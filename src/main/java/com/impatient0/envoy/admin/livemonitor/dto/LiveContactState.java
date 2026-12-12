package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Derived live runtime state for a contact in {@code ActiveChatSummary} and
 * {@code ContactLiveSnapshot} (ADR 0009 §3, ADR 0010 §3).
 */
public enum LiveContactState {
    IGNORED("ignored"),
    OBSERVE_ONLY("observe_only"),
    PAUSED("paused"),
    ACTIVE_TURN("active_turn"),
    COMPOSING_HOLD("composing_hold"),
    HUMAN_ACTIVE("human_active"),
    SENDING_OUTBOUND("sending_outbound"),
    IN_CHAT_HOLD("in_chat_hold"),
    SETTLING_BURST("settling_burst"),
    QUIET_HOURS_CLAMPED("quiet_hours_clamped"),
    WAITING_WAKE("waiting_wake"),
    PENDING_DRAFT("pending_draft"),
    WARM_SESSION("warm_session"),
    IDLE("idle");

    private final String wireValue;

    LiveContactState(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }
}
