package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.testsupport.StateWebhookFixtures;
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

class V9StickerPragmaticsRepositoryIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV9TablesEnforcesChecksAndPersistsVisualCacheAndPragmaticsProfiles() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v9-pragmatics.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v9-migration-test");
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> visualCols = readColumnNames(stmt, "sticker_visual_cache");
                assertThat(visualCols).containsExactlyInAnyOrder(
                        "sticker_id",
                        "sticker_set_name",
                        "sticker_emoji",
                        "animated",
                        "visual_summary",
                        "vision_model",
                        "created_at",
                        "updated_at");

                Set<String> pragmaticsCols = readColumnNames(stmt, "chat_pragmatics_profiles");
                assertThat(pragmaticsCols).containsExactlyInAnyOrder(
                        "chat_id",
                        "stickers_json",
                        "emojis_json",
                        "reactions_json",
                        "status",
                        "source_sample_msgs",
                        "source_latest_msg_id",
                        "curated_model",
                        "curated_at",
                        "pinned",
                        "updated_at");

                Set<String> indexes = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA index_list(chat_pragmatics_profiles)")) {
                    while (rs.next()) {
                        indexes.add(rs.getString("name"));
                    }
                }
                assertThat(indexes).contains("idx_chat_pragmatics_profiles_status");

                assertThatThrownBy(() -> stmt.executeUpdate(
                                "INSERT INTO chat_pragmatics_profiles (chat_id, status, updated_at) VALUES (1, 'invalid', '2026-12-09T00:00:00Z')"))
                        .isInstanceOf(Exception.class);
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            StickerVisualCacheRepository visualRepo = stateConfig.stickerVisualCacheRepository(jdbi);
            ChatPragmaticsProfileRepository pragmaticsRepo = stateConfig.chatPragmaticsProfileRepository(jdbi);

            Instant t1 = Instant.parse("2026-12-09T10:00:00Z");
            visualRepo.upsert(new StickerVisualEntry(
                    "stk_1",
                    "cat_pack",
                    "💀",
                    false,
                    "Cartoon cat staring blankly with skull eyes",
                    "google/gemini-3-flash-preview",
                    t1,
                    t1));
            StickerVisualEntry first = visualRepo.findByStickerId("stk_1").orElseThrow();
            assertThat(first.visualSummary()).isEqualTo("Cartoon cat staring blankly with skull eyes");
            assertThat(first.animated()).isFalse();
            assertThat(first.createdAt()).isEqualTo(t1);

            Instant t2 = Instant.parse("2026-12-09T11:00:00Z");
            visualRepo.upsert(new StickerVisualEntry(
                    "stk_1",
                    "cat_pack_v2",
                    "💀",
                    true,
                    "Updated animated cat skull glare",
                    "google/gemini-3-flash-preview",
                    t2,
                    t2));
            StickerVisualEntry updatedVisual = visualRepo.findByStickerId("stk_1").orElseThrow();
            // Upsert preserves original created_at while updating summary and updated_at.
            assertThat(updatedVisual.createdAt()).isEqualTo(t1);
            assertThat(updatedVisual.updatedAt()).isEqualTo(t2);
            assertThat(updatedVisual.animated()).isTrue();
            assertThat(updatedVisual.visualSummary()).isEqualTo("Updated animated cat skull glare");

            visualRepo.upsert(new StickerVisualEntry(
                    "stk_2",
                    "meme_pack",
                    "🔥",
                    false,
                    "Thumbs up frog in sunglasses",
                    "google/gemini-3-flash-preview",
                    t2,
                    t2));
            assertThat(visualRepo.findByStickerIds(List.of())).isEmpty();
            assertThat(visualRepo.findByStickerIds(List.of("stk_1", "stk_2", "stk_1", "missing")))
                    .extracting(StickerVisualEntry::stickerId)
                    .containsExactlyInAnyOrder("stk_1", "stk_2");
            assertThat(visualRepo.deleteByStickerId("stk_2")).isEqualTo(1);
            assertThat(visualRepo.findByStickerId("stk_2")).isEmpty();

            // Chat pragmatics profile lifecycle + fail-open preservation.
            pragmaticsRepo.markRefreshing(501L, t1);
            ChatPragmaticsProfile initialRefreshing = pragmaticsRepo.findByChatId(501L).orElseThrow();
            assertThat(initialRefreshing.status()).isEqualTo("refreshing");
            assertThat(initialRefreshing.stickersJson()).isNull();

            pragmaticsRepo.saveReady(
                    501L,
                    "[{\"sticker_id\":\"stk_1\",\"when_to_use\":\"prod broke\",\"tone\":\"deadpan\",\"disabled\":false}]",
                    "[{\"emoji\":\"✨\",\"owner_send_count\":9,\"meaning_and_register\":\"ironic hype\"}]", null,
                    18,
                    862710L,
                    "curator-model",
                    t2,
                    t2);
            ChatPragmaticsProfile ready = pragmaticsRepo.findByChatId(501L).orElseThrow();
            assertThat(ready.status()).isEqualTo("ready");
            assertThat(ready.sourceSampleMsgs()).isEqualTo(18);
            assertThat(ready.sourceLatestMsgId()).isEqualTo(862710L);
            assertThat(ready.pinned()).isFalse();

            // Pin via upsert, markRefreshing, then markFailed — must preserve prior ready JSON and pinned.
            pragmaticsRepo.upsert(StateWebhookFixtures.chatPragmaticsProfile(
                    501L,
                    ready.stickersJson(),
                    ready.emojisJson(),
                    "ready",
                    18,
                    862710L,
                    ready.curatedModel(),
                    t2,
                    true,
                    t2));
            Instant t3 = Instant.parse("2026-12-23T10:00:00Z");
            pragmaticsRepo.markRefreshing(501L, t3);
            assertThat(pragmaticsRepo.restoreReadyIfCurated(501L, t3)).isEqualTo(1);
            assertThat(pragmaticsRepo.findByChatId(501L).orElseThrow().status()).isEqualTo("ready");

            pragmaticsRepo.markRefreshing(501L, t3);
            Instant t4 = Instant.parse("2026-12-23T10:01:00Z");
            pragmaticsRepo.markFailed(501L, t4);
            ChatPragmaticsProfile failedPreservingReady = pragmaticsRepo.findByChatId(501L).orElseThrow();
            assertThat(failedPreservingReady.status()).isEqualTo("failed");
            assertThat(failedPreservingReady.stickersJson()).isEqualTo(ready.stickersJson());
            assertThat(failedPreservingReady.emojisJson()).isEqualTo(ready.emojisJson());
            assertThat(failedPreservingReady.sourceSampleMsgs()).isEqualTo(18);
            assertThat(failedPreservingReady.sourceLatestMsgId()).isEqualTo(862710L);
            assertThat(failedPreservingReady.curatedAt()).isEqualTo(t2);
            assertThat(failedPreservingReady.pinned()).isTrue();
            assertThat(failedPreservingReady.updatedAt()).isEqualTo(t4);

            // Cold-start failure inserts failed row cleanly without JSON.
            pragmaticsRepo.markFailed(502L, t4);
            ChatPragmaticsProfile coldFailed = pragmaticsRepo.findByChatId(502L).orElseThrow();
            assertThat(coldFailed.status()).isEqualTo("failed");
            assertThat(coldFailed.stickersJson()).isNull();
            assertThat(coldFailed.emojisJson()).isNull();

            assertThat(pragmaticsRepo.findAll()).extracting(ChatPragmaticsProfile::chatId)
                    .containsExactly(501L, 502L);
            assertThat(pragmaticsRepo.deleteByChatId(502L)).isEqualTo(1);
            assertThat(pragmaticsRepo.findByChatId(502L)).isEmpty();
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }

    private static Set<String> readColumnNames(Statement stmt, String tableName) throws Exception {
        Set<String> cols = new LinkedHashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }
}
