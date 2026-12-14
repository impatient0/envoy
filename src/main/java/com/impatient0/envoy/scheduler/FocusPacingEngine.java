package com.impatient0.envoy.scheduler;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.PickupCurve;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;

/**
 * Unified probabilistic {@code focus} ([0.0, 1.0]) attention and presence timing engine (ADR 0005 §2).
 * Replaces binary {@code active_window} and {@code BurstPressureTracker} with continuous exponential decay,
 * saturating event boosts, viewport reconciliation across restarts, smooth pickup-delay interpolation,
 * and exact closed-form survival-time sampling for {@code hold_in_chat_sec} and {@code offline_delay_sec}.
 */
public class FocusPacingEngine {

    private static final double LN_2 = Math.log(2.0);
    private static final double MIN_UNIFORM = 1e-12;
    private static final double PICKUP_LOG_OFFSET_MS = 1000.0;
    private static final double PHOTO_GLANCE_SEC = 3.0;
    private static final double MAX_BURST_PHOTO_GLANCE_SEC = 15.0;
    private static final double DOCUMENT_SKIM_MAX_SEC = 25.0;
    private static final double DOCUMENT_FALLBACK_GLANCE_SEC = 8.0;
    private static final double INGESTION_JITTER_FRACTION = 0.15;
    private static final double[] LANCZOS_COEFFS = {
        0.99999999999980993,
        676.5203681218851,
        -1259.1392167224028,
        771.32342877765313,
        -176.61502916214059,
        12.507343278686905,
        -0.13857109526572012,
        9.9843695780195716e-6,
        1.5056327351493116e-7
    };

    private final PolicyCatalogProvider catalogProvider;
    private final DoubleSupplier randomDouble;
    private final ConcurrentHashMap<Long, FocusState> states = new ConcurrentHashMap<>();

    public FocusPacingEngine(PolicyCatalogProvider catalogProvider, DoubleSupplier randomDouble) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.randomDouble = Objects.requireNonNull(randomDouble, "randomDouble must not be null");
    }

    /**
     * Returns the decayed {@code focus} value in {@code [0.0, 1.0]} for {@code chatId} at {@code now}
     * without mutating state.
     */
    public double currentFocus(long chatId, Instant now) {
        return currentFocus(focusConfig(), chatId, now);
    }

    public double currentFocus(ResolvedPolicy policy, long chatId, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return currentFocus(policy.focus(), chatId, now);
    }

    public double currentFocus(PolicyCatalog.Defaults.Focus focus, long chatId, Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        FocusState state = states.get(chatId);
        if (state == null) {
            return 0.0;
        }
        return decay(state.focus(), state.updatedAt(), now, focus);
    }

    /**
     * Reconciles in-memory {@code focus} against authoritative {@code tg-cadence} viewport metadata
     * ({@code daemon_in_chat} / {@code last_daemon_in_chat_at}) across cold starts or restarts (ADR 0005 §2).
     */
    public double reconcileViewport(
            long chatId, boolean daemonInChat, Long lastDaemonInChatAtSec, Instant now) {
        return reconcileViewport(focusConfig(), chatId, daemonInChat, lastDaemonInChatAtSec, now);
    }

    public double reconcileViewport(
            ResolvedPolicy policy, long chatId, boolean daemonInChat, Long lastDaemonInChatAtSec, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return reconcileViewport(policy.focus(), chatId, daemonInChat, lastDaemonInChatAtSec, now);
    }

    public double reconcileViewport(
            PolicyCatalog.Defaults.Focus focus,
            long chatId,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        FocusState updated = states.compute(chatId, (id, prev) -> {
            double base = prev == null ? 0.0 : decay(prev.focus(), prev.updatedAt(), now, focus);
            double reconciled = applyViewportFloor(base, daemonInChat, lastDaemonInChatAtSec, now, focus);
            return new FocusState(reconciled, now);
        });
        return updated.focus();
    }

    /**
     * Records an incoming peer burst of {@code messageCount} messages, reconciling viewport state first
     * and applying saturating boosts {@code f' = 1 - (1 - f) * (1 - b_peer)^n} (ADR 0005 §2).
     */
    public double recordPeerMessages(
            long chatId,
            int messageCount,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now) {
        return recordPeerMessages(focusConfig(), chatId, messageCount, daemonInChat, lastDaemonInChatAtSec, now);
    }

    public double recordPeerMessages(
            ResolvedPolicy policy,
            long chatId,
            int messageCount,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return recordPeerMessages(policy.focus(), chatId, messageCount, daemonInChat, lastDaemonInChatAtSec, now);
    }

    public double recordPeerMessages(
            PolicyCatalog.Defaults.Focus focus,
            long chatId,
            int messageCount,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        int n = Math.max(1, messageCount);
        FocusState updated = states.compute(chatId, (id, prev) -> {
            double base = prev == null ? 0.0 : decay(prev.focus(), prev.updatedAt(), now, focus);
            double reconciled = applyViewportFloor(base, daemonInChat, lastDaemonInChatAtSec, now, focus);
            double boosted = 1.0 - (1.0 - reconciled) * Math.pow(1.0 - focus.peerMessageBoost(), n);
            return new FocusState(clampUnit(boosted), now);
        });
        return updated.focus();
    }

    /**
     * Boosts {@code focus} after an outbound {@code send_message} using the classifier-mapped {@code dwellBoost}.
     */
    public double recordOutboundSend(long chatId, double dwellBoost, Instant now) {
        return recordOutboundSend(focusConfig(), chatId, dwellBoost, now);
    }

    public double recordOutboundSend(ResolvedPolicy policy, long chatId, double dwellBoost, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return recordOutboundSend(policy.focus(), chatId, dwellBoost, now);
    }

    public double recordOutboundSend(
            PolicyCatalog.Defaults.Focus focus, long chatId, double dwellBoost, Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        double safeBoost = Double.isFinite(dwellBoost) && dwellBoost > 0.0 ? Math.min(1.0, dwellBoost) : 0.0;
        FocusState updated = states.compute(chatId, (id, prev) -> {
            double base = prev == null ? 0.0 : decay(prev.focus(), prev.updatedAt(), now, focus);
            // ADR 0005 §2: Saturating boost matching recordPeerMessages so a single high-dwell turn never snaps to 1.0.
            double boosted = 1.0 - (1.0 - base) * (1.0 - safeBoost);
            return new FocusState(clampUnit(boosted), now);
        });
        return updated.focus();
    }

    /**
     * Applies a lighter {@code ack_boost} after lightweight outbound acknowledgements
     * ({@code send_reaction} or explicit {@code mark_as_read}).
     */
    public double recordOutboundAck(long chatId, Instant now) {
        return recordOutboundAck(focusConfig(), chatId, now);
    }

    public double recordOutboundAck(ResolvedPolicy policy, long chatId, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return recordOutboundAck(policy.focus(), chatId, now);
    }

    public double recordOutboundAck(PolicyCatalog.Defaults.Focus focus, long chatId, Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        double ackBoost = clampUnit(focus.ackBoost());
        FocusState updated = states.compute(chatId, (id, prev) -> {
            double base = prev == null ? 0.0 : decay(prev.focus(), prev.updatedAt(), now, focus);
            // ADR 0005 §2: Saturating boost matching recordPeerMessages.
            double boosted = 1.0 - (1.0 - base) * (1.0 - ackBoost);
            return new FocusState(clampUnit(boosted), now);
        });
        return updated.focus();
    }

    /**
     * Applies cumulative saturating outbound boosts once per write batch using
     * {@code f' = 1 - (1 - f) * prod(1 - b_i)} across at most one classifier {@code dwellBoost}
     * (when {@code hasSendMessage == true}), {@code sticker_boost} per {@code send_sticker}, and
     * {@code ack_boost} per {@code send_reaction} / {@code mark_as_read} (ADR 0016 §3).
     */
    public double recordOutboundBatch(
            long chatId,
            boolean hasSendMessage,
            double dwellBoost,
            int stickerCount,
            int ackCount,
            Instant now) {
        return recordOutboundBatch(focusConfig(), chatId, hasSendMessage, dwellBoost, stickerCount, ackCount, now);
    }

    public double recordOutboundBatch(
            ResolvedPolicy policy,
            long chatId,
            boolean hasSendMessage,
            double dwellBoost,
            int stickerCount,
            int ackCount,
            Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return recordOutboundBatch(policy.focus(), chatId, hasSendMessage, dwellBoost, stickerCount, ackCount, now);
    }

    public double recordOutboundBatch(
            PolicyCatalog.Defaults.Focus focus,
            long chatId,
            boolean hasSendMessage,
            double dwellBoost,
            int stickerCount,
            int ackCount,
            Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(now, "now must not be null");
        double safeDwell = hasSendMessage && Double.isFinite(dwellBoost) && dwellBoost > 0.0
                ? Math.min(1.0, dwellBoost)
                : 0.0;
        double stickerBoost = stickerBoost(focus);
        double ackBoost = clampUnit(focus.ackBoost());
        int safeStickers = Math.max(0, stickerCount);
        int safeAcks = Math.max(0, ackCount);
        FocusState updated = states.compute(chatId, (id, prev) -> {
            double base = prev == null ? 0.0 : decay(prev.focus(), prev.updatedAt(), now, focus);
            // ADR 0016 §3: Single turn-level cumulative saturating composition across the batch.
            double retention = 1.0;
            if (hasSendMessage) {
                retention *= (1.0 - safeDwell);
            }
            if (safeStickers > 0) {
                retention *= Math.pow(1.0 - stickerBoost, safeStickers);
            }
            if (safeAcks > 0) {
                retention *= Math.pow(1.0 - ackBoost, safeAcks);
            }
            double boosted = 1.0 - (1.0 - base) * retention;
            return new FocusState(clampUnit(boosted), now);
        });
        return updated.focus();
    }

    /**
     * Derives the constant {@code send_sticker} focus boost from {@code ack_boost}, bounded to {@code [0, 1]}
     * (ADR 0016 §3).
     */
    public static double stickerBoost(PolicyCatalog.Defaults.Focus focus) {
        Objects.requireNonNull(focus, "focus must not be null");
        return clampUnit(focus.ackBoost() * 1.5);
    }

    /**
     * Immediately zeroes {@code focus} for {@code chatId} on {@code human_takeover} (ADR 0005 §2).
     */
    public void resetOnTakeover(long chatId) {
        states.remove(chatId);
    }

    /**
     * Returns a read-only pacing snapshot (live decayed {@code focus}, derived pickup delay range,
     * and expected mean viewport hold) for {@code chatId} without mutating internal focus state (ADR 0009 §3).
     */
    public FocusSnapshot snapshot(ResolvedPolicy policy, long chatId, Instant now) {
        return snapshot(policy, chatId, false, null, now);
    }

    /**
     * Returns a read-only pacing snapshot for {@code chatId}, reconciling read-only against optional
     * {@code tg-cadence} viewport metadata ({@code daemonInChat} / {@code lastDaemonInChatAtSec}) without
     * mutating internal focus state (ADR 0009 §3).
     */
    public FocusSnapshot snapshot(
            ResolvedPolicy policy,
            long chatId,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(now, "now must not be null");
        PolicyCatalog.Defaults.Focus cfg = policy.focus();
        double base = currentFocus(cfg, chatId, now);
        // ADR 0009 §3: Reconcile read-only against viewport metadata without mutating FocusPacingEngine state.
        double focus = applyViewportFloor(base, daemonInChat, lastDaemonInChatAtSec, now, cfg);
        PickupBoundsMs bounds = pickupBoundsMs(policy, focus, daemonInChat);
        double maxHoldSec = cfg.maxHold().toMillis() / 1000.0;
        double expectedHoldSec;
        if (maxHoldSec <= 0.0) {
            expectedHoldSec = 0.0;
        } else {
            double tauHigh = Math.max(0.001, cfg.highFocusMeanHold().toMillis() / 1000.0);
            double tauLow = Math.max(0.001, cfg.lowFocusMeanHold().toMillis() / 1000.0);
            expectedHoldSec = Math.min(maxHoldSec, Math.max(0.0, lerp(tauLow, tauHigh, clampUnit(focus))));
        }
        return new FocusSnapshot(
                focus,
                bounds.minMs() / 1000.0,
                bounds.maxMs() / 1000.0,
                expectedHoldSec);
    }

    /**
     * Samples a smooth pickup delay before waking a dialog turn (ADR 0005 §2):
     * {@code 0s} when {@code daemonInChat == true}; otherwise interpolates continuously as a function of
     * {@code (1 - focus)^pickup_exponent} between the warm floor and the profile's {@code [min_delay, max_delay]}.
     */
    public Duration samplePickupDelay(ResolvedPolicy policy, double focus, boolean daemonInChat) {
        Objects.requireNonNull(policy, "policy must not be null");
        PickupBoundsMs bounds = pickupBoundsMs(policy, focus, daemonInChat);
        long effMinMs = bounds.minMs();
        long effMaxMs = bounds.maxMs();
        if (effMaxMs == effMinMs) {
            return Duration.ofMillis(effMinMs);
        }
        double u = sampleUnit();
        // Shifted log-uniform over [effMinMs, effMaxMs] preserves heavy-tailed human reply pickups
        // (fast median with realistic upper tail) while handling effMinMs == 0 cleanly (ADR 0005 §2).
        double lo = effMinMs + PICKUP_LOG_OFFSET_MS;
        double hi = effMaxMs + PICKUP_LOG_OFFSET_MS;
        long sampledMs = Math.round(lo * Math.pow(hi / lo, u) - PICKUP_LOG_OFFSET_MS);
        return Duration.ofMillis(Math.min(effMaxMs, Math.max(effMinMs, sampledMs)));
    }

    private static PickupBoundsMs pickupBoundsMs(ResolvedPolicy policy, double focus, boolean daemonInChat) {
        if (daemonInChat) {
            return new PickupBoundsMs(0L, 0L);
        }
        PickupCurve curve = policy.pickupCurve();
        long coldMinMs = Math.max(0L, curve.minDelay().toMillis());
        long coldMaxMs = Math.max(coldMinMs, curve.maxDelay().toMillis());
        if (coldMinMs == 0L && coldMaxMs == 0L) {
            return new PickupBoundsMs(0L, 0L);
        }

        // ADR 0008 §1: Use the chat's resolved 3-tier behavioral focus parameters.
        PolicyCatalog.Defaults.Focus cfg = policy.focus();
        // Warm floor never exceeds the profile's cold-start bounds (e.g., instant_pickup 0s-5s).
        long warmMinMs = Math.min(coldMinMs, Math.max(0L, cfg.warmMinDelay().toMillis()));
        long warmMaxMs = Math.min(coldMaxMs, Math.max(warmMinMs, cfg.warmMaxDelay().toMillis()));

        double g = Math.pow(1.0 - clampUnit(focus), cfg.pickupExponent());
        long effMinMs = Math.round(lerp(warmMinMs, coldMinMs, g));
        long effMaxMs = Math.max(effMinMs, Math.round(lerp(warmMaxMs, coldMaxMs, g)));
        return new PickupBoundsMs(effMinMs, effMaxMs);
    }

    /**
     * Proportionally accelerates an already-pending wake's remaining delay when a follow-up peer burst
     * raises {@code focus} from {@code focusBefore} to {@code focusAfter} (ADR 0005 §2).
     * Avoids the downward order-statistics collapse caused by taking {@code min(existingWake, newRandomSample)}
     * across multiple independent draws, while preserving strict monotonicity ({@code result <= remainingDelay}).
     */
    public Duration acceleratePendingDelay(
            ResolvedPolicy policy,
            Duration remainingDelay,
            double focusBefore,
            double focusAfter,
            boolean daemonInChat) {
        Objects.requireNonNull(policy, "policy must not be null");
        if (daemonInChat || remainingDelay == null || remainingDelay.isZero() || remainingDelay.isNegative()) {
            return Duration.ZERO;
        }
        long remainingMs = remainingDelay.toMillis();
        // ADR 0008 §1: Use the chat's resolved 3-tier behavioral focus parameters.
        PolicyCatalog.Defaults.Focus cfg = policy.focus();
        double fBefore = clampUnit(focusBefore);
        double fAfter = Math.max(fBefore, clampUnit(focusAfter));
        double gBefore = Math.pow(1.0 - fBefore, cfg.pickupExponent());
        double gAfter = Math.pow(1.0 - fAfter, cfg.pickupExponent());
        if (gBefore <= 1e-9) {
            return remainingDelay;
        }
        double ratio = Math.clamp(gAfter / gBefore, 0.0, 1.0);
        long coldMinMs = Math.max(0L, policy.pickupCurve().minDelay().toMillis());
        long warmMinMs = Math.min(coldMinMs, Math.max(0L, cfg.warmMinDelay().toMillis()));
        long floorMs = Math.min(remainingMs, warmMinMs);
        long scaledMs = Math.round(remainingMs * ratio);
        return Duration.ofMillis(Math.min(remainingMs, Math.max(floorMs, scaledMs)));
    }

    /**
     * Samples {@code hold_in_chat_sec} from the Weibull-shaped decaying-focus survival distribution
     * {@code S(t) = exp(-[Gamma(1 + 1/k) * Lambda_1(t)]^k)} with linear mean hold
     * {@code tau(f) = tau_low + (tau_high - tau_low) * f} (ADR 0005 §2).
     */
    public double sampleHoldInChatSec(long chatId, Instant now) {
        return sampleHoldInChatSec(focusConfig(), chatId, now);
    }

    public double sampleHoldInChatSec(ResolvedPolicy policy, long chatId, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return sampleHoldInChatSec(policy.focus(), chatId, now);
    }

    public double sampleHoldInChatSec(PolicyCatalog.Defaults.Focus focus, long chatId, Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        return sampleHoldInChatSec(focus, currentFocus(focus, chatId, now));
    }

    public double sampleHoldInChatSec(double focus0) {
        return sampleHoldInChatSec(focusConfig(), focus0);
    }

    public double sampleHoldInChatSec(ResolvedPolicy policy, double focus0) {
        Objects.requireNonNull(policy, "policy must not be null");
        return sampleHoldInChatSec(policy.focus(), focus0);
    }

    public double sampleHoldInChatSec(PolicyCatalog.Defaults.Focus cfg, double focus0) {
        Objects.requireNonNull(cfg, "focus must not be null");
        double maxHoldSec = cfg.maxHold().toMillis() / 1000.0;
        if (maxHoldSec <= 0.0) {
            return 0.0;
        }
        double f0 = clampUnit(focus0);
        double tauHigh = Math.max(0.001, cfg.highFocusMeanHold().toMillis() / 1000.0);
        double tauLow = Math.max(0.001, cfg.lowFocusMeanHold().toMillis() / 1000.0);
        double halfLifeSec = Math.max(0.001, cfg.halfLife().toMillis() / 1000.0);
        double kd = LN_2 / halfLifeSec;
        double k = Math.max(1.0, cfg.holdShape());

        double u = Math.max(MIN_UNIFORM, sampleUnit());
        // ADR 0005 §2: Closed-form overflow-safe Weibull-shaped decaying-focus survival inverse.
        double eEff = Math.pow(-Math.log(u), 1.0 / k) / gamma(1.0 + 1.0 / k);
        double deltaTau = Math.max(0.0, tauHigh - tauLow);
        double sampled;
        if (deltaTau <= 1e-12 || f0 <= 1e-12) {
            sampled = tauLow * eEff;
        } else {
            double a = kd * tauLow * eEff;
            double logTerm = Math.log1p((deltaTau * f0 / tauLow) * (-Math.expm1(-a)));
            sampled = (a + logTerm) / kd;
        }
        return Math.min(maxHoldSec, Math.max(0.0, sampled));
    }

    /**
     * Samples {@code offline_delay_sec} from the focus-modulated chat-list linger hazard (ADR 0005 §2).
     */
    public double sampleOfflineDelaySec(long chatId, Instant now) {
        return sampleOfflineDelaySec(focusConfig(), chatId, now);
    }

    public double sampleOfflineDelaySec(ResolvedPolicy policy, long chatId, Instant now) {
        Objects.requireNonNull(policy, "policy must not be null");
        return sampleOfflineDelaySec(policy.focus(), chatId, now);
    }

    public double sampleOfflineDelaySec(PolicyCatalog.Defaults.Focus focus, long chatId, Instant now) {
        Objects.requireNonNull(focus, "focus must not be null");
        return sampleOfflineDelaySec(focus, currentFocus(focus, chatId, now));
    }

    public double sampleOfflineDelaySec(double focus0) {
        return sampleOfflineDelaySec(focusConfig(), focus0);
    }

    public double sampleOfflineDelaySec(ResolvedPolicy policy, double focus0) {
        Objects.requireNonNull(policy, "policy must not be null");
        return sampleOfflineDelaySec(policy.focus(), focus0);
    }

    public double sampleOfflineDelaySec(PolicyCatalog.Defaults.Focus cfg, double focus0) {
        Objects.requireNonNull(cfg, "focus must not be null");
        double minSec = cfg.minOffline().toMillis() / 1000.0;
        double maxSec = cfg.maxOffline().toMillis() / 1000.0;
        if (maxSec <= minSec) {
            return Math.max(0.0, minSec);
        }
        double lowMean = cfg.lowFocusMeanOffline().toMillis() / 1000.0;
        double highMean = cfg.highFocusMeanOffline().toMillis() / 1000.0;
        double mean = lerp(lowMean, highMean, clampUnit(focus0));
        double u = Math.max(MIN_UNIFORM, sampleUnit());
        double sampled = -mean * Math.log(u);
        return Math.min(maxSec, Math.max(minSec, sampled));
    }

    /**
     * Returns the configured pre-LLM {@code mark_as_read} viewport headroom duration in seconds (ADR 0005 §3).
     */
    public double earlyReadHeadroomSec() {
        return Math.max(0.0, focusConfig().earlyReadHeadroom().toMillis() / 1000.0);
    }

    /**
     * Universal content-aware ingestion-delay calculator over an unread peer burst (ADR 0020 §1):
     * sums text/caption reading time, duration-bearing media playback ({@code voice}, {@code audio},
     * {@code video_note}, {@code video}), bounded photo glances, and bounded document skims (with
     * fixed fallback when extracted text is absent), applies light {@code ±15%} multiplicative jitter,
     * and clamps to {@code [min_ingestion_delay, max_ingestion_delay]}.
     */
    public double computeIngestionDelaySec(List<IngestionItem> items) {
        return computeIngestionDelaySec(focusConfig(), items);
    }

    public double computeIngestionDelaySec(ResolvedPolicy policy, List<IngestionItem> items) {
        Objects.requireNonNull(policy, "policy must not be null");
        return computeIngestionDelaySec(policy.focus(), items);
    }

    public double computeIngestionDelaySec(PolicyCatalog.Defaults.Focus cfg, List<IngestionItem> items) {
        Objects.requireNonNull(cfg, "focus must not be null");
        double minSec = Math.max(0.0, cfg.minIngestionDelay().toMillis() / 1000.0);
        double maxSec = Math.max(minSec, cfg.maxIngestionDelay().toMillis() / 1000.0);
        double readingCps = Math.max(1e-6, cfg.readingCharsPerSec());
        double mediaSpeed = Math.max(1e-6, cfg.mediaIngestionSpeed());

        double rawSec = 0.0;
        int photoCount = 0;
        if (items != null) {
            for (IngestionItem item : items) {
                if (item == null) {
                    continue;
                }
                if (item.textLength() > 0) {
                    rawSec += item.textLength() / readingCps;
                }
                String mt = item.mediaType();
                if (mt == null) {
                    continue;
                }
                switch (mt) {
                    case "voice", "audio", "video_note", "video" -> {
                        Double dur = item.mediaDurationSec();
                        if (dur != null && Double.isFinite(dur) && dur > 0.0) {
                            rawSec += dur / mediaSpeed;
                        }
                    }
                    case "photo" -> photoCount++;
                    case "document" -> {
                        String extracted = item.extractedDocumentText();
                        if (extracted != null && !extracted.isBlank()) {
                            double skimSec = Math.min(
                                    DOCUMENT_SKIM_MAX_SEC,
                                    extracted.length() / (2.0 * readingCps));
                            rawSec += skimSec / mediaSpeed;
                        } else {
                            rawSec += DOCUMENT_FALLBACK_GLANCE_SEC / mediaSpeed;
                        }
                    }
                    default -> {
                        // Stickers, GIFs, and unknown media rely on caption chars and min_ingestion_delay floor.
                    }
                }
            }
        }
        if (photoCount > 0) {
            double photoGlanceSec = Math.min(MAX_BURST_PHOTO_GLANCE_SEC, photoCount * PHOTO_GLANCE_SEC);
            rawSec += photoGlanceSec / mediaSpeed;
        }

        double jitterMultiplier = (1.0 - INGESTION_JITTER_FRACTION)
                + (2.0 * INGESTION_JITTER_FRACTION) * sampleUnit();
        double jittered = rawSec * jitterMultiplier;
        return Math.min(maxSec, Math.max(minSec, jittered));
    }

    static double gamma(double z) {
        double shifted = z - 1.0;
        double x = LANCZOS_COEFFS[0];
        for (int i = 1; i < LANCZOS_COEFFS.length; i++) {
            x += LANCZOS_COEFFS[i] / (shifted + i);
        }
        double t = shifted + 7.5;
        return Math.sqrt(2.0 * Math.PI) * Math.pow(t, shifted + 0.5) * Math.exp(-t) * x;
    }

    private PolicyCatalog.Defaults.Focus focusConfig() {
        return catalogProvider.current().defaults().focus();
    }

    private double sampleUnit() {
        double raw = randomDouble.getAsDouble();
        if (!Double.isFinite(raw)) {
            return 0.5;
        }
        return clampUnit(raw);
    }

    private static double applyViewportFloor(
            double currentFocus,
            boolean daemonInChat,
            Long lastDaemonInChatAtSec,
            Instant now,
            PolicyCatalog.Defaults.Focus cfg) {
        if (daemonInChat) {
            return Math.max(currentFocus, cfg.inChatReconcileFocus());
        }
        if (lastDaemonInChatAtSec != null && lastDaemonInChatAtSec > 0L) {
            Instant lastAt = Instant.ofEpochSecond(lastDaemonInChatAtSec);
            double decayedFloor = decay(cfg.inChatReconcileFocus(), lastAt, now, cfg);
            return Math.max(currentFocus, decayedFloor);
        }
        return currentFocus;
    }

    private static double decay(
            double focus0, Instant from, Instant to, PolicyCatalog.Defaults.Focus cfg) {
        if (focus0 <= 0.0 || from == null || to == null) {
            return 0.0;
        }
        double dtSec = Math.max(0.0, Duration.between(from, to).toMillis() / 1000.0);
        if (dtSec == 0.0) {
            return clampUnit(focus0);
        }
        double halfLifeSec = Math.max(0.001, cfg.halfLife().toMillis() / 1000.0);
        return clampUnit(focus0 * Math.pow(0.5, dtSec / halfLifeSec));
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    private static double clampUnit(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private record PickupBoundsMs(long minMs, long maxMs) {}

    public record FocusSnapshot(
            @JsonProperty("focus") double focus,
            @JsonProperty("min_pickup_sec") double minPickupSec,
            @JsonProperty("max_pickup_sec") double maxPickupSec,
            @JsonProperty("expected_hold_sec") double expectedHoldSec) {}

    public record IngestionItem(
            int textLength,
            String mediaType,
            Double mediaDurationSec,
            String extractedDocumentText) {

        public IngestionItem {
            textLength = Math.max(0, textLength);
            mediaType = (mediaType == null || mediaType.isBlank())
                    ? null
                    : mediaType.trim().toLowerCase(Locale.ROOT);
        }
    }

    private record FocusState(double focus, Instant updatedAt) {}
}
