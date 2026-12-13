package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted normalized model catalog entry in {@code llm_model_catalog_entries} (Flyway V14; ADR 0019 §3).
 */
public record ModelCatalogEntryRecord(
        String providerName,
        String modelId,
        String displayName,
        Integer contextLength,
        String inputModalitiesJson,
        String outputModalitiesJson,
        Double promptPricePerMillion,
        Double completionPricePerMillion,
        Instant updatedAt) {

    @JdbiConstructor
    public ModelCatalogEntryRecord {}
}
