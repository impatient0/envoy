package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Structured outbound message bubble with an optional per-bubble quote-reply target
 * (Cadence Protocol v1.6 §4.3, §5, §6; ADR 0011 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutboundBubble(
        @JsonProperty("text") String text,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId) {

    public OutboundBubble {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (replyToMsgId != null && replyToMsgId <= 0L) {
            throw new IllegalArgumentException("reply_to_msg_id must be a positive integer");
        }
    }

    public static OutboundBubble plain(String text) {
        return new OutboundBubble(text, null);
    }
}
