package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactLiveSnapshot(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("timestamp") Instant timestamp,
        @JsonProperty("configured") boolean configured,
        @JsonProperty("tags") List<String> tags,
        @JsonProperty("policy_profile") String policyProfile,
        @JsonProperty("policy_mode") String policyMode,
        @JsonProperty("effective_mode") String effectiveMode,
        @JsonProperty("temporary_autonomy_active") boolean temporaryAutonomyActive,
        @JsonProperty("mode_override") String modeOverride,
        @JsonProperty("external_peer_id") String externalPeerId,
        @JsonProperty("autonomy_paused") boolean autonomyPaused,
        @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
        @JsonProperty("paused_at") Instant pausedAt,
        @JsonProperty("typing_patience_baseline") double typingPatienceBaseline,
        @JsonProperty("state") LiveContactState state,
        @JsonProperty("active_turn") boolean activeTurn,
        @JsonProperty("pending_coordinator_count") int pendingCoordinatorCount,
        @JsonProperty("active_phase") ChatActivityTracker.ActiveTurnPhase activePhase,
        @JsonProperty("focus") FocusPacingEngine.FocusSnapshot focus,
        @JsonProperty("pending_burst") IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
        @JsonProperty("peer_typing") boolean peerTyping,
        @JsonProperty("peer_typing_expires_at") Instant peerTypingExpiresAt,
        @JsonProperty("composing_hold_active") boolean composingHoldActive,
        @JsonProperty("composing_hold_expires_at") Instant composingHoldExpiresAt,
        @JsonProperty("pending_wakes") List<PendingWakeSummary> pendingWakes,
        @JsonProperty("warm_session") WarmSessionSummary warmSession,
        @JsonProperty("pending_drafts") List<PendingDraftSummary> pendingDrafts,
        @JsonProperty("active_directives") List<ActiveDirectiveSummary> activeDirectives,
        @JsonProperty("recent_decisions") List<TurnDecisionSummary> recentDecisions,
        @JsonProperty("recent_events") List<ChatActivityTracker.TurnEvent> recentEvents,
        @JsonProperty("prompt_snapshot_available") boolean promptSnapshotAvailable,
        @JsonProperty("last_noop_reason") String lastNoopReason,
        @JsonProperty("last_noop_at") Instant lastNoopAt,
        @JsonProperty("last_error") String lastError,
        @JsonProperty("last_error_at") Instant lastErrorAt,
        @JsonProperty("last_interruption") String lastInterruption,
        @JsonProperty("last_interruption_at") Instant lastInterruptionAt,
        @JsonProperty("connector") ConnectorLiveState connector,
        @JsonProperty("takeover_blackout_until") Instant takeoverBlackoutUntil,
        @JsonProperty("takeover_blackout_reason") String takeoverBlackoutReason) {

    public ContactLiveSnapshot {
        recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
    }
}
