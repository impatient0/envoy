package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Dispatch source reported by {@code POST /admin/api/contacts/{chatId}/wake} (ADR 0009 §3).
 */
public enum ForceWakeSource {
    FLUSHED_BURST("flushed_burst"),
    PENDING_WAKE("pending_wake"),
    PROACTIVE_TURN("proactive_turn");

    private final String wireValue;

    ForceWakeSource(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }
}
