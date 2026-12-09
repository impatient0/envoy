package com.impatient0.envoy.mcp;

import java.util.List;

/**
 * Single-chat {@code /mcp/dialog} client contract implemented by {@link DialogMcpClient} (ADR 0002 §2).
 */
public interface DialogClient extends AutoCloseable {

    ReadChatResponse readChat();

    ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId);

    SearchChatHistoryResponse searchChatHistory(String query, Integer limit);

    /**
     * Enqueues structured per-bubble message delivery on {@code /mcp/dialog}
     * (Cadence Protocol v1.6 §4.3, ADR 0011 §1).
     */
    OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles, Boolean markRead, Double patience);

    default OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec) {
        return sendMessage(bubbles, markRead, patience);
    }

    default OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec) {
        return sendMessage(bubbles, markRead, patience, holdInChatSec, offlineDelaySec);
    }

    OutboundJobQueuedResponse sendReaction(long msgId, String emoji, Boolean markRead, Double patience);

    default OutboundJobQueuedResponse sendReaction(
            long msgId,
            String emoji,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec) {
        return sendReaction(msgId, emoji, markRead, patience);
    }

    /**
     * Enqueues a single sticker delivery on {@code /mcp/dialog} (Cadence Protocol v1.8 §4.3, ADR 0013 §1).
     */
    default OutboundJobQueuedResponse sendSticker(String stickerId) {
        return sendSticker(stickerId, null, null, null, null, null);
    }

    /**
     * Enqueues a single sticker delivery on {@code /mcp/dialog} (Cadence Protocol v1.8 §4.3, ADR 0013 §1).
     */
    default OutboundJobQueuedResponse sendSticker(
            String stickerId, Long replyToMsgId, Boolean markRead, Double patience) {
        return sendSticker(stickerId, replyToMsgId, markRead, patience, null, null);
    }

    /**
     * Enqueues a single sticker delivery on {@code /mcp/dialog} with optional runner-injected
     * viewport hold and offline linger timing (Cadence Protocol v1.8 §4.3, ADR 0013 §1).
     */
    default OutboundJobQueuedResponse sendSticker(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec) {
        throw new UnsupportedOperationException("sendSticker is not implemented by " + getClass().getName());
    }

    OutboundJobQueuedResponse editMessage(long msgId, String text);

    OutboundJobQueuedResponse deleteMessage(long msgId);

    OutboundJobQueuedResponse markAsRead(long upToMsgId);

    default OutboundJobQueuedResponse markAsRead(
            long upToMsgId, Double holdInChatSec, Double offlineDelaySec) {
        return markAsRead(upToMsgId);
    }

    default OutboundJobQueuedResponse markAsRead(
            long upToMsgId, Double holdInChatSec, Double offlineDelaySec, Boolean startTyping) {
        return markAsRead(upToMsgId, holdInChatSec, offlineDelaySec);
    }

    /**
     * Marks messages read up to {@code upToMsgId} with optional runner-injected viewport hold,
     * offline linger, pre-send typing indicator, and char-scaled read-beat delay (Cadence Protocol v1.3 §4.3).
     */
    default OutboundJobQueuedResponse markAsRead(
            long upToMsgId,
            Double holdInChatSec,
            Double offlineDelaySec,
            Boolean startTyping,
            Double typingDelaySec) {
        return markAsRead(upToMsgId, holdInChatSec, offlineDelaySec, startTyping);
    }

    /**
     * Runner-internal viewport hold trim/close operation (never exposed to LLM toolpacks;
     * Cadence Protocol v1.1 §4.3, ADR 0005 §1).
     */
    default LeaveChatResponse leaveChat() {
        return leaveChat(null, null);
    }

    /**
     * Runner-internal viewport hold trim/close operation with explicit hold/offline timing
     * (Cadence Protocol v1.1 §4.3, §5).
     */
    default LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
        return new LeaveChatResponse("closed", 0L, false);
    }

    /**
     * Runner-internal mechanical job cancellation & viewport close (never exposed to LLM toolpacks;
     * Cadence Protocol v1.2 §4.3, ADR 0006 §1).
     */
    default CancelOutboundJobsResponse cancelOutboundJobs() {
        return cancelOutboundJobs(null);
    }

    /**
     * Runner-internal mechanical job cancellation & viewport close (never exposed to LLM toolpacks;
     * Cadence Protocol v1.2 §4.3, ADR 0006 §1).
     */
    CancelOutboundJobsResponse cancelOutboundJobs(String reason);

    OutboundJobRecord getJobStatus(String jobId);

    @Override
    void close();
}
