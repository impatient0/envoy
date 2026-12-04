package com.impatient0.envoy.policy;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Immutable in-memory {@link PolicyCatalogProvider} used by static resource configs and unit tests.
 */
final class StaticPolicyCatalogProvider implements PolicyCatalogProvider {

    private final AtomicReference<PolicyCatalog> catalogRef;
    private final Clock clock;

    StaticPolicyCatalogProvider(PolicyCatalog catalog) {
        this(catalog, Clock.systemUTC());
    }

    StaticPolicyCatalogProvider(PolicyCatalog catalog, Clock clock) {
        this.catalogRef = new AtomicReference<>(Objects.requireNonNull(catalog, "catalog must not be null"));
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public PolicyCatalog current() {
        return catalogRef.get();
    }

    @Override
    public ReloadResult reload() {
        return ReloadResult.success(false, catalogRef.get(), clock.instant());
    }
}
