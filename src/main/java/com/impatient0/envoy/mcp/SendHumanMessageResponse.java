package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Synchronous owner-initiated manual send response returned by {@code send_human_message}
 * on {@code /mcp} ({@code mode: "control"}; Cadence Protocol v1.5 §4.1, §5; ADR 0010 §4).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SendHumanMessageResponse(
        @JsonProperty("status") String status,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("origin") String origin,
        @JsonProperty("cancelled_jobs") int cancelledJobs) {}
