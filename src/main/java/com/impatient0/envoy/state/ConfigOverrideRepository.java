package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

/**
 * Jdbi 3 repository for allowlisted global overrides in {@code config_overrides} (ADR 0019 §1).
 * All reads and writes are gated through {@link ConfigOverrideKey}.
 */
@RegisterConstructorMapper(ConfigOverride.class)
public interface ConfigOverrideRepository {

    default Optional<ConfigOverride> findByKey(ConfigOverrideKey key) {
        Objects.requireNonNull(key, "key must not be null");
        return findByRawKey(key.dbKey());
    }

    default ConfigOverride upsert(
            ConfigOverrideKey key, String valueText, Instant updatedAt, String updatedBy) {
        Objects.requireNonNull(key, "key must not be null");
        ConfigOverride row = new ConfigOverride(key.dbKey(), valueText, updatedAt, updatedBy);
        upsertRow(row);
        return row;
    }

    default int deleteByKey(ConfigOverrideKey key) {
        Objects.requireNonNull(key, "key must not be null");
        return deleteByRawKey(key.dbKey());
    }

    @SqlQuery("""
            SELECT config_key, value_text, updated_at, updated_by
            FROM config_overrides
            WHERE config_key = :configKey
            """)
    Optional<ConfigOverride> findByRawKey(@Bind("configKey") String configKey);

    @SqlUpdate("""
            INSERT INTO config_overrides (config_key, value_text, updated_at, updated_by)
            VALUES (:configKey, :valueText, :updatedAt, :updatedBy)
            ON CONFLICT(config_key) DO UPDATE SET
                value_text = excluded.value_text,
                updated_at = excluded.updated_at,
                updated_by = excluded.updated_by
            """)
    void upsertRow(@BindMethods ConfigOverride row);

    @SqlUpdate("DELETE FROM config_overrides WHERE config_key = :configKey")
    int deleteByRawKey(@Bind("configKey") String configKey);
}
