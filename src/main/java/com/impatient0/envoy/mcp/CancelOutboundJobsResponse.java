package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Mechanical outbound job cancellation and viewport-close response returned by {@code cancel_outbound_jobs}
 * on {@code /mcp} and {@code /mcp/dialog} (Cadence Protocol v1.2 §4.1, §4.3, §5; ADR 0006 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CancelOutboundJobsResponse(
        @JsonProperty("status") String status,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("cancelled_jobs") int cancelledJobs,
        @JsonProperty("closed_viewport") boolean closedViewport) {}
