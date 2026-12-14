package com.impatient0.envoy.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class MessagesDbTraceReaderTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void loadsRawV12MessagesDbWithAndWithoutTagProfile() throws Exception {
        Path dbPath = tempDir.resolve("messages-v12.db");
        createPureV12MessagesDb(dbPath);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 10L, "Alice");
            insertContact(conn, 20L, null);
            insertMessage(conn, 10L, 1L, 0, "peer", "hi", 1_700_000_000L);
            insertMessage(conn, 20L, 1L, 0, "peer", "hello", 1_700_000_010L);
        }

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset untagged = reader.load(dbPath, null, Filter.none());
        assertThat(untagged.contacts()).hasSize(2);
        assertThat(untagged.contacts().get(0).tags()).isEmpty();
        assertThat(untagged.contacts().get(0).modeOverride()).isNull();
        assertThat(untagged.contacts().get(1).displayName()).isEqualTo("20");

        // Without envoy.db, requiredTag acts as an explicit simulation profile tag.
        TraceDataset profileTag = reader.load(dbPath, null, new Filter(Set.of(10L), "friend"));
        assertThat(profileTag.contacts()).hasSize(1);
        ContactTrace alice = profileTag.contacts().getFirst();
        assertThat(alice.chatId()).isEqualTo(10L);
        assertThat(alice.tags()).isEqualTo(List.of("friend"));
        assertThat(alice.modeOverride()).isNull();
        assertThat(alice.messages()).hasSize(1);
    }

    @Test
    void mergesEnvoyChatSettingsAndFiltersByTagWhenEnvoyDbProvided() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        createPureV12MessagesDb(dbPath);
        createEnvoyDb(envoyDbPath);

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 10L, "Alice");
            insertContact(conn, 20L, "Bob");
            insertContact(conn, 30L, "Unconfigured");
            insertMessage(conn, 10L, 1L, 0, "peer", "a", 1_700_000_000L);
            insertMessage(conn, 20L, 1L, 0, "peer", "b", 1_700_000_010L);
            insertMessage(conn, 30L, 1L, 0, "peer", "c", 1_700_000_020L);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            insertChatSettings(conn, 10L, "[\"friend\", \"vip\"]", "shadow_draft");
            insertChatSettings(conn, 20L, "[\"client\"]", null);
        }

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset merged = reader.load(dbPath, envoyDbPath, Filter.none());
        assertThat(merged.contacts()).hasSize(3);
        assertThat(merged.contacts().get(0).tags()).containsExactly("friend", "vip");
        assertThat(merged.contacts().get(0).modeOverride()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(merged.contacts().get(1).tags()).containsExactly("client");
        assertThat(merged.contacts().get(1).modeOverride()).isNull();
        assertThat(merged.contacts().get(2).tags()).isEmpty();
        assertThat(merged.contacts().get(2).modeOverride()).isNull();

        TraceDataset filtered = reader.load(dbPath, envoyDbPath, new Filter(Set.of(), "client"));
        assertThat(filtered.contacts()).extracting(ContactTrace::chatId).containsExactly(20L);
        assertThat(filtered.totalMessages()).isEqualTo(1);
    }

    @Test
    void readsV6EnvoyDbWithoutModeOverrideColumnAndLoadsPolicyOverrides() throws Exception {
        Path dbPath = tempDir.resolve("messages-v6.db");
        Path envoyDbPath = tempDir.resolve("envoy-v6.db");
        createPureV12MessagesDb(dbPath);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 10L, "Alice");
            insertMessage(conn, 10L, 1L, 0, "peer", "hi", 1_700_000_000L);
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
                    VALUES (10, '["friend"]', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                    """);
            st.execute("""
                    INSERT INTO policy_overrides (scope_type, scope_key, field_path, value_json, updated_at, updated_by)
                    VALUES
                    ('defaults', 'global', 'focus.half_life', '"5m"', '2026-12-01T00:00:00Z', 'admin'),
                    ('chat', '10', 'mode', '"observe_only"', '2026-12-01T00:00:00Z', 'mcp')
                    """);
        }

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset dataset = reader.load(dbPath, envoyDbPath, Filter.none());
        assertThat(dataset.contacts()).hasSize(1);
        assertThat(dataset.contacts().getFirst().tags()).containsExactly("friend");
        assertThat(dataset.contacts().getFirst().modeOverride()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(dataset.policyOverrides()).hasSize(2);
    }

    @Test
    void rejectsMissingEnvoyDbPath() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        createPureV12MessagesDb(dbPath);
        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);

        assertThatThrownBy(() -> reader.load(dbPath, tempDir.resolve("missing-envoy.db"), Filter.none()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Envoy SQLite database file not found");
    }

    @Test
    void loadsOptionalMediaTypeColumnAndHandlesTablesWithoutMediaType() throws Exception {
        Path withMediaDb = tempDir.resolve("messages-with-media.db");
        createPureV12MessagesDb(withMediaDb);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + withMediaDb.toAbsolutePath())) {
            insertContact(conn, 10L, "Alice");
            insertMessage(conn, 10L, 1L, 0, "peer", "plain", null, null, 1_700_000_000L);
            insertMessage(conn, 10L, 2L, 0, "peer", null, "photo", null, 1_700_000_001L);
            insertMessage(conn, 10L, 3L, 0, "peer", "clip", "VIDEO", "{\"duration_sec\":42.5}", 1_700_000_002L);
            insertMessage(conn, 10L, 4L, 0, "peer", "doc", "document", "{bad json", 1_700_000_003L);
            insertMessage(conn, 10L, 5L, 0, "peer", null, "sticker", null, 1_700_000_004L);
        }

        MessagesDbTraceReader reader = new MessagesDbTraceReader(JSON_MAPPER);
        TraceDataset withMedia = reader.load(withMediaDb, null, Filter.none());
        assertThat(withMedia.contacts()).hasSize(1);
        assertThat(withMedia.contacts().getFirst().messages())
                .extracting(TraceMessage::mediaType)
                .containsExactly(null, "photo", "VIDEO", "document", "sticker");
        assertThat(withMedia.contacts().getFirst().messages())
                .extracting(TraceMessage::mediaDurationSec)
                .containsExactly(null, null, 42.5, null, null);

        // fromText and metadataOnly factories default mediaType and mediaDurationSec to null when omitted.
        assertThat(TraceMessage.fromText(1L, 1L, false, "peer", "hi", null, null, 100L).mediaType()).isNull();
        assertThat(TraceMessage.metadataOnly(1L, 1L, false, "peer", 100L, 2, false, null, null).mediaType()).isNull();

        // Minimal legacy fixture without media_type column loads cleanly with null mediaType.
        Path noMediaDb = tempDir.resolve("messages-no-media-col.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + noMediaDb.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id INTEGER PRIMARY KEY,
                        display_name TEXT
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        chat_id INTEGER NOT NULL,
                        msg_id INTEGER NOT NULL,
                        is_outgoing INTEGER NOT NULL,
                        origin TEXT,
                        text TEXT,
                        timestamp INTEGER NOT NULL,
                        deleted_at INTEGER
                    )
                    """);
            st.execute("INSERT INTO contacts (chat_id, display_name) VALUES (10, 'Legacy')");
            st.execute("""
                    INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, timestamp)
                    VALUES (10, 1, 0, 'peer', 'hello', 1700000000)
                    """);
        }

        TraceDataset withoutMediaCol = reader.load(noMediaDb, null, Filter.none());
        assertThat(withoutMediaCol.contacts()).hasSize(1);
        assertThat(withoutMediaCol.contacts().getFirst().messages()).hasSize(1);
        assertThat(withoutMediaCol.contacts().getFirst().messages().getFirst().mediaType()).isNull();
    }

    private static void createPureV12MessagesDb(Path dbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id                INTEGER PRIMARY KEY,
                        username               TEXT,
                        display_name           TEXT,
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
            if (displayName == null) {
                ps.setNull(2, java.sql.Types.VARCHAR);
            } else {
                ps.setString(2, displayName);
            }
            ps.executeUpdate();
        }
    }

    private static void insertMessage(
            Connection conn, long chatId, long msgId, int isOutgoing, String origin, String text, long ts)
            throws Exception {
        insertMessage(conn, chatId, msgId, isOutgoing, origin, text, null, null, ts);
    }

    private static void insertMessage(
            Connection conn,
            long chatId,
            long msgId,
            int isOutgoing,
            String origin,
            String text,
            String mediaType,
            String mediaMetaJson,
            long ts)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (chat_id, msg_id, is_outgoing, origin, text, media_type, media_meta_json, timestamp, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            ps.setInt(3, isOutgoing);
            ps.setString(4, origin);
            if (text == null) {
                ps.setNull(5, java.sql.Types.VARCHAR);
            } else {
                ps.setString(5, text);
            }
            if (mediaType == null) {
                ps.setNull(6, java.sql.Types.VARCHAR);
            } else {
                ps.setString(6, mediaType);
            }
            if (mediaMetaJson == null) {
                ps.setNull(7, java.sql.Types.VARCHAR);
            } else {
                ps.setString(7, mediaMetaJson);
            }
            ps.setLong(8, ts);
            ps.setLong(9, ts);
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
