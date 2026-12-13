package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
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

class V12StyleLibraryMigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesV12StyleLibraryProfilesAndSupportsRepositoryCrud() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v12-style-library.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v12-migration-test");
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                Set<String> cols = new LinkedHashSet<>();
                try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(style_library_profiles)")) {
                    while (rs.next()) {
                        cols.add(rs.getString("name"));
                    }
                }
                assertThat(cols).containsExactlyInAnyOrder(
                        "slug",
                        "name",
                        "description",
                        "curated_json",
                        "metrics_json",
                        "pragmatics_json",
                        "source_meta_json",
                        "curated_model",
                        "created_at",
                        "updated_at");
            }

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            StyleLibraryRepository repo = stateConfig.styleLibraryRepository(jdbi);

            Instant t1 = Instant.parse("2026-12-13T10:00:00Z");
            StyleLibraryProfile casual = new StyleLibraryProfile(
                    "casual-warm",
                    "Casual Warm",
                    "Friendly everyday tone",
                    "{\"pragmatic_notes\":[\"short bubbles\"],\"excerpts\":[],\"top_emojis\":[\"😂\"],\"top_reactions\":[\"👍\"]}",
                    "{\"mean_bubbles\":1.8,\"median_bubble_chars\":22.0,\"lowercase_frac\":0.8,\"trailing_period_frac\":0.1,\"emoji_rate\":0.2,\"sticker_share\":0.0,\"reaction_rate\":0.1}",
                    null,
                    "{\"sample_size_turns\":40}",
                    "curator-model",
                    t1,
                    t1);
            StyleLibraryProfile alpha = new StyleLibraryProfile(
                    "alpha-concise",
                    "Alpha Concise",
                    "",
                    "{\"pragmatic_notes\":[],\"excerpts\":[]}",
                    null,
                    null,
                    null,
                    null,
                    t1,
                    t1);

            repo.insert(casual);
            repo.insert(alpha);

            assertThat(repo.existsBySlug("casual-warm")).isTrue();
            assertThat(repo.existsBySlug("missing")).isFalse();
            assertThat(repo.findAllSlugs()).containsExactly("alpha-concise", "casual-warm");
            assertThat(repo.findAll()).extracting(StyleLibraryProfile::slug)
                    .containsExactly("alpha-concise", "casual-warm");
            assertThat(repo.findBySlug("casual-warm")).contains(casual);

            Instant t2 = Instant.parse("2026-12-13T11:00:00Z");
            StyleLibraryProfile updatedCasual = new StyleLibraryProfile(
                    "casual-warm",
                    "Casual Warm v2",
                    "Updated description",
                    "{\"pragmatic_notes\":[\"updated\"],\"excerpts\":[]}",
                    null,
                    null,
                    null,
                    null,
                    t1,
                    t2);
            assertThat(repo.update(updatedCasual)).isEqualTo(1);
            StyleLibraryProfile reloaded = repo.findBySlug("casual-warm").orElseThrow();
            assertThat(reloaded.name()).isEqualTo("Casual Warm v2");
            assertThat(reloaded.createdAt()).isEqualTo(t1);
            assertThat(reloaded.updatedAt()).isEqualTo(t2);

            assertThat(repo.deleteBySlug("alpha-concise")).isEqualTo(1);
            assertThat(repo.findBySlug("alpha-concise")).isEmpty();
            assertThat(repo.findAllSlugs()).containsExactly("casual-warm");
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
