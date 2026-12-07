package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.OutboundJobRecord;

/**
 * Signed {@code daemon_activity} live-motor push webhook payload emitted by {@code tg-cadence}
 * (Cadence Protocol v1.5 §3.4, ADR 0010 §3).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DaemonActivityWebhookPayload(
        @JsonProperty("event") String event,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("daemon_typing") boolean daemonTyping,
        @JsonProperty("motor_phase") String motorPhase,
        @JsonProperty("viewport_hold_remaining_sec") Double viewportHoldRemainingSec,
        @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
        @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
        @JsonProperty("latest_msg_id") Long latestMsgId,
        @JsonProperty("timestamp") long timestamp) {}
