package com.impatient0.envoy.mcp;

import java.util.List;
import java.util.Optional;

/**
 * Read-only {@code tg-cadence} {@code /mcp/ro} operations used for passive Honcho sync, inbox polling,
 * cold-start style profile retrieval, and privacy-safe pacing history calibration.
 */
public interface TgCadenceReadOnlyOperations {

    default InboxStatusResponse getInboxStatus() {
        return getInboxStatus(InboxStatusQuery.defaults());
    }

    InboxStatusResponse getInboxStatus(InboxStatusQuery query);

    default ReadChatResponse readChat(long chatId) {
        return readChat(chatId, null, null, null, null);
    }

    ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId);

    default Optional<StyleProfile> getStyleProfile(long chatId) {
        return Optional.empty();
    }

    default Optional<StyleProfile> getStyleProfile(long chatId, Integer maxCandidates) {
        return getStyleProfile(chatId);
    }

    /**
     * Fetches Cadence Protocol {@code v1.7} {@code get_style_profile} with optional lookback,
     * candidate pool cap, and prompt-gap bound (ADR 0012 §2).
     */
    default Optional<StyleProfile> getStyleProfile(
            long chatId, Integer lookbackDays, Integer maxCandidates, Integer maxPromptGapSec) {
        return getStyleProfile(chatId, maxCandidates);
    }

    /**
     * Fetches Cadence Protocol {@code v1.8} {@code get_style_profile} with optional lookback,
     * candidate pool cap, prompt-gap bound, and multi-turn exchange depth ({@code 1..12}, ADR 0013 §1).
     */
    default Optional<StyleProfile> getStyleProfile(
            long chatId,
            Integer lookbackDays,
            Integer maxCandidates,
            Integer maxPromptGapSec,
            Integer maxExchangeTurns) {
        return getStyleProfile(chatId, lookbackDays, maxCandidates, maxPromptGapSec);
    }

    /**
     * Fetches Cadence Protocol {@code v1.8} {@code get_sticker_emoji_context} returning entity-grouped
     * authentic owner sticker and recurring inline-emoji usage occurrences (ADR 0013 §1).
     */
    default StickerEmojiContextResponse getStickerEmojiContext(long chatId) {
        return getStickerEmojiContext(chatId, null, null, null, null, null);
    }

    /**
     * Fetches Cadence Protocol {@code v1.8} {@code get_sticker_emoji_context} with optional sampling bounds
     * (ADR 0013 §1).
     */
    default StickerEmojiContextResponse getStickerEmojiContext(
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

    /**
     * Fetches Cadence Protocol {@code v1.9} {@code get_sticker_emoji_context} with optional sampling bounds
     * including {@code max_reactions} ({@code 1..30}, ADR 0015 §1).
     */
    default StickerEmojiContextResponse getStickerEmojiContext(
            long chatId,
            Integer lookbackDays,
            Integer maxStickers,
            Integer maxEmojis,
            Integer maxReactions,
            Integer samplesPerItem,
            Integer contextMessagesBefore) {
        return StickerEmojiContextResponse.empty(chatId);
    }

    default PacingHistoryResponse getPacingHistory() {
        return getPacingHistory(PacingHistoryQuery.defaults());
    }

    default PacingHistoryResponse getPacingHistory(PacingHistoryQuery query) {
        return new PacingHistoryResponse(
                query != null ? query.since() : null,
                query != null ? query.until() : null,
                false,
                List.of());
    }
}
