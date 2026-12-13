package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted provider fetch metadata row in {@code llm_model_catalog_providers} (Flyway V14; ADR 0019 §3).
 */
public record ModelCatalogProviderRecord(
        String providerName,
        String preset,
        String status,
        int modelCount,
        Instant fetchedAt,
        String errorMessage) {

    @JdbiConstructor
    public ModelCatalogProviderRecord {}
}
