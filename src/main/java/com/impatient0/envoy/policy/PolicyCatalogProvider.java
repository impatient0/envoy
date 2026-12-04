package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/**
 * Provides lock-free access to the active immutable {@link PolicyCatalog} snapshot and supports
 * atomic hot-reload (ADR 0004 §1). Preserves a clean seam for composing the YAML baseline with a
 * future sparse SQLite dashboard overlay.
 */
public interface PolicyCatalogProvider {

    PolicyCatalog current();

    ReloadResult reload();

    static PolicyCatalogProvider staticCatalog(PolicyCatalog catalog) {
        return new StaticPolicyCatalogProvider(catalog);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ReloadResult(
            @JsonProperty("reloaded") boolean reloaded,
            @JsonProperty("changed") boolean changed,
            @JsonProperty("primary_profiles") int primaryProfiles,
            @JsonProperty("modifiers") int modifiers,
            @JsonProperty("chat_overrides") int chatOverrides,
            @JsonProperty("reloaded_at") Instant reloadedAt,
            @JsonProperty("error") String error) {

        public static ReloadResult success(boolean changed, PolicyCatalog catalog, Instant reloadedAt) {
            return new ReloadResult(
                    true,
                    changed,
                    catalog.primaryProfiles().size(),
                    catalog.modifiers().size(),
                    catalog.chatOverrides().size(),
                    reloadedAt,
                    null);
        }

        public static ReloadResult failure(PolicyCatalog retainedCatalog, Instant reloadedAt, String error) {
            return new ReloadResult(
                    false,
                    false,
                    retainedCatalog.primaryProfiles().size(),
                    retainedCatalog.modifiers().size(),
                    retainedCatalog.chatOverrides().size(),
                    reloadedAt,
                    (error == null || error.isBlank()) ? "Policy reload failed" : error);
        }
    }
}
