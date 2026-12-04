package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Immediate queue receipt returned by write tools ({@code tg-cadence} {@code OutboundJobQueuedResponse}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OutboundJobQueuedResponse(
        @JsonProperty("status") String status,
        @JsonProperty("job_id") String jobId,
        @JsonProperty("queue_position") int queuePosition) {}
