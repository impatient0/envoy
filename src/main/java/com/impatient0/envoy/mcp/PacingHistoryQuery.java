package com.impatient0.envoy.mcp;

import java.util.List;

/**
 * Optional filter and bounding arguments for {@code get_pacing_history} on {@code /mcp/ro}
 * (ADR 0008 §2, Cadence Protocol v1.4 §4.2).
 */
public record PacingHistoryQuery(
        List<Long> chatIds,
        Long since,
        Long until,
        Integer maxChats,
        Integer maxMessagesPerChat,
        Integer maxTotalMessages) {

    public static final int MAX_CHAT_IDS = 100;
    public static final int MAX_CHATS_LIMIT = 100;
    public static final int MAX_MESSAGES_PER_CHAT_LIMIT = 2000;
    public static final int MAX_TOTAL_MESSAGES_LIMIT = 25000;

    public PacingHistoryQuery {
        if (chatIds != null) {
            if (chatIds.size() > MAX_CHAT_IDS) {
                throw new IllegalArgumentException(
                        "chatIds size must not exceed " + MAX_CHAT_IDS + ": " + chatIds.size());
            }
            for (Long chatId : chatIds) {
                if (chatId == null || chatId <= 0) {
                    throw new IllegalArgumentException("chatIds entries must be positive: " + chatId);
                }
            }
            chatIds = List.copyOf(chatIds);
        }
        if (since != null && since < 0) {
            throw new IllegalArgumentException("since must be non-negative: " + since);
        }
        if (until != null && until < 0) {
            throw new IllegalArgumentException("until must be non-negative: " + until);
        }
        if (since != null && until != null && until < since) {
            throw new IllegalArgumentException("until (" + until + ") must not be less than since (" + since + ")");
        }
        if (maxChats != null && (maxChats < 1 || maxChats > MAX_CHATS_LIMIT)) {
            throw new IllegalArgumentException(
                    "maxChats must be in [1, " + MAX_CHATS_LIMIT + "]: " + maxChats);
        }
        if (maxMessagesPerChat != null
                && (maxMessagesPerChat < 1 || maxMessagesPerChat > MAX_MESSAGES_PER_CHAT_LIMIT)) {
            throw new IllegalArgumentException(
                    "maxMessagesPerChat must be in [1, "
                            + MAX_MESSAGES_PER_CHAT_LIMIT
                            + "]: "
                            + maxMessagesPerChat);
        }
        if (maxTotalMessages != null && (maxTotalMessages < 1 || maxTotalMessages > MAX_TOTAL_MESSAGES_LIMIT)) {
            throw new IllegalArgumentException(
                    "maxTotalMessages must be in [1, "
                            + MAX_TOTAL_MESSAGES_LIMIT
                            + "]: "
                            + maxTotalMessages);
        }
    }

    public static PacingHistoryQuery defaults() {
        return new PacingHistoryQuery(null, null, null, null, null, null);
    }

    public static PacingHistoryQuery forChat(long chatId) {
        return new PacingHistoryQuery(List.of(chatId), null, null, null, null, null);
    }

    public static PacingHistoryQuery forChat(
            long chatId, Long since, Long until, Integer maxMessagesPerChat) {
        return new PacingHistoryQuery(List.of(chatId), since, until, null, maxMessagesPerChat, null);
    }

    public static PacingHistoryQuery forChats(
            List<Long> chatIds,
            Long since,
            Long until,
            Integer maxMessagesPerChat,
            Integer maxTotalMessages) {
        return new PacingHistoryQuery(chatIds, since, until, null, maxMessagesPerChat, maxTotalMessages);
    }

    public static PacingHistoryQuery recentChats(
            Long since,
            Long until,
            Integer maxChats,
            Integer maxMessagesPerChat,
            Integer maxTotalMessages) {
        return new PacingHistoryQuery(null, since, until, maxChats, maxMessagesPerChat, maxTotalMessages);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private List<Long> chatIds;
        private Long since;
        private Long until;
        private Integer maxChats;
        private Integer maxMessagesPerChat;
        private Integer maxTotalMessages;

        private Builder() {}

        public Builder chatIds(List<Long> chatIds) {
            this.chatIds = chatIds;
            return this;
        }

        public Builder chatId(long chatId) {
            this.chatIds = List.of(chatId);
            return this;
        }

        public Builder since(Long since) {
            this.since = since;
            return this;
        }

        public Builder until(Long until) {
            this.until = until;
            return this;
        }

        public Builder maxChats(Integer maxChats) {
            this.maxChats = maxChats;
            return this;
        }

        public Builder maxMessagesPerChat(Integer maxMessagesPerChat) {
            this.maxMessagesPerChat = maxMessagesPerChat;
            return this;
        }

        public Builder maxTotalMessages(Integer maxTotalMessages) {
            this.maxTotalMessages = maxTotalMessages;
            return this;
        }

        public PacingHistoryQuery build() {
            return new PacingHistoryQuery(
                    chatIds, since, until, maxChats, maxMessagesPerChat, maxTotalMessages);
        }
    }
}
