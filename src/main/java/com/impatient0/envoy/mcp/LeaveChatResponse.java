package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Response payload returned by runner-internal {@code leave_chat} on {@code /mcp/dialog}
 * (Cadence Protocol v1.1 §4.3, §5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LeaveChatResponse(
        @JsonProperty("status") String status,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("in_chat") boolean inChat) {}
