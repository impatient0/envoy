package com.impatient0.envoy.runner;

import java.util.Locale;
import java.util.Optional;

/**
 * Target subject for on-demand Tier 3 {@code recall_memory(question, subject?)} lookups (ADR 0022 §4).
 */
public enum MemoryRecallSubject {
    CONTACT("contact"),
    OWNER("owner"),
    SHARED("shared");

    private final String wireValue;

    MemoryRecallSubject(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static Optional<MemoryRecallSubject> fromWireValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (MemoryRecallSubject subject : values()) {
            if (subject.wireValue.equals(normalized)) {
                return Optional.of(subject);
            }
        }
        return Optional.empty();
    }
}
