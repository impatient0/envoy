package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Policy-gated pre-LLM read-receipt mode controlling when Envoy sends {@code mark_as_read}
 * with a viewport headroom hold before invoking the main persona LLM (ADR 0005 §3).
 */
public enum EarlyReadMode {
    NEVER("never"),
    IN_CHAT_ONLY("in_chat_only"),
    ALWAYS_AFTER_MEDIA_GATE("always_after_media_gate");

    private final String yamlValue;

    EarlyReadMode(String yamlValue) {
        this.yamlValue = yamlValue;
    }

    @JsonValue
    public String yamlValue() {
        return yamlValue;
    }

    @JsonCreator
    public static EarlyReadMode fromYaml(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("early_read_before_llm must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EarlyReadMode mode : values()) {
            if (mode.yamlValue.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown early_read_before_llm mode: '" + raw + "'");
    }
}
