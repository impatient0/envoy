package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted reusable style profile row in {@code style_library_profiles} (ADR 0017 §1).
 */
public record StyleLibraryProfile(
        String slug,
        String name,
        String description,
        String curatedJson,
        String metricsJson,
        String pragmaticsJson,
        String sourceMetaJson,
        String curatedModel,
        Instant createdAt,
        Instant updatedAt) {

    @JdbiConstructor
    public StyleLibraryProfile {}
}
