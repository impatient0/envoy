package com.impatient0.envoy.scheduler;

import java.util.Locale;

/**
 * Three-level urgency classification for macro-scheduled wakes (ADR 0004 §3).
 */
public enum WakeUrgency {
    NORMAL("normal", 0),
    URGENT("urgent", 1),
    EMERGENCY("emergency", 2);

    private final String dbValue;
    private final int rank;

    WakeUrgency(String dbValue, int rank) {
        this.dbValue = dbValue;
        this.rank = rank;
    }

    public String dbValue() {
        return dbValue;
    }

    public int rank() {
        return rank;
    }

    public static WakeUrgency max(WakeUrgency a, WakeUrgency b) {
        if (a == null) {
            return b == null ? NORMAL : b;
        }
        if (b == null) {
            return a;
        }
        return a.rank >= b.rank ? a : b;
    }

    public static WakeUrgency fromDbValue(String value) {
        if (value == null || value.isBlank()) {
            return NORMAL;
        }
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "urgent", "high" -> URGENT;
            case "emergency" -> EMERGENCY;
            default -> NORMAL;
        };
    }
}
