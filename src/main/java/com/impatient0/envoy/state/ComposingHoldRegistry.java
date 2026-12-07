package com.impatient0.envoy.state;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-memory per-{@code chat_id} composing-hold lease registry for brief manual takeover from the
 * Live Monitor composer (ADR 0010 §4).
 *
 * <p>While a lease is active on {@code chat_id}, Envoy defers burst settling and due scheduled
 * wakes without latching {@code autonomy_paused}. Leases auto-expire on a scheduled timer and
 * notify registered listeners + {@link LiveMonitorEventBus} immediately on acquire, release, or
 * expiry.
 */
public class ComposingHoldRegistry implements AutoCloseable {

    public static final Duration DEFAULT_TTL = Duration.ofSeconds(30);
    public static final Duration MAX_TTL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(ComposingHoldRegistry.class);

    private final Duration defaultTtl;
    private final Clock clock;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ExpiryScheduler expiryScheduler;
    private final ConcurrentHashMap<Long, HoldState> holds = new ConcurrentHashMap<>();
    private final List<LongConsumer> releaseListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ComposingHoldRegistry(Duration defaultTtl, Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        this(defaultTtl, clock, liveMonitorEventBus, new DefaultExpiryScheduler());
    }

    ComposingHoldRegistry(
            Duration defaultTtl,
            Clock clock,
            LiveMonitorEventBus liveMonitorEventBus,
            ExpiryScheduler expiryScheduler) {
        Duration resolved = defaultTtl == null ? DEFAULT_TTL : defaultTtl;
        if (resolved.isZero() || resolved.isNegative() || resolved.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException(
                    "composing hold TTL must be positive and at most " + MAX_TTL.toSeconds() + "s");
        }
        this.defaultTtl = resolved;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.liveMonitorEventBus = liveMonitorEventBus;
        this.expiryScheduler = Objects.requireNonNull(expiryScheduler, "expiryScheduler must not be null");
    }

    public Duration defaultTtl() {
        return defaultTtl;
    }

    public void addReleaseListener(LongConsumer listener) {
        if (listener != null) {
            releaseListeners.add(listener);
        }
    }

    public void removeReleaseListener(LongConsumer listener) {
        if (listener != null) {
            releaseListeners.remove(listener);
        }
    }

    /**
     * Acquires or refreshes the composing hold for {@code chatId} using {@link #defaultTtl()}.
     */
    public HoldSnapshot acquireOrRefresh(long chatId) {
        requirePositiveChatId(chatId);
        if (closed.get()) {
            return HoldSnapshot.inactive(chatId, defaultTtl);
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(defaultTtl);
        HoldState state = holds.computeIfAbsent(chatId, id -> new HoldState());
        synchronized (state) {
            if (closed.get()) {
                return HoldSnapshot.inactive(chatId, defaultTtl);
            }
            long gen = ++state.generation;
            state.expiresAt = expiresAt;
            cancelTimerLocked(state);
            state.expiryTimer = expiryScheduler.schedule(defaultTtl, () -> expireIfUnchanged(chatId, gen));
        }
        publishSnapshotChanged(chatId);
        return new HoldSnapshot(chatId, true, expiresAt, defaultTtl.toSeconds());
    }

    /**
     * Releases any active composing hold for {@code chatId} and triggers release listeners.
     */
    public HoldSnapshot release(long chatId) {
        requirePositiveChatId(chatId);
        boolean wasActive = clearHold(chatId);
        if (wasActive) {
            publishSnapshotChanged(chatId);
            notifyReleased(chatId);
        }
        return HoldSnapshot.inactive(chatId, defaultTtl);
    }

    /**
     * Releases any active composing hold for {@code chatId} without firing wake/burst resume
     * listeners (used by {@code send-human} right after cancelling pre-send bursts/wakes;
     * still notifies {@link LiveMonitorEventBus}).
     */
    public boolean releaseSilently(long chatId) {
        requirePositiveChatId(chatId);
        boolean wasActive = clearHold(chatId);
        if (wasActive) {
            publishSnapshotChanged(chatId);
        }
        return wasActive;
    }

    public boolean isHeld(long chatId) {
        return activeExpiresAt(chatId).isPresent();
    }

    public Optional<Instant> activeExpiresAt(long chatId) {
        if (chatId <= 0 || closed.get()) {
            return Optional.empty();
        }
        HoldState state = holds.get(chatId);
        if (state == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        boolean expiredNow = false;
        Instant result = null;
        synchronized (state) {
            if (state.expiresAt != null) {
                if (state.expiresAt.isAfter(now)) {
                    result = state.expiresAt;
                } else {
                    state.generation++;
                    state.expiresAt = null;
                    cancelTimerLocked(state);
                    expiredNow = true;
                }
            }
        }
        if (expiredNow) {
            publishSnapshotChanged(chatId);
            notifyReleased(chatId);
        }
        return Optional.ofNullable(result);
    }

    public Set<Long> heldChatIds() {
        if (closed.get()) {
            return Set.of();
        }
        Instant now = clock.instant();
        Set<Long> active = new LinkedHashSet<>();
        for (Map.Entry<Long, HoldState> entry : holds.entrySet()) {
            HoldState state = entry.getValue();
            synchronized (state) {
                if (state.expiresAt != null && state.expiresAt.isAfter(now)) {
                    active.add(entry.getKey());
                }
            }
        }
        return Set.copyOf(active);
    }

    private boolean clearHold(long chatId) {
        HoldState state = holds.get(chatId);
        if (state == null) {
            return false;
        }
        boolean wasActive;
        synchronized (state) {
            wasActive = state.expiresAt != null;
            state.generation++;
            state.expiresAt = null;
            cancelTimerLocked(state);
        }
        return wasActive;
    }

    private void expireIfUnchanged(long chatId, long expectedGeneration) {
        if (closed.get()) {
            return;
        }
        HoldState state = holds.get(chatId);
        if (state == null) {
            return;
        }
        boolean expired = false;
        synchronized (state) {
            if (closed.get() || state.generation != expectedGeneration || state.expiresAt == null) {
                return;
            }
            Instant now = clock.instant();
            if (state.expiresAt.isAfter(now)) {
                Duration remaining = Duration.between(now, state.expiresAt);
                long gen = ++state.generation;
                state.expiryTimer = expiryScheduler.schedule(remaining, () -> expireIfUnchanged(chatId, gen));
                return;
            }
            state.generation++;
            state.expiresAt = null;
            state.expiryTimer = null;
            expired = true;
        }
        if (expired) {
            log.debug("Composing hold expired for chat_id={}", chatId);
            publishSnapshotChanged(chatId);
            notifyReleased(chatId);
        }
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
    }

    private void notifyReleased(long chatId) {
        for (LongConsumer listener : releaseListeners) {
            try {
                listener.accept(chatId);
            } catch (RuntimeException ex) {
                log.warn("Composing hold release listener failed for chat_id={}", chatId, ex);
            }
        }
    }

    private static void cancelTimerLocked(HoldState state) {
        if (state.expiryTimer != null) {
            state.expiryTimer.cancel();
            state.expiryTimer = null;
        }
    }

    private static void requirePositiveChatId(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (HoldState state : holds.values()) {
                synchronized (state) {
                    state.generation++;
                    state.expiresAt = null;
                    cancelTimerLocked(state);
                }
            }
            holds.clear();
            expiryScheduler.close();
        }
    }

    public record HoldSnapshot(long chatId, boolean active, Instant expiresAt, long ttlSec) {
        static HoldSnapshot inactive(long chatId, Duration defaultTtl) {
            return new HoldSnapshot(chatId, false, null, defaultTtl.toSeconds());
        }
    }

    private static final class HoldState {
        long generation;
        Instant expiresAt;
        Cancellable expiryTimer;
    }

    interface Cancellable {
        void cancel();
    }

    interface ExpiryScheduler extends AutoCloseable {
        Cancellable schedule(Duration delay, Runnable task);

        @Override
        default void close() {}
    }

    private static final class DefaultExpiryScheduler implements ExpiryScheduler {

        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "envoy-composing-hold-timer");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public Cancellable schedule(Duration delay, Runnable task) {
            long delayMs = Math.max(1L, delay == null ? 1L : delay.toMillis());
            try {
                ScheduledFuture<?> future = executor.schedule(
                        () -> Thread.ofVirtual().name("envoy-composing-hold-expire").start(task),
                        delayMs,
                        TimeUnit.MILLISECONDS);
                return () -> future.cancel(false);
            } catch (RejectedExecutionException ignored) {
                return () -> {};
            }
        }

        @Override
        public void close() {
            executor.shutdownNow();
        }
    }
}
