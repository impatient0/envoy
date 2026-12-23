package com.impatient0.envoy.mission;

import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Centralizes read-time evaluation of mission-scoped temporary autonomy, {@code autonomy_paused}
 * and {@link PolicyMode#IGNORE} precedence, and in-memory {@code observe_only} escalation-only
 * tail-watch posture tracking (ADR 0022 §2, §4).
 */
public class EffectiveModeResolver {

    private final DirectiveRepository directiveRepository;
    private final Clock clock;
    private final Duration tailWatchWindow;
    private final ConcurrentHashMap<Long, Instant> lastTailEscalatedAt = new ConcurrentHashMap<>();

    public EffectiveModeResolver(
            DirectiveRepository directiveRepository,
            Clock clock,
            Duration tailWatchWindow) {
        this.directiveRepository = Objects.requireNonNull(
                directiveRepository, "directiveRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tailWatchWindow = Objects.requireNonNull(
                tailWatchWindow, "tailWatchWindow must not be null");
        if (this.tailWatchWindow.isNegative()) {
            throw new IllegalArgumentException("tailWatchWindow must not be negative");
        }
    }

    public Resolution resolve(long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        Objects.requireNonNull(baseMode, "baseMode must not be null");
        // ADR 0022 §2: autonomy_paused and base PolicyMode.IGNORE always supersede temporary_autonomy and tail watch.
        if (autonomyPaused || baseMode == PolicyMode.IGNORE) {
            return new Resolution(baseMode, baseMode, false, null, ExecutionPosture.BASE, null, null);
        }

        Instant now = clock.instant();
        List<Directive> activeTemp = directiveRepository.findActiveTemporaryAutonomyByChatId(chatId, now);
        if (!activeTemp.isEmpty()) {
            Instant earliestDeadline = activeTemp.getFirst().deadlineAt();
            return new Resolution(
                    baseMode,
                    PolicyMode.AUTONOMOUS,
                    true,
                    earliestDeadline,
                    ExecutionPosture.TEMPORARY_AUTONOMY,
                    null,
                    null);
        }

        // ADR 0022 §4: Base observe_only chats enter read-only escalation tail watch after eligible temp-autonomy resolution.
        if (baseMode == PolicyMode.OBSERVE_ONLY && !tailWatchWindow.isZero()) {
            Instant since = now.minus(tailWatchWindow);
            Optional<Directive> latestOpt =
                    directiveRepository.findLatestResolvedTemporaryAutonomyByChatId(chatId, since);
            if (latestOpt.isPresent()) {
                Instant latestResolvedAt = latestOpt.get().resolvedAt();
                Instant watchEndsAt = latestResolvedAt.plus(tailWatchWindow);
                Instant escalatedAt = lastTailEscalatedAt.get(chatId);
                boolean alreadyEscalated = escalatedAt != null && !escalatedAt.isBefore(latestResolvedAt);
                if (now.isBefore(watchEndsAt) && !alreadyEscalated) {
                    return new Resolution(
                            baseMode,
                            PolicyMode.OBSERVE_ONLY,
                            false,
                            null,
                            ExecutionPosture.TAIL_WATCH,
                            watchEndsAt,
                            latestResolvedAt);
                }
            }
        }

        return new Resolution(baseMode, baseMode, false, null, ExecutionPosture.BASE, null, null);
    }

    public PolicyMode effectiveMode(long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        return resolve(chatId, baseMode, autonomyPaused).effectiveMode();
    }

    public boolean hasActiveTemporaryAutonomy(long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        return resolve(chatId, baseMode, autonomyPaused).temporaryAutonomyActive();
    }

    public Optional<Instant> activeTemporaryAutonomyDeadline(
            long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        return Optional.ofNullable(resolve(chatId, baseMode, autonomyPaused).temporaryAutonomyDeadlineAt());
    }

    public ExecutionPosture executionPosture(long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        return resolve(chatId, baseMode, autonomyPaused).posture();
    }

    /**
     * Ends any active tail watch on {@code chatId} for directives resolved at or before the current
     * timestamp without latching {@code autonomy_paused} or adding database state (ADR 0022 §4).
     */
    public void recordTailWatchEscalation(long chatId) {
        Instant now = clock.instant();
        lastTailEscalatedAt.merge(chatId, now, (prev, next) -> next.isAfter(prev) ? next : prev);
    }

    public Duration tailWatchWindow() {
        return tailWatchWindow;
    }

    public enum ExecutionPosture {
        BASE,
        TEMPORARY_AUTONOMY,
        TAIL_WATCH
    }

    public record Resolution(
            PolicyMode baseMode,
            PolicyMode effectiveMode,
            boolean temporaryAutonomyActive,
            Instant temporaryAutonomyDeadlineAt,
            ExecutionPosture posture,
            Instant tailWatchEndsAt,
            Instant tailWatchLatestResolvedAt) {}
}
