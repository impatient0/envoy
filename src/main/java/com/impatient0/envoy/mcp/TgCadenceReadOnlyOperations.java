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
