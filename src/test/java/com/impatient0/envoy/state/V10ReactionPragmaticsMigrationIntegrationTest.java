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

class V10ReactionPragmaticsMigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV9RowsLosslesslyWithNullReactionsJsonAndPersistsReactionsCrud() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v9-to-v10.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v10-migration-test");
        try {
            // 1. Migrate only to V9 and seed an existing pre-V10 row.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .target("9")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        INSERT INTO chat_pragmatics_profiles (
                            chat_id, stickers_json, emojis_json, status,
                            source_sample_msgs, source_latest_msg_id,
                            curated_model, curated_at, pinned, updated_at
                        ) VALUES (
                            601,
                            '[{"sticker_id":"stk_1","when_to_use":"hype","tone":"fun","disabled":false}]',
                            '[{"emoji":"✨","owner_send_count":4,"meaning_and_register":"ironic"}]',
                            'ready',
                            12,
                            7001,
                            'curator-v9',
                            '2026-12-01T10:00:00Z',
                            1,
                            '2026-12-01T10:00:00Z'
                        )
                        """);
            }

            // 2. Apply V10 migration.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> cols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(chat_pragmatics_profiles)")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                assertThat(cols).contains("reactions_json");
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            ChatPragmaticsProfileRepository repo = stateConfig.chatPragmaticsProfileRepository(jdbi);

            // Existing V9 row preserved losslessly with reactions_json = null.
            ChatPragmaticsProfile upgradedV9 = repo.findByChatId(601L).orElseThrow();
            assertThat(upgradedV9.reactionsJson()).isNull();
            assertThat(upgradedV9.stickersJson()).contains("stk_1");
            assertThat(upgradedV9.emojisJson()).contains("✨");
            assertThat(upgradedV9.status()).isEqualTo("ready");
            assertThat(upgradedV9.pinned()).isTrue();
            assertThat(upgradedV9.sourceSampleMsgs()).isEqualTo(12);

            // Reaction-only row: saveReady, markRefreshing, restoreReadyIfCurated, markFailed.
            Instant t1 = Instant.parse("2026-12-10T10:00:00Z");
            Instant t2 = Instant.parse("2026-12-10T11:00:00Z");
            String reactionsJson = "[{\"emoji\":\"🔥\",\"owner_reaction_count\":6,\"when_to_use\":\"big win\"}]";
            repo.saveReady(602L, null, null, reactionsJson, 14, 7100L, "curator-v10", t1, t1);
            ChatPragmaticsProfile reactionOnly = repo.findByChatId(602L).orElseThrow();
            assertThat(reactionOnly.stickersJson()).isNull();
            assertThat(reactionOnly.emojisJson()).isNull();
            assertThat(reactionOnly.reactionsJson()).isEqualTo(reactionsJson);
            assertThat(reactionOnly.sourceSampleMsgs()).isEqualTo(14);

            repo.markRefreshing(602L, t2);
            assertThat(repo.findByChatId(602L).orElseThrow().status()).isEqualTo("refreshing");
            assertThat(repo.restoreReadyIfCurated(602L, t2)).isEqualTo(1);
            ChatPragmaticsProfile restored = repo.findByChatId(602L).orElseThrow();
            assertThat(restored.status()).isEqualTo("ready");
            assertThat(restored.reactionsJson()).isEqualTo(reactionsJson);

            repo.markFailed(602L, t2);
            ChatPragmaticsProfile failed = repo.findByChatId(602L).orElseThrow();
            assertThat(failed.status()).isEqualTo("failed");
            assertThat(failed.reactionsJson()).isEqualTo(reactionsJson);

            List<ChatPragmaticsProfile> all = repo.findAll();
            assertThat(all).extracting(ChatPragmaticsProfile::chatId).containsExactly(601L, 602L);
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
