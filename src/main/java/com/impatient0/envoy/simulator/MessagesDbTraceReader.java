package com.impatient0.envoy.simulator;

import com.impatient0.envoy.policy.PolicyMode;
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
 * Strictly read-only trace loader for {@code tg-cadence}'s {@code messages.db} SQLite store
 * and optional Envoy {@code envoy.db} {@code chat_settings} + {@code policy_overrides} overlay
 * (ADR 0005 §5, ADR 0006 §5, ADR 0007 §1).
 * Opens input databases with {@link SQLiteConfig#setReadOnly(boolean)} so no WAL files or mutations
 * are ever performed on source databases, and filters out deleted messages.
 */
public final class MessagesDbTraceReader {

    private final JsonMapper jsonMapper;

    public MessagesDbTraceReader(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public TraceDataset load(Path dbPath, Path envoyDbPath, Filter filter) throws SQLException {
        Objects.requireNonNull(dbPath, "dbPath must not be null");
        Filter effectiveFilter = filter == null ? Filter.none() : filter;
        if (!Files.exists(dbPath) || !Files.isRegularFile(dbPath)) {
            throw new IllegalArgumentException("SQLite database file not found: " + dbPath.toAbsolutePath());
        }

        EnvoyStateOverlay envoyOverlay = envoyDbPath == null
                ? EnvoyStateOverlay.empty()
                : loadEnvoyOverlay(envoyDbPath);

        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        String jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();

        Map<Long, ContactBuilder<TraceMessage>> contactsById = new LinkedHashMap<>();
        int totalMessages = 0;

        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            // ADR 0006 §5: Cadence Protocol v1.2 contacts table holds strictly transport metadata.
            try (PreparedStatement stmt = conn.prepareStatement("""
                    SELECT chat_id, display_name
                    FROM contacts
                    ORDER BY chat_id ASC
                    """);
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
                        // ADR 0006 §5: Without --envoy-db, --tag acts as an explicit simulation profile tag.
                        tags = effectiveFilter.requiredTag() != null
                                ? List.of(effectiveFilter.requiredTag())
                                : List.of();
                        modeOverride = null;
                    }
                    String displayName = rs.getString("display_name");
                    contactsById.put(
                            chatId,
                            new ContactBuilder<>(
                                    chatId,
                                    displayName == null ? String.valueOf(chatId) : displayName,
                                    tags,
                                    modeOverride));
                }
            }

            if (!contactsById.isEmpty()) {
                Set<String> msgCols = readTableColumns(conn, "messages");
                boolean hasMediaType = msgCols.contains("media_type");
                boolean hasMediaMetaJson = msgCols.contains("media_meta_json");
                StringBuilder sqlBuilder = new StringBuilder(
                        "SELECT chat_id, msg_id, is_outgoing, origin, text");
                if (hasMediaType) {
                    sqlBuilder.append(", media_type");
                }
                if (hasMediaMetaJson) {
                    sqlBuilder.append(", media_meta_json");
                }
                sqlBuilder.append("""
                        , timestamp
                        FROM messages
                        WHERE deleted_at IS NULL
                        ORDER BY chat_id ASC, timestamp ASC, msg_id ASC
                        """);
                try (PreparedStatement stmt = conn.prepareStatement(sqlBuilder.toString());
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        ContactBuilder<TraceMessage> builder = contactsById.get(chatId);
                        if (builder == null) {
                            continue;
                        }
                        long msgId = rs.getLong("msg_id");
                        boolean isOutgoing = rs.getInt("is_outgoing") != 0;
                        String origin = normalizeOrigin(rs.getString("origin"));
                        String text = rs.getString("text");
                        String mediaType = hasMediaType ? rs.getString("media_type") : null;
                        Double mediaDurationSec = hasMediaMetaJson
                                ? parseMediaDurationSec(rs.getString("media_meta_json"), jsonMapper)
                                : null;
                        long timestampSec = rs.getLong("timestamp");
                        builder.addMessage(TraceMessage.fromText(
                                chatId, msgId, isOutgoing, origin, text, mediaType, mediaDurationSec, timestampSec));
                        totalMessages++;
                    }
                }
            }
        }

        List<ContactTrace> contacts = contactsById.values().stream()
                .map(b -> new ContactTrace(b.chatId(), b.displayName(), b.tags(), b.modeOverride(), b.messages()))
                .toList();
        return new TraceDataset(contacts, totalMessages, envoyOverlay.policyOverrides());
    }

    private EnvoyStateOverlay loadEnvoyOverlay(Path envoyDbPath) throws SQLException {
        if (!Files.exists(envoyDbPath) || !Files.isRegularFile(envoyDbPath)) {
            throw new IllegalArgumentException(
                    "Envoy SQLite database file not found: " + envoyDbPath.toAbsolutePath());
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        String jdbcUrl = "jdbc:sqlite:" + envoyDbPath.toAbsolutePath();
        Map<Long, EnvoyChatSettings> settings = Map.of();
        List<PolicyOverride> policyOverrides = List.of();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            Set<String> tables = readTableNames(conn);
            if (tables.contains("chat_settings")) {
                settings = readChatSettings(conn, jsonMapper);
            }
            if (tables.contains("policy_overrides")) {
                policyOverrides = readPolicyOverrides(conn);
            }
        }
        Map<Long, PolicyMode> chatModeOverrides = extractChatModeOverrides(policyOverrides, jsonMapper);
        return new EnvoyStateOverlay(settings, policyOverrides, chatModeOverrides);
    }

    public static List<PolicyOverride> readPolicyOverrides(Connection conn) throws SQLException {
        List<PolicyOverride> rows = new ArrayList<>();
        try (PreparedStatement stmt = conn.prepareStatement("""
                SELECT scope_type, scope_key, field_path, value_json, updated_at, updated_by
                FROM policy_overrides
                ORDER BY CASE scope_type
                             WHEN 'defaults' THEN 0
                             WHEN 'primary_profile' THEN 1
                             WHEN 'modifier' THEN 2
                             WHEN 'chat' THEN 3
                             ELSE 4
                         END,
                         scope_key ASC,
                         field_path ASC
                """);
                ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                rows.add(new PolicyOverride(
                        rs.getString("scope_type"),
                        rs.getString("scope_key"),
                        rs.getString("field_path"),
                        rs.getString("value_json"),
                        parseInstantOrNull(rs.getString("updated_at")),
                        rs.getString("updated_by")));
            }
        }
        return List.copyOf(rows);
    }

    public static Map<Long, PolicyMode> extractChatModeOverrides(
            List<PolicyOverride> overrides, JsonMapper jsonMapper) {
        if (overrides == null || overrides.isEmpty()) {
            return Map.of();
        }
        Map<Long, PolicyMode> modes = new LinkedHashMap<>();
        for (PolicyOverride row : overrides) {
            if (!"chat".equals(row.scopeType()) || !"mode".equals(row.fieldPath())) {
                continue;
            }
            try {
                long chatId = Long.parseLong(row.scopeKey().strip());
                JsonNode node = jsonMapper.readTree(row.valueJson());
                if (node != null && node.isString()) {
                    modes.put(chatId, PolicyMode.fromYaml(node.asString()));
                }
            } catch (RuntimeException ignored) {
                // Invalid override rows are isolated and reported during PolicyCatalog composition.
            }
        }
        return Map.copyOf(modes);
    }

    public static Set<String> readTableColumns(Connection conn, String tableName) throws SQLException {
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

    public static Set<String> readTableNames(Connection conn) throws SQLException {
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

    public static Map<Long, EnvoyChatSettings> readChatSettings(Connection conn, JsonMapper jsonMapper)
            throws SQLException {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        Map<Long, EnvoyChatSettings> settings = new LinkedHashMap<>();
        Set<String> chatCols = readTableColumns(conn, "chat_settings");
        boolean hasLegacyModeOverride = chatCols.contains("mode_override");
        String sql = hasLegacyModeOverride
                ? "SELECT chat_id, tags_json, mode_override FROM chat_settings ORDER BY chat_id ASC"
                : "SELECT chat_id, tags_json FROM chat_settings ORDER BY chat_id ASC";
        try (PreparedStatement stmt = conn.prepareStatement(sql);
                ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                long chatId = rs.getLong("chat_id");
                List<String> tags = parseTags(rs.getString("tags_json"), jsonMapper);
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
        return Map.copyOf(settings);
    }

    public static Instant parseInstantOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.strip());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public static List<String> parseTags(String tagsJson, JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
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

    public static Double parseMediaDurationSec(String mediaMetaJson, JsonMapper jsonMapper) {
        if (mediaMetaJson == null || mediaMetaJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = jsonMapper.readTree(mediaMetaJson);
            if (node == null || !node.isObject()) {
                return null;
            }
            JsonNode durNode = node.get("duration_sec");
            if (durNode == null || !durNode.isNumber()) {
                return null;
            }
            double d = durNode.asDouble();
            return (Double.isFinite(d) && d >= 0.0) ? d : null;
        } catch (JacksonException ex) {
            return null;
        }
    }

    public static String normalizeOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return "unknown";
        }
        return origin.strip().toLowerCase(Locale.ROOT);
    }

    public record Filter(Set<Long> chatIds, String requiredTag) {
        public Filter {
            chatIds = chatIds == null ? Set.of() : Set.copyOf(chatIds);
            requiredTag = (requiredTag == null || requiredTag.isBlank()) ? null : requiredTag.strip();
        }

        public static Filter none() {
            return new Filter(Set.of(), null);
        }
    }

    public record TraceMessage(
            long chatId,
            long msgId,
            boolean isOutgoing,
            String origin,
            String text,
            long timestampSec,
            int charLen,
            boolean endsWithQuestion,
            String mediaType,
            Double mediaDurationSec) {

        public TraceMessage {
            charLen = Math.max(0, charLen);
            if (mediaDurationSec != null && (!Double.isFinite(mediaDurationSec) || mediaDurationSec < 0.0)) {
                mediaDurationSec = null;
            }
        }

        public static TraceMessage fromText(
                long chatId,
                long msgId,
                boolean isOutgoing,
                String origin,
                String text,
                String mediaType,
                Double mediaDurationSec,
                long timestampSec) {
            return new TraceMessage(
                    chatId,
                    msgId,
                    isOutgoing,
                    origin,
                    text,
                    timestampSec,
                    text == null ? 0 : text.length(),
                    detectEndsWithQuestion(text),
                    mediaType,
                    mediaDurationSec);
        }

        public static TraceMessage metadataOnly(
                long chatId,
                long msgId,
                boolean isOutgoing,
                String origin,
                long timestampSec,
                int charLen,
                boolean endsWithQuestion,
                String mediaType,
                Double mediaDurationSec) {
            return new TraceMessage(
                    chatId,
                    msgId,
                    isOutgoing,
                    origin,
                    null,
                    timestampSec,
                    charLen,
                    endsWithQuestion,
                    mediaType,
                    mediaDurationSec);
        }

        public boolean isAuthenticOwnerReply() {
            String normalized = normalizeOrigin(origin);
            return isOutgoing && ("human".equals(normalized) || "unknown".equals(normalized));
        }

        private static boolean detectEndsWithQuestion(String text) {
            if (text == null || text.isBlank()) {
                return false;
            }
            String stripped = text.strip();
            return stripped.endsWith("?") || stripped.endsWith("？");
        }
    }

    public record ContactTrace(
            long chatId,
            String displayName,
            List<String> tags,
            PolicyMode modeOverride,
            List<TraceMessage> messages) {

        public ContactTrace {
            tags = tags == null ? List.of() : List.copyOf(tags);
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public record TraceDataset(
            List<ContactTrace> contacts,
            int totalMessages,
            List<PolicyOverride> policyOverrides) {

        public TraceDataset {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
            policyOverrides = policyOverrides == null ? List.of() : List.copyOf(policyOverrides);
        }
    }

    public record EnvoyChatSettings(List<String> tags, PolicyMode legacyModeOverride) {}

    private record EnvoyStateOverlay(
            Map<Long, EnvoyChatSettings> chatSettings,
            List<PolicyOverride> policyOverrides,
            Map<Long, PolicyMode> chatModeOverrides) {
        static EnvoyStateOverlay empty() {
            return new EnvoyStateOverlay(Map.of(), List.of(), Map.of());
        }
    }

    public static final class ContactBuilder<M> {
        private final long chatId;
        private final String displayName;
        private final List<String> tags;
        private final PolicyMode modeOverride;
        private final List<M> messages = new ArrayList<>();

        public ContactBuilder(long chatId, String displayName, List<String> tags, PolicyMode modeOverride) {
            this.chatId = chatId;
            this.displayName = displayName;
            this.tags = tags;
            this.modeOverride = modeOverride;
        }

        public long chatId() {
            return chatId;
        }

        public String displayName() {
            return displayName;
        }

        public List<String> tags() {
            return tags;
        }

        public PolicyMode modeOverride() {
            return modeOverride;
        }

        public List<M> messages() {
            return messages;
        }

        public void addMessage(M message) {
            messages.add(message);
        }
    }
}
