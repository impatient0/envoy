package com.impatient0.envoy.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class FocusPacingEngineTest {

    private final PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
    private final PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalog);

    @Test
    void decaysExponentiallyReconcilesViewportAndResetsOnTakeover() {
        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        ResolvedPolicy chat1 = resolver.resolve(1L, List.of("friend"));
        ResolvedPolicy chat2 = resolver.resolve(2L, List.of("friend"));
        ResolvedPolicy chat3 = resolver.resolve(3L, List.of("friend"));
        ResolvedPolicy chat4 = resolver.resolve(4L, List.of("friend"));
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");

        assertThat(engine.currentFocus(chat1, 1L, t0)).isZero();

        // 1 bubble boost: 1 - (1 - 0) * (1 - 0.10)^1 = 0.10
        double f1 = engine.recordPeerMessages(chat1, 1L, 1, false, null, t0);
        assertThat(f1).isCloseTo(0.10, within(1e-9));

        // 2 more bubbles immediately: 1 - (1 - 0.10) * 0.90^2 = 1 - 0.729 = 0.271
        double f2 = engine.recordPeerMessages(chat1, 1L, 2, false, null, t0);
        assertThat(f2).isCloseTo(0.271, within(1e-9));

        // Half-life = 150s -> after 150s focus halves cleanly
        assertThat(engine.currentFocus(chat1, 1L, t0.plus(Duration.ofSeconds(150))))
                .isCloseTo(0.271 / 2.0, within(1e-9));

        // Restart viewport reconciliation: daemon_in_chat=true floors at in_chat_reconcile_focus (0.75)
        double reconciledInChat = engine.reconcileViewport(chat2, 2L, true, null, t0);
        assertThat(reconciledInChat).isCloseTo(0.75, within(1e-9));

        // Restart viewport reconciliation: last_daemon_in_chat_at 150s ago floors at 0.75 / 2 = 0.375
        double reconciledRecent = engine.reconcileViewport(
                chat3, 3L, false, t0.minus(Duration.ofSeconds(150)).getEpochSecond(), t0);
        assertThat(reconciledRecent).isCloseTo(0.375, within(1e-9));

        // human_takeover zeroes focus immediately
        engine.resetOnTakeover(1L);
        assertThat(engine.currentFocus(chat1, 1L, t0)).isZero();

        // Saturating outbound boosts: f' = 1 - (1 - f) * (1 - boost) (never snaps directly to 1.0)
        double afterHighDwell = engine.recordOutboundSend(chat4, 4L, 0.60, t0);
        assertThat(afterHighDwell).isCloseTo(0.60, within(1e-9));
        double afterSecondHighDwell = engine.recordOutboundSend(chat4, 4L, 0.60, t0);
        assertThat(afterSecondHighDwell).isCloseTo(0.84, within(1e-9));
        double afterAck = engine.recordOutboundAck(chat4, 4L, t0);
        assertThat(afterAck).isCloseTo(1.0 - (1.0 - 0.84) * (1.0 - 0.15), within(1e-9));
    }

    @Test
    void interpolatesPickupDelaySmoothlyAndReturnsZeroWhenDaemonInChat() {
        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 1.0);
        ResolvedPolicy friend = resolver.resolve(10L, List.of("friend")); // 30s..20m

        // Active viewport -> 0s pickup delay
        assertThat(engine.samplePickupDelay(friend, 0.0, true)).isEqualTo(Duration.ZERO);

        // Cold start (focus = 0.0) -> maxDelay (20m) with random=1.0
        assertThat(engine.samplePickupDelay(friend, 0.0, false)).isEqualTo(Duration.ofMinutes(20));

        // Max focus (focus = 1.0) -> warmMaxDelay (4s) with random=1.0
        assertThat(engine.samplePickupDelay(friend, 1.0, false)).isEqualTo(Duration.ofSeconds(4));

        // Mid focus (focus = 0.5) -> strictly between warm floor and cold max
        Duration mid = engine.samplePickupDelay(friend, 0.5, false);
        assertThat(mid).isGreaterThan(Duration.ofSeconds(4)).isLessThan(Duration.ofMinutes(20));

        // Shifted log-uniform at u=0.5 produces geometric-like median (~192s), well below linear midpoint (615s)
        FocusPacingEngine medianEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        Duration coldMedian = medianEngine.samplePickupDelay(friend, 0.0, false);
        assertThat(coldMedian).isGreaterThan(Duration.ofSeconds(150)).isLessThan(Duration.ofSeconds(240));

        // Proportional pending wake acceleration shrinks monotonically by (1 - fAfter)/(1 - fBefore)
        Duration accelerated = engine.acceleratePendingDelay(friend, Duration.ofSeconds(400), 0.10, 0.19, false);
        assertThat(accelerated).isEqualTo(Duration.ofSeconds(360));
        assertThat(engine.acceleratePendingDelay(friend, Duration.ofSeconds(400), 0.10, 0.19, true))
                .isEqualTo(Duration.ZERO);

        // Warm floor never exceeds profile cold bounds (untagged 0s..0s -> 0s)
        ResolvedPolicy untagged = resolver.resolve(11L, List.of());
        assertThat(engine.samplePickupDelay(untagged, 0.9, false)).isEqualTo(Duration.ZERO);
    }

    @Test
    void samplesExactClosedFormWeibullSurvivalTimesAndReadBeatBounds() {
        double u = Math.exp(-1.0); // -ln(u) = 1.0
        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(catalog, () -> u);
        ResolvedPolicy friendPolicy = resolver.resolve(1L, List.of("friend"));

        // With hold_shape = 1.8 and f0 = 0.0: T = tauLow * (-ln u)^(1/k) / Gamma(1 + 1/k)
        PolicyCatalog.Defaults.Focus cfg = catalog.defaults().focus();
        double k = cfg.holdShape();
        double gammaFactor = FocusPacingEngine.gamma(1.0 + 1.0 / k);
        assertThat(k).isEqualTo(1.8);
        assertThat(FocusPacingEngine.gamma(2.0)).isCloseTo(1.0, within(1e-12));
        assertThat(FocusPacingEngine.gamma(1.5)).isCloseTo(Math.sqrt(Math.PI) / 2.0, within(1e-12));

        double lowHold = engine.sampleHoldInChatSec(friendPolicy, 0.0);
        assertThat(lowHold).isCloseTo(8.0 / gammaFactor, within(1e-6));

        // Monotonicity in focus0 and verify exact Weibull-decay cumulative hazard identity:
        // [Gamma(1 + 1/k) * Lambda_1(T)]^k == -ln(u)
        double midHold = engine.sampleHoldInChatSec(friendPolicy, 0.5);
        double highHold = engine.sampleHoldInChatSec(friendPolicy, 0.8);
        double fullHold = engine.sampleHoldInChatSec(friendPolicy, 1.0);
        assertThat(lowHold).isLessThan(midHold);
        assertThat(midHold).isLessThan(highHold);
        assertThat(highHold).isLessThan(fullHold);
        assertThat(fullHold).isLessThanOrEqualTo(240.0);

        double tauLow = cfg.lowFocusMeanHold().toMillis() / 1000.0;
        double tauHigh = cfg.highFocusMeanHold().toMillis() / 1000.0;
        double deltaTau = tauHigh - tauLow;
        double kd = Math.log(2.0) / (cfg.halfLife().toMillis() / 1000.0);
        double lambda1 = (1.0 / (kd * tauLow))
                * Math.log((tauLow * Math.exp(kd * highHold) + deltaTau * 0.8) / (tauLow + deltaTau * 0.8));
        assertThat(Math.pow(gammaFactor * lambda1, k)).isCloseTo(1.0, within(1e-6));

        // k = 1.0 reduces cleanly to exponential survival at f0 = 0 (T = tauLow * (-ln u) = 8.0s)
        PolicyCatalog k1Catalog = withFocusOverrides(catalog, 1.0, cfg.halfLife(), Duration.ofSeconds(240));
        ResolvedPolicy k1Policy = PolicyResolver.forStaticCatalog(k1Catalog).resolve(1L, List.of("friend"));
        FocusPacingEngine k1Engine = SchedulerFixtures.focusPacingEngine(k1Catalog, () -> u);
        assertThat(k1Engine.sampleHoldInChatSec(k1Policy, 0.0)).isCloseTo(8.0, within(1e-6));
        double k1High = k1Engine.sampleHoldInChatSec(k1Policy, 0.8);
        double k1Lambda1 = (1.0 / (kd * tauLow))
                * Math.log((tauLow * Math.exp(kd * k1High) + deltaTau * 0.8) / (tauLow + deltaTau * 0.8));
        assertThat(k1Lambda1).isCloseTo(1.0, within(1e-6));

        // Monotonicity in uniform draw U (smaller U -> longer survival)
        FocusPacingEngine p90Engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.1);
        FocusPacingEngine p10Engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.9);
        assertThat(p90Engine.sampleHoldInChatSec(friendPolicy, 0.5))
                .isGreaterThan(p10Engine.sampleHoldInChatSec(friendPolicy, 0.5));

        // Empirical constant-focus mean at f0 = 0 matches tauLow = 8.0s via Gamma(1 + 1/k) normalization
        double sum = 0.0;
        int n = 1000;
        for (int i = 0; i < n; i++) {
            double ui = (i + 0.5) / n;
            FocusPacingEngine sampleEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> ui);
            sum += sampleEngine.sampleHoldInChatSec(friendPolicy, 0.0);
        }
        assertThat(sum / n).isCloseTo(8.0, within(0.15));

        // Overflow safety under extreme tail u = 1e-12 and fast half-life (kd * tauLow * eEff >> 1000)
        PolicyCatalog extremeCatalog = withFocusOverrides(catalog, 1.8, Duration.ofMillis(10), Duration.ofSeconds(100_000));
        ResolvedPolicy extremePolicy = PolicyResolver.forStaticCatalog(extremeCatalog).resolve(1L, List.of("friend"));
        FocusPacingEngine extremeTailEngine = SchedulerFixtures.focusPacingEngine(extremeCatalog, () -> 1e-12);
        double extremeHold = extremeTailEngine.sampleHoldInChatSec(extremePolicy, 1.0);
        assertThat(extremeHold).isFinite().isPositive().isLessThanOrEqualTo(100_000.0);

        // Offline linger scales smoothly with focus and clamps to [minOffline, maxOffline]
        double lowOff = engine.sampleOfflineDelaySec(friendPolicy, 0.0);
        double highOff = engine.sampleOfflineDelaySec(friendPolicy, 1.0);
        assertThat(lowOff).isCloseTo(10.0, within(1e-6));
        assertThat(highOff).isCloseTo(30.0, within(1e-6));

        // Universal content-aware ingestion delay (ADR 0020 §1):
        // Empty / short burst clamps to min_ingestion_delay (1.0s)
        FocusPacingEngine neutralEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of())).isCloseTo(1.0, within(1e-9));
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(10, null, null, null)))).isCloseTo(1.0, within(1e-9));
        // 100 chars at 25 cps -> 4.0s
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(100, null, null, null)))).isCloseTo(4.0, within(1e-9));
        // 90s voice note at speed 1.25 -> 72.0s; + 25 char caption -> 73.0s
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(25, "voice", 90.0, null)))).isCloseTo(73.0, within(1e-9));
        // Photo glance (3s / 1.25 = 2.4s each, capped at 15s / 1.25 = 12s per burst)
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(0, "photo", null, null)))).isCloseTo(2.4, within(1e-9));
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(0, "photo", null, null),
                new FocusPacingEngine.IngestionItem(0, "photo", null, null),
                new FocusPacingEngine.IngestionItem(0, "photo", null, null),
                new FocusPacingEngine.IngestionItem(0, "photo", null, null),
                new FocusPacingEngine.IngestionItem(0, "photo", null, null),
                new FocusPacingEngine.IngestionItem(0, "photo", null, null)))).isCloseTo(12.0, within(1e-9));
        // Document with extractedText (500 chars at 2x 25 cps = 10s / 1.25 = 8.0s) and without (8s / 1.25 = 6.4s)
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(0, "document", null, "x".repeat(500))))).isCloseTo(8.0, within(1e-9));
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(0, "document", null, null)))).isCloseTo(6.4, within(1e-9));
        // Very long voice note clamps to max_ingestion_delay (180.0s)
        assertThat(neutralEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(0, "voice", 500.0, null)))).isCloseTo(180.0, within(1e-9));
        // Multiplicative ±15% jitter (sampleUnit 0.0 -> 0.85x, sampleUnit 1.0 -> 1.15x)
        FocusPacingEngine lowJitterEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.0);
        FocusPacingEngine highJitterEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> 1.0);
        assertThat(lowJitterEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(250, null, null, null)))).isCloseTo(8.5, within(1e-9));
        assertThat(highJitterEngine.computeIngestionDelaySec(friendPolicy, List.of(
                new FocusPacingEngine.IngestionItem(250, null, null, null)))).isCloseTo(11.5, within(1e-9));
    }

    private static PolicyCatalog withFocusOverrides(
            PolicyCatalog base, double holdShape, Duration halfLife, Duration maxHold) {
        PolicyCatalog.Defaults d = base.defaults();
        PolicyCatalog.Defaults.Focus f = d.focus();
        PolicyCatalog.Defaults.Focus updatedFocus = new PolicyCatalog.Defaults.Focus(
                halfLife,
                f.peerMessageBoost(),
                f.ackBoost(),
                f.inChatReconcileFocus(),
                f.pickupExponent(),
                f.warmMinDelay(),
                f.warmMaxDelay(),
                f.highFocusMeanHold(),
                f.lowFocusMeanHold(),
                maxHold,
                f.lowFocusMeanOffline(),
                f.highFocusMeanOffline(),
                f.minOffline(),
                f.maxOffline(),
                f.earlyReadHeadroom(),
                holdShape,
                f.minIngestionDelay(),
                f.maxIngestionDelay(),
                f.readingCharsPerSec(),
                f.mediaIngestionSpeed());
        return new PolicyCatalog(
                d.withFocus(updatedFocus),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
    }

    @Test
    void usesPerChatResolvedFocusOverridesWhileKeepingDefaultsDelegation() {
        String yaml = PolicyFixtures.baselineDefaultsYaml() + """
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 10s, max_delay: 100s, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                chat_overrides:
                  201:
                    focus:
                      half_life: 300s
                      peer_message_boost: 0.50
                      pickup_exponent: 2.0
                      warm_min_delay: 5s
                      warm_max_delay: 20s
                      high_focus_mean_hold: 180s
                      low_focus_mean_hold: 20s
                """;
        PolicyCatalog customCatalog = new PolicyLoader().loadYaml(yaml);
        PolicyResolver customResolver = PolicyResolver.forStaticCatalog(customCatalog);
        ResolvedPolicy defaultChat = customResolver.resolve(101L, List.of("friend"));
        ResolvedPolicy stickyChat = customResolver.resolve(201L, List.of("friend"));

        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(customCatalog, () -> Math.exp(-1.0));
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");

        assertThat(engine.recordPeerMessages(defaultChat, 101L, 1, false, null, t0)).isCloseTo(0.10, within(1e-9));
        assertThat(engine.recordPeerMessages(stickyChat, 201L, 1, false, null, t0)).isCloseTo(0.50, within(1e-9));

        // 150s later: chat 101 (half_life=150s) halved to 0.05; chat 201 (half_life=300s) decayed by 2^(-0.5)
        Instant t1 = t0.plusSeconds(150);
        assertThat(engine.currentFocus(defaultChat, 101L, t1)).isCloseTo(0.05, within(1e-9));
        assertThat(engine.currentFocus(stickyChat, 201L, t1)).isCloseTo(0.50 * Math.pow(0.5, 0.5), within(1e-9));

        // Viewport reconcile uses chat's resolved half_life
        assertThat(engine.reconcileViewport(stickyChat, 202L, false, t0.getEpochSecond(), t0.plusSeconds(300)))
                .isCloseTo(0.75 * 0.5, within(1e-9));

        // Outbound send/ack decay with resolved half_life
        engine.recordOutboundSend(stickyChat, 203L, 0.40, t0);
        assertThat(engine.currentFocus(stickyChat, 203L, t0.plusSeconds(300))).isCloseTo(0.20, within(1e-9));
        assertThat(engine.recordOutboundAck(stickyChat, 203L, t0.plusSeconds(300)))
                .isCloseTo(1.0 - (1.0 - 0.20) * (1.0 - 0.15), within(1e-9));

        // Warm pickup bounds and exponent come from resolved policy.focus()
        FocusPacingEngine maxEngine = SchedulerFixtures.focusPacingEngine(customCatalog, () -> 1.0);
        assertThat(maxEngine.samplePickupDelay(defaultChat, 1.0, false)).isEqualTo(Duration.ofSeconds(4));
        assertThat(maxEngine.samplePickupDelay(stickyChat, 1.0, false)).isEqualTo(Duration.ofSeconds(20));

        Duration accelDefault = maxEngine.acceleratePendingDelay(defaultChat, Duration.ofSeconds(40), 0.0, 0.5, false);
        Duration accelSticky = maxEngine.acceleratePendingDelay(stickyChat, Duration.ofSeconds(40), 0.0, 0.5, false);
        // exp=1.0 -> ratio 0.5 => 20s; exp=2.0 -> ratio 0.25 => 10s
        assertThat(accelDefault).isEqualTo(Duration.ofSeconds(20));
        assertThat(accelSticky).isEqualTo(Duration.ofSeconds(10));

        // Hold time and chat-scoped offline delay respect resolved focus
        assertThat(engine.sampleHoldInChatSec(stickyChat, 0.0))
                .isGreaterThan(engine.sampleHoldInChatSec(defaultChat, 0.0));
        assertThat(engine.sampleHoldInChatSec(stickyChat, engine.currentFocus(stickyChat, 201L, t1)))
                .isGreaterThan(engine.sampleHoldInChatSec(defaultChat, engine.currentFocus(defaultChat, 101L, t1)));
        assertThat(engine.sampleOfflineDelaySec(stickyChat, engine.currentFocus(stickyChat, 201L, t1)))
                .isGreaterThanOrEqualTo(5.0);
    }

    @Test
    void readOnlySnapshotComputesDecayedFocusPickupBoundsAndExpectedHoldWithoutMutatingState() {
        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        ResolvedPolicy friend = resolver.resolve(10L, List.of("friend")); // 30s..20m
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");

        // Record 1 message -> focus = 0.10
        engine.recordPeerMessages(friend, 10L, 1, false, null, t0);
        Instant t1 = t0.plusSeconds(150); // decayed to 0.05

        FocusPacingEngine.FocusSnapshot decayedOnly = engine.snapshot(friend, 10L, false, null, t1);
        assertThat(decayedOnly.focus()).isCloseTo(0.05, within(1e-9));
        assertThat(decayedOnly.minPickupSec()).isGreaterThan(0.0).isLessThanOrEqualTo(30.0);
        assertThat(decayedOnly.maxPickupSec()).isGreaterThanOrEqualTo(decayedOnly.minPickupSec())
                .isLessThanOrEqualTo(1200.0);
        assertThat(decayedOnly.expectedHoldSec()).isGreaterThan(8.0).isLessThan(120.0);

        // Read-only viewport reconciliation floors snapshot focus at 0.75 without mutating internal state
        FocusPacingEngine.FocusSnapshot inChatSnap = engine.snapshot(friend, 10L, true, null, t1);
        double tauLow = friend.focus().lowFocusMeanHold().toMillis() / 1000.0;
        double tauHigh = friend.focus().highFocusMeanHold().toMillis() / 1000.0;
        assertThat(inChatSnap.focus()).isCloseTo(0.75, within(1e-9));
        assertThat(inChatSnap.minPickupSec()).isZero();
        assertThat(inChatSnap.maxPickupSec()).isZero();
        assertThat(inChatSnap.expectedHoldSec()).isCloseTo(tauLow + (tauHigh - tauLow) * 0.75, within(1e-6));

        // Internal state must remain unmutated at 0.05
        assertThat(engine.currentFocus(friend, 10L, t1)).isCloseTo(0.05, within(1e-9));
    }

    @Test
    void recordsCumulativeSaturatingBatchBoostsAcrossSendMessageStickerAndAck() {
        FocusPacingEngine engine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        ResolvedPolicy chat55 = resolver.resolve(55L, List.of("friend"));
        ResolvedPolicy chat56 = resolver.resolve(56L, List.of("friend"));
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");
        PolicyCatalog.Defaults.Focus cfg = catalog.defaults().focus();

        double expectedStickerBoost = Math.min(1.0, Math.max(0.0, cfg.ackBoost() * 1.5));
        assertThat(FocusPacingEngine.stickerBoost(cfg)).isCloseTo(expectedStickerBoost, within(1e-12));

        // Seed initial focus = 0.20 via send_message(dwellBoost=0.20)
        engine.recordOutboundSend(chat55, 55L, 0.20, t0);
        // Batch: 1 send_message (dwell=0.30) + 1 send_sticker + 2 acks (send_reaction + mark_as_read)
        double afterBatch = engine.recordOutboundBatch(chat55, 55L, true, 0.30, 1, 2, t0);
        double expected = 1.0 - (1.0 - 0.20)
                * (1.0 - 0.30)
                * (1.0 - expectedStickerBoost)
                * Math.pow(1.0 - cfg.ackBoost(), 2);
        assertThat(afterBatch).isCloseTo(expected, within(1e-9));

        // Batch without send_message (1 sticker + 1 reaction) ignores dwellBoost
        double afterStickerReaction = engine.recordOutboundBatch(chat56, 56L, false, 0.90, 1, 1, t0);
        double expectedNoSend = 1.0 - (1.0 - expectedStickerBoost) * (1.0 - cfg.ackBoost());
        assertThat(afterStickerReaction).isCloseTo(expectedNoSend, within(1e-9));
    }
}
