package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import java.util.List;

/**
 * Settled inbound burst payload handed from {@link IncomingBurstSettler} to
 * {@link IncomingBurstDispatcher} (Cadence Protocol v1.2 §3.1, ADR 0006 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IncomingBurstWebhookPayload(
        @JsonProperty("event") String event,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("burst_messages") List<WebhookBurstMessage> burstMessages,
        @JsonProperty("aborted_draft") AbortedDraftSummary abortedDraft,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("settle_elapsed_sec") Double settleElapsedSec) {

    public IncomingBurstWebhookPayload {
        burstMessages = burstMessages == null ? List.of() : List.copyOf(burstMessages);
    }

    @JsonCreator
    static IncomingBurstWebhookPayload fromJson(
            @JsonProperty("event") String event,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("burst_messages") List<WebhookBurstMessage> burstMessages,
            @JsonProperty("aborted_draft") AbortedDraftSummary abortedDraft,
            @JsonProperty("daemon_in_chat") Boolean daemonInChat,
            @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
            @JsonProperty("settle_elapsed_sec") Double settleElapsedSec) {
        return new IncomingBurstWebhookPayload(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                burstMessages,
                abortedDraft,
                Boolean.TRUE.equals(daemonInChat),
                lastDaemonInChatAt,
                settleElapsedSec);
    }

    public IncomingBurstWebhookPayload(
            String event,
            long chatId,
            String displayName,
            String username,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft,
            boolean daemonInChat,
            Long lastDaemonInChatAt) {
        this(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                burstMessages,
                abortedDraft,
                daemonInChat,
                lastDaemonInChatAt,
                null);
    }

    public IncomingBurstWebhookPayload(
            String event,
            long chatId,
            String displayName,
            String username,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft) {
        this(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                burstMessages,
                abortedDraft,
                false,
                null,
                null);
    }

    @Override
    public String toString() {
        return "IncomingBurstWebhookPayload["
                + "event=" + event
                + ", chatId=" + chatId
                + ", displayName=" + displayName
                + ", username=" + username
                + ", unreadCount=" + unreadCount
                + ", burstMessagesCount=" + burstMessages.size()
                + ", abortedDraft=" + abortedDraft
                + ", daemonInChat=" + daemonInChat
                + ", lastDaemonInChatAt=" + lastDaemonInChatAt
                + ", settleElapsedSec=" + settleElapsedSec
                + "]";
    }
}
