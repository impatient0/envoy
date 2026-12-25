package com.impatient0.envoy.runner;

import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import java.time.Clock;
import java.util.Objects;
import java.util.function.LongPredicate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Scheduling/pacing, burst inspection, observability, JSON codec, and clock collaborators for
 * {@link DialogTurnRunner}.
 */
public record DialogRunnerRuntime(
        RunnerProperties runnerProperties,
        FocusPacingEngine focusPacingEngine,
        TurnPacingClassifier turnPacingClassifier,
        LongPredicate pendingBurstChecker,
        EnvoyMetrics metrics,
        LastPromptSnapshotStore promptSnapshotStore,
        ChatActivityTracker activityTracker,
        JsonMapper jsonMapper,
        Clock clock) {

    public DialogRunnerRuntime {
        Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        Objects.requireNonNull(focusPacingEngine, "focusPacingEngine must not be null");
        Objects.requireNonNull(turnPacingClassifier, "turnPacingClassifier must not be null");
        Objects.requireNonNull(pendingBurstChecker, "pendingBurstChecker must not be null");
        Objects.requireNonNull(metrics, "metrics must not be null");
        Objects.requireNonNull(promptSnapshotStore, "promptSnapshotStore must not be null");
        Objects.requireNonNull(activityTracker, "activityTracker must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        Objects.requireNonNull(clock, "clock must not be null");
    }
}
