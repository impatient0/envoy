package com.impatient0.envoy.observability;

import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.scheduler.WakeUrgency;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Low-cardinality Micrometer metrics for Envoy turns, LLM tokens/cost/latency,
 * semantic classifiers, and wake lifecycle events (ADR 0003 §2).
 *
 * <p>Hard cardinality/PII invariant: never attach {@code chat_id}, {@code display_name},
 * {@code username}, or {@code session_key} as Micrometer tags.
 */
public final class EnvoyMetrics {

    public static final String METRIC_TURNS_COMPLETED = "envoy.turns.completed";
    public static final String METRIC_LLM_TURN_LATENCY = "envoy.llm.turn.latency";
    public static final String METRIC_LLM_TOOL_ROUNDS = "envoy.llm.tool_rounds";
    public static final String METRIC_LLM_TOKENS_INPUT = "envoy.llm.tokens.input";
    public static final String METRIC_LLM_TOKENS_OUTPUT = "envoy.llm.tokens.output";
    public static final String METRIC_LLM_TOKENS_CACHE_CREATION = "envoy.llm.tokens.cache_creation";
    public static final String METRIC_LLM_TOKENS_CACHE_READ = "envoy.llm.tokens.cache_read";
    public static final String METRIC_LLM_TOKENS_REASONING = "envoy.llm.tokens.reasoning";
    public static final String METRIC_LLM_COST_USD = "envoy.llm.cost.usd";
    public static final String METRIC_LLM_COST_RUB = "envoy.llm.cost.rub";
    public static final String METRIC_CLASSIFIER_PACING = "envoy.classifier.pacing";
    public static final String METRIC_CLASSIFIER_URGENCY = "envoy.classifier.urgency";
    public static final String METRIC_WAKES_LIFECYCLE = "envoy.wakes.lifecycle";

    private final MeterRegistry registry;

    public EnvoyMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    public static EnvoyMetrics noop() {
        return new EnvoyMetrics(new SimpleMeterRegistry());
    }

    public MeterRegistry registry() {
        return registry;
    }

    public void recordTurnCompleted(
            String policyProfile,
            String model,
            String terminalAction,
            int toolRounds,
            int inputTokens,
            int outputTokens,
            int cacheCreationInputTokens,
            int cacheReadInputTokens,
            int reasoningTokens,
            Double costUsd,
            Double costRub,
            long latencyMs) {
        String safeProfile = sanitizeTag(policyProfile);
        String safeModel = sanitizeTag(model);
        String safeAction = sanitizeTag(terminalAction);

        Counter.builder(METRIC_TURNS_COMPLETED)
                .description("Completed dialog turns")
                .tag("policy_profile", safeProfile)
                .tag("model", safeModel)
                .tag("terminal_action", safeAction)
                .register(registry)
                .increment();

        if (toolRounds > 0) {
            Timer.builder(METRIC_LLM_TURN_LATENCY)
                    .description("Total LLM round-trip latency per completed dialog turn")
                    .tag("policy_profile", safeProfile)
                    .tag("model", safeModel)
                    .tag("terminal_action", safeAction)
                    .register(registry)
                    .record(Math.max(0L, latencyMs), TimeUnit.MILLISECONDS);

            DistributionSummary.builder(METRIC_LLM_TOOL_ROUNDS)
                    .description("LLM round count per completed dialog turn")
                    .tag("policy_profile", safeProfile)
                    .tag("model", safeModel)
                    .tag("terminal_action", safeAction)
                    .register(registry)
                    .record(toolRounds);
        }

        incrementTokenCounter(METRIC_LLM_TOKENS_INPUT, safeProfile, safeModel, safeAction, inputTokens);
        incrementTokenCounter(METRIC_LLM_TOKENS_OUTPUT, safeProfile, safeModel, safeAction, outputTokens);
        incrementTokenCounter(METRIC_LLM_TOKENS_CACHE_CREATION, safeProfile, safeModel, safeAction, cacheCreationInputTokens);
        incrementTokenCounter(METRIC_LLM_TOKENS_CACHE_READ, safeProfile, safeModel, safeAction, cacheReadInputTokens);
        incrementTokenCounter(METRIC_LLM_TOKENS_REASONING, safeProfile, safeModel, safeAction, reasoningTokens);

        if (costUsd != null && Double.isFinite(costUsd) && costUsd >= 0.0) {
            Counter.builder(METRIC_LLM_COST_USD)
                    .description("Accumulated LLM cost in USD")
                    .tag("policy_profile", safeProfile)
                    .tag("model", safeModel)
                    .tag("terminal_action", safeAction)
                    .register(registry)
                    .increment(costUsd);
        }
        if (costRub != null && Double.isFinite(costRub) && costRub >= 0.0) {
            Counter.builder(METRIC_LLM_COST_RUB)
                    .description("Accumulated LLM cost in RUB")
                    .tag("policy_profile", safeProfile)
                    .tag("model", safeModel)
                    .tag("terminal_action", safeAction)
                    .register(registry)
                    .increment(costRub);
        }
    }

    public void recordPacingClassification(TurnPacingClassifier.PacingDecision decision) {
        if (decision == null) {
            return;
        }
        String dwell = decision.dwell() == null ? "normal" : decision.dwell().name().toLowerCase(Locale.ROOT);
        String patience = decision.patience() == null ? "normal" : decision.patience().name().toLowerCase(Locale.ROOT);
        Counter.builder(METRIC_CLASSIFIER_PACING)
                .description("Post-send TurnPacingClassifier decisions")
                .tag("dwell", dwell)
                .tag("patience", patience)
                .tag("llm_classified", Boolean.toString(decision.llmClassified()))
                .register(registry)
                .increment();
    }

    public void recordUrgencyClassification(WakeUrgency urgency) {
        String value = urgency == null ? WakeUrgency.NORMAL.dbValue() : urgency.dbValue();
        Counter.builder(METRIC_CLASSIFIER_URGENCY)
                .description("Incoming-burst LlmUrgencyClassifier decisions")
                .tag("urgency", value)
                .register(registry)
                .increment();
    }

    public void recordWakeLifecycle(String event) {
        recordWakeLifecycle(event, 1);
    }

    public void recordWakeLifecycle(String event, int count) {
        if (count <= 0) {
            return;
        }
        Counter.builder(METRIC_WAKES_LIFECYCLE)
                .description("Scheduled wake lifecycle transitions")
                .tag("event", sanitizeTag(event))
                .register(registry)
                .increment(count);
    }

    private void incrementTokenCounter(String name, String profile, String model, String action, int amount) {
        Counter.builder(name)
                .tag("policy_profile", profile)
                .tag("model", model)
                .tag("terminal_action", action)
                .register(registry)
                .increment(Math.max(0, amount));
    }

    private static String sanitizeTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.strip();
    }
}
