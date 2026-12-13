package com.impatient0.envoy.state;

import java.util.Locale;

/**
 * Explicit allowlist of keys permitted in {@code config_overrides} (ADR 0019 §1).
 * Secrets, network topology, and {@code policies.yaml} leaf paths are strictly excluded.
 */
public enum ConfigOverrideKey {
    OWNER_PROFILE("owner_profile");

    private final String dbKey;

    ConfigOverrideKey(String dbKey) {
        this.dbKey = dbKey;
    }

    public String dbKey() {
        return dbKey;
    }

    public static ConfigOverrideKey fromDbKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("config_key must not be blank");
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        for (ConfigOverrideKey key : values()) {
            if (key.dbKey.equals(normalized)) {
                return key;
            }
        }
        throw new IllegalArgumentException("Unsupported config_key: " + raw);
    }
}
