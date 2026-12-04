package com.impatient0.envoy.llm;

import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Explicit 4-block wire request passed to {@link LlmRouter} without Spring AI advisors or prompt rewriting (ADR 0002, ADR 0003).
 */
public record LlmRequest(
        long chatId,
        String stickySessionId,
        String model,
        CacheTtl cacheTtl,
        ReasoningEffort reasoningEffort,
        List<LlmToolDefinition> tools,
        List<PromptBlock> systemBlocks,
        List<LlmMessage> messages,
        Integer maxTokens,
        Duration requestTimeout) {

    public LlmRequest {
        Objects.requireNonNull(stickySessionId, "stickySessionId must not be null");
        Objects.requireNonNull(model, "model must not be null");
        Objects.requireNonNull(cacheTtl, "cacheTtl must not be null");
        Objects.requireNonNull(reasoningEffort, "reasoningEffort must not be null");
        if (requestTimeout != null && (requestTimeout.isZero() || requestTimeout.isNegative())) {
            throw new IllegalArgumentException("requestTimeout must be positive when provided");
        }
        tools = tools == null ? List.of() : List.copyOf(tools);
        systemBlocks = systemBlocks == null ? List.of() : List.copyOf(systemBlocks);
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    public LlmRequest(
            long chatId,
            String stickySessionId,
            String model,
            CacheTtl cacheTtl,
            ReasoningEffort reasoningEffort,
            List<LlmToolDefinition> tools,
            List<PromptBlock> systemBlocks,
            List<LlmMessage> messages,
            Integer maxTokens) {
        this(chatId, stickySessionId, model, cacheTtl, reasoningEffort, tools, systemBlocks, messages, maxTokens, null);
    }
}
