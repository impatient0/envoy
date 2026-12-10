package com.impatient0.envoy.mcp;

import io.modelcontextprotocol.client.McpSyncClient;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * Static {@code /mcp/ro} read-only client used for passive Honcho sync and inbox inspection (ADR 0002 §2).
 * Lazily initializes on first use so Spring contexts boot cleanly without live {@code tg-cadence}.
 */
public class TgCadenceReadOnlyClient implements TgCadenceReadOnlyOperations, AutoCloseable {

    private final JsonMapper jsonMapper;
    private final McpTransportSupport.ManagedMcpSession session;

    public TgCadenceReadOnlyClient(TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.session = new McpTransportSupport.ManagedMcpSession(
                "TgCadenceReadOnlyClient", () -> openReadOnlyClient(properties, this.jsonMapper));
    }

    TgCadenceReadOnlyClient(JsonMapper jsonMapper, Supplier<McpSyncClient> clientOpener) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.session = new McpTransportSupport.ManagedMcpSession("TgCadenceReadOnlyClient", clientOpener);
    }

    @Override
    public InboxStatusResponse getInboxStatus() {
        return getInboxStatus(InboxStatusQuery.defaults());
    }

    @Override
    public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
        InboxStatusQuery effective = query == null ? InboxStatusQuery.defaults() : query;
        InboxStatusQuery.validateVolumeWindowDays(effective.volumeWindowDays());
        Map<String, Object> args = new HashMap<>();
        putIfNonNull(args, "limit", effective.limit());
        putIfNonNull(args, "cursor", effective.cursor());
        putIfNonNull(args, "unread_only", effective.unreadOnly());
        putIfNonNull(args, "chat_ids", effective.chatIds());
        putIfNonNull(args, "since", effective.since());
        putIfNonNull(args, "include_preview", effective.includePreview());
        putIfNonNull(args, "preview_chars", effective.previewChars());
        // ADR 0010 §5 / Cadence Protocol v1.5 §4.2: opt-in rolling volume window; omit when null so non-Dashboard callers pay zero SQL cost.
        putIfNonNull(args, "volume_window_days", effective.volumeWindowDays());
        return session.executeWithStaleSessionRetry(
                "get_inbox_status",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "get_inbox_status", args, InboxStatusResponse.class));
    }

    @Override
    public ReadChatResponse readChat(long chatId) {
        return readChat(chatId, null, null, null, null);
    }

    @Override
    public ReadChatResponse readChat(
            long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        putIfNonNull(args, "limit", limit);
        putIfNonNull(args, "before_msg_id", beforeMsgId);
        putIfNonNull(args, "around_msg_id", aroundMsgId);
        putIfNonNull(args, "after_msg_id", afterMsgId);
        return session.executeWithStaleSessionRetry(
                "read_chat",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "read_chat", args, ReadChatResponse.class));
    }

    @Override
    public Optional<StyleProfile> getStyleProfile(long chatId) {
        return getStyleProfile(chatId, null, null, null, null);
    }

    @Override
    public Optional<StyleProfile> getStyleProfile(long chatId, Integer maxCandidates) {
        return getStyleProfile(chatId, null, maxCandidates, null, null);
    }

    @Override
    public Optional<StyleProfile> getStyleProfile(
            long chatId, Integer lookbackDays, Integer maxCandidates, Integer maxPromptGapSec) {
        return getStyleProfile(chatId, lookbackDays, maxCandidates, maxPromptGapSec, null);
    }

    @Override
    public Optional<StyleProfile> getStyleProfile(
            long chatId,
            Integer lookbackDays,
            Integer maxCandidates,
            Integer maxPromptGapSec,
            Integer maxExchangeTurns) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        // Cadence Protocol v1.7/v1.8 §4.2 (ADR 0013 §1): enforce documented parameter bounds fail-fast on the client.
        if (lookbackDays != null && (lookbackDays < 1 || lookbackDays > 365)) {
            throw new IllegalArgumentException("lookbackDays must be in [1, 365]");
        }
        if (maxCandidates != null && (maxCandidates < 1 || maxCandidates > 100)) {
            throw new IllegalArgumentException("maxCandidates must be in [1, 100]");
        }
        if (maxPromptGapSec != null && (maxPromptGapSec < 60 || maxPromptGapSec > 86400)) {
            throw new IllegalArgumentException("maxPromptGapSec must be in [60, 86400]");
        }
        if (maxExchangeTurns != null && (maxExchangeTurns < 1 || maxExchangeTurns > 12)) {
            throw new IllegalArgumentException("maxExchangeTurns must be in [1, 12]");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        putIfNonNull(args, "lookback_days", lookbackDays);
        putIfNonNull(args, "max_candidates", maxCandidates);
        putIfNonNull(args, "max_prompt_gap_sec", maxPromptGapSec);
        putIfNonNull(args, "max_exchange_turns", maxExchangeTurns);
        return session.executeWithStaleSessionRetry(
                "get_style_profile",
                client -> McpTransportSupport.callOptionalTool(
                        client, jsonMapper, "get_style_profile", args, StyleProfile.class));
    }

    @Override
    public StickerEmojiContextResponse getStickerEmojiContext(long chatId) {
        return getStickerEmojiContext(chatId, null, null, null, null, null, null);
    }

    @Override
    public StickerEmojiContextResponse getStickerEmojiContext(
            long chatId,
            Integer lookbackDays,
            Integer maxStickers,
            Integer maxEmojis,
            Integer samplesPerItem,
            Integer contextMessagesBefore) {
        return getStickerEmojiContext(
                chatId,
                lookbackDays,
                maxStickers,
                maxEmojis,
                null,
                samplesPerItem,
                contextMessagesBefore);
    }

    @Override
    public StickerEmojiContextResponse getStickerEmojiContext(
            long chatId,
            Integer lookbackDays,
            Integer maxStickers,
            Integer maxEmojis,
            Integer maxReactions,
            Integer samplesPerItem,
            Integer contextMessagesBefore) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        // Cadence Protocol v1.8/v1.9 §4.2 (ADR 0013 §1, ADR 0015 §1): enforce documented parameter bounds fail-fast on the client.
        if (lookbackDays != null && (lookbackDays < 1 || lookbackDays > 365)) {
            throw new IllegalArgumentException("lookbackDays must be in [1, 365]");
        }
        if (maxStickers != null && (maxStickers < 1 || maxStickers > 50)) {
            throw new IllegalArgumentException("maxStickers must be in [1, 50]");
        }
        if (maxEmojis != null && (maxEmojis < 1 || maxEmojis > 30)) {
            throw new IllegalArgumentException("maxEmojis must be in [1, 30]");
        }
        if (maxReactions != null && (maxReactions < 1 || maxReactions > 30)) {
            throw new IllegalArgumentException("maxReactions must be in [1, 30]");
        }
        if (samplesPerItem != null && (samplesPerItem < 1 || samplesPerItem > 10)) {
            throw new IllegalArgumentException("samplesPerItem must be in [1, 10]");
        }
        if (contextMessagesBefore != null && (contextMessagesBefore < 0 || contextMessagesBefore > 10)) {
            throw new IllegalArgumentException("contextMessagesBefore must be in [0, 10]");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        putIfNonNull(args, "lookback_days", lookbackDays);
        putIfNonNull(args, "max_stickers", maxStickers);
        putIfNonNull(args, "max_emojis", maxEmojis);
        putIfNonNull(args, "max_reactions", maxReactions);
        putIfNonNull(args, "samples_per_item", samplesPerItem);
        putIfNonNull(args, "context_messages_before", contextMessagesBefore);
        return session.executeWithStaleSessionRetry(
                "get_sticker_emoji_context",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "get_sticker_emoji_context", args, StickerEmojiContextResponse.class));
    }

    @Override
    public PacingHistoryResponse getPacingHistory() {
        return getPacingHistory(PacingHistoryQuery.defaults());
    }

    @Override
    public PacingHistoryResponse getPacingHistory(PacingHistoryQuery query) {
        PacingHistoryQuery effective = query == null ? PacingHistoryQuery.defaults() : query;
        Map<String, Object> args = new HashMap<>();
        putIfNonNull(args, "chat_ids", effective.chatIds());
        putIfNonNull(args, "since", effective.since());
        putIfNonNull(args, "until", effective.until());
        putIfNonNull(args, "max_chats", effective.maxChats());
        putIfNonNull(args, "max_messages_per_chat", effective.maxMessagesPerChat());
        putIfNonNull(args, "max_total_messages", effective.maxTotalMessages());
        // ADR 0008 §2 / Cadence Protocol v1.4 §4.2: privacy-safe /mcp/ro timing history without plaintext.
        return session.executeWithStaleSessionRetry(
                "get_pacing_history",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "get_pacing_history", args, PacingHistoryResponse.class));
    }

    private static McpSyncClient openReadOnlyClient(TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        if (!properties.hasRoToken()) {
            throw new IllegalStateException(
                    "envoy.tg-cadence.ro-token (TG_CADENCE_RO_TOKEN) is not configured");
        }
        String mcpRoUrl = McpTransportSupport.joinEndpointUrl(properties.baseUrl(), "/mcp/ro");
        return McpTransportSupport.openClient(
                mcpRoUrl,
                properties.roToken(),
                jsonMapper,
                properties.connectTimeout(),
                properties.requestTimeout());
    }

    @PreDestroy
    @Override
    public void close() {
        session.close();
    }

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
