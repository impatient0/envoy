package com.impatient0.envoy.llm;

import java.util.List;
import java.util.Objects;

/**
 * Normalized completion response returned by any configured {@link LlmClient}.
 */
public record LlmResponse(
        String id,
        String model,
        String textContent,
        String reasoningContent,
        List<LlmToolCall> toolCalls,
        String stopReason,
        LlmUsage usage,
        long latencyMs) {

    public LlmResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        usage = Objects.requireNonNullElse(usage, LlmUsage.ZERO);
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
