package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Single message match returned by {@code search_chat_history}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SearchMatch(
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("origin") String origin,
        @JsonProperty("is_outgoing") boolean isOutgoing,
        @JsonProperty("text") String text,
        @JsonProperty("snippet") String snippet) {}
