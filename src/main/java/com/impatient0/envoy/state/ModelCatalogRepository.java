package com.impatient0.envoy.state;

import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlBatch;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

/**
 * Jdbi 3 repository for cached provider model catalogs in {@code llm_model_catalog_providers}
 * and {@code llm_model_catalog_entries} (Flyway V14; ADR 0019 §3).
 */
@RegisterConstructorMapper(ModelCatalogProviderRecord.class)
@RegisterConstructorMapper(ModelCatalogEntryRecord.class)
public interface ModelCatalogRepository {

    @SqlQuery("""
            SELECT provider_name, preset, status, model_count, fetched_at, error_message
            FROM llm_model_catalog_providers
            ORDER BY provider_name ASC
            """)
    List<ModelCatalogProviderRecord> findAllProviders();

    @SqlQuery("""
            SELECT provider_name, preset, status, model_count, fetched_at, error_message
            FROM llm_model_catalog_providers
            WHERE provider_name = :providerName
            """)
    Optional<ModelCatalogProviderRecord> findProvider(@Bind("providerName") String providerName);

    @SqlUpdate("""
            INSERT INTO llm_model_catalog_providers (
                provider_name, preset, status, model_count, fetched_at, error_message
            ) VALUES (
                :providerName, :preset, :status, :modelCount, :fetchedAt, :errorMessage
            )
            ON CONFLICT(provider_name) DO UPDATE SET
                preset = excluded.preset,
                status = excluded.status,
                model_count = excluded.model_count,
                fetched_at = excluded.fetched_at,
                error_message = excluded.error_message
            """)
    void upsertProvider(@BindMethods ModelCatalogProviderRecord provider);

    @SqlUpdate("DELETE FROM llm_model_catalog_providers WHERE provider_name = :providerName")
    int deleteProvider(@Bind("providerName") String providerName);

    @SqlQuery("""
            SELECT provider_name, model_id, display_name, context_length,
                   input_modalities_json, output_modalities_json,
                   prompt_price_per_million, completion_price_per_million, updated_at
            FROM llm_model_catalog_entries
            ORDER BY provider_name ASC, model_id ASC
            """)
    List<ModelCatalogEntryRecord> findAllEntries();

    @SqlQuery("""
            SELECT provider_name, model_id, display_name, context_length,
                   input_modalities_json, output_modalities_json,
                   prompt_price_per_million, completion_price_per_million, updated_at
            FROM llm_model_catalog_entries
            WHERE provider_name = :providerName
            ORDER BY model_id ASC
            """)
    List<ModelCatalogEntryRecord> findEntriesByProvider(@Bind("providerName") String providerName);

    @SqlBatch("""
            INSERT INTO llm_model_catalog_entries (
                provider_name, model_id, display_name, context_length,
                input_modalities_json, output_modalities_json,
                prompt_price_per_million, completion_price_per_million, updated_at
            ) VALUES (
                :providerName, :modelId, :displayName, :contextLength,
                :inputModalitiesJson, :outputModalitiesJson,
                :promptPricePerMillion, :completionPricePerMillion, :updatedAt
            )
            """)
    void insertEntries(@BindMethods List<ModelCatalogEntryRecord> entries);

    @SqlUpdate("DELETE FROM llm_model_catalog_entries WHERE provider_name = :providerName")
    int deleteEntriesByProvider(@Bind("providerName") String providerName);
}
