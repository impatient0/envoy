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

class V11TurnTelemetryActionsMigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV10RowsLosslesslyWithNullExecutedActionsJsonAndPersistsBatchTelemetry() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v10-to-v11.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v11-migration-test");
        try {
            // 1. Migrate only to V10 and seed a legacy pre-V11 telemetry row.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .target("10")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        INSERT INTO turn_telemetry (
                            chat_id, session_key, policy_profile, model, cache_ttl, terminal_action,
                            input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens,
                            cost_rub, latency_ms, created_at, cost_usd, reasoning_tokens, tool_rounds
                        ) VALUES (
                            501, 'tg-chat-501', 'friend', 'kimi-k3', '5m', 'send_message',
                            100, 20, 0, 80,
                            0.12, 340, '2026-12-01T10:00:00Z', 0.0015, 10, 1
                        )
                        """);
            }

            // 2. Apply V11 migration.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> cols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(turn_telemetry)")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                assertThat(cols).contains("executed_actions_json");
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            TurnTelemetryRepository repo = stateConfig.turnTelemetryRepository(jdbi);

            TurnTelemetry legacy = repo.findRecentByChatId(501L, 5).getFirst();
            assertThat(legacy.terminalAction()).isEqualTo("send_message");
            assertThat(legacy.executedActionsJson()).isNull();

            Instant t2 = Instant.parse("2026-12-11T10:00:00Z");
            long batchId = repo.insert(new TurnTelemetry(
                    null, 502L, "tg-chat-502", "friend", "kimi-k3", "5m", "write_batch",
                    200, 35, 0, 120, 0.20, 410L, t2,
                    0.0025, 12, 1, 0.78, 22.5, "normal", 0.65, Boolean.FALSE,
                    "[\"send_reaction\",\"send_message\",\"send_sticker\"]"));

            TurnTelemetry loadedBatch = repo.findById(batchId).orElseThrow();
            assertThat(loadedBatch.terminalAction()).isEqualTo("write_batch");
            assertThat(loadedBatch.executedActionsJson())
                    .isEqualTo("[\"send_reaction\",\"send_message\",\"send_sticker\"]");

            List<TurnTelemetry> recent502 = repo.findRecentByChatId(502L, 5);
            assertThat(recent502).hasSize(1);
            assertThat(recent502.getFirst().executedActionsJson())
                    .isEqualTo("[\"send_reaction\",\"send_message\",\"send_sticker\"]");
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
