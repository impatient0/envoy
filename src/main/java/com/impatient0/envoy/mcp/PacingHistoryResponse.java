package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Privacy-safe chronological timing history response for {@code get_pacing_history} on {@code /mcp/ro}
 * (ADR 0008 §2, Cadence Protocol v1.4 §5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PacingHistoryResponse(
        @JsonProperty("since") Long since,
        @JsonProperty("until") Long until,
        @JsonProperty("truncated") boolean truncated,
        @JsonProperty("chats") List<ChatPacingHistory> chats) {

    public PacingHistoryResponse {
        chats = chats == null ? List.of() : List.copyOf(chats);
    }

    /**
     * Per-chat chronological metadata-only message history within the requested window.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatPacingHistory(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("total_messages_in_window") int totalMessagesInWindow,
            @JsonProperty("truncated") boolean truncated,
            @JsonProperty("messages") List<PacingMessage> messages) {

        public ChatPacingHistory {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    /**
     * Strictly non-plaintext per-message timing and structural metadata (Cadence Protocol v1.4 / v1.11 §4.2, §5).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PacingMessage(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("is_outgoing") boolean isOutgoing,
            @JsonProperty("origin") String origin,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("char_len") int charLen,
            @JsonProperty("ends_with_question") boolean endsWithQuestion,
            @JsonProperty("media_type") String mediaType,
            @JsonProperty("media_duration_sec") Double mediaDurationSec) {}
}
