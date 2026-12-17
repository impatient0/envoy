package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Reasoning effort cap passed to thinking-capable LLM providers and routers (ADR 0003 §2).
 */
public enum ReasoningEffort {
    NONE("none"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max");

    private final String yamlValue;

    ReasoningEffort(String yamlValue) {
        this.yamlValue = yamlValue;
    }

    @JsonValue
    public String yamlValue() {
        return yamlValue;
    }

    @JsonCreator
    public static ReasoningEffort fromYaml(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Reasoning effort must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ReasoningEffort effort : values()) {
            if (effort.yamlValue.equals(normalized)) {
                return effort;
            }
        }
        throw new IllegalArgumentException("Unknown reasoning_effort: '" + raw + "'");
    }
}
