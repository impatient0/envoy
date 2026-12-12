package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactMessagesPage(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
        @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
        @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
        @JsonProperty("has_more") boolean hasMore,
        @JsonProperty("next_before_msg_id") Long nextBeforeMsgId,
        @JsonProperty("next_after_msg_id") Long nextAfterMsgId,
        @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
        @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
        @JsonProperty("messages") List<LiveChatMessage> messages,
        // ADR 0011 §1: Connector mechanical takeover fuse deadline (Unix epoch seconds).
        @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {}
