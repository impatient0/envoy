package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.time.Duration;
import java.util.Locale;

/**
 * Supported upstream prompt-cache TTL tiers (ADR 0003 §2).
 */
public enum CacheTtl {
    FIVE_MINUTES("5m", Duration.ofMinutes(5)),
    ONE_HOUR("1h", Duration.ofHours(1));

    private final String yamlValue;
    private final Duration duration;

    CacheTtl(String yamlValue, Duration duration) {
        this.yamlValue = yamlValue;
        this.duration = duration;
    }

    @JsonValue
    public String yamlValue() {
        return yamlValue;
    }

    public Duration duration() {
        return duration;
    }

    @JsonCreator
    public static CacheTtl fromYaml(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("cache_ttl must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (CacheTtl ttl : values()) {
            if (ttl.yamlValue.equals(normalized)) {
                return ttl;
            }
        }
        throw new IllegalArgumentException("Invalid cache_ttl '" + raw + "' (expected '5m' or '1h')");
    }
}
