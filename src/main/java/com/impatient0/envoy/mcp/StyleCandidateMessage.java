package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Single verbatim message inside a {@code tg-cadence} {@code StyleCandidateSnippet}
 * or {@code StickerEmojiContextResponse} window
 * (Cadence Protocol {@code v1.7} / {@code v1.8}, ADR 0012, ADR 0013 §1).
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
        @JsonProperty("sticker_id") String stickerId,
        @JsonProperty("sticker_set_name") String stickerSetName,
        @JsonProperty("sticker_animated") Boolean stickerAnimated,
        @JsonProperty("reactions") List<MessageReaction> reactions) {

    public StyleCandidateMessage {
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
    }

    public StyleCandidateMessage(
            long msgId,
            String role,
            long timestamp,
            String text,
            Long replyToMsgId,
            String mediaType,
            String stickerEmoji,
            List<MessageReaction> reactions) {
        this(
                msgId,
                role,
                timestamp,
                text,
                replyToMsgId,
                mediaType,
                stickerEmoji,
                null,
                null,
                null,
                reactions);
    }
}
