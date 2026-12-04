package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Turn execution mode for a resolved contact policy (ADR 0004 §1).
 */
public enum PolicyMode {
    AUTONOMOUS("autonomous"),
    SHADOW_DRAFT("shadow_draft"),
    OBSERVE_ONLY("observe_only"),
    IGNORE("ignore");

    private final String yamlValue;

    PolicyMode(String yamlValue) {
        this.yamlValue = yamlValue;
    }

    @JsonValue
    public String yamlValue() {
        return yamlValue;
    }

    @JsonCreator
    public static PolicyMode fromYaml(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Policy mode must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (PolicyMode mode : values()) {
            if (mode.yamlValue.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown policy mode: '" + raw + "'");
    }
}
