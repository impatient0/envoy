package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;

/**
 * Signed raw, tokenless, policy-free {@code peer_message} webhook payload emitted by {@code tg-cadence}
 * (Cadence Protocol v1.2 §3.1, ADR 0006 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PeerMessageWebhookPayload(
        @JsonProperty("event") String event,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
        @JsonProperty("message") WebhookBurstMessage message,
        @JsonProperty("aborted_draft") AbortedDraftSummary abortedDraft) {

    @JsonCreator
    static PeerMessageWebhookPayload fromJson(
            @JsonProperty("event") String event,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("daemon_in_chat") Boolean daemonInChat,
            @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
            @JsonProperty("message") WebhookBurstMessage message,
            @JsonProperty("aborted_draft") AbortedDraftSummary abortedDraft) {
        return new PeerMessageWebhookPayload(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                Boolean.TRUE.equals(daemonInChat),
                lastDaemonInChatAt,
                message,
                abortedDraft);
    }

    @Override
    public String toString() {
        return "PeerMessageWebhookPayload["
                + "event=" + event
                + ", chatId=" + chatId
                + ", displayName=" + displayName
                + ", username=" + username
                + ", unreadCount=" + unreadCount
                + ", daemonInChat=" + daemonInChat
                + ", lastDaemonInChatAt=" + lastDaemonInChatAt
                + ", msgId=" + (message == null ? null : message.msgId())
                + ", edited=" + (message != null && message.edited())
                + ", abortedDraft=" + abortedDraft
                + "]";
    }
}
