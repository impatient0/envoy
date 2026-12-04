package com.impatient0.envoy.simulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PacingSimulatorCliTest {

    private static final Path DEFAULT_POLICIES = Path.of("config/policies.yaml");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void helpDocumentsEnvoyDbAndTagBehavior() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = PacingSimulatorCli.run(
                new String[] {"--help"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(code).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("--envoy-db <path>")
                .contains("With --envoy-db, filter to contacts with tag; without --envoy-db, apply as simulation profile tag");
    }

    @Test
    void supportsEnvoyDbOverlayAndTagFilteringAndRejectsInvalidEnvoyDbArgs() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        createPureV12MessagesDb(dbPath);
        createEnvoyDb(envoyDbPath);

        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 101L, "Alice");
            insertContact(conn, 102L, "Bob");
            insertContact(conn, 103L, "Charlie");
            insertMessage(conn, 101L, 1L, 0, "peer", "hey", t0);
            insertMessage(conn, 102L, 1L, 0, "peer", "status?", t0 + 30);
            insertMessage(conn, 103L, 1L, 0, "peer", "ignored msg", t0 + 60);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(conn, 101L, "[\"friend\"]", null);
            insertChatSettings(conn, 102L, "[\"client\"]", null);
            insertChatSettings(conn, 103L, "[\"friend\"]", "shadow_draft");
        }

        // 1. --envoy-db without --tag simulates autonomous chats (101, 102) and skips shadow_draft override (103)
        ByteArrayOutputStream allOut = new ByteArrayOutputStream();
        ByteArrayOutputStream allErr = new ByteArrayOutputStream();
        int allCode = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--policies", DEFAULT_POLICIES.toString(),
                    "--format", "json"
                },
                new PrintStream(allOut, true, StandardCharsets.UTF_8),
                new PrintStream(allErr, true, StandardCharsets.UTF_8));
        assertThat(allCode).isZero();
        JsonNode allJson = JSON_MAPPER.readTree(allOut.toString(StandardCharsets.UTF_8));
        assertThat(allJson.path("contacts_loaded").asInt()).isEqualTo(3);
        assertThat(allJson.path("contacts_simulated").asInt()).isEqualTo(2);

        // 2. --envoy-db with --tag client filters to contacts having client in envoy.db
        ByteArrayOutputStream tagOut = new ByteArrayOutputStream();
        ByteArrayOutputStream tagErr = new ByteArrayOutputStream();
        int tagCode = PacingSimulatorCli.run(
                new String[] {
                    "--db=" + dbPath,
                    "--envoy-db=" + envoyDbPath,
                    "--tag", "client",
                    "--format", "json"
                },
                new PrintStream(tagOut, true, StandardCharsets.UTF_8),
                new PrintStream(tagErr, true, StandardCharsets.UTF_8));
        assertThat(tagCode).isZero();
        JsonNode tagJson = JSON_MAPPER.readTree(tagOut.toString(StandardCharsets.UTF_8));
        assertThat(tagJson.path("contacts_loaded").asInt()).isEqualTo(1);
        assertThat(tagJson.path("contacts_simulated").asInt()).isEqualTo(1);

        // 3. Without --envoy-db, --tag friend applies friend profile to all loaded contacts
        ByteArrayOutputStream rawTagOut = new ByteArrayOutputStream();
        ByteArrayOutputStream rawTagErr = new ByteArrayOutputStream();
        int rawTagCode = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--tag", "friend",
                    "--format", "json"
                },
                new PrintStream(rawTagOut, true, StandardCharsets.UTF_8),
                new PrintStream(rawTagErr, true, StandardCharsets.UTF_8));
        assertThat(rawTagCode).isZero();
        JsonNode rawTagJson = JSON_MAPPER.readTree(rawTagOut.toString(StandardCharsets.UTF_8));
        assertThat(rawTagJson.path("contacts_loaded").asInt()).isEqualTo(3);
        assertThat(rawTagJson.path("contacts_simulated").asInt()).isEqualTo(3);

        // 4. Blank --envoy-db -> usage error exit code 2
        ByteArrayOutputStream blankOut = new ByteArrayOutputStream();
        ByteArrayOutputStream blankErr = new ByteArrayOutputStream();
        int blankCode = PacingSimulatorCli.run(
                new String[] {"--db", dbPath.toString(), "--envoy-db", "  "},
                new PrintStream(blankOut, true, StandardCharsets.UTF_8),
                new PrintStream(blankErr, true, StandardCharsets.UTF_8));
        assertThat(blankCode).isEqualTo(2);

        // 5. Missing --envoy-db file -> simulation failure exit code 1
        ByteArrayOutputStream missingOut = new ByteArrayOutputStream();
        ByteArrayOutputStream missingErr = new ByteArrayOutputStream();
        int missingCode = PacingSimulatorCli.run(
                new String[] {"--db", dbPath.toString(), "--envoy-db", tempDir.resolve("nope.db").toString()},
                new PrintStream(missingOut, true, StandardCharsets.UTF_8),
                new PrintStream(missingErr, true, StandardCharsets.UTF_8));
        assertThat(missingCode).isEqualTo(1);
        assertThat(missingErr.toString(StandardCharsets.UTF_8)).contains("Simulation failed:");
    }

    @Test
    void composesV6PolicyOverridesFromEnvoyDbIntoSimulationCatalog() throws Exception {
        Path dbPath = tempDir.resolve("messages-v6.db");
        Path envoyDbPath = tempDir.resolve("envoy-v6.db");
        Path traceOut = tempDir.resolve("v6-trace.json");
        createPureV12MessagesDb(dbPath);

        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 101L, "Alice");
            insertContact(conn, 102L, "Bob");
            insertMessage(conn, 101L, 1L, 0, "peer", "hey", t0);
            insertMessage(conn, 102L, 1L, 0, "peer", "status?", t0 + 30);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id                 INTEGER PRIMARY KEY,
                        tags_json               TEXT    NOT NULL DEFAULT '[]',
                        external_peer_id        TEXT,
                        autonomy_paused         INTEGER NOT NULL DEFAULT 0,
                        autonomy_paused_reason  TEXT,
                        paused_at               TEXT,
                        created_at              TEXT    NOT NULL,
                        updated_at              TEXT    NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE policy_overrides (
                        scope_type  TEXT NOT NULL,
                        scope_key   TEXT NOT NULL,
                        field_path  TEXT NOT NULL,
                        value_json  TEXT NOT NULL,
                        updated_at  TEXT NOT NULL,
                        updated_by  TEXT NOT NULL,
                        PRIMARY KEY (scope_type, scope_key, field_path)
                    )
                    """);
            st.execute("""
                    INSERT INTO chat_settings (chat_id, tags_json, created_at, updated_at)
                    VALUES
                    (101, '["friend"]', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z'),
                    (102, '["client"]', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                    """);
            st.execute("""
                    INSERT INTO policy_overrides (scope_type, scope_key, field_path, value_json, updated_at, updated_by)
                    VALUES
                    ('defaults', 'global', 'focus.half_life', '"300s"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '102', 'mode', '"shadow_draft"', '2026-12-01T00:00:00Z', 'mcp')
                    """);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = PacingSimulatorCli.run(
                new String[] {
                    "--db", dbPath.toString(),
                    "--envoy-db", envoyDbPath.toString(),
                    "--policies", DEFAULT_POLICIES.toString(),
                    "--format", "json",
                    "--trace-out", traceOut.toString()
                },
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(code).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();

        JsonNode report = JSON_MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(report.path("contacts_loaded").asInt()).isEqualTo(2);
        // Chat 102 mode overridden to shadow_draft via policy_overrides -> excluded from autonomous simulation.
        assertThat(report.path("contacts_simulated").asInt()).isEqualTo(1);

        JsonNode trace = JSON_MAPPER.readTree(traceOut.toFile());
        assertThat(trace.path("focus_half_life_sec").asDouble()).isEqualTo(300.0);
    }

    private static void createPureV12MessagesDb(Path dbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id                INTEGER PRIMARY KEY,
                        username               TEXT,
                        display_name           TEXT NOT NULL,
                        read_inbox_max_id      INTEGER NOT NULL DEFAULT 0,
                        last_human_activity_at INTEGER,
                        last_human_message_at  INTEGER,
                        created_at             INTEGER NOT NULL,
                        updated_at             INTEGER NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        rowid_pk         INTEGER PRIMARY KEY AUTOINCREMENT,
                        chat_id          INTEGER NOT NULL,
                        msg_id           INTEGER NOT NULL,
                        sender_id        INTEGER,
                        is_outgoing      INTEGER NOT NULL,
                        origin           TEXT NOT NULL DEFAULT 'unknown',
                        text             TEXT,
                        media_type       TEXT,
                        media_meta_json  TEXT,
                        reply_to_msg_id  INTEGER,
                        timestamp        INTEGER NOT NULL,
                        edited_at        INTEGER,
                        deleted_at       INTEGER,
                        reactions_json   TEXT,
                        ingested_at      INTEGER NOT NULL
                    )
                    """);
        }
    }

    private static void createEnvoyDb(Path envoyDbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id                 INTEGER PRIMARY KEY,
                        tags_json               TEXT    NOT NULL DEFAULT '[]',
                        mode_override           TEXT,
                        external_peer_id        TEXT,
                        autonomy_paused         INTEGER NOT NULL DEFAULT 0,
                        autonomy_paused_reason  TEXT,
                        paused_at               TEXT,
                        created_at              TEXT    NOT NULL,
                        updated_at              TEXT    NOT NULL
                    )
                    """);
        }
    }

    private static void insertContact(Connection conn, long chatId, String displayName) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO contacts (chat_id, display_name, created_at, updated_at)
                VALUES (?, ?, 1700000000, 1700000000)
                """)) {
            ps.setLong(1, chatId);
            ps.setString(2, displayName);
            ps.executeUpdate();
        }
    }

    private static void insertMessage(
            Connection conn, long chatId, long msgId, int isOutgoing, String origin, String text, long ts)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, timestamp, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            ps.setInt(3, isOutgoing);
            ps.setString(4, origin);
            ps.setString(5, text);
            ps.setLong(6, ts);
            ps.setLong(7, ts);
            ps.executeUpdate();
        }
    }

    private static void insertChatSettings(
            Connection conn, long chatId, String tagsJson, String modeOverride) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO chat_settings (chat_id, tags_json, mode_override, created_at, updated_at)
                VALUES (?, ?, ?, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                """)) {
            ps.setLong(1, chatId);
            ps.setString(2, tagsJson);
            if (modeOverride == null) {
                ps.setNull(3, java.sql.Types.VARCHAR);
            } else {
                ps.setString(3, modeOverride);
            }
            ps.executeUpdate();
        }
    }
}
