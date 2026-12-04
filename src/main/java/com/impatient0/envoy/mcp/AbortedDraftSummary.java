package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Summary of sent vs. unsent bubbles from an aborted outbound job ({@code tg-cadence} {@code AbortedDraftSummary}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AbortedDraftSummary(
        @JsonProperty("job_id") String jobId,
        @JsonProperty("status") String status,
        @JsonProperty("sent_bubbles") List<String> sentBubbles,
        @JsonProperty("unsent_bubbles") List<String> unsentBubbles) {

    public AbortedDraftSummary {
        sentBubbles = sentBubbles == null ? List.of() : List.copyOf(sentBubbles);
        unsentBubbles = unsentBubbles == null ? List.of() : List.copyOf(unsentBubbles);
    }
}
