package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Mirrored private conversation message ({@code tg-cadence} {@code MessageRecord}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MessageRecord(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("sender_id") Long senderId,
        @JsonProperty("is_outgoing") boolean isOutgoing,
        @JsonProperty("origin") String origin,
        @JsonProperty("text") String text,
        @JsonProperty("media_type") String mediaType,
        @JsonProperty("media_meta") MediaMetadata mediaMeta,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("edited_at") Long editedAt,
        @JsonProperty("deleted_at") Long deletedAt,
        @JsonProperty("reactions") List<MessageReaction> reactions,
        @JsonProperty("ingested_at") long ingestedAt) {

    public MessageRecord {
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
    }
}
