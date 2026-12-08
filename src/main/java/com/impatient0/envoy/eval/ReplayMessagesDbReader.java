package com.impatient0.envoy.eval;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.simulator.MessagesDbTraceReader;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.PolicyOverride;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.sqlite.SQLiteConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly read-only loader for {@code tg-cadence}'s {@code messages.db} (full {@link MessageRecord} fields
 * and {@code contacts.username}) plus optional Envoy {@code envoy.db} {@code chat_settings} and cached
 * {@code media_artifacts} (ADR 0003 §2, ADR 0006 §5).
 */
public final class ReplayMessagesDbReader {

    private final JsonMapper jsonMapper;

    public ReplayMessagesDbReader() {
        this(JsonMapper.builder().build());
    }

    public ReplayMessagesDbReader(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public ReplayDataset load(Path dbPath) throws SQLException {
        return load(dbPath, null, Filter.none());
    }

    public ReplayDataset load(Path dbPath, Path envoyDbPath, Filter filter) throws SQLException {
        Objects.requireNonNull(dbPath, "dbPath must not be null");
        Filter effectiveFilter = filter == null ? Filter.none() : filter;
        if (!Files.exists(dbPath) || !Files.isRegularFile(dbPath)) {
            throw new IllegalArgumentException("SQLite database file not found: " + dbPath.toAbsolutePath());
        }

        EnvoyOverlay envoyOverlay = envoyDbPath == null ? EnvoyOverlay.empty() : loadEnvoyOverlay(envoyDbPath);

        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        String jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();

        Map<Long, ContactBuilder> contactsById = new LinkedHashMap<>();
        int totalMessages = 0;

        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            Set<String> contactCols = readTableColumns(conn, "contacts");
            boolean hasDisplayName = contactCols.contains("display_name");
            boolean hasUsername = contactCols.contains("username");

            String contactSql = "SELECT chat_id"
                    + (hasDisplayName ? ", display_name" : "")
                    + (hasUsername ? ", username" : "")
                    + " FROM contacts ORDER BY chat_id ASC";

            try (PreparedStatement stmt = conn.prepareStatement(contactSql);
                    ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    long chatId = rs.getLong("chat_id");
                    if (!effectiveFilter.chatIds().isEmpty() && !effectiveFilter.chatIds().contains(chatId)) {
                        continue;
                    }
                    List<String> tags;
                    PolicyMode modeOverride;
                    if (envoyDbPath != null) {
                        EnvoyChatSettings settings = envoyOverlay.chatSettings().get(chatId);
                        tags = settings != null ? settings.tags() : List.of();
                        PolicyMode overrideMode = envoyOverlay.chatModeOverrides().get(chatId);
                        modeOverride = overrideMode != null
                                ? overrideMode
                                : (settings != null ? settings.legacyModeOverride() : null);
                        if (effectiveFilter.requiredTag() != null && !tags.contains(effectiveFilter.requiredTag())) {
                            continue;
                        }
                    } else {
                        // ADR 0006 §5: Without --envoy-db, --tag acts as an explicit eval profile tag.
                        tags = effectiveFilter.requiredTag() != null
                                ? List.of(effectiveFilter.requiredTag())
                                : List.of();
                        modeOverride = null;
                    }
                    String displayName = hasDisplayName ? rs.getString("display_name") : null;
                    String username = hasUsername ? rs.getString("username") : null;
                    Map<Long, MediaArtifact> artifacts = envoyOverlay.mediaArtifactsByChat()
                            .getOrDefault(chatId, Map.of());
                    contactsById.put(
                            chatId,
                            new ContactBuilder(
                                    chatId,
                                    (displayName == null || displayName.isBlank())
                                            ? String.valueOf(chatId)
                                            : displayName,
                                    username,
                                    tags,
                                    modeOverride,
                                    artifacts));
                }
            }

            if (!contactsById.isEmpty()) {
                Set<String> msgCols = readTableColumns(conn, "messages");
                boolean hasSenderId = msgCols.contains("sender_id");
                boolean hasMediaType = msgCols.contains("media_type");
                boolean hasMediaMeta = msgCols.contains("media_meta_json");
                boolean hasReplyTo = msgCols.contains("reply_to_msg_id");
                boolean hasEditedAt = msgCols.contains("edited_at");
                boolean hasDeletedAt = msgCols.contains("deleted_at");
                boolean hasReactions = msgCols.contains("reactions_json");
                boolean hasIngestedAt = msgCols.contains("ingested_at");

                StringBuilder msgSql = new StringBuilder("SELECT chat_id, msg_id, is_outgoing, origin, text, timestamp");
                if (hasSenderId) {
                    msgSql.append(", sender_id");
                }
                if (hasMediaType) {
                    msgSql.append(", media_type");
                }
                if (hasMediaMeta) {
                    msgSql.append(", media_meta_json");
                }
                if (hasReplyTo) {
                    msgSql.append(", reply_to_msg_id");
                }
                if (hasEditedAt) {
                    msgSql.append(", edited_at");
                }
                if (hasDeletedAt) {
                    msgSql.append(", deleted_at");
                }
                if (hasReactions) {
                    msgSql.append(", reactions_json");
                }
                if (hasIngestedAt) {
                    msgSql.append(", ingested_at");
                }
                msgSql.append(" FROM messages");
                if (hasDeletedAt) {
                    msgSql.append(" WHERE deleted_at IS NULL");
                }
                msgSql.append(" ORDER BY chat_id ASC, timestamp ASC, msg_id ASC");

                try (PreparedStatement stmt = conn.prepareStatement(msgSql.toString());
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        ContactBuilder builder = contactsById.get(chatId);
                        if (builder == null) {
                            continue;
                        }
                        long msgId = rs.getLong("msg_id");
                        Long senderId = hasSenderId ? getNullableLong(rs, "sender_id") : null;
                        boolean isOutgoing = rs.getInt("is_outgoing") != 0;
                        String origin = normalizeOrigin(rs.getString("origin"));
                        String text = rs.getString("text");
                        String mediaType = hasMediaType ? rs.getString("media_type") : null;
                        MediaMetadata mediaMeta = hasMediaMeta
                                ? parseMediaMeta(rs.getString("media_meta_json"))
                                : null;
                        Long replyToMsgId = hasReplyTo ? getNullableLong(rs, "reply_to_msg_id") : null;
                        long timestamp = rs.getLong("timestamp");
                        Long editedAt = hasEditedAt ? getNullableLong(rs, "edited_at") : null;
                        Long deletedAt = hasDeletedAt ? getNullableLong(rs, "deleted_at") : null;
                        List<MessageReaction> reactions = hasReactions
                                ? parseReactions(rs.getString("reactions_json"))
                                : List.of();
                        long ingestedAt = hasIngestedAt ? getLongOrDefault(rs, "ingested_at", timestamp) : timestamp;

                        builder.messages.add(new MessageRecord(
                                chatId,
                                msgId,
                                senderId,
                                isOutgoing,
                                origin,
                                text,
                                mediaType,
                                mediaMeta,
                                replyToMsgId,
                                timestamp,
                                editedAt,
                                deletedAt,
                                reactions,
                                ingestedAt));
                        totalMessages++;
                    }
                }
            }
        }

        List<ContactHistory> contacts = contactsById.values().stream()
                .map(ContactBuilder::build)
                .toList();
        return new ReplayDataset(
                contacts,
                totalMessages,
                envoyOverlay.policyOverrides(),
                envoyOverlay.curatedStyleProfiles());
    }

    private EnvoyOverlay loadEnvoyOverlay(Path envoyDbPath) throws SQLException {
        if (!Files.exists(envoyDbPath) || !Files.isRegularFile(envoyDbPath)) {
            throw new IllegalArgumentException(
                    "Envoy SQLite database file not found: " + envoyDbPath.toAbsolutePath());
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        String jdbcUrl = "jdbc:sqlite:" + envoyDbPath.toAbsolutePath();

        Map<Long, EnvoyChatSettings> settings = new LinkedHashMap<>();
        List<PolicyOverride> policyOverrides = List.of();
        Map<Long, Map<Long, MediaArtifact>> artifactsByChat = new LinkedHashMap<>();
        Map<Long, ResolvedStyleProfile> curatedStyleProfiles = new LinkedHashMap<>();

        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            Set<String> tables = readTableNames(conn);
            if (tables.contains("chat_settings")) {
                Set<String> chatCols = readTableColumns(conn, "chat_settings");
                boolean hasLegacyModeOverride = chatCols.contains("mode_override");
                String sql = hasLegacyModeOverride
                        ? "SELECT chat_id, tags_json, mode_override FROM chat_settings ORDER BY chat_id ASC"
                        : "SELECT chat_id, tags_json FROM chat_settings ORDER BY chat_id ASC";
                try (PreparedStatement stmt = conn.prepareStatement(sql);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        List<String> tags = parseTags(rs.getString("tags_json"));
                        PolicyMode legacyModeOverride = null;
                        if (hasLegacyModeOverride) {
                            String rawModeOverride = rs.getString("mode_override");
                            if (rawModeOverride != null && !rawModeOverride.isBlank()) {
                                legacyModeOverride = PolicyMode.fromYaml(rawModeOverride);
                            }
                        }
                        settings.put(chatId, new EnvoyChatSettings(tags, legacyModeOverride));
                    }
                }
            }
            if (tables.contains("policy_overrides")) {
                policyOverrides = MessagesDbTraceReader.readPolicyOverrides(conn);
            }
            if (tables.contains("media_artifacts")) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                        SELECT chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec,
                               transcript, tone_note, summary_text, extracted_text, provider,
                               created_at, updated_at
                        FROM media_artifacts
                        ORDER BY chat_id ASC, msg_id ASC
                        """);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        long msgId = rs.getLong("msg_id");
                        MediaArtifact artifact = new MediaArtifact(
                                chatId,
                                msgId,
                                rs.getString("media_type"),
                                rs.getString("mime_type"),
                                getNullableLong(rs, "size_bytes"),
                                getNullableDouble(rs, "duration_sec"),
                                rs.getString("transcript"),
                                rs.getString("tone_note"),
                                rs.getString("summary_text"),
                                rs.getString("extracted_text"),
                                rs.getString("provider"),
                                parseInstant(rs.getString("created_at")),
                                parseInstant(rs.getString("updated_at")));
                        artifactsByChat
                                .computeIfAbsent(chatId, ignored -> new LinkedHashMap<>())
                                .put(msgId, artifact);
                    }
                }
            }
            if (tables.contains("chat_style_profiles")) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                        SELECT chat_id, curated_json, metrics_json, status,
                               source_sample_turns, source_latest_msg_id,
                               curated_model, curated_at, pinned, updated_at
                        FROM chat_style_profiles
                        ORDER BY chat_id ASC
                        """);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        ChatStyleProfile row = new ChatStyleProfile(
                                chatId,
                                rs.getString("curated_json"),
                                rs.getString("metrics_json"),
                                rs.getString("status"),
                                rs.getInt("source_sample_turns"),
                                getNullableLong(rs, "source_latest_msg_id"),
                                rs.getString("curated_model"),
                                parseInstant(rs.getString("curated_at")),
                                rs.getInt("pinned") != 0,
                                parseInstant(rs.getString("updated_at")));
                        StyleProfileCuratorService.parsePersistedResolvedProfile(row, jsonMapper)
                                .ifPresent(resolved -> curatedStyleProfiles.put(chatId, resolved));
                    }
                }
            }
        }
        Map<Long, PolicyMode> chatModeOverrides =
                MessagesDbTraceReader.extractChatModeOverrides(policyOverrides, jsonMapper);
        return new EnvoyOverlay(
                settings, policyOverrides, chatModeOverrides, artifactsByChat, curatedStyleProfiles);
    }

    private static Set<String> readTableColumns(Connection conn, String tableName) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (rs.next()) {
                String name = rs.getString("name");
                if (name != null) {
                    cols.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    private static Set<String> readTableNames(Connection conn) throws SQLException {
        Set<String> tables = new HashSet<>();
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
            while (rs.next()) {
                String name = rs.getString("name");
                if (name != null) {
                    tables.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return tables;
    }

    private List<String> parseTags(String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = jsonMapper.readTree(tagsJson);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> tags = new ArrayList<>();
            for (JsonNode item : node) {
                if (item.isString()) {
                    String trimmed = item.asString().strip();
                    if (!trimmed.isEmpty() && !tags.contains(trimmed)) {
                        tags.add(trimmed);
                    }
                }
            }
            return List.copyOf(tags);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Invalid tags_json in chat_settings table: " + tagsJson, ex);
        }
    }

    private MediaMetadata parseMediaMeta(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(rawJson, MediaMetadata.class);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private List<MessageReaction> parseReactions(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = jsonMapper.readTree(rawJson);
            if (!node.isArray()) {
                return List.of();
            }
            List<MessageReaction> reactions = new ArrayList<>();
            for (JsonNode item : node) {
                if (item != null && item.isObject()) {
                    MessageReaction reaction = jsonMapper.treeToValue(item, MessageReaction.class);
                    if (reaction != null && reaction.emoji() != null && !reaction.emoji().isBlank()) {
                        reactions.add(reaction);
                    }
                }
            }
            return List.copyOf(reactions);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static long getLongOrDefault(ResultSet rs, String col, long fallback) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? fallback : val;
    }

    private static Double getNullableDouble(ResultSet rs, String col) throws SQLException {
        double val = rs.getDouble(col);
        return rs.wasNull() ? null : val;
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.strip());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String normalizeOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return "unknown";
        }
        return origin.strip().toLowerCase(Locale.ROOT);
    }

    public static boolean isAuthenticOwnerReply(MessageRecord msg) {
        if (msg == null || !msg.isOutgoing()) {
            return false;
        }
        String origin = normalizeOrigin(msg.origin());
        return "human".equals(origin) || "unknown".equals(origin);
    }

    public record ContactHistory(
            long chatId,
            String displayName,
            String username,
            List<String> tags,
            PolicyMode modeOverride,
            List<MessageRecord> messages,
            Map<Long, MediaArtifact> mediaArtifacts) {

        public ContactHistory {
            tags = tags == null ? List.of() : List.copyOf(tags);
            messages = messages == null ? List.of() : List.copyOf(messages);
            mediaArtifacts = mediaArtifacts == null ? Map.of() : Map.copyOf(mediaArtifacts);
        }
    }

    public record ReplayDataset(
            List<ContactHistory> contacts,
            int totalMessages,
            List<PolicyOverride> policyOverrides,
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles) {

        public ReplayDataset(List<ContactHistory> contacts, int totalMessages) {
            this(contacts, totalMessages, List.of(), Map.of());
        }

        public ReplayDataset(
                List<ContactHistory> contacts,
                int totalMessages,
                List<PolicyOverride> policyOverrides) {
            this(contacts, totalMessages, policyOverrides, Map.of());
        }

        public ReplayDataset {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
            policyOverrides = policyOverrides == null ? List.of() : List.copyOf(policyOverrides);
            curatedStyleProfiles = curatedStyleProfiles == null ? Map.of() : Map.copyOf(curatedStyleProfiles);
        }
    }

    private record EnvoyChatSettings(List<String> tags, PolicyMode legacyModeOverride) {}

    private record EnvoyOverlay(
            Map<Long, EnvoyChatSettings> chatSettings,
            List<PolicyOverride> policyOverrides,
            Map<Long, PolicyMode> chatModeOverrides,
            Map<Long, Map<Long, MediaArtifact>> mediaArtifactsByChat,
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles) {
        static EnvoyOverlay empty() {
            return new EnvoyOverlay(Map.of(), List.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private static final class ContactBuilder {
        final long chatId;
        final String displayName;
        final String username;
        final List<String> tags;
        final PolicyMode modeOverride;
        final Map<Long, MediaArtifact> mediaArtifacts;
        final List<MessageRecord> messages = new ArrayList<>();

        ContactBuilder(
                long chatId,
                String displayName,
                String username,
                List<String> tags,
                PolicyMode modeOverride,
                Map<Long, MediaArtifact> mediaArtifacts) {
            this.chatId = chatId;
            this.displayName = displayName;
            this.username = username;
            this.tags = tags;
            this.modeOverride = modeOverride;
            this.mediaArtifacts = mediaArtifacts;
        }

        ContactHistory build() {
            return new ContactHistory(chatId, displayName, username, tags, modeOverride, messages, mediaArtifacts);
        }
    }
}
