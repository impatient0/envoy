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
     * (Cadence Protocol v1.6 / v1.11 §4.3, ADR 0011 §1, ADR 0020 §3).
     */
    OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed);

    /**
     * Enqueues a reaction update on {@code /mcp/dialog}
     * (Cadence Protocol v1.1 / v1.11 §4.3, ADR 0020 §3).
     */
    OutboundJobQueuedResponse sendReaction(
            long msgId,
            String emoji,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed);

    /**
     * Enqueues a single sticker delivery on {@code /mcp/dialog} with optional runner-injected
     * viewport hold, offline linger, reading pause, and media ingestion speed
     * (Cadence Protocol v1.8 / v1.11 §4.3, ADR 0013 §1, ADR 0020 §3).
     */
    OutboundJobQueuedResponse sendSticker(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed);

    OutboundJobQueuedResponse editMessage(long msgId, String text);

    OutboundJobQueuedResponse deleteMessage(long msgId);

    /**
     * Marks messages read up to {@code upToMsgId} with optional runner-injected viewport hold,
     * offline linger, pre-send typing indicator, ingestion typing delay, and media ingestion speed
     * (Cadence Protocol v1.3 / v1.11 §4.3, ADR 0020 §3).
     */
    OutboundJobQueuedResponse markAsRead(
            long upToMsgId,
            Double holdInChatSec,
            Double offlineDelaySec,
            Boolean startTyping,
            Double typingDelaySec,
            Double mediaIngestionSpeed);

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
