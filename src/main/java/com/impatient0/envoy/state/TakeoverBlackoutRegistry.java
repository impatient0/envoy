package com.impatient0.envoy.state;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory per-{@code chat_id} Envoy-owned behavioral takeover blackout registry
 * (ADR 0011 §2).
 *
 * <p>Stores active blackout deadlines ({@code blackoutUntil}, latest {@code triggerReason}, and
 * {@code startedAt}) without SQLite schema migrations. Expired entries are evicted lazily when
 * read, and state transitions publish immediately to {@link LiveMonitorEventBus}.
 */
public class TakeoverBlackoutRegistry {

    private final Clock clock;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ConcurrentHashMap<Long, BlackoutState> blackouts = new ConcurrentHashMap<>();

    public TakeoverBlackoutRegistry() {
        this(Clock.systemUTC(), null);
    }

    public TakeoverBlackoutRegistry(Clock clock) {
        this(clock, null);
    }

    public TakeoverBlackoutRegistry(Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.liveMonitorEventBus = liveMonitorEventBus;
    }

    /**
     * Records or extends a behavioral takeover blackout for {@code chatId} (ADR 0011 §2).
     *
     * <p>A positive {@code duration} sets {@code blackoutUntil = max(existingBlackoutUntil, now + duration)},
     * updates {@code triggerReason} to the latest trigger, and sets {@code startedAt = now} when
     * starting fresh or extending. Non-positive durations are a no-op and never shorten an active
     * blackout.
     */
    public Optional<BlackoutState> record(long chatId, Duration duration, String triggerReason) {
        requirePositiveChatId(chatId);
        if (duration == null || duration.isZero() || duration.isNegative()) {
            return activeBlackout(chatId);
        }
        BlackoutState updated = blackouts.compute(chatId, (id, existing) -> {
            Instant now = clock.instant();
            Instant candidateUntil = now.plus(duration);
            if (existing == null || !existing.blackoutUntil().isAfter(now)) {
                return new BlackoutState(candidateUntil, triggerReason, now);
            }
            if (candidateUntil.isAfter(existing.blackoutUntil())) {
                return new BlackoutState(candidateUntil, triggerReason, now);
            }
            return new BlackoutState(existing.blackoutUntil(), triggerReason, existing.startedAt());
        });
        publishSnapshotChanged(chatId);
        return Optional.of(updated);
    }

    /**
     * Returns the active blackout for {@code chatId}, lazily evicting an expired entry
     * ({@code !blackoutUntil.isAfter(now)}).
     */
    public Optional<BlackoutState> activeBlackout(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        BlackoutState active = blackouts.computeIfPresent(
                chatId, (id, existing) -> existing.blackoutUntil().isAfter(now) ? existing : null);
        return Optional.ofNullable(active);
    }

    /**
     * Returns the active blackout deadline for {@code chatId}, lazily evicting expired entries.
     */
    public Optional<Instant> activeUntil(long chatId) {
        return activeBlackout(chatId).map(BlackoutState::blackoutUntil);
    }

    public boolean isBlackedOut(long chatId) {
        return activeBlackout(chatId).isPresent();
    }

    /**
     * Clears any blackout entry for {@code chatId}, returning {@code true} iff an active
     * (unexpired) blackout was cleared.
     */
    public boolean clear(long chatId) {
        requirePositiveChatId(chatId);
        Instant now = clock.instant();
        BlackoutState removed = blackouts.remove(chatId);
        boolean wasActive = removed != null && removed.blackoutUntil().isAfter(now);
        if (wasActive) {
            publishSnapshotChanged(chatId);
        }
        return wasActive;
    }

    /**
     * Returns an immutable snapshot of all currently active blackouts (lazily evicting expired
     * entries) for zero-RPC {@code GlobalLiveSummary} enrichment (ADR 0011 §2).
     */
    public Map<Long, BlackoutState> activeEntries() {
        Instant now = clock.instant();
        Map<Long, BlackoutState> active = new LinkedHashMap<>();
        for (Map.Entry<Long, BlackoutState> entry : blackouts.entrySet()) {
            Long chatId = entry.getKey();
            BlackoutState state = entry.getValue();
            if (state == null || !state.blackoutUntil().isAfter(now)) {
                blackouts.remove(chatId, state);
            } else {
                active.put(chatId, state);
            }
        }
        return Map.copyOf(active);
    }

    public Set<Long> activeChatIds() {
        return Set.copyOf(activeEntries().keySet());
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
    }

    private static void requirePositiveChatId(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
    }

    public record BlackoutState(Instant blackoutUntil, String triggerReason, Instant startedAt) {
        public BlackoutState {
            Objects.requireNonNull(blackoutUntil, "blackoutUntil must not be null");
            triggerReason = (triggerReason == null || triggerReason.isBlank())
                    ? "unknown"
                    : triggerReason.trim();
            Objects.requireNonNull(startedAt, "startedAt must not be null");
        }
    }
}
