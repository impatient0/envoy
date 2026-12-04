package com.impatient0.envoy.state;

import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

/**
 * Jdbi 3 repository for sparse leaf-path behavioral overrides in {@code policy_overrides} (ADR 0007 §1).
 */
@RegisterConstructorMapper(PolicyOverride.class)
public interface PolicyOverrideRepository {

    @SqlQuery("""
            SELECT scope_type, scope_key, field_path, value_json, updated_at, updated_by
            FROM policy_overrides
            ORDER BY CASE scope_type
                         WHEN 'defaults' THEN 0
                         WHEN 'primary_profile' THEN 1
                         WHEN 'modifier' THEN 2
                         WHEN 'chat' THEN 3
                         ELSE 4
                     END,
                     scope_key ASC,
                     field_path ASC
            """)
    List<PolicyOverride> findAll();

    @SqlQuery("""
            SELECT scope_type, scope_key, field_path, value_json, updated_at, updated_by
            FROM policy_overrides
            WHERE scope_type = :scopeType AND scope_key = :scopeKey
            ORDER BY field_path ASC
            """)
    List<PolicyOverride> findByScope(
            @Bind("scopeType") String scopeType, @Bind("scopeKey") String scopeKey);

    @SqlQuery("""
            SELECT scope_type, scope_key, field_path, value_json, updated_at, updated_by
            FROM policy_overrides
            WHERE scope_type = :scopeType
            ORDER BY scope_key ASC, field_path ASC
            """)
    List<PolicyOverride> findByScopeType(@Bind("scopeType") String scopeType);

    @SqlQuery("""
            SELECT scope_type, scope_key, field_path, value_json, updated_at, updated_by
            FROM policy_overrides
            WHERE scope_type = :scopeType AND scope_key = :scopeKey AND field_path = :fieldPath
            """)
    Optional<PolicyOverride> findOne(
            @Bind("scopeType") String scopeType,
            @Bind("scopeKey") String scopeKey,
            @Bind("fieldPath") String fieldPath);

    @SqlUpdate("""
            INSERT INTO policy_overrides (
                scope_type, scope_key, field_path, value_json, updated_at, updated_by
            ) VALUES (
                :scopeType, :scopeKey, :fieldPath, :valueJson, :updatedAt, :updatedBy
            )
            ON CONFLICT(scope_type, scope_key, field_path) DO UPDATE SET
                value_json = excluded.value_json,
                updated_at = excluded.updated_at,
                updated_by = excluded.updated_by
            """)
    void upsert(@BindMethods PolicyOverride override);

    @SqlUpdate("""
            DELETE FROM policy_overrides
            WHERE scope_type = :scopeType AND scope_key = :scopeKey AND field_path = :fieldPath
            """)
    int deleteField(
            @Bind("scopeType") String scopeType,
            @Bind("scopeKey") String scopeKey,
            @Bind("fieldPath") String fieldPath);

    @SqlUpdate("""
            DELETE FROM policy_overrides
            WHERE scope_type = :scopeType AND scope_key = :scopeKey
            """)
    int deleteScope(@Bind("scopeType") String scopeType, @Bind("scopeKey") String scopeKey);

    @SqlQuery("SELECT COUNT(*) FROM policy_overrides")
    long countAll();
}
