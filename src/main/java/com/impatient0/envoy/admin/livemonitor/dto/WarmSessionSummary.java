package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record WarmSessionSummary(
        @JsonProperty("session_key") String sessionKey,
        @JsonProperty("last_active_at") Instant lastActiveAt,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("turn_count") int turnCount,
        @JsonProperty("wake_baseline_tokens") int wakeBaselineTokens,
        @JsonProperty("estimated_tokens") int estimatedTokens,
        @JsonProperty("last_reconciled_msg_id") long lastReconciledMsgId,
        @JsonProperty("expired") boolean expired) {}
