package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class V14ModelCatalogMigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV14ModelCatalogTablesWithoutCheckConstraintsAndSupportsRepositoryCrud()
            throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v14-model-catalog.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v14-migration-test");
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                assertThat(tableColumns(stmt, "llm_model_catalog_providers")).containsExactlyInAnyOrder(
                        "provider_name",
                        "preset",
                        "status",
                        "model_count",
                        "fetched_at",
                        "error_message");

                assertThat(tableColumns(stmt, "llm_model_catalog_entries")).containsExactlyInAnyOrder(
                        "provider_name",
                        "model_id",
                        "display_name",
                        "context_length",
                        "input_modalities_json",
                        "output_modalities_json",
                        "prompt_price_per_million",
                        "completion_price_per_million",
                        "updated_at");

                Set<String> indexes = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA index_list(llm_model_catalog_entries)")) {
                    while (rs.next()) {
                        indexes.add(rs.getString("name"));
                    }
                }
                assertThat(indexes).contains("idx_llm_model_catalog_provider");
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            ModelCatalogRepository repo = jdbi.onDemand(ModelCatalogRepository.class);

            Instant t1 = Instant.parse("2026-12-14T01:00:00Z");
            // Arbitrary provider_name and preset values must succeed (no CHECK constraints; ADR 0019 §3).
            ModelCatalogProviderRecord customProvider = new ModelCatalogProviderRecord(
                    "custom-vllm-cluster", "custom-openai-preset", "ok", 2, t1, null);
            repo.upsertProvider(customProvider);
            assertThat(repo.findProvider("custom-vllm-cluster")).contains(customProvider);

            ModelCatalogEntryRecord entry1 = new ModelCatalogEntryRecord(
                    "custom-vllm-cluster",
                    "qwen/qwen3-32b",
                    "Qwen 3 32B",
                    131072,
                    "[\"text\"]",
                    "[\"text\"]",
                    0.05,
                    0.20,
                    t1);
            ModelCatalogEntryRecord entry2 = new ModelCatalogEntryRecord(
                    "custom-vllm-cluster",
                    "llama/llama-4-scout",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    t1);

            repo.insertEntries(List.of(entry1, entry2));

            assertThat(repo.findEntriesByProvider("custom-vllm-cluster"))
                    .containsExactly(entry2, entry1);
            assertThat(repo.findAllEntries()).containsExactly(entry2, entry1);

            ModelCatalogProviderRecord errorUpdate = new ModelCatalogProviderRecord(
                    "custom-vllm-cluster", "custom-openai-preset", "error", 2, t1, "HTTP 503");
            repo.upsertProvider(errorUpdate);
            assertThat(repo.findAllProviders()).containsExactly(errorUpdate);

            assertThat(repo.deleteEntriesByProvider("custom-vllm-cluster")).isEqualTo(2);
            assertThat(repo.deleteProvider("custom-vllm-cluster")).isEqualTo(1);
            assertThat(repo.findAllProviders()).isEmpty();
            assertThat(repo.findAllEntries()).isEmpty();
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }

    private static Set<String> tableColumns(Statement stmt, String tableName) throws Exception {
        Set<String> cols = new LinkedHashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }
}
