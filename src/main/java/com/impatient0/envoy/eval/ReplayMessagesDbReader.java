package com.impatient0.envoy.eval;

import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.runner.ResolvedPragmaticsProfile;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.simulator.MessagesDbTraceReader;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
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
import java.util.Optional;
import java.util.Set;
import org.sqlite.SQLiteConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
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

    private static final TypeReference<List<CuratedStickerEntry>> STICKER_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedEmojiEntry>> EMOJI_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedReactionEntry>> REACTION_LIST_TYPE = new TypeReference<>() {};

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
                envoyOverlay.curatedStyleProfiles(),
                envoyOverlay.curatedPragmaticsProfiles(),
                envoyOverlay.stickerVisualSummaries());
    }

    /**
     * Resolves per-chat Block 2 pragmatics from a loaded {@link ReplayDataset} respecting
     * {@code defaults.style_curator} caps and disabled-sticker filtering (ADR 0014 §2).
     */
    public Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(
            long chatId, ReplayDataset dataset, PolicyCatalog.Defaults.StyleCurator config) {
        if (dataset == null) {
            return Optional.empty();
        }
        return resolvePragmaticsForBlock2(
                dataset.curatedPragmaticsProfiles().get(chatId),
                config,
                dataset.stickerVisualSummaries(),
                jsonMapper);
    }

    /**
     * Resolves a persisted {@link ChatPragmaticsProfile} row into a {@link ResolvedPragmaticsProfile}
     * identically to {@code StickerEmojiPragmaticsService.resolvePragmaticsForBlock2} (ADR 0014 §2).
     */
    public Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(
            ChatPragmaticsProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Map<String, String> stickerVisualSummaries) {
        return resolvePragmaticsForBlock2(row, config, stickerVisualSummaries, jsonMapper);
    }

    public static Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(
            ChatPragmaticsProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Map<String, String> stickerVisualSummaries,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (row == null) {
            return Optional.empty();
        }
        if (config != null) {
            if (!config.pragmaticsEnabled()
                    || (config.model() != null && "none".equalsIgnoreCase(config.model().trim()))) {
                return Optional.empty();
            }
        }
        Optional<CuratedPragmaticsProfile> parsedOpt = parsePersistedPragmaticsProfile(row, jsonMapper);
        if (parsedOpt.isEmpty()) {
            return Optional.empty();
        }
        CuratedPragmaticsProfile parsed = parsedOpt.get();
        int maxStickers = config != null
                ? config.maxStickersPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_STICKERS_PER_CHAT;
        int maxEmojis = config != null
                ? config.maxEmojisPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_EMOJIS_PER_CHAT;
        int maxReactions = config != null
                ? config.maxReactionsPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_REACTIONS_PER_CHAT;

        // ADR 0013 §2-§3, ADR 0014 §2: filter disabled stickers before applying maxStickersPerChat cap.
        List<CuratedStickerEntry> enabledStickers = parsed.stickers().stream()
                .filter(Objects::nonNull)
                .filter(s -> !s.disabled())
                .limit(maxStickers)
                .toList();
        List<CuratedEmojiEntry> cappedEmojis = parsed.emojis().stream()
                .filter(Objects::nonNull)
                .limit(maxEmojis)
                .toList();
        List<CuratedReactionEntry> cappedReactions = parsed.reactions().stream()
                .filter(Objects::nonNull)
                .limit(maxReactions)
                .toList();
        boolean reactionsCurated = row.reactionsJson() != null;

        if (enabledStickers.isEmpty() && cappedEmojis.isEmpty() && cappedReactions.isEmpty() && !reactionsCurated) {
            return Optional.empty();
        }

        Map<String, String> visualMap = stickerVisualSummaries == null ? Map.of() : stickerVisualSummaries;
        List<ResolvedPragmaticsProfile.ResolvedSticker> resolvedStickers = new ArrayList<>(enabledStickers.size());
        for (CuratedStickerEntry sticker : enabledStickers) {
            String visualSummary = sticker.stickerId() == null
                    ? null
                    : visualMap.get(sticker.stickerId().strip());
            resolvedStickers.add(new ResolvedPragmaticsProfile.ResolvedSticker(
                    sticker.stickerId(),
                    sticker.stickerSetName(),
                    sticker.stickerEmoji(),
                    sticker.animated(),
                    sticker.ownerSendCount(),
                    visualSummary,
                    sticker.whenToUse(),
                    sticker.tone()));
        }
        return Optional.of(new ResolvedPragmaticsProfile(
                resolvedStickers, cappedEmojis, cappedReactions, reactionsCurated));
    }

    private static Optional<CuratedPragmaticsProfile> parsePersistedPragmaticsProfile(
            ChatPragmaticsProfile row, JsonMapper jsonMapper) {
        boolean hasStickers = row.stickersJson() != null && !row.stickersJson().isBlank();
        boolean hasEmojis = row.emojisJson() != null && !row.emojisJson().isBlank();
        boolean hasReactions = row.reactionsJson() != null && !row.reactionsJson().isBlank();
        if (!hasStickers && !hasEmojis && !hasReactions) {
            return Optional.empty();
        }
        try {
            List<CuratedStickerEntry> stickers = hasStickers
                    ? jsonMapper.readValue(row.stickersJson(), STICKER_LIST_TYPE)
                    : List.of();
            List<CuratedEmojiEntry> emojis = hasEmojis
                    ? jsonMapper.readValue(row.emojisJson(), EMOJI_LIST_TYPE)
                    : List.of();
            List<CuratedReactionEntry> reactions = hasReactions
                    ? jsonMapper.readValue(row.reactionsJson(), REACTION_LIST_TYPE)
                    : List.of();
            return Optional.of(new CuratedPragmaticsProfile(stickers, emojis, reactions));
        } catch (JacksonException ex) {
            return Optional.empty();
        }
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
        Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles = new LinkedHashMap<>();
        Map<String, String> stickerVisualSummaries = new LinkedHashMap<>();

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
                Set<String> pragCols = readTableColumns(conn, "chat_pragmatics_profiles");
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
                                parseInstant(rs.getString("curated_at")),
                                rs.getInt("pinned") != 0,
                                parseInstant(rs.getString("updated_at")));
                        curatedPragmaticsProfiles.put(chatId, row);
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
                stickerVisualSummaries);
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
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles,
            Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles,
            Map<String, String> stickerVisualSummaries) {

        public ReplayDataset(List<ContactHistory> contacts, int totalMessages) {
            this(contacts, totalMessages, List.of(), Map.of(), Map.of(), Map.of());
        }

        public ReplayDataset(
                List<ContactHistory> contacts,
                int totalMessages,
                List<PolicyOverride> policyOverrides) {
            this(contacts, totalMessages, policyOverrides, Map.of(), Map.of(), Map.of());
        }

        public ReplayDataset(
                List<ContactHistory> contacts,
                int totalMessages,
                List<PolicyOverride> policyOverrides,
                Map<Long, ResolvedStyleProfile> curatedStyleProfiles) {
            this(contacts, totalMessages, policyOverrides, curatedStyleProfiles, Map.of(), Map.of());
        }

        public ReplayDataset {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
            policyOverrides = policyOverrides == null ? List.of() : List.copyOf(policyOverrides);
            curatedStyleProfiles = curatedStyleProfiles == null ? Map.of() : Map.copyOf(curatedStyleProfiles);
            curatedPragmaticsProfiles =
                    curatedPragmaticsProfiles == null ? Map.of() : Map.copyOf(curatedPragmaticsProfiles);
            stickerVisualSummaries =
                    stickerVisualSummaries == null ? Map.of() : Map.copyOf(stickerVisualSummaries);
        }
    }

    private record EnvoyChatSettings(List<String> tags, PolicyMode legacyModeOverride) {}

    private record EnvoyOverlay(
            Map<Long, EnvoyChatSettings> chatSettings,
            List<PolicyOverride> policyOverrides,
            Map<Long, PolicyMode> chatModeOverrides,
            Map<Long, Map<Long, MediaArtifact>> mediaArtifactsByChat,
            Map<Long, ResolvedStyleProfile> curatedStyleProfiles,
            Map<Long, ChatPragmaticsProfile> curatedPragmaticsProfiles,
            Map<String, String> stickerVisualSummaries) {
        static EnvoyOverlay empty() {
            return new EnvoyOverlay(
                    Map.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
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
