package com.impatient0.envoy.mcp;

import java.util.Optional;

/**
 * Read-only {@code tg-cadence} {@code /mcp/ro} operations used for passive Honcho sync, inbox polling,
 * and cold-start style profile retrieval.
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

    default Optional<StyleProfile> getStyleProfile(long chatId, Integer maxSamples) {
        return getStyleProfile(chatId);
    }
}
