package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;

/**
 * Classification of why a pending wake's effective {@code wake_at} was delayed past
 * {@code raw_wake_at} (ADR 0011 §3, §5).
 */
public enum WakeClampReason {
    QUIET_HOURS(MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS),
    TAKEOVER_BLACKOUT(MacroAvailabilityPlanner.CLAMP_REASON_TAKEOVER_BLACKOUT),
    BOTH(MacroAvailabilityPlanner.CLAMP_REASON_BOTH);

    private final String wireValue;

    WakeClampReason(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    public static WakeClampReason fromWireValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return switch (value.strip()) {
            case MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS -> QUIET_HOURS;
            case MacroAvailabilityPlanner.CLAMP_REASON_TAKEOVER_BLACKOUT -> TAKEOVER_BLACKOUT;
            case MacroAvailabilityPlanner.CLAMP_REASON_BOTH -> BOTH;
            default -> throw new IllegalArgumentException("Unknown clamp reason: " + value);
        };
    }
}
