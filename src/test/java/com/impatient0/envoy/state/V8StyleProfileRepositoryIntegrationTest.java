package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class V8StyleProfileRepositoryIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV8ChatStyleProfilesAndPreservesPriorReadyProfileOnFailure() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v8-style.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v8-migration-test");
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> cols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(chat_style_profiles)")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                assertThat(cols).containsExactlyInAnyOrder(
                        "chat_id",
                        "curated_json",
                        "metrics_json",
                        "status",
                        "source_sample_turns",
                        "source_latest_msg_id",
                        "curated_model",
                        "curated_at",
                        "pinned",
                        "updated_at");
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            ChatStyleProfileRepository repo = stateConfig.chatStyleProfileRepository(jdbi);

            Instant t1 = Instant.parse("2026-12-08T10:00:00Z");
            repo.markRefreshing(101L, t1);
            ChatStyleProfile initialRefreshing = repo.findByChatId(101L).orElseThrow();
            assertThat(initialRefreshing.status()).isEqualTo("refreshing");
            assertThat(initialRefreshing.curatedJson()).isNull();

            Instant t2 = Instant.parse("2026-12-08T10:00:10Z");
            repo.saveReady(
                    101L,
                    "{\"pragmatic_notes\":[\"short\"],\"excerpts\":[]}",
                    "{\"mean_bubbles\":2.0}",
                    42,
                    900L,
                    "anthropic/claude-sonnet-5.5",
                    t2,
                    t2);
            ChatStyleProfile ready = repo.findByChatId(101L).orElseThrow();
            assertThat(ready.status()).isEqualTo("ready");
            assertThat(ready.sourceSampleTurns()).isEqualTo(42);
            assertThat(ready.sourceLatestMsgId()).isEqualTo(900L);
            assertThat(ready.curatedModel()).isEqualTo("anthropic/claude-sonnet-5.5");
            assertThat(ready.curatedAt()).isEqualTo(t2);
            assertThat(ready.pinned()).isFalse();

            // Pin via upsert and ensure subsequent markRefreshing + markFailed preserve curated_json and pinned.
            repo.upsert(new ChatStyleProfile(
                    101L,
                    ready.curatedJson(),
                    ready.metricsJson(),
                    "ready",
                    42,
                    900L,
                    ready.curatedModel(),
                    t2,
                    true,
                    t2));

            Instant t3 = Instant.parse("2026-12-22T10:00:00Z");
            repo.markRefreshing(101L, t3);
            ChatStyleProfile refreshingExisting = repo.findByChatId(101L).orElseThrow();
            assertThat(refreshingExisting.status()).isEqualTo("refreshing");
            assertThat(refreshingExisting.curatedJson()).isEqualTo(ready.curatedJson());
            assertThat(refreshingExisting.pinned()).isTrue();

            Instant t4 = Instant.parse("2026-12-22T10:00:20Z");
            repo.markFailed(101L, t4);
            ChatStyleProfile failedPreservingReady = repo.findByChatId(101L).orElseThrow();
            assertThat(failedPreservingReady.status()).isEqualTo("failed");
            assertThat(failedPreservingReady.curatedJson()).isEqualTo(ready.curatedJson());
            assertThat(failedPreservingReady.metricsJson()).isEqualTo(ready.metricsJson());
            assertThat(failedPreservingReady.sourceSampleTurns()).isEqualTo(42);
            assertThat(failedPreservingReady.sourceLatestMsgId()).isEqualTo(900L);
            assertThat(failedPreservingReady.curatedAt()).isEqualTo(t2);
            assertThat(failedPreservingReady.pinned()).isTrue();
            assertThat(failedPreservingReady.updatedAt()).isEqualTo(t4);

            // Cold-start chat failure inserts failed row cleanly without curated_json.
            repo.markFailed(202L, t4);
            ChatStyleProfile coldFailed = repo.findByChatId(202L).orElseThrow();
            assertThat(coldFailed.status()).isEqualTo("failed");
            assertThat(coldFailed.curatedJson()).isNull();
        } finally {
            if (dataSource instanceof com.zaxxer.hikari.HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
