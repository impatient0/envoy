package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Decision emitted by the metadata-only media policy gate prior to downloading bytes (ADR 0004 §2).
 */
public enum MediaAction {
    PROCESS("process"),
    ESCALATE("escalate"),
    DECLINE_NATURALLY("decline_naturally"),
    IGNORE("ignore");

    private final String yamlValue;

    MediaAction(String yamlValue) {
        this.yamlValue = yamlValue;
    }

    @JsonValue
    public String yamlValue() {
        return yamlValue;
    }

    @JsonCreator
    public static MediaAction fromYaml(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Media action must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (MediaAction action : values()) {
            if (action.yamlValue.equals(normalized)) {
                return action;
            }
        }
        throw new IllegalArgumentException("Unknown media action: '" + raw + "'");
    }
}
