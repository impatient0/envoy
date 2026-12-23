package com.impatient0.envoy.mission;

import java.util.Locale;

/**
 * Execution mode for Owner Control Protocol v3.0 mission directives (ADR 0022 §1).
 */
public enum MissionExecutionMode {
    DEFAULT("default"),
    ALLOW_SHADOW_DRAFTS("allow_shadow_drafts"),
    TEMPORARY_AUTONOMY("temporary_autonomy");

    private final String wireValue;

    MissionExecutionMode(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static MissionExecutionMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "default" -> DEFAULT;
            case "allow_shadow_drafts" -> ALLOW_SHADOW_DRAFTS;
            case "temporary_autonomy" -> TEMPORARY_AUTONOMY;
            default -> throw new IllegalArgumentException(
                    "Unsupported execution_mode: " + raw
                            + "; expected default, allow_shadow_drafts, or temporary_autonomy");
        };
    }
}
