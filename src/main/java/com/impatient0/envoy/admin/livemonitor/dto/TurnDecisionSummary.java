package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record TurnDecisionSummary(
        @JsonProperty("id") Long id,
        @JsonProperty("session_key") String sessionKey,
        @JsonProperty("policy_profile") String policyProfile,
        @JsonProperty("model") String model,
        @JsonProperty("cache_ttl") String cacheTtl,
        @JsonProperty("terminal_action") String terminalAction,
        @JsonProperty("executed_actions") List<String> executedActions,
        @JsonProperty("input_tokens") int inputTokens,
        @JsonProperty("output_tokens") int outputTokens,
        @JsonProperty("cache_creation_input_tokens") int cacheCreationInputTokens,
        @JsonProperty("cache_read_input_tokens") int cacheReadInputTokens,
        @JsonProperty("reasoning_tokens") int reasoningTokens,
        @JsonProperty("tool_rounds") int toolRounds,
        @JsonProperty("cost_usd") Double costUsd,
        @JsonProperty("cost_rub") Double costRub,
        @JsonProperty("latency_ms") long latencyMs,
        @JsonProperty("focus_after") Double focusAfter,
        @JsonProperty("hold_in_chat_sec") Double holdInChatSec,
        @JsonProperty("pacing_dwell") String pacingDwell,
        @JsonProperty("pacing_patience") Double pacingPatience,
        @JsonProperty("pacing_llm_classified") Boolean pacingLlmClassified,
        @JsonProperty("created_at") Instant createdAt) {

    public TurnDecisionSummary {
        executedActions = (executedActions == null || executedActions.isEmpty())
                ? (terminalAction == null || terminalAction.isBlank() ? List.of() : List.of(terminalAction))
                : List.copyOf(executedActions);
    }
}
