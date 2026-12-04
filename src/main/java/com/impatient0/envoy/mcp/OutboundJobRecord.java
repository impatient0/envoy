package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * Persisted humanized outbound job status ({@code tg-cadence} {@code OutboundJobRecord}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OutboundJobRecord(
        @JsonProperty("job_id") String jobId,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("job_type") String jobType,
        @JsonProperty("bubbles") List<String> bubbles,
        @JsonProperty("payload") Map<String, Object> payload,
        @JsonProperty("up_to_msg_id") Long upToMsgId,
        @JsonProperty("mark_read") boolean markRead,
        @JsonProperty("patience") Double patience,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId,
        @JsonProperty("status") String status,
        @JsonProperty("sent_msg_ids") List<Long> sentMsgIds,
        @JsonProperty("error") String error,
        @JsonProperty("created_at") long createdAt,
        @JsonProperty("updated_at") long updatedAt) {

    public OutboundJobRecord {
        bubbles = bubbles == null ? null : List.copyOf(bubbles);
        payload = payload == null ? null : Map.copyOf(payload);
        sentMsgIds = sentMsgIds == null ? List.of() : List.copyOf(sentMsgIds);
    }
}
