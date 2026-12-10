package com.impatient0.envoy.llm;

/**
 * Token accounting, optional router RUB/USD cost, and reasoning token counts reported by an LLM provider (ADR 0003 §2).
 * {@code inputTokens} canonically represents uncached input tokens across all providers; use {@link #totalInputTokens()}
 * when total prompt size (uncached + cache creation + cache read) is needed.
 */
public record LlmUsage(
        int inputTokens,
        int outputTokens,
        int cacheCreationInputTokens,
        int cacheReadInputTokens,
        Double costRub,
        Double costUsd,
        int reasoningTokens) {

    public static final LlmUsage ZERO = new LlmUsage(0, 0, 0, 0, null, null, 0);

    public LlmUsage(
            int inputTokens,
            int outputTokens,
            int cacheCreationInputTokens,
            int cacheReadInputTokens,
            Double costRub) {
        this(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, costRub, null, 0);
    }

    public int totalInputTokens() {
        return inputTokens + cacheCreationInputTokens + cacheReadInputTokens;
    }

    public static long totalInputTokens(
            long inputTokens, long cacheCreationInputTokens, long cacheReadInputTokens) {
        return inputTokens + cacheCreationInputTokens + cacheReadInputTokens;
    }

    public LlmUsage plus(LlmUsage other) {
        if (other == null) {
            return this;
        }
        return new LlmUsage(
                this.inputTokens + other.inputTokens,
                this.outputTokens + other.outputTokens,
                this.cacheCreationInputTokens + other.cacheCreationInputTokens,
                this.cacheReadInputTokens + other.cacheReadInputTokens,
                sumNullableDouble(this.costRub, other.costRub),
                sumNullableDouble(this.costUsd, other.costUsd),
                this.reasoningTokens + other.reasoningTokens);
    }

    private static Double sumNullableDouble(Double a, Double b) {
        if (a == null && b == null) {
            return null;
        }
        return (a == null ? 0.0 : a) + (b == null ? 0.0 : b);
    }
}
