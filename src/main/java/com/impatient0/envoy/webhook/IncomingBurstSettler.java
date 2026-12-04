package com.impatient0.envoy.webhook;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;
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
        this(
                burstDispatcher,
                configSupplier,
                clock,
                () -> ThreadLocalRandom.current().nextDouble(),
                new DefaultSettleScheduler(),
                contactSettingsService);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler) {
        this(burstDispatcher, configSupplier, clock, randomDouble, settleScheduler, null);
    }

    IncomingBurstSettler(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock,
            DoubleSupplier randomDouble,
            SettleScheduler settleScheduler,
            ContactSettingsService contactSettingsService) {
        this.burstDispatcher = Objects.requireNonNull(burstDispatcher, "burstDispatcher must not be null");
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.randomDouble = Objects.requireNonNull(randomDouble, "randomDouble must not be null");
        this.settleScheduler = Objects.requireNonNull(settleScheduler, "settleScheduler must not be null");
        this.contactSettingsService = contactSettingsService;
    }

    @Override
    public boolean submitPeerMessage(PeerMessageWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        // ADR 0006 §1, §4: Short-circuit paused, ignore, and observe_only chats before buffering or scheduling timers.
        if (shouldDropIngress(payload.chatId())) {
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
        return true;
    }

    @Override
    public boolean submitPeerTyping(PeerTypingWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        // ADR 0006 §1, §4: Short-circuit paused, ignore, and observe_only chats before buffering or extending timers.
        if (shouldDropIngress(payload.chatId())) {
            return true;
        }
        WebhookProperties.BurstSettleConfig config = effectiveConfig();
        Instant now = clock.instant();
        ChatSettleState state = stateFor(payload.chatId());

        synchronized (state) {
            if (closed.get()) {
                return false;
            }
            if (payload.typing()) {
                Duration expiresIn = durationFromSeconds(payload.expiresInSec());
                state.typingExpiresAt = now.plus(expiresIn);
                PendingBurst burst = state.activeBurst;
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
                PendingBurst burst = state.activeBurst;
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
        return true;
    }

    /**
     * Immediately cancels any unsettled burst and typing state for {@code chatId} (used on pause/escalation; ADR 0006 §4).
     */
    public void cancelPendingBurst(long chatId) {
        ChatSettleState state = chatStates.get(chatId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.generation++;
            state.activeBurst = null;
            state.typingExpiresAt = null;
            cancelTimerLocked(state);
        }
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

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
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

        synchronized (state) {
            if (closed.get()) {
                return;
            }
            PendingBurst burst = state.activeBurst;
            if (burst == null || burst.generation != expectedGeneration) {
                return;
            }
            state.activeBurst = null;
            state.typingExpiresAt = null;
            state.pendingTimer = null;

            PeerMessageWebhookPayload latest = burst.latestPayload;
            IncomingBurstWebhookPayload settled = new IncomingBurstWebhookPayload(
                    "peer_message",
                    latest.chatId(),
                    latest.displayName(),
                    latest.username(),
                    latest.unreadCount(),
                    List.copyOf(burst.messagesById.values()),
                    burst.latestAbortedDraft,
                    latest.daemonInChat(),
                    latest.lastDaemonInChatAt());

            try {
                if (!burstDispatcher.submitIncomingBurst(settled)) {
                    log.debug("Downstream dispatcher rejected settled burst for chat_id={} during shutdown", chatId);
                }
            } catch (RuntimeException ex) {
                log.warn("Failed to submit settled burst for chat_id={}", chatId, ex);
            }
        }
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
            this.maxDeadline = maxDeadline;
            this.baseTargetAt = baseTargetAt;
            this.effectiveTargetAt = baseTargetAt;
            this.latestPayload = latestPayload;
            this.latestAbortedDraft = latestPayload.abortedDraft();
        }
    }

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
