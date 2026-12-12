package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConnectorLiveState(
        @JsonProperty("reachable") boolean reachable,
        @JsonProperty("error") String error,
        @JsonProperty("display_name") String displayName,
        @JsonProperty("username") String username,
        @JsonProperty("online_status") String onlineStatus,
        @JsonProperty("last_seen") Long lastSeen,
        @JsonProperty("is_typing") boolean isTyping,
        @JsonProperty("unread_count") int unreadCount,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
        @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
        @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
        @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
        @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
        @JsonProperty("daemon_typing") boolean daemonTyping,
        @JsonProperty("motor_phase") String motorPhase,
        @JsonProperty("viewport_hold_remaining_sec") Double viewportHoldRemainingSec,
        // ADR 0011 §1: Connector mechanical takeover fuse deadline (Unix epoch seconds).
        @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {

    public static ConnectorLiveState reachable(ConnectorActivityCache.CachedConnectorState c, Instant now) {
        return new ConnectorLiveState(
                true,
                null,
                c.displayName(),
                c.username(),
                c.onlineStatus(),
                c.lastSeen(),
                c.isTyping(),
                c.unreadCount(),
                c.daemonInChat(),
                c.lastDaemonInChatAt(),
                // ADR 0011 §1: Decay mechanical fuse flag once now >= human_takeover_until.
                c.effectiveHumanActiveInChatRecently(now),
                c.lastHumanMessageAt(),
                c.activeOutboundJob(),
                c.lastAbortedDraft(),
                c.daemonTyping(),
                c.motorPhase(),
                c.effectiveViewportHoldRemainingSec(now),
                c.humanTakeoverUntil());
    }

    public static ConnectorLiveState unreachable(String error) {
        String msg = (error == null || error.isBlank()) ? "tg-cadence connector unreachable" : error.strip();
        return new ConnectorLiveState(
                false, msg, null, null, null, null, false, 0, false, null, false, null, null, null,
                false, null, null, null);
    }
}
