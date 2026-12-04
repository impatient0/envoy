package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class V3MigrationIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesLegacyV2RowsCoalescingNullAndBlankDodPreservesCascadeAndEnforcesNotNull() throws Exception {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("v2-to-v3.db");
        StateConfiguration stateConfig = new StateConfiguration();
        DataSource dataSource = stateConfig.dataSource(jdbcUrl, 2, "v3-migration-test");
        try {
            // 1. Migrate only to V2 to simulate an existing production DB before V3.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .target("2")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute("""
                        INSERT INTO missions (
                            mission_id, objective, definition_of_done, completion_mode, urgency,
                            notify_on_progress, status, created_at, updated_at
                        ) VALUES
                        ('m-null', 'Ask Alice', NULL, 'collect_all', 'normal', 0, 'active', '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z'),
                        ('m-blank', 'Ask Bob', '   ', 'collect_all', 'normal', 0, 'active', '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z'),
                        ('m-valid', 'Ask Carol', '  Carol replies yes/no  ', 'collect_all', 'normal', 0, 'active', '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z')
                        """);

                stmt.execute("""
                        INSERT INTO directives (
                            directive_id, mission_id, chat_id, instruction, definition_of_done,
                            status, wrap_up_only, created_at, updated_at
                        ) VALUES
                        ('d-null', 'm-null', 101, 'Ask Alice', NULL, 'active', 0, '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z'),
                        ('d-blank', 'm-blank', 102, 'Ask Bob', '', 'active', 0, '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z'),
                        ('d-valid', 'm-valid', 103, 'Ask Carol', '  Carol replies yes/no  ', 'active', 0, '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z'),
                        ('d-standalone', NULL, 104, 'Remind Dan', '  ', 'active', 0, '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z')
                        """);
            }

            // 2. Run V3 migration with PRAGMA foreign_keys = ON active on the pool.
            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            Jdbi jdbi = stateConfig.jdbi(dataSource);
            MissionRepository missionRepo = stateConfig.missionRepository(jdbi);
            DirectiveRepository directiveRepo = stateConfig.directiveRepository(jdbi);

            // 3. Verify zero rows were wiped by ON DELETE CASCADE and all values migrated accurately.
            assertThat(missionRepo.findAll()).hasSize(3);
            assertThat(missionRepo.findById("m-null").orElseThrow().definitionOfDone())
                    .isEqualTo("infer from objective");
            assertThat(missionRepo.findById("m-blank").orElseThrow().definitionOfDone())
                    .isEqualTo("infer from objective");
            assertThat(missionRepo.findById("m-valid").orElseThrow().definitionOfDone())
                    .isEqualTo("Carol replies yes/no");

            Directive dNull = directiveRepo.findById("d-null").orElseThrow();
            Directive dBlank = directiveRepo.findById("d-blank").orElseThrow();
            Directive dValid = directiveRepo.findById("d-valid").orElseThrow();
            Directive dStandalone = directiveRepo.findById("d-standalone").orElseThrow();

            assertThat(dNull.definitionOfDone()).isEqualTo("infer from objective");
            assertThat(dBlank.definitionOfDone()).isEqualTo("infer from objective");
            assertThat(dValid.definitionOfDone()).isEqualTo("Carol replies yes/no");
            assertThat(dStandalone.definitionOfDone()).isEqualTo("infer from objective");
            assertThat(List.of(dNull, dBlank, dValid, dStandalone)).allSatisfy(d -> assertThat(d.oneShot()).isFalse());

            // 4. Verify NOT NULL constraints on both tables and preserved indexes/FK cascade.
            try (Connection conn = dataSource.getConnection()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO missions (mission_id, objective, definition_of_done, created_at, updated_at) VALUES (?, ?, NULL, ?, ?)")) {
                    ps.setString(1, "m-fail");
                    ps.setString(2, "Objective");
                    ps.setString(3, "2026-11-01T10:00:00Z");
                    ps.setString(4, "2026-11-01T10:00:00Z");
                    assertThatThrownBy(ps::executeUpdate).hasMessageContaining("NOT NULL constraint failed");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO directives (directive_id, chat_id, instruction, definition_of_done, created_at, updated_at) VALUES (?, ?, ?, NULL, ?, ?)")) {
                    ps.setString(1, "d-fail");
                    ps.setLong(2, 105L);
                    ps.setString(3, "Instruction");
                    ps.setString(4, "2026-11-01T10:00:00Z");
                    ps.setString(5, "2026-11-01T10:00:00Z");
                    assertThatThrownBy(ps::executeUpdate).hasMessageContaining("NOT NULL constraint failed");
                }

                try (Statement stmt = conn.createStatement();
                        ResultSet rs = stmt.executeQuery(
                                "SELECT name FROM sqlite_master WHERE type = 'index' AND name IN ('idx_missions_status', 'idx_missions_status_deadline', 'idx_directives_chat_status', 'idx_directives_mission_id')")) {
                    int indexCount = 0;
                    while (rs.next()) {
                        indexCount++;
                    }
                    assertThat(indexCount).isEqualTo(4);
                }

                // Verify foreign key points to missions (not missions_new) and cascades on delete.
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("DELETE FROM missions WHERE mission_id = 'm-null'");
                }
                assertThat(directiveRepo.findById("d-null")).isEmpty();
                assertThat(directiveRepo.findById("d-standalone")).isPresent();
            }
        } finally {
            if (dataSource instanceof HikariDataSource hikari) {
                hikari.close();
            }
        }
    }
}
