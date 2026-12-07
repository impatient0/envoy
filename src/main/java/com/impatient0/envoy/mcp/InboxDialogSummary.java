package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Per-dialog summary item in {@code get_inbox_status} (Cadence Protocol v1.5 §5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InboxDialogSummary(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("online_status") String onlineStatus,
        @JsonProperty("last_seen") Long lastSeen,
        @JsonProperty("is_typing") boolean isTyping,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("has_pending_outbound") boolean hasPendingOutbound,
        @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
        @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
        @JsonProperty("last_message_at") Long lastMessageAt,
        @JsonProperty("last_message_outgoing") Boolean lastMessageOutgoing,
        @JsonProperty("last_message_origin") String lastMessageOrigin,
        @JsonProperty("last_message_preview") String lastMessagePreview,
        @JsonProperty("volume_chars") Long volumeChars,
        @JsonProperty("volume_min_msg_id") Long volumeMinMsgId) {

    public InboxDialogSummary(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean hasPendingOutbound,
            boolean humanActiveInChatRecently,
            Long lastHumanMessageAt,
            Long lastMessageAt,
            Boolean lastMessageOutgoing,
            String lastMessageOrigin,
            String lastMessagePreview) {
        this(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                hasPendingOutbound,
                humanActiveInChatRecently,
                lastHumanMessageAt,
                lastMessageAt,
                lastMessageOutgoing,
                lastMessageOrigin,
                lastMessagePreview,
                null,
                null);
    }
}
