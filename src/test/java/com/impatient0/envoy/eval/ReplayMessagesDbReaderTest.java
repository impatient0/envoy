package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.eval.ReplayMessagesDbReader.ContactHistory;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ReplayDataset;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.state.MediaArtifact;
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

class ReplayMessagesDbReaderTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void loadsFullMessageFieldsUsernameAndEnvoyMediaArtifacts() throws Exception {
        Path dbPath = tempDir.resolve("messages.db");
        Path envoyDbPath = tempDir.resolve("envoy.db");
        createFullMessagesDb(dbPath);
        createFullEnvoyDb(envoyDbPath);

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            insertContact(conn, 101L, "alice_tg", "Alice");
            insertContact(conn, 102L, "bob_tg", "Bob");

            insertFullMessage(
                    conn,
                    101L,
                    10L,
                    101L,
                    0,
                    "peer",
                    "listen to this",
                    "voice",
                    "{\"duration_sec\":12.5,\"mime_type\":\"audio/ogg\"}",
                    null,
                    1_700_000_000L,
                    null,
                    null,
                    "[{\"emoji\":\"👍\",\"count\":1,\"chosen\":false}]");
            insertFullMessage(
                    conn,
                    101L,
                    11L,
                    1L,
                    1,
                    "human",
                    "got it",
                    null,
                    null,
                    10L,
                    1_700_000_030L,
                    1_700_000_040L,
                    null,
                    null);
            // Soft-deleted message must be filtered out
            insertFullMessage(
                    conn,
                    101L,
                    12L,
                    101L,
                    0,
                    "peer",
                    "deleted msg",
                    null,
                    null,
                    null,
                    1_700_000_050L,
                    null,
                    1_700_000_060L,
                    null);
            insertFullMessage(
                    conn,
                    102L,
                    20L,
                    102L,
                    0,
                    "peer",
                    "work question",
                    null,
                    null,
                    null,
                    1_700_000_100L,
                    null,
                    null,
                    null);
        }

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO chat_settings (chat_id, tags_json, mode_override, created_at, updated_at)
                    VALUES (?, ?, ?, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                    """)) {
                ps.setLong(1, 101L);
                ps.setString(2, "[\"friend\"]");
                ps.setNull(3, java.sql.Types.VARCHAR);
                ps.executeUpdate();

                ps.setLong(1, 102L);
                ps.setString(2, "[\"client\"]");
                ps.setString(3, "shadow_draft");
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_artifacts (
                        chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec,
                        transcript, tone_note, summary_text, extracted_text, provider,
                        created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                    """)) {
                ps.setLong(1, 101L);
                ps.setLong(2, 10L);
                ps.setString(3, "voice");
                ps.setString(4, "audio/ogg");
                ps.setLong(5, 4200L);
                ps.setDouble(6, 12.5);
                ps.setString(7, "Hey are we still on for coffee?");
                ps.setString(8, "casual");
                ps.setNull(9, java.sql.Types.VARCHAR);
                ps.setNull(10, java.sql.Types.VARCHAR);
                ps.setString(11, "openrouter");
                ps.executeUpdate();
            }
        }

        ReplayMessagesDbReader reader = new ReplayMessagesDbReader(JSON_MAPPER);
        ReplayDataset dataset = reader.load(dbPath, envoyDbPath, Filter.none());
        assertThat(dataset.contacts()).hasSize(2);
        assertThat(dataset.totalMessages()).isEqualTo(3);

        ContactHistory alice = dataset.contacts().get(0);
        assertThat(alice.chatId()).isEqualTo(101L);
        assertThat(alice.username()).isEqualTo("alice_tg");
        assertThat(alice.tags()).containsExactly("friend");
        assertThat(alice.messages()).hasSize(2);

        MessageRecord voiceMsg = alice.messages().get(0);
        assertThat(voiceMsg.mediaType()).isEqualTo("voice");
        assertThat(voiceMsg.mediaMeta()).isNotNull();
        assertThat(voiceMsg.mediaMeta().durationSec()).isEqualTo(12.5);
        assertThat(voiceMsg.reactions()).hasSize(1);
        assertThat(voiceMsg.reactions().getFirst().emoji()).isEqualTo("👍");

        MessageRecord replyMsg = alice.messages().get(1);
        assertThat(replyMsg.replyToMsgId()).isEqualTo(10L);
        assertThat(replyMsg.editedAt()).isEqualTo(1_700_000_040L);

        MediaArtifact artifact = alice.mediaArtifacts().get(10L);
        assertThat(artifact).isNotNull();
        assertThat(artifact.transcript()).isEqualTo("Hey are we still on for coffee?");
        assertThat(artifact.toneNote()).isEqualTo("casual");

        ContactHistory bob = dataset.contacts().get(1);
        assertThat(bob.modeOverride()).isEqualTo(PolicyMode.SHADOW_DRAFT);

        // Tag filter with --envoy-db
        ReplayDataset friendOnly = reader.load(dbPath, envoyDbPath, new Filter(Set.of(), "friend"));
        assertThat(friendOnly.contacts()).extracting(ContactHistory::chatId).containsExactly(101L);

        // Without --envoy-db, --tag acts as explicit eval profile tag
        ReplayDataset rawTag = reader.load(dbPath, null, new Filter(Set.of(102L), "colleague"));
        assertThat(rawTag.contacts()).hasSize(1);
        assertThat(rawTag.contacts().getFirst().tags()).containsExactly("colleague");
        assertThat(rawTag.contacts().getFirst().mediaArtifacts()).isEmpty();
    }

    @Test
    void handlesMinimalSchemaWithoutOptionalColumns() throws Exception {
        Path dbPath = tempDir.resolve("minimal.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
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
                        origin TEXT NOT NULL,
                        text TEXT,
                        timestamp INTEGER NOT NULL
                    )
                    """);
            st.execute("INSERT INTO contacts (chat_id, display_name) VALUES (55, 'MinUser')");
            st.execute("INSERT INTO messages VALUES (55, 2, 1, 'human', 'second', 200)");
            st.execute("INSERT INTO messages VALUES (55, 1, 0, 'peer', 'first', 100)");
        }

        ReplayMessagesDbReader reader = new ReplayMessagesDbReader(JSON_MAPPER);
        ReplayDataset dataset = reader.load(dbPath);
        assertThat(dataset.contacts()).hasSize(1);
        ContactHistory contact = dataset.contacts().getFirst();
        assertThat(contact.username()).isNull();
        assertThat(contact.messages()).extracting(MessageRecord::msgId).containsExactly(1L, 2L);
        assertThat(contact.messages().getFirst().reactions()).isEmpty();
        assertThat(contact.messages().getFirst().mediaMeta()).isNull();
    }

    @Test
    void rejectsMissingDatabases() {
        ReplayMessagesDbReader reader = new ReplayMessagesDbReader(JSON_MAPPER);
        assertThatThrownBy(() -> reader.load(tempDir.resolve("missing.db")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SQLite database file not found");
    }

    private static void createFullMessagesDb(Path dbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE contacts (
                        chat_id INTEGER PRIMARY KEY,
                        username TEXT,
                        display_name TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE messages (
                        rowid_pk INTEGER PRIMARY KEY AUTOINCREMENT,
                        chat_id INTEGER NOT NULL,
                        msg_id INTEGER NOT NULL,
                        sender_id INTEGER,
                        is_outgoing INTEGER NOT NULL,
                        origin TEXT NOT NULL DEFAULT 'unknown',
                        text TEXT,
                        media_type TEXT,
                        media_meta_json TEXT,
                        reply_to_msg_id INTEGER,
                        timestamp INTEGER NOT NULL,
                        edited_at INTEGER,
                        deleted_at INTEGER,
                        reactions_json TEXT,
                        ingested_at INTEGER NOT NULL
                    )
                    """);
        }
    }

    private static void createFullEnvoyDb(Path envoyDbPath) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + envoyDbPath.toAbsolutePath());
                Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE chat_settings (
                        chat_id INTEGER PRIMARY KEY,
                        tags_json TEXT NOT NULL DEFAULT '[]',
                        mode_override TEXT,
                        external_peer_id TEXT,
                        autonomy_paused INTEGER NOT NULL DEFAULT 0,
                        autonomy_paused_reason TEXT,
                        paused_at TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE media_artifacts (
                        chat_id INTEGER NOT NULL,
                        msg_id INTEGER NOT NULL,
                        media_type TEXT NOT NULL,
                        mime_type TEXT,
                        size_bytes INTEGER,
                        duration_sec REAL,
                        transcript TEXT,
                        tone_note TEXT,
                        summary_text TEXT,
                        extracted_text TEXT,
                        provider TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        PRIMARY KEY (chat_id, msg_id)
                    )
                    """);
        }
    }

    private static void insertContact(Connection conn, long chatId, String username, String displayName)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO contacts (chat_id, username, display_name, created_at, updated_at)
                VALUES (?, ?, ?, 1700000000, 1700000000)
                """)) {
            ps.setLong(1, chatId);
            ps.setString(2, username);
            ps.setString(3, displayName);
            ps.executeUpdate();
        }
    }

    private static void insertFullMessage(
            Connection conn,
            long chatId,
            long msgId,
            Long senderId,
            int isOutgoing,
            String origin,
            String text,
            String mediaType,
            String mediaMetaJson,
            Long replyToMsgId,
            long ts,
            Long editedAt,
            Long deletedAt,
            String reactionsJson)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO messages (
                    chat_id, msg_id, sender_id, is_outgoing, origin, text,
                    media_type, media_meta_json, reply_to_msg_id, timestamp,
                    edited_at, deleted_at, reactions_json, ingested_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, chatId);
            ps.setLong(2, msgId);
            if (senderId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, senderId);
            }
            ps.setInt(4, isOutgoing);
            ps.setString(5, origin);
            ps.setString(6, text);
            ps.setString(7, mediaType);
            ps.setString(8, mediaMetaJson);
            if (replyToMsgId == null) {
                ps.setNull(9, java.sql.Types.BIGINT);
            } else {
                ps.setLong(9, replyToMsgId);
            }
            ps.setLong(10, ts);
            if (editedAt == null) {
                ps.setNull(11, java.sql.Types.BIGINT);
            } else {
                ps.setLong(11, editedAt);
            }
            if (deletedAt == null) {
                ps.setNull(12, java.sql.Types.BIGINT);
            } else {
                ps.setLong(12, deletedAt);
            }
            ps.setString(13, reactionsJson);
            ps.setLong(14, ts);
            ps.executeUpdate();
        }
    }
}
