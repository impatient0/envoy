package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Response payload for {@code read_chat} across {@code /mcp/ro} and {@code /mcp/dialog} (Cadence Protocol v1.2 §5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReadChatResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("online_status") String onlineStatus,
        @JsonProperty("last_seen") Long lastSeen,
        @JsonProperty("is_typing") boolean isTyping,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
        @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
        @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
        @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
        @JsonProperty("messages") List<MessageRecord> messages,
        @JsonProperty("has_more") boolean hasMore,
        @JsonProperty("next_before_msg_id") Long nextBeforeMsgId,
        @JsonProperty("next_after_msg_id") Long nextAfterMsgId,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt) {

    public ReadChatResponse {
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    @JsonCreator
    static ReadChatResponse fromJson(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("online_status") String onlineStatus,
            @JsonProperty("last_seen") Long lastSeen,
            @JsonProperty("is_typing") boolean isTyping,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
            @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
            @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
            @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
            @JsonProperty("messages") List<MessageRecord> messages,
            @JsonProperty("has_more") boolean hasMore,
            @JsonProperty("next_before_msg_id") Long nextBeforeMsgId,
            @JsonProperty("next_after_msg_id") Long nextAfterMsgId,
            @JsonProperty("daemon_in_chat") Boolean daemonInChat,
            @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt) {
        return new ReadChatResponse(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                humanActiveInChatRecently,
                lastHumanMessageAt,
                activeOutboundJob,
                lastAbortedDraft,
                messages,
                hasMore,
                nextBeforeMsgId,
                nextAfterMsgId,
                Boolean.TRUE.equals(daemonInChat),
                lastDaemonInChatAt);
    }

    public ReadChatResponse(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean humanActiveInChatRecently,
            OutboundJobRecord activeOutboundJob,
            AbortedDraftSummary lastAbortedDraft,
            List<MessageRecord> messages,
            boolean hasMore,
            Long nextBeforeMsgId,
            Long nextAfterMsgId) {
        this(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                humanActiveInChatRecently,
                null,
                activeOutboundJob,
                lastAbortedDraft,
                messages,
                hasMore,
                nextBeforeMsgId,
                nextAfterMsgId,
                false,
                null);
    }
}
