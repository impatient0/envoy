package com.impatient0.envoy.mission;

import java.util.Locale;

/**
 * Mission completion policies for multi-contact Hermes outreach (ADR 0004 §5).
 */
public enum MissionCompletionMode {
    COLLECT_ALL("collect_all"),
    REQUIRE_ALL_CONFIRMED("require_all_confirmed"),
    QUORUM_CONFIRMED("quorum_confirmed");

    private final String dbValue;

    MissionCompletionMode(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public static MissionCompletionMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return COLLECT_ALL;
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "collect_all" -> COLLECT_ALL;
            case "require_all_confirmed" -> REQUIRE_ALL_CONFIRMED;
            case "quorum_confirmed", "first_confirmed" -> QUORUM_CONFIRMED;
            default -> throw new IllegalArgumentException("Unsupported completion_mode: " + raw);
        };
    }

    public static boolean isFirstConfirmedAlias(String raw) {
        return raw != null && "first_confirmed".equalsIgnoreCase(raw.strip());
    }
}
