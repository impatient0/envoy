package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ActiveChatSummary(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("tags") List<String> tags,
        @JsonProperty("policy_profile") String policyProfile,
        @JsonProperty("policy_mode") String policyMode,
        @JsonProperty("effective_mode") String effectiveMode,
        @JsonProperty("temporary_autonomy_active") boolean temporaryAutonomyActive,
        @JsonProperty("autonomy_paused") boolean autonomyPaused,
        @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
        @JsonProperty("state") LiveContactState state,
        @JsonProperty("active_turn") boolean activeTurn,
        @JsonProperty("pending_coordinator_count") int pendingCoordinatorCount,
        @JsonProperty("active_phase") ChatActivityTracker.ActiveTurnPhase activePhase,
        @JsonProperty("pending_burst") IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
        @JsonProperty("next_pending_wake_at") Instant nextPendingWakeAt,
        @JsonProperty("next_wake_quiet_hours_clamped") boolean nextWakeQuietHoursClamped,
        @JsonProperty("pending_wake_count") int pendingWakeCount,
        @JsonProperty("pending_draft_count") int pendingDraftCount,
        @JsonProperty("active_directive_count") int activeDirectiveCount,
        @JsonProperty("warm_session") boolean warmSession,
        @JsonProperty("focus") double focus,
        @JsonProperty("last_noop_reason") String lastNoopReason,
        @JsonProperty("last_noop_at") Instant lastNoopAt,
        @JsonProperty("last_error") String lastError,
        @JsonProperty("last_error_at") Instant lastErrorAt,
        @JsonProperty("last_interruption") String lastInterruption,
        @JsonProperty("last_interruption_at") Instant lastInterruptionAt,
        @JsonProperty("daemon_in_chat") boolean daemonInChat,
        @JsonProperty("daemon_typing") boolean daemonTyping,
        @JsonProperty("motor_phase") String motorPhase,
        @JsonProperty("sending_outbound") boolean sendingOutbound,
        @JsonProperty("viewport_hold_remaining_sec") Double viewportHoldRemainingSec,
        @JsonProperty("composing_hold_active") boolean composingHoldActive,
        @JsonProperty("takeover_blackout_until") Instant takeoverBlackoutUntil,
        @JsonProperty("takeover_blackout_reason") String takeoverBlackoutReason) {}
