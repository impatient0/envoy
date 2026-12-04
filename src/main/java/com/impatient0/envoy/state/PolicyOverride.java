package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted sparse leaf-path override row in {@code policy_overrides} (Flyway V6; ADR 0007 §1).
 */
public record PolicyOverride(
        String scopeType,
        String scopeKey,
        String fieldPath,
        String valueJson,
        Instant updatedAt,
        String updatedBy) {

    @JdbiConstructor
    public PolicyOverride {}
}
