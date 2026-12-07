package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Envoy-owned per-{@code chat_id} typing-aware burst settler (ADR 0005 §1).
 * Buffers raw {@code peer_message} events, collapses in-buffer edits, extends settle timers on
 * {@code peer_typing}, cancels unsettled state immediately on {@code human_takeover}, and hands
 * settled {@link IncomingBurstWebhookPayload} bursts to {@link IncomingBurstDispatcher}.
 */
public class IncomingBurstSettler implements CadenceWebhookHandler, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IncomingBurstSettler.class);
    private static final double MAX_TYPING_EXPIRY_SEC = 86_400.0;

    private final IncomingBurstDispatcher burstDispatcher;
    private final Supplier<WebhookProperties.BurstSettleConfig> configSupplier;
    private final Clock clock;
    private final DoubleSupplier randomDouble;
    private final SettleScheduler settleScheduler;
    private final ContactSettingsService contactSettingsService;
    private final LongConsumer peerMessagePreemptor;
    private final ConnectorActivityCache connectorActivityCache;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ComposingHoldRegistry composingHoldRegistry;
    private final LongConsumer composingHoldReleaseListener = this::onComposingHoldReleased;
    private final ConcurrentHashMap<Long, ChatSettleState> chatStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock) {
        this(burstDispatcher, configSupplier, clock, null);
    }

    public IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            ContactSettingsService contactSettingsService) {
        this(burstDispatcher, configSupplier, clock, contactSettingsService, null);
    }

    public IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                () -> ThreadLocalRandom.current().nextDouble(),
                new DefaultSettleScheduler(),
                contactSettingsService,
                peerMessagePreemptor,
                null,
                null);
    }

    public IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                () -> ThreadLocalRandom.current().nextDouble(),
                new DefaultSettleScheduler(),
                contactSettingsService,
                peerMessagePreemptor,
                connectorActivityCache,
                liveMonitorEventBus,
                null);
    }

    public IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                () -> ThreadLocalRandom.current().nextDouble(),
                new DefaultSettleScheduler(),
                contactSettingsService,
                peerMessagePreemptor,
                connectorActivityCache,
                liveMonitorEventBus,
                composingHoldRegistry);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler) {
        this(burstDispatcher, configSupplier, clock, randomDouble, settleScheduler, null, null, null, null);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler,
            ContactSettingsService contactSettingsService) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                randomDouble,
                settleScheduler,
                contactSettingsService,
                null,
                null,
                null);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                randomDouble,
                settleScheduler,
                contactSettingsService,
                peerMessagePreemptor,
                null,
                null);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus) {
        this(
                burstDispatcher,
                configSupplier,
                clock,
                randomDouble,
                settleScheduler,
                contactSettingsService,
                peerMessagePreemptor,
                connectorActivityCache,
                liveMonitorEventBus,
                null);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler,
            ContactSettingsService contactSettingsService,
            LongConsumer peerMessagePreemptor,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry) {
        this.burstDispatcher = Objects.requireNonNull(burstDispatcher, "burstDispatcher must not be null");
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.randomDouble = Objects.requireNonNull(randomDouble, "randomDouble must not be null");
        this.settleScheduler = Objects.requireNonNull(settleScheduler, "settleScheduler must not be null");
        this.contactSettingsService = contactSettingsService;
        this.peerMessagePreemptor = peerMessagePreemptor;
        this.connectorActivityCache = connectorActivityCache;
        this.liveMonitorEventBus = liveMonitorEventBus;
        this.composingHoldRegistry = composingHoldRegistry;
        if (this.composingHoldRegistry != null) {
            this.composingHoldRegistry.addReleaseListener(composingHoldReleaseListener);
        }
    }

    @Override
    public boolean submitPeerMessage(PeerMessageWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        if (connectorActivityCache != null) {
            connectorActivityCache.recordPeerMessage(payload);
        }
        // ADR 0006 §1, §4: Short-circuit paused, ignore, and observe_only chats before buffering or scheduling timers.
        if (shouldDropIngress(payload.chatId())) {
            // ADR 0010 §3: Still clear pre-ingress peer_typing expiry when peer_message arrives on
            // paused/observe_only/ignore chats and emit SSE notifications for Live Monitor viewers.
            clearTypingExpiryIfPresent(payload.chatId());
            publishPeerMessageNotifications(payload);
            return true;
        }
        WebhookProperties.BurstSettleConfig config = effectiveConfig();
        Instant now = clock.instant();
        ChatSettleState state = stateFor(payload.chatId());

        synchronized (state) {
            if (closed.get()) {
                return false;
            }
            // Match connector semantics: peer message completes the prior typing episode until a fresh edge arrives.
            state.typingExpiresAt = null;

            Duration baseDelay = sampleBaseDelay(config);
            if (isCaptionMediaType(payload.message().mediaType())) {
                // ADR 0005 §1: Give caption-prone media (photo/video/document) extra settle grace for follow-up text.
                baseDelay = baseDelay.plus(config.mediaGrace());
            }
            if (state.activeBurst == null) {
                long gen = ++state.generation;
                Instant maxDeadline = now.plus(config.maxWait());
                Instant targetAt = minInstant(maxDeadline, now.plus(baseDelay));
                PendingBurst burst = new PendingBurst(gen, now, maxDeadline, targetAt, payload);
                burst.messagesById.put(payload.message().msgId(), payload.message());
                state.activeBurst = burst;
                rescheduleLocked(state, payload.chatId(), now, targetAt, gen);
            } else {
                PendingBurst burst = state.activeBurst;
                burst.latestPayload = payload;
                burst.latestArrival = now;
                if (payload.abortedDraft() != null) {
                    burst.latestAbortedDraft = payload.abortedDraft();
                }
                mergeMessageInPlace(burst.messagesById, payload.message());
                Instant maxDeadline = burst.firstArrival.plus(config.maxWait());
                burst.maxDeadline = maxDeadline;
                Instant targetAt = minInstant(maxDeadline, now.plus(baseDelay));
                burst.baseTargetAt = targetAt;
                burst.effectiveTargetAt = targetAt;
                burst.extendedByTyping = false;
                long gen = ++state.generation;
                burst.generation = gen;
                rescheduleLocked(state, payload.chatId(), now, targetAt, gen);
            }
        }
        // ADR 0002 §3, ADR 0005 §1: Preempt any in-flight pre-commit turn immediately after buffering
        // the accepted peer_message, while keeping the new burst settling normally (never on peer_typing).
        if (peerMessagePreemptor != null) {
            try {
                peerMessagePreemptor.accept(payload.chatId());
            } catch (RuntimeException ex) {
                log.warn("Pre-commit turn preemption failed for chat_id={}", payload.chatId(), ex);
            }
        }
        publishPeerMessageNotifications(payload);
        return true;
    }

    @Override
    public boolean submitPeerTyping(PeerTypingWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        // ADR 0010 §3: Record pre-ingress peer_typing expiry before shouldDropIngress short-circuits
        // paused, ignore, or observe_only chats so Live Monitor shows peer typing without altering bursts.
        boolean dropIngress = shouldDropIngress(payload.chatId());
        WebhookProperties.BurstSettleConfig config = dropIngress ? null : effectiveConfig();
        Instant now = clock.instant();
        ChatSettleState state = stateFor(payload.chatId());

        synchronized (state) {
            if (closed.get()) {
                return false;
            }
            if (payload.typing()) {
                Duration expiresIn = durationFromSeconds(payload.expiresInSec());
                state.typingExpiresAt = now.plus(expiresIn);
                PendingBurst burst = dropIngress ? null : state.activeBurst;
                if (burst != null) {
                    Instant maxDeadline = burst.firstArrival.plus(config.maxWait());
                    burst.maxDeadline = maxDeadline;
                    Duration extension = expiresIn.compareTo(config.typingExtend()) < 0
                            ? expiresIn
                            : config.typingExtend();
                    Instant candidate = minInstant(maxDeadline, now.plus(extension));
                    if (candidate.isAfter(burst.effectiveTargetAt)) {
                        burst.effectiveTargetAt = candidate;
                        burst.extendedByTyping = candidate.isAfter(burst.baseTargetAt);
                        long gen = ++state.generation;
                        burst.generation = gen;
                        rescheduleLocked(state, payload.chatId(), now, candidate, gen);
                    }
                }
            } else {
                state.typingExpiresAt = null;
                PendingBurst burst = dropIngress ? null : state.activeBurst;
                if (burst != null && burst.extendedByTyping) {
                    burst.extendedByTyping = false;
                    Instant maxDeadline = burst.firstArrival.plus(config.maxWait());
                    burst.maxDeadline = maxDeadline;
                    Instant targetAt = minInstant(maxDeadline, maxInstant(now, burst.baseTargetAt));
                    burst.effectiveTargetAt = targetAt;
                    long gen = ++state.generation;
                    burst.generation = gen;
                    rescheduleLocked(state, payload.chatId(), now, targetAt, gen);
                }
            }
        }
        publishSnapshotChanged(payload.chatId());
        return true;
    }

    @Override
    public boolean submitHumanTakeover(HumanTakeoverWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        ChatSettleState state = stateFor(payload.chatId());
        synchronized (state) {
            if (closed.get()) {
                return false;
            }
            state.generation++;
            state.activeBurst = null;
            state.typingExpiresAt = null;
            cancelTimerLocked(state);
            burstDispatcher.onHumanTakeover(payload);
        }
        if (connectorActivityCache != null) {
            connectorActivityCache.recordHumanTakeover(payload);
        }
        publishSnapshotChanged(payload.chatId());
        return true;
    }

    @Override
    public boolean submitDaemonActivity(DaemonActivityWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        if (connectorActivityCache != null) {
            connectorActivityCache.recordDaemonActivity(payload);
        }
        publishSnapshotChanged(payload.chatId());
        if (payload.latestMsgId() != null && payload.latestMsgId() > 0) {
            publishMessagesHint(payload.chatId(), payload.latestMsgId());
        }
        return true;
    }

    /**
     * Immediately cancels any unsettled burst and typing state for {@code chatId} (used on pause/escalation; ADR 0006 §4).
     */
    public void cancelPendingBurst(long chatId) {
        cancelPendingBurstIfPresent(chatId);
    }

    /**
     * Cancels any unsettled burst and typing state for {@code chatId}, returning {@code true} if a burst or
     * active settle timer was present (ADR 0009 §3).
     */
    public boolean cancelPendingBurstIfPresent(long chatId) {
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return false;
        }
        boolean hadPending;
        synchronized (state) {
            hadPending = state.activeBurst != null || state.pendingTimer != null;
            state.generation++;
            state.activeBurst = null;
            state.typingExpiresAt = null;
            cancelTimerLocked(state);
        }
        if (hadPending) {
            publishSnapshotChanged(chatId);
        }
        return hadPending;
    }

    /**
     * Cancels buffered messages with {@code msg_id <= maxMsgId} for {@code chatId} (used by manual
     * Dashboard sends so pre-send peer bursts are suppressed while newer peer messages arriving
     * concurrently during the send RPC are preserved; ADR 0010 §4).
     *
     * @return {@code true} if at least one buffered message was removed or the burst was cleared.
     */
    public boolean cancelPendingBurstUpTo(long chatId, long maxMsgId) {
        if (maxMsgId <= 0) {
            return cancelPendingBurstIfPresent(chatId);
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return false;
        }
        boolean modified = false;
        synchronized (state) {
            PendingBurst burst = state.activeBurst;
            if (burst == null) {
                return false;
            }
            modified = burst.messagesById.keySet().removeIf(msgId -> msgId <= maxMsgId);
            if (burst.messagesById.isEmpty()) {
                state.generation++;
                state.activeBurst = null;
                state.typingExpiresAt = null;
                cancelTimerLocked(state);
                modified = true;
            }
        }
        if (modified) {
            publishSnapshotChanged(chatId);
        }
        return modified;
    }

    /**
     * Resumes any burst whose settlement was deferred while a composing hold was active (ADR 0010 §4).
     */
    public void onComposingHoldReleased(long chatId) {
        if (closed.get() || chatId <= 0) {
            return;
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return;
        }
        Instant now = clock.instant();
        synchronized (state) {
            if (closed.get() || state.activeBurst == null) {
                return;
            }
            PendingBurst burst = state.activeBurst;
            Instant targetAt = maxInstant(now, burst.effectiveTargetAt);
            long gen = ++state.generation;
            burst.generation = gen;
            rescheduleLocked(state, chatId, now, targetAt, gen);
        }
    }

    /**
     * Returns {@code true} if {@code chatId} currently holds an unsettled pending burst in the settle buffer
     * (ADR 0002 §3, ADR 0005 §1).
     */
    public boolean hasPendingBurst(long chatId) {
        if (closed.get()) {
            return false;
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return !closed.get() && state.activeBurst != null;
        }
    }

    /**
     * Returns a read-only snapshot of any currently unsettled burst for {@code chatId} (ADR 0009 §3).
     */
    public Optional<PendingBurstSnapshot> peekPendingBurst(long chatId) {
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        synchronized (state) {
            PendingBurst burst = state.activeBurst;
            if (burst == null) {
                return Optional.empty();
            }
            Instant activeTypingExpiry = (state.typingExpiresAt != null && state.typingExpiresAt.isAfter(now))
                    ? state.typingExpiresAt
                    : null;
            return Optional.of(new PendingBurstSnapshot(
                    chatId,
                    burst.messagesById.size(),
                    burst.firstArrival,
                    burst.latestArrival,
                    burst.effectiveTargetAt,
                    activeTypingExpiry,
                    burst.extendedByTyping));
        }
    }

    /**
     * Returns an immutable snapshot of {@code chat_id}s currently holding an unsettled burst (ADR 0009 §3).
     */
    public Set<Long> pendingChatIds() {
        Set<Long> result = new LinkedHashSet<>();
        for (Map.Entry<Long, ChatSettleState> entry : chatStates.entrySet()) {
            ChatSettleState state = entry.getValue();
            synchronized (state) {
                if (state.activeBurst != null) {
                    result.add(entry.getKey());
                }
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Cancels the settle timer and immediately dispatches any buffered burst for {@code chatId} to
     * {@link IncomingBurstDispatcher} (ADR 0009 §3).
     *
     * @return {@code true} if an unsettled burst was present and flushed.
     */
    public boolean flushNow(long chatId) {
        Optional<IncomingBurstWebhookPayload> drained = drainPendingBurst(chatId);
        if (drained.isEmpty()) {
            return false;
        }
        dispatchSettled(chatId, drained.get());
        return true;
    }

    /**
     * Cancels the settle timer and removes any buffered burst for {@code chatId}, returning the
     * settled payload without invoking {@link IncomingBurstDispatcher} (used when Force Wake overrides
     * dispatch with an operator steering hint; ADR 0009 §3).
     */
    public Optional<IncomingBurstWebhookPayload> drainPendingBurst(long chatId) {
        if (closed.get()) {
            return Optional.empty();
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return Optional.empty();
        }
        IncomingBurstWebhookPayload drained;
        synchronized (state) {
            if (closed.get() || state.activeBurst == null) {
                return Optional.empty();
            }
            PendingBurst burst = state.activeBurst;
            state.generation++;
            state.activeBurst = null;
            state.typingExpiresAt = null;
            cancelTimerLocked(state);
            drained = buildSettledPayload(burst, clock.instant());
        }
        publishSnapshotChanged(chatId);
        return Optional.of(drained);
    }

    private boolean shouldDropIngress(long chatId) {
        if (contactSettingsService == null) {
            return false;
        }
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        if (settings.autonomyPaused()) {
            log.debug("Dropping webhook ingress for chat_id={}: autonomy_paused=true", chatId);
            return true;
        }
        ResolvedPolicy policy = contactSettingsService.resolvePolicy(chatId);
        if (policy.mode() == PolicyMode.IGNORE || policy.mode() == PolicyMode.OBSERVE_ONLY) {
            log.debug("Dropping webhook ingress for chat_id={} under mode={}", chatId, policy.mode());
            return true;
        }
        return false;
    }

    /**
     * Returns the unexpired {@code peer_typing} expiry timestamp for {@code chatId} regardless of
     * whether an unsettled burst exists or ingress is paused/observe_only (ADR 0010 §3).
     */
    public Instant activePeerTypingExpiresAt(long chatId) {
        if (closed.get()) {
            return null;
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return null;
        }
        Instant now = clock.instant();
        synchronized (state) {
            Instant expiresAt = state.typingExpiresAt;
            return (expiresAt != null && expiresAt.isAfter(now)) ? expiresAt : null;
        }
    }

    /**
     * Package-private inspection helper for unit tests verifying typing state without an active burst.
     */
    Instant typingExpiresAt(long chatId) {
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return null;
        }
        synchronized (state) {
            return state.typingExpiresAt;
        }
    }

    private void clearTypingExpiryIfPresent(long chatId) {
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.typingExpiresAt = null;
        }
    }

    private void publishPeerMessageNotifications(PeerMessageWebhookPayload payload) {
        publishSnapshotChanged(payload.chatId());
        if (payload.message() != null && payload.message().msgId() > 0) {
            publishMessagesHint(payload.chatId(), payload.message().msgId());
        }
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
    }

    private void publishMessagesHint(long chatId, long latestMsgId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishMessagesHint(chatId, latestMsgId);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            if (composingHoldRegistry != null) {
                composingHoldRegistry.removeReleaseListener(composingHoldReleaseListener);
            }
            for (ChatSettleState state : chatStates.values()) {
                synchronized (state) {
                    state.generation++;
                    state.activeBurst = null;
                    state.typingExpiresAt = null;
                    cancelTimerLocked(state);
                }
            }
            settleScheduler.close();
        }
    }

    private void settleChat(long chatId, long expectedGeneration) {
        if (closed.get()) {
            return;
        }
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return;
        }

        IncomingBurstWebhookPayload settled;
        synchronized (state) {
            if (closed.get()) {
                return;
            }
            PendingBurst burst = state.activeBurst;
            if (burst == null || burst.generation != expectedGeneration) {
                return;
            }
            // ADR 0010 §4: Defer burst settlement while a Dashboard composing hold is active on chat_id.
            Optional<Instant> holdUntil = composingHoldRegistry != null
                    ? composingHoldRegistry.activeExpiresAt(chatId)
                    : Optional.empty();
            if (holdUntil.isPresent()) {
                Instant now = clock.instant();
                Instant deferredTarget = maxInstant(now.plusMillis(50), holdUntil.get());
                long gen = ++state.generation;
                burst.generation = gen;
                rescheduleLocked(state, chatId, now, deferredTarget, gen);
                return;
            }
            state.activeBurst = null;
            state.typingExpiresAt = null;
            state.pendingTimer = null;
            settled = buildSettledPayload(burst, clock.instant());
        }
        dispatchSettled(chatId, settled);
        publishSnapshotChanged(chatId);
    }

    private void dispatchSettled(long chatId, IncomingBurstWebhookPayload settled) {
        try {
            if (!burstDispatcher.submitIncomingBurst(settled)) {
                log.debug("Downstream dispatcher rejected settled burst for chat_id={} during shutdown", chatId);
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to submit settled burst for chat_id={}", chatId, ex);
        }
    }

    private static IncomingBurstWebhookPayload buildSettledPayload(PendingBurst burst, Instant settledAt) {
        PeerMessageWebhookPayload latest = burst.latestPayload;
        long elapsedMillis = Math.max(0L, Duration.between(burst.latestArrival, settledAt).toMillis());
        double settleElapsedSec = elapsedMillis / 1000.0;
        return new IncomingBurstWebhookPayload(
                "peer_message",
                latest.chatId(),
                latest.displayName(),
                latest.username(),
                latest.unreadCount(),
                List.copyOf(burst.messagesById.values()),
                burst.latestAbortedDraft,
                latest.daemonInChat(),
                latest.lastDaemonInChatAt(),
                settleElapsedSec);
    }

    private static boolean isCaptionMediaType(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return false;
        }
        return switch (mediaType.trim().toLowerCase(Locale.ROOT)) {
            case "photo", "video", "document" -> true;
            default -> false;
        };
    }

    private void rescheduleLocked(
            ChatSettleState state, long chatId, Instant now, Instant targetAt, long generation) {
        cancelTimerLocked(state);
        Duration delay = Duration.between(now, targetAt);
        if (delay.isNegative()) {
            delay = Duration.ZERO;
        }
        state.pendingTimer = settleScheduler.schedule(delay, () -> settleChat(chatId, generation));
    }

    private static void cancelTimerLocked(ChatSettleState state) {
        if (state.pendingTimer != null) {
            state.pendingTimer.cancel();
            state.pendingTimer = null;
        }
    }

    private ChatSettleState stateFor(long chatId) {
        return chatStates.computeIfAbsent(chatId, id -> new ChatSettleState());
    }

    private WebhookProperties.BurstSettleConfig effectiveConfig() {
        WebhookProperties.BurstSettleConfig cfg = configSupplier.get();
        return cfg == null ? WebhookProperties.BurstSettleConfig.defaults() : cfg;
    }

    private Duration sampleBaseDelay(WebhookProperties.BurstSettleConfig config) {
        long minNanos = Math.max(0L, config.baseMin().toNanos());
        long maxNanos = Math.max(minNanos, config.baseMax().toNanos());
        if (maxNanos == minNanos) {
            return Duration.ofNanos(minNanos);
        }
        double u = randomDouble.getAsDouble();
        if (!Double.isFinite(u)) {
            u = 0.5;
        }
        u = Math.max(0.0, Math.min(1.0, u));
        long sampled = minNanos + Math.round(u * (maxNanos - minNanos));
        return Duration.ofNanos(Math.min(maxNanos, Math.max(minNanos, sampled)));
    }

    private static Duration durationFromSeconds(double seconds) {
        if (!Double.isFinite(seconds) || seconds <= 0.0) {
            return Duration.ZERO;
        }
        double clamped = Math.min(seconds, MAX_TYPING_EXPIRY_SEC);
        return Duration.ofNanos(Math.round(clamped * 1_000_000_000.0));
    }

    private static Instant minInstant(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant maxInstant(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static void mergeMessageInPlace(
            Map<Long, WebhookBurstMessage> messagesById, WebhookBurstMessage incoming) {
        WebhookBurstMessage existing = messagesById.get(incoming.msgId());
        if (existing == null) {
            messagesById.put(incoming.msgId(), incoming);
            return;
        }
        if (!existing.edited()) {
            // ADR 0005 §1: Collapse edits (or duplicate non-edit deliveries) of a new message still in the
            // unsettled buffer while keeping edited=false and previous_text=null.
            messagesById.put(
                    incoming.msgId(),
                    new WebhookBurstMessage(
                            incoming.msgId(),
                            incoming.text(),
                            incoming.replyToMsgId(),
                            incoming.mediaType(),
                            incoming.mediaMeta(),
                            incoming.timestamp(),
                            false,
                            null));
            return;
        }
        if (incoming.edited()) {
            String originalPreviousText =
                    existing.previousText() != null ? existing.previousText() : incoming.previousText();
            messagesById.put(
                    incoming.msgId(),
                    new WebhookBurstMessage(
                            incoming.msgId(),
                            incoming.text(),
                            incoming.replyToMsgId(),
                            incoming.mediaType(),
                            incoming.mediaMeta(),
                            incoming.timestamp(),
                            true,
                            originalPreviousText));
            return;
        }
        messagesById.put(incoming.msgId(), incoming);
    }

    private static final class ChatSettleState {
        long generation;
        PendingBurst activeBurst;
        Instant typingExpiresAt;
        Cancellable pendingTimer;
    }

    private static final class PendingBurst {
        long generation;
        final Instant firstArrival;
        Instant latestArrival;
        Instant maxDeadline;
        Instant baseTargetAt;
        Instant effectiveTargetAt;
        boolean extendedByTyping;
        PeerMessageWebhookPayload latestPayload;
        AbortedDraftSummary latestAbortedDraft;
        final Map<Long, WebhookBurstMessage> messagesById = new LinkedHashMap<>();

        PendingBurst(
                long generation,
                Instant firstArrival,
                Instant maxDeadline,
                Instant baseTargetAt,
                PeerMessageWebhookPayload latestPayload) {
            this.generation = generation;
            this.firstArrival = firstArrival;
            this.latestArrival = firstArrival;
            this.maxDeadline = maxDeadline;
            this.baseTargetAt = baseTargetAt;
            this.effectiveTargetAt = baseTargetAt;
            this.latestPayload = latestPayload;
            this.latestAbortedDraft = latestPayload.abortedDraft();
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingBurstSnapshot(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("message_count") int messageCount,
            @JsonProperty("earliest_at") Instant earliestAt,
            @JsonProperty("latest_at") Instant latestAt,
            @JsonProperty("scheduled_settle_at") Instant scheduledSettleAt,
            @JsonProperty("typing_expires_at") Instant typingExpiresAt,
            @JsonProperty("extended_by_typing") boolean extendedByTyping) {}

    interface Cancellable {
        void cancel();
    }

    interface SettleScheduler extends AutoCloseable {
        Cancellable schedule(Duration delay, Runnable task);

        @Override
        default void close() {}
    }

    private static final class DefaultSettleScheduler implements SettleScheduler {

        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "envoy-burst-settler-timer");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public Cancellable schedule(Duration delay, Runnable task) {
            if (closed.get()) {
                return () -> {};
            }
            AtomicBoolean cancelled = new AtomicBoolean(false);
            long delayNanos = Math.max(0L, delay.toNanos());
            if (delayNanos == 0L) {
                Thread.ofVirtual().name("envoy-burst-settle").start(() -> {
                    if (!closed.get() && !cancelled.get()) {
                        task.run();
                    }
                });
                return () -> cancelled.set(true);
            }
            try {
                ScheduledFuture<?> future = executor.schedule(
                        () -> {
                            if (closed.get() || cancelled.get()) {
                                return;
                            }
                            Thread.ofVirtual().name("envoy-burst-settle").start(() -> {
                                if (!closed.get() && !cancelled.get()) {
                                    task.run();
                                }
                            });
                        },
                        delayNanos,
                        TimeUnit.NANOSECONDS);
                return () -> {
                    cancelled.set(true);
                    future.cancel(false);
                };
            } catch (RejectedExecutionException ignored) {
                return () -> cancelled.set(true);
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                executor.shutdownNow();
            }
        }
    }
}
