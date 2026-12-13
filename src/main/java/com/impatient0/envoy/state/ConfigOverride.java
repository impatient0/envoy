package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.Objects;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted allowlisted global configuration override row in {@code config_overrides}
 * (Flyway V13; ADR 0019 §1).
 */
public record ConfigOverride(
        String configKey,
        String valueText,
        Instant updatedAt,
        String updatedBy) {

    @JdbiConstructor
    public ConfigOverride {
        configKey = ConfigOverrideKey.fromDbKey(configKey).dbKey();
        valueText = valueText == null ? "" : valueText;
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        updatedBy = (updatedBy == null || updatedBy.isBlank()) ? "admin" : updatedBy.strip();
    }
}
