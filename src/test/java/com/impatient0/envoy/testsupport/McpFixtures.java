package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import java.util.List;

/**
 * Test-only builders and defaults for {@code com.impatient0.envoy.mcp} wire DTO records,
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class McpFixtures {

    private McpFixtures() {}

    public static InboxDialogSummaryBuilder inboxDialogSummary(long chatId) {
        return new InboxDialogSummaryBuilder(chatId);
    }

    public static InboxDialogSummary inboxDialogSummary(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean hasPendingOutbound,
            boolean humanActiveInChatRecently,
            Long lastHumanMessageAt,
            Long lastMessageAt,
            Boolean lastMessageOutgoing,
            String lastMessageOrigin,
            String lastMessagePreview) {
        return new InboxDialogSummary(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                hasPendingOutbound,
                humanActiveInChatRecently,
                lastHumanMessageAt,
                lastMessageAt,
                lastMessageOutgoing,
                lastMessageOrigin,
                lastMessagePreview,
                null,
                null);
    }

    public static MediaMetadata mediaMetadata(
            Double durationSec,
            String fileName,
            String mimeType,
            String stickerEmoji,
            Long sizeBytes) {
        return new MediaMetadata(durationSec, fileName, mimeType, stickerEmoji, sizeBytes, null, null, null);
    }

    public static ReadChatResponseBuilder readChatResponse(long chatId) {
        return new ReadChatResponseBuilder(chatId);
    }

    public static ReadChatResponse readChatResponse(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean humanActiveInChatRecently,
            OutboundJobRecord activeOutboundJob,
            AbortedDraftSummary lastAbortedDraft,
            List<MessageRecord> messages,
            boolean hasMore,
            Long nextBeforeMsgId,
            Long nextAfterMsgId) {
        return new ReadChatResponse(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                humanActiveInChatRecently,
                null,
                activeOutboundJob,
                lastAbortedDraft,
                messages,
                hasMore,
                nextBeforeMsgId,
                nextAfterMsgId,
                false,
                null,
                false,
                null,
                null,
                null);
    }

    public static ReadChatResponse readChatResponse(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean humanActiveInChatRecently,
            Long lastHumanMessageAt,
            OutboundJobRecord activeOutboundJob,
            AbortedDraftSummary lastAbortedDraft,
            List<MessageRecord> messages,
            boolean hasMore,
            Long nextBeforeMsgId,
            Long nextAfterMsgId,
            boolean daemonInChat,
            Long lastDaemonInChatAt) {
        return new ReadChatResponse(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                humanActiveInChatRecently,
                lastHumanMessageAt,
                activeOutboundJob,
                lastAbortedDraft,
                messages,
                hasMore,
                nextBeforeMsgId,
                nextAfterMsgId,
                daemonInChat,
                lastDaemonInChatAt,
                false,
                null,
                null,
                null);
    }

    public static ReadChatResponse readChatResponse(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean humanActiveInChatRecently,
            Long lastHumanMessageAt,
            OutboundJobRecord activeOutboundJob,
            AbortedDraftSummary lastAbortedDraft,
            List<MessageRecord> messages,
            boolean hasMore,
            Long nextBeforeMsgId,
            Long nextAfterMsgId,
            boolean daemonInChat,
            Long lastDaemonInChatAt,
            boolean daemonTyping,
            String motorPhase,
            Double viewportHoldRemainingSec) {
        return new ReadChatResponse(
                chatId,
                displayName,
                username,
                onlineStatus,
                lastSeen,
                isTyping,
                unreadCount,
                humanActiveInChatRecently,
                lastHumanMessageAt,
                activeOutboundJob,
                lastAbortedDraft,
                messages,
                hasMore,
                nextBeforeMsgId,
                nextAfterMsgId,
                daemonInChat,
                lastDaemonInChatAt,
                daemonTyping,
                motorPhase,
                viewportHoldRemainingSec,
                null);
    }

    public static StickerEmojiContextResponse stickerEmojiContext(
            long chatId,
            int sampleSizeStickerMsgs,
            Long latestOwnerMsgId,
            List<StickerEmojiContextResponse.StickerContextEntry> stickers,
            List<StickerEmojiContextResponse.EmojiContextEntry> emojis) {
        return new StickerEmojiContextResponse(
                chatId,
                sampleSizeStickerMsgs,
                0,
                latestOwnerMsgId,
                stickers,
                emojis,
                List.of());
    }

    public static StyleCandidateMessage styleCandidateMessage(
            long msgId,
            String role,
            long timestamp,
            String text,
            Long replyToMsgId,
            String mediaType,
            String stickerEmoji,
            List<MessageReaction> reactions) {
        return new StyleCandidateMessage(
                msgId,
                role,
                timestamp,
                text,
                replyToMsgId,
                mediaType,
                stickerEmoji,
                null,
                null,
                null,
                reactions);
    }

    public static final class InboxDialogSummaryBuilder {
        private final long chatId;
        private String displayName = "Contact";
        private String username;
        private String onlineStatus = "offline";
        private Long lastSeen;
        private boolean isTyping;
        private int unreadCount;
        private boolean hasPendingOutbound;
        private boolean humanActiveInChatRecently;
        private Long lastHumanMessageAt;
        private Long lastMessageAt;
        private Boolean lastMessageOutgoing;
        private String lastMessageOrigin;
        private String lastMessagePreview;
        private Long volumeChars;
        private Long volumeMinMsgId;

        private InboxDialogSummaryBuilder(long chatId) {
            this.chatId = chatId;
        }

        public InboxDialogSummaryBuilder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public InboxDialogSummaryBuilder username(String username) {
            this.username = username;
            return this;
        }

        public InboxDialogSummaryBuilder onlineStatus(String onlineStatus) {
            this.onlineStatus = onlineStatus;
            return this;
        }

        public InboxDialogSummaryBuilder lastSeen(Long lastSeen) {
            this.lastSeen = lastSeen;
            return this;
        }

        public InboxDialogSummaryBuilder typing(boolean isTyping) {
            this.isTyping = isTyping;
            return this;
        }

        public InboxDialogSummaryBuilder unreadCount(int unreadCount) {
            this.unreadCount = unreadCount;
            return this;
        }

        public InboxDialogSummaryBuilder hasPendingOutbound(boolean hasPendingOutbound) {
            this.hasPendingOutbound = hasPendingOutbound;
            return this;
        }

        public InboxDialogSummaryBuilder humanActiveInChatRecently(boolean humanActiveInChatRecently) {
            this.humanActiveInChatRecently = humanActiveInChatRecently;
            return this;
        }

        public InboxDialogSummaryBuilder lastHumanMessageAt(Long lastHumanMessageAt) {
            this.lastHumanMessageAt = lastHumanMessageAt;
            return this;
        }

        public InboxDialogSummaryBuilder lastMessage(
                Long lastMessageAt, Boolean outgoing, String origin, String preview) {
            this.lastMessageAt = lastMessageAt;
            this.lastMessageOutgoing = outgoing;
            this.lastMessageOrigin = origin;
            this.lastMessagePreview = preview;
            return this;
        }

        public InboxDialogSummaryBuilder volume(Long volumeChars, Long volumeMinMsgId) {
            this.volumeChars = volumeChars;
            this.volumeMinMsgId = volumeMinMsgId;
            return this;
        }

        public InboxDialogSummary build() {
            return new InboxDialogSummary(
                    chatId,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    hasPendingOutbound,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    lastMessageAt,
                    lastMessageOutgoing,
                    lastMessageOrigin,
                    lastMessagePreview,
                    volumeChars,
                    volumeMinMsgId);
        }
    }

    public static final class ReadChatResponseBuilder {
        private final long chatId;
        private String displayName = "Contact";
        private String username;
        private String onlineStatus = "offline";
        private Long lastSeen;
        private boolean isTyping;
        private int unreadCount;
        private boolean humanActiveInChatRecently;
        private Long lastHumanMessageAt;
        private OutboundJobRecord activeOutboundJob;
        private AbortedDraftSummary lastAbortedDraft;
        private List<MessageRecord> messages = List.of();
        private boolean hasMore;
        private Long nextBeforeMsgId;
        private Long nextAfterMsgId;
        private boolean daemonInChat;
        private Long lastDaemonInChatAt;
        private boolean daemonTyping;
        private String motorPhase;
        private Double viewportHoldRemainingSec;
        private Long humanTakeoverUntil;

        private ReadChatResponseBuilder(long chatId) {
            this.chatId = chatId;
        }

        public ReadChatResponseBuilder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public ReadChatResponseBuilder username(String username) {
            this.username = username;
            return this;
        }

        public ReadChatResponseBuilder onlineStatus(String onlineStatus) {
            this.onlineStatus = onlineStatus;
            return this;
        }

        public ReadChatResponseBuilder lastSeen(Long lastSeen) {
            this.lastSeen = lastSeen;
            return this;
        }

        public ReadChatResponseBuilder typing(boolean isTyping) {
            this.isTyping = isTyping;
            return this;
        }

        public ReadChatResponseBuilder unreadCount(int unreadCount) {
            this.unreadCount = unreadCount;
            return this;
        }

        public ReadChatResponseBuilder humanActiveInChatRecently(boolean humanActiveInChatRecently) {
            this.humanActiveInChatRecently = humanActiveInChatRecently;
            return this;
        }

        public ReadChatResponseBuilder lastHumanMessageAt(Long lastHumanMessageAt) {
            this.lastHumanMessageAt = lastHumanMessageAt;
            return this;
        }

        public ReadChatResponseBuilder activeOutboundJob(OutboundJobRecord activeOutboundJob) {
            this.activeOutboundJob = activeOutboundJob;
            return this;
        }

        public ReadChatResponseBuilder lastAbortedDraft(AbortedDraftSummary lastAbortedDraft) {
            this.lastAbortedDraft = lastAbortedDraft;
            return this;
        }

        public ReadChatResponseBuilder messages(List<MessageRecord> messages) {
            this.messages = messages;
            return this;
        }

        public ReadChatResponseBuilder pagination(boolean hasMore, Long nextBeforeMsgId, Long nextAfterMsgId) {
            this.hasMore = hasMore;
            this.nextBeforeMsgId = nextBeforeMsgId;
            this.nextAfterMsgId = nextAfterMsgId;
            return this;
        }

        public ReadChatResponseBuilder daemonActivity(
                boolean daemonInChat,
                Long lastDaemonInChatAt,
                boolean daemonTyping,
                String motorPhase,
                Double viewportHoldRemainingSec) {
            this.daemonInChat = daemonInChat;
            this.lastDaemonInChatAt = lastDaemonInChatAt;
            this.daemonTyping = daemonTyping;
            this.motorPhase = motorPhase;
            this.viewportHoldRemainingSec = viewportHoldRemainingSec;
            return this;
        }

        public ReadChatResponseBuilder humanTakeoverUntil(Long humanTakeoverUntil) {
            this.humanTakeoverUntil = humanTakeoverUntil;
            return this;
        }

        public ReadChatResponse build() {
            return new ReadChatResponse(
                    chatId,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    activeOutboundJob,
                    lastAbortedDraft,
                    messages,
                    hasMore,
                    nextBeforeMsgId,
                    nextAfterMsgId,
                    daemonInChat,
                    lastDaemonInChatAt,
                    daemonTyping,
                    motorPhase,
                    viewportHoldRemainingSec,
                    humanTakeoverUntil);
        }
    }
}
