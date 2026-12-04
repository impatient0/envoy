package com.impatient0.envoy.policy;

import java.util.Set;

/**
 * Callback notified after the live {@link PolicyCatalog} snapshot refreshes from a SQLite override
 * commit or a YAML baseline reload (ADR 0007 §2–§3).
 */
@FunctionalInterface
public interface PolicyChangeListener {

    void onPolicyChanged(PolicyChangeEvent event);

    record PolicyChangeEvent(
            Kind kind,
            PolicyOverrideSchema.ScopeType scopeType,
            String scopeKey,
            Long chatId,
            Set<String> changedFieldPaths,
            PolicyCatalog catalog) {

        public enum Kind {
            OVERRIDE_UPDATED,
            SCOPE_RESET,
            FIELD_RESET,
            CATALOG_RELOADED
        }
    }
}
