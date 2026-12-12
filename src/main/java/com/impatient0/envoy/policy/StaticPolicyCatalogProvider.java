package com.impatient0.envoy.policy;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Immutable in-memory {@link PolicyCatalogProvider} used by static resource configs and unit tests.
 */
final class StaticPolicyCatalogProvider implements PolicyCatalogProvider {

    private final AtomicReference<PolicyCatalog> catalogRef;

    StaticPolicyCatalogProvider(PolicyCatalog catalog) {
        this.catalogRef = new AtomicReference<>(Objects.requireNonNull(catalog, "catalog must not be null"));
    }

    @Override
    public PolicyCatalog current() {
        return catalogRef.get();
    }

    @Override
    public ReloadResult reload() {
        return ReloadResult.success(false, catalogRef.get(), Instant.now());
    }
}
