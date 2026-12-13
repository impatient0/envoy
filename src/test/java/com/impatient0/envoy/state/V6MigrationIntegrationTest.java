package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class V6MigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV5ChatSettingsModeOverridesRebuildsTableAndBackfillsRawWakeAt() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v5-to-v6.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v6-migration-test");
        try {
            // 1. Migrate only to V5 to simulate an existing production DB before V6.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .target("5")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        INSERT INTO chat_settings (
                            chat_id, tags_json, mode_override, external_peer_id,
                            autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
                        ) VALUES
                        (101, '["friend"]', NULL, 'peer_101', 0, NULL, NULL, '2026-12-01T10:00:00Z', '2026-12-01T10:01:00Z'),
                        (102, '["friend","vip"]', 'observe_only', 'peer_102', 1, 'manual_hold', '2026-12-01T11:00:00Z', '2026-12-01T09:00:00Z', '2026-12-01T11:05:00Z'),
                        (103, '["client"]', 'ignore', NULL, 0, NULL, NULL, '2026-12-01T08:00:00Z', '2026-12-01T12:00:00Z'),
                        (104, '["friend"]', 'shadow_draft', 'peer_104', 0, NULL, NULL, '2026-12-01T07:00:00Z', '2026-12-01T12:30:00Z')
                        """);

                stmt.execute("""
                        INSERT INTO scheduled_wakes (
                            chat_id, reason, wake_at, status, urgency, payload_json, created_at, updated_at
                        ) VALUES
                        (101, 'incoming_burst', '2026-12-01T13:00:00Z', 'pending', 'normal', '{}', '2026-12-01T12:50:00Z', '2026-12-01T12:50:00Z'),
                        (102, 'mission_outreach', '2026-12-01T14:00:00Z', 'completed', 'urgent', '{}', '2026-12-01T12:55:00Z', '2026-12-01T14:00:00Z')
                        """);
            }

            // 2. Run V6 migration with PRAGMA foreign_keys = ON active on the pool.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                // Verify chat_settings rebuilt without mode_override.
                Set<String> chatCols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(chat_settings)")) {
                    while (rs.next()) {
                        chatCols.add(rs.getString("name"));
                    }
                }
                assertThat(chatCols).containsExactlyInAnyOrder(
                        "chat_id",
                        "tags_json",
                        "external_peer_id",
                        "autonomy_paused",
                        "autonomy_paused_reason",
                        "paused_at",
                        "created_at",
                        "updated_at");
                assertThat(chatCols).doesNotContain("mode_override");

                // Verify policy_overrides index exists.
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'idx_policy_overrides_scope'")) {
                    assertThat(rs.next()).isTrue();
                }

                // Verify scheduled_wakes.raw_wake_at added and backfilled from wake_at.
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT chat_id, wake_at, raw_wake_at FROM scheduled_wakes ORDER BY chat_id ASC")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong("chat_id")).isEqualTo(101L);
                    assertThat(rs.getString("raw_wake_at")).isEqualTo(rs.getString("wake_at"));
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong("chat_id")).isEqualTo(102L);
                    assertThat(rs.getString("raw_wake_at")).isEqualTo(rs.getString("wake_at"));
                    assertThat(rs.next()).isFalse();
                }
            }

            // 3. Verify Jdbi repositories and CompositePolicyCatalogProvider read migrated data cleanly.
            Jdbi jdbi = stateConfig.jdbi(dataSource);
            ChatSettingsRepository chatRepo = stateConfig.chatSettingsRepository(jdbi);
            PolicyOverrideRepository overrideRepo = stateConfig.policyOverrideRepository(jdbi);

            List<ChatSettings> rows = chatRepo.findAll();
            assertThat(rows).hasSize(4);
            ChatSettings chat102 = chatRepo.findByChatId(102L).orElseThrow();
            assertThat(chat102.tagsJson()).isEqualTo("[\"friend\",\"vip\"]");
            assertThat(chat102.externalPeerId()).isEqualTo("peer_102");
            assertThat(chat102.autonomyPaused()).isTrue();
            assertThat(chat102.autonomyPausedReason()).isEqualTo("manual_hold");

            List<PolicyOverride> migratedOverrides = overrideRepo.findAll();
            assertThat(migratedOverrides).hasSize(3);
            assertThat(migratedOverrides)
                    .allSatisfy(ov -> {
                        assertThat(ov.scopeType()).isEqualTo("chat");
                        assertThat(ov.fieldPath()).isEqualTo("mode");
                        assertThat(ov.updatedBy()).isEqualTo("migration");
                    });
            assertThat(overrideRepo.findOne("chat", "101", "mode")).isEmpty();
            assertThat(overrideRepo.findOne("chat", "102", "mode").orElseThrow().valueJson())
                    .isEqualTo("\"observe_only\"");
            assertThat(overrideRepo.findOne("chat", "103", "mode").orElseThrow().valueJson())
                    .isEqualTo("\"ignore\"");
            assertThat(overrideRepo.findOne("chat", "104", "mode").orElseThrow().valueJson())
                    .isEqualTo("\"shadow_draft\"");

            PolicyLoader loader = new PolicyLoader();
            PolicyCatalog baseline = loader.load(Path.of("config/policies.yaml"));
            JsonMapper jsonMapper = JsonMapper.builder().build();
            Clock clock = Clock.fixed(Instant.parse("2026-12-01T15:00:00Z"), ZoneOffset.UTC);
            CompositePolicyCatalogProvider provider = new CompositePolicyCatalogProvider(
                    PolicyCatalogProvider.staticCatalog(baseline),
                    overrideRepo,
                    stateConfig.styleLibraryRepository(jdbi),
                    loader,
                    jsonMapper,
                    clock);
            PolicyResolver resolver = new PolicyResolver(provider);
            PolicyOverrideService overrideService = new PolicyOverrideService(
                    provider, overrideRepo, loader, jdbi, jsonMapper, clock);
            ContactSettingsService settingsService = StateWebhookFixtures.contactSettingsService(
                    chatRepo, resolver, overrideService, jdbi, jsonMapper, clock);

            assertThat(settingsService.resolvePolicy(101L).mode()).isEqualTo(PolicyMode.AUTONOMOUS);
            assertThat(settingsService.resolvePolicy(102L).mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
            assertThat(settingsService.resolvePolicy(103L).mode()).isEqualTo(PolicyMode.IGNORE);
            assertThat(settingsService.resolvePolicy(104L).mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
            assertThat(settingsService.activeModeOverride(102L)).isEqualTo(PolicyMode.OBSERVE_ONLY);
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
