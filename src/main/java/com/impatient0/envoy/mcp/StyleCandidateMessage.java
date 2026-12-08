package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Single verbatim message inside a {@code tg-cadence} {@code StyleCandidateSnippet}
 * (Cadence Protocol {@code v1.7}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleCandidateMessage(
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("role") String role,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("text") String text,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId,
        @JsonProperty("media_type") String mediaType,
        @JsonProperty("sticker_emoji") String stickerEmoji,
        @JsonProperty("reactions") List<MessageReaction> reactions) {

    public StyleCandidateMessage {
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
    }
}
