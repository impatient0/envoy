package com.impatient0.envoy.eval;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.simulator.MessagesDbTraceReader;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactBuilder;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.EnvoyChatSettings;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ConfigOverrideKey;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.StyleLibraryProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.sqlite.SQLiteConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly read-only loader for {@code tg-cadence}'s {@code messages.db} (full {@link MessageRecord} fields
 * and {@code contacts.username}) plus optional Envoy {@code envoy.db} {@code chat_settings},
 * {@code policy_overrides}, cached {@code media_artifacts}, {@code chat_style_profiles},
 * {@code chat_pragmatics_profiles}, and {@code sticker_visual_cache}
 * (ADR 0003 §2, ADR 0006 §5, ADR 0013 §2, ADR 0014 §2, ADR 0015 §2).
 */
public final class ReplayMessagesDbReader {

    private final JsonMapper jsonMapper;

    public ReplayMessagesDbReader(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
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

        Map<Long, ContactBuilder<MessageRecord>> contactsById = new LinkedHashMap<>();
        Map<Long, String> usernamesByChat = new LinkedHashMap<>();
        int totalMessages = 0;

        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            Set<String> contactCols = MessagesDbTraceReader.readTableColumns(conn, "contacts");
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
                    if (hasUsername) {
                        usernamesByChat.put(chatId, rs.getString("username"));
                    }
                    contactsById.put(
                            chatId,
                            new ContactBuilder<>(
                                    chatId,
                                    (displayName == null || displayName.isBlank())
                                            ? String.valueOf(chatId)
                                            : displayName,
                                    tags,
                                    modeOverride));
                }
            }

            if (!contactsById.isEmpty()) {
                Set<String> msgCols = MessagesDbTraceReader.readTableColumns(conn, "messages");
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
                        ContactBuilder<MessageRecord> builder = contactsById.get(chatId);
                        if (builder == null) {
                            continue;
                        }
                        long msgId = rs.getLong("msg_id");
                        Long senderId = hasSenderId ? getNullableLong(rs, "sender_id") : null;
                        boolean isOutgoing = rs.getInt("is_outgoing") != 0;
                        String origin = MessagesDbTraceReader.normalizeOrigin(rs.getString("origin"));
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

                        builder.addMessage(new MessageRecord(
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
                .map(b -> new ContactHistory(
                        b.chatId(),
                        b.displayName(),
                        usernamesByChat.get(b.chatId()),
                        b.tags(),
                        b.modeOverride(),
                        b.messages(),
                        envoyOverlay.mediaArtifactsByChat().getOrDefault(b.chatId(), Map.of())))
                .toList();
        return new ReplayDataset(
                contacts,
                totalMessages,
                envoyOverlay.policyOverrides(),
                envoyOverlay.curatedStyleProfiles(),
                envoyOverlay.curatedPragmaticsProfiles(),
                envoyOverlay.styleLibraryProfiles(),
                envoyOverlay.stickerVisualSummaries(),
                envoyOverlay.ownerProfileOverride());
    }

    private EnvoyOverlay loadEnvoyOverlay(Path envoyDbPath) throws SQLException {
        if (!Files.exists(envoyDbPath) || !Files.isRegularFile(envoyDbPath)) {
            throw new IllegalArgumentException(
                    "Envoy SQLite database file not found: " + envoyDbPath.toAbsolutePath());
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        String jdbcUrl = "jdbc:sqlite:" + envoyDbPath.toAbsolutePath();

        Map<Long, EnvoyChatSettings> settings = Map.of();
        List<PolicyOverride> policyOverrides = List.of();
        Map<Long, Map<Long, MediaArtifact>> artifactsByChat = new LinkedHashMap<>();
        Map<Long, ResolvedStyleProfile> curatedStyleProfiles = new LinkedHashMap<>();
        Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles = new LinkedHashMap<>();
        Map<String, StyleLibraryProfile> styleLibraryProfiles = new LinkedHashMap<>();
        Map<String, String> stickerVisualSummaries = new LinkedHashMap<>();
        String ownerProfileOverride = null;

        try (Connection conn = DriverManager.getConnection(jdbcUrl, config.toProperties())) {
            Set<String> tables = MessagesDbTraceReader.readTableNames(conn);
            if (tables.contains("chat_settings")) {
                settings = MessagesDbTraceReader.readChatSettings(conn, jsonMapper);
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
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("created_at")),
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("updated_at")));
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
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("curated_at")),
                                rs.getInt("pinned") != 0,
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("updated_at")));
                        StyleProfileCuratorService.parsePersistedResolvedProfile(row, jsonMapper)
                                .ifPresent(resolved -> curatedStyleProfiles.put(chatId, resolved));
                    }
                }
            }
            if (tables.contains("sticker_visual_cache")) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                        SELECT sticker_id, visual_summary
                        FROM sticker_visual_cache
                        ORDER BY sticker_id ASC
                        """);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String stickerId = rs.getString("sticker_id");
                        String visualSummary = rs.getString("visual_summary");
                        if (stickerId != null && !stickerId.isBlank()
                                && visualSummary != null && !visualSummary.isBlank()) {
                            stickerVisualSummaries.put(stickerId.strip(), visualSummary.strip());
                        }
                    }
                }
            }
            if (tables.contains("chat_pragmatics_profiles")) {
                // ADR 0014 §2: gracefully handle pre-V10 schemas without reactions_json.
                Set<String> pragCols = MessagesDbTraceReader.readTableColumns(conn, "chat_pragmatics_profiles");
                boolean hasReactionsJson = pragCols.contains("reactions_json");
                String pragSql = hasReactionsJson
                        ? """
                          SELECT chat_id, stickers_json, emojis_json, reactions_json, status,
                                 source_sample_msgs, source_latest_msg_id,
                                 curated_model, curated_at, pinned, updated_at
                          FROM chat_pragmatics_profiles
                          ORDER BY chat_id ASC
                          """
                        : """
                          SELECT chat_id, stickers_json, emojis_json, status,
                                 source_sample_msgs, source_latest_msg_id,
                                 curated_model, curated_at, pinned, updated_at
                          FROM chat_pragmatics_profiles
                          ORDER BY chat_id ASC
                          """;
                try (PreparedStatement stmt = conn.prepareStatement(pragSql);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        long chatId = rs.getLong("chat_id");
                        ChatPragmaticsProfile row = new ChatPragmaticsProfile(
                                chatId,
                                rs.getString("stickers_json"),
                                rs.getString("emojis_json"),
                                hasReactionsJson ? rs.getString("reactions_json") : null,
                                rs.getString("status"),
                                rs.getInt("source_sample_msgs"),
                                getNullableLong(rs, "source_latest_msg_id"),
                                rs.getString("curated_model"),
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("curated_at")),
                                rs.getInt("pinned") != 0,
                                MessagesDbTraceReader.parseInstantOrNull(rs.getString("updated_at")));
                        curatedPragmaticsProfiles.put(chatId, row);
                    }
                }
            }
            if (tables.contains("style_library_profiles")) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                        SELECT slug, name, description, curated_json, metrics_json, pragmatics_json,
                               source_meta_json, curated_model, created_at, updated_at
                        FROM style_library_profiles
                        ORDER BY slug ASC
                        """);
                        ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String rawSlug = rs.getString("slug");
                        if (rawSlug == null || rawSlug.isBlank()) {
                            continue;
                        }
                        String slug = StyleLibraryService.validateSlug(rawSlug);
                        styleLibraryProfiles.put(
                                slug,
                                new StyleLibraryProfile(
                                        slug,
                                        rs.getString("name"),
                                        rs.getString("description"),
                                        rs.getString("curated_json"),
                                        rs.getString("metrics_json"),
                                        rs.getString("pragmatics_json"),
                                        rs.getString("source_meta_json"),
                                        rs.getString("curated_model"),
                                        MessagesDbTraceReader.parseInstantOrNull(rs.getString("created_at")),
                                        MessagesDbTraceReader.parseInstantOrNull(rs.getString("updated_at"))));
                    }
                }
            }
            if (tables.contains("config_overrides")) {
                try (PreparedStatement stmt = conn.prepareStatement("""
                        SELECT value_text
                        FROM config_overrides
                        WHERE config_key = ?
                        """)) {
                    stmt.setString(1, ConfigOverrideKey.OWNER_PROFILE.dbKey());
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            String raw = rs.getString("value_text");
                            ownerProfileOverride = raw == null ? "" : raw.trim();
                        }
                    }
                }
            }
        }
        Map<Long, PolicyMode> chatModeOverrides =
                MessagesDbTraceReader.extractChatModeOverrides(policyOverrides, jsonMapper);
        return new EnvoyOverlay(
                settings,
                policyOverrides,
                chatModeOverrides,
                artifactsByChat,
                curatedStyleProfiles,
                curatedPragmaticsProfiles,
                styleLibraryProfiles,
                stickerVisualSummaries,
                ownerProfileOverride);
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

    public static boolean isAuthenticOwnerReply(MessageRecord msg) {
        if (msg == null || !msg.isOutgoing()) {
            return false;
        }
        String origin = MessagesDbTraceReader.normalizeOrigin(msg.origin());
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
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles,
            Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles,
            Map<String, StyleLibraryProfile> styleLibraryProfiles,
            Map<String, String> stickerVisualSummaries,
            String ownerProfileOverride) {

        public ReplayDataset {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
            policyOverrides = policyOverrides == null ? List.of() : List.copyOf(policyOverrides);
            curatedStyleProfiles = curatedStyleProfiles == null ? Map.of() : Map.copyOf(curatedStyleProfiles);
            curatedPragmaticsProfiles =
                    curatedPragmaticsProfiles == null ? Map.of() : Map.copyOf(curatedPragmaticsProfiles);
            styleLibraryProfiles =
                    styleLibraryProfiles == null ? Map.of() : Map.copyOf(styleLibraryProfiles);
            stickerVisualSummaries =
                    stickerVisualSummaries == null ? Map.of() : Map.copyOf(stickerVisualSummaries);
            ownerProfileOverride = ownerProfileOverride == null ? null : ownerProfileOverride.trim();
        }
    }

    private record EnvoyOverlay(
            Map<Long, EnvoyChatSettings> chatSettings,
            List<PolicyOverride> policyOverrides,
            Map<Long, PolicyMode> chatModeOverrides,
            Map<Long, Map<Long, MediaArtifact>> mediaArtifactsByChat,
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles,
            Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles,
            Map<String, StyleLibraryProfile> styleLibraryProfiles,
            Map<String, String> stickerVisualSummaries,
            String ownerProfileOverride) {
        static EnvoyOverlay empty() {
            return new EnvoyOverlay(
                    Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null);
        }
    }
}
