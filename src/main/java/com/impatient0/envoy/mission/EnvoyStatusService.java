package com.impatient0.envoy.mission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Operational status and 24h prompt-cache/cost telemetry snapshot for Hermes ({@code get_envoy_status}; ADR 0004 §5).
 */
public class EnvoyStatusService {

    private final CacheSessionStore sessionStore;
    private final DialogActorCoordinator coordinator;
    private final ScheduledWakeRepository wakeRepository;
    private final ShadowDraftRepository shadowDraftRepository;
    private final MissionRepository missionRepository;
    private final TurnTelemetryRepository turnTelemetryRepository;
    private final Clock clock;

    public EnvoyStatusService(
            CacheSessionStore sessionStore,
            DialogActorCoordinator coordinator,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            MissionRepository missionRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            Clock clock) {
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.wakeRepository = Objects.requireNonNull(wakeRepository, "wakeRepository must not be null");
        this.shadowDraftRepository = Objects.requireNonNull(shadowDraftRepository, "shadowDraftRepository must not be null");
        this.missionRepository = Objects.requireNonNull(missionRepository, "missionRepository must not be null");
        this.turnTelemetryRepository = Objects.requireNonNull(turnTelemetryRepository, "turnTelemetryRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public EnvoyStatusSnapshot getEnvoyStatus() {
        Instant now = clock.instant();
        Instant since24h = now.minus(Duration.ofHours(24));

        TurnTelemetryRepository.TurnTelemetrySummary summary = turnTelemetryRepository.summarizeSince(since24h);
        long totalInputTokens = LlmUsage.totalInputTokens(
                summary.inputTokens(),
                summary.cacheCreationInputTokens(),
                summary.cacheReadInputTokens());
        double cacheHitRatio = totalInputTokens == 0L
                ? 0.0
                : Math.round(((double) summary.cacheReadInputTokens() / totalInputTokens) * 10_000.0) / 10_000.0;

        return new EnvoyStatusSnapshot(
                now,
                sessionStore.activeCount(),
                coordinator.activeActorCount(),
                wakeRepository.countPending(),
                shadowDraftRepository.countPending(),
                missionRepository.countByStatus("active"),
                new Telemetry24h(
                        summary.turnCount(),
                        summary.inputTokens(),
                        summary.outputTokens(),
                        summary.reasoningTokens(),
                        summary.cacheCreationInputTokens(),
                        summary.cacheReadInputTokens(),
                        cacheHitRatio,
                        summary.costRub(),
                        summary.costUsd()));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EnvoyStatusSnapshot(
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("active_cache_sessions") int activeCacheSessions,
            @JsonProperty("active_dialog_actors") int activeDialogActors,
            @JsonProperty("pending_wakes") long pendingWakes,
            @JsonProperty("pending_shadow_drafts") long pendingShadowDrafts,
            @JsonProperty("active_missions") long activeMissions,
            @JsonProperty("telemetry_24h") Telemetry24h telemetry24h) {}

    /**
     * 24h aggregated telemetry snapshot exposed via {@code get_envoy_status} (Owner Control Protocol v1.2 §4.1).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Telemetry24h(
            @JsonProperty("turn_count") long turnCount,
            @JsonProperty("input_tokens") long inputTokens,
            @JsonProperty("output_tokens") long outputTokens,
            @JsonProperty("reasoning_tokens") long reasoningTokens,
            @JsonProperty("cache_creation_input_tokens") long cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") long cacheReadInputTokens,
            @JsonProperty("cache_hit_ratio") double cacheHitRatio,
            @JsonProperty("cost_rub") double costRub,
            @JsonProperty("cost_usd") double costUsd) {}
}
