package com.impatient0.envoy.mcp;

import io.modelcontextprotocol.client.McpSyncClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Per-dialog MCP client bound to a single-chat {@code /mcp/dialog} Bearer token (ADR 0002 §2).
 * Notice that zero {@code /mcp/dialog} tools accept a {@code chat_id} argument.
 */
public final class DialogMcpClient implements DialogClient {

    private final McpSyncClient client;
    private final JsonMapper jsonMapper;

    DialogMcpClient(McpSyncClient client, JsonMapper jsonMapper) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public ReadChatResponse readChat() {
        return readChat(null, null, null, null);
    }

    public ReadChatResponse readChat(
            Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
        Map<String, Object> args = new HashMap<>();
        putIfNonNull(args, "limit", limit);
        putIfNonNull(args, "before_msg_id", beforeMsgId);
        putIfNonNull(args, "around_msg_id", aroundMsgId);
        putIfNonNull(args, "after_msg_id", afterMsgId);
        return McpTransportSupport.callTool(
                client, jsonMapper, "read_chat", args, ReadChatResponse.class);
    }

    public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
        Objects.requireNonNull(query, "query must not be null");
        Map<String, Object> args = new HashMap<>();
        args.put("query", query);
        putIfNonNull(args, "limit", limit);
        return McpTransportSupport.callTool(
                client, jsonMapper, "search_chat_history", args, SearchChatHistoryResponse.class);
    }

    @Override
    public OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        Objects.requireNonNull(bubbles, "bubbles must not be null");
        if (bubbles.isEmpty()) {
            throw new IllegalArgumentException("bubbles must not be empty");
        }
        List<OutboundBubble> validatedBubbles = new ArrayList<>(bubbles.size());
        for (OutboundBubble bubble : bubbles) {
            validatedBubbles.add(Objects.requireNonNull(bubble, "bubbles entries must not be null"));
        }
        validateNonNegativeDuration(holdInChatSec, "holdInChatSec");
        validateNonNegativeDuration(offlineDelaySec, "offlineDelaySec");
        validateNonNegativeDuration(typingCreditSec, "typingCreditSec");
        validateNonNegativeDuration(readingPauseSec, "readingPauseSec");
        validatePositiveNumber(mediaIngestionSpeed, "mediaIngestionSpeed");
        Map<String, Object> args = new HashMap<>();
        // Cadence Protocol v1.6 §4.3 / ADR 0011 §1: structured per-bubble quote-replies replace top-level text/reply_to_msg_id.
        args.put("bubbles", List.copyOf(validatedBubbles));
        putIfNonNull(args, "mark_read", markRead);
        putIfNonNull(args, "patience", patience);
        // Cadence Protocol v1.1 / v1.11 §4.3 / ADR 0005 §1 / ADR 0020 §3: runner-injected survival hold, offline linger,
        // typing credit, universal reading pause, and media ingestion speed.
        putIfNonNull(args, "hold_in_chat_sec", holdInChatSec);
        putIfNonNull(args, "offline_delay_sec", offlineDelaySec);
        putIfNonNull(args, "typing_credit_sec", typingCreditSec);
        putIfNonNull(args, "reading_pause_sec", readingPauseSec);
        putIfNonNull(args, "media_ingestion_speed", mediaIngestionSpeed);
        return McpTransportSupport.callTool(
                client, jsonMapper, "send_message", args, OutboundJobQueuedResponse.class);
    }

    @Override
    public OutboundJobQueuedResponse sendReaction(
            long msgId,
            String emoji,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        validateNonNegativeDuration(holdInChatSec, "holdInChatSec");
        validateNonNegativeDuration(offlineDelaySec, "offlineDelaySec");
        validateNonNegativeDuration(readingPauseSec, "readingPauseSec");
        validatePositiveNumber(mediaIngestionSpeed, "mediaIngestionSpeed");
        Map<String, Object> args = new HashMap<>();
        args.put("msg_id", msgId);
        // Explicitly allow null emoji to clear an existing reaction on tg-cadence.
        args.put("emoji", emoji);
        putIfNonNull(args, "mark_read", markRead);
        putIfNonNull(args, "patience", patience);
        putIfNonNull(args, "hold_in_chat_sec", holdInChatSec);
        putIfNonNull(args, "offline_delay_sec", offlineDelaySec);
        putIfNonNull(args, "reading_pause_sec", readingPauseSec);
        putIfNonNull(args, "media_ingestion_speed", mediaIngestionSpeed);
        return McpTransportSupport.callTool(
                client, jsonMapper, "send_reaction", args, OutboundJobQueuedResponse.class);
    }

    @Override
    public OutboundJobQueuedResponse sendSticker(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        if (stickerId == null || stickerId.isBlank()) {
            throw new IllegalArgumentException("stickerId must not be blank");
        }
        if (replyToMsgId != null && replyToMsgId <= 0) {
            throw new IllegalArgumentException("replyToMsgId must be positive");
        }
        validateNonNegativeDuration(holdInChatSec, "holdInChatSec");
        validateNonNegativeDuration(offlineDelaySec, "offlineDelaySec");
        validateNonNegativeDuration(readingPauseSec, "readingPauseSec");
        validatePositiveNumber(mediaIngestionSpeed, "mediaIngestionSpeed");
        Map<String, Object> args = new HashMap<>();
        // Cadence Protocol v1.8 / v1.11 §4.3 / ADR 0013 §1 / ADR 0020 §3: standalone send_sticker with runner-injected pacing.
        args.put("sticker_id", stickerId.strip());
        putIfNonNull(args, "reply_to_msg_id", replyToMsgId);
        putIfNonNull(args, "mark_read", markRead);
        putIfNonNull(args, "patience", patience);
        putIfNonNull(args, "hold_in_chat_sec", holdInChatSec);
        putIfNonNull(args, "offline_delay_sec", offlineDelaySec);
        putIfNonNull(args, "reading_pause_sec", readingPauseSec);
        putIfNonNull(args, "media_ingestion_speed", mediaIngestionSpeed);
        return McpTransportSupport.callTool(
                client, jsonMapper, "send_sticker", args, OutboundJobQueuedResponse.class);
    }

    public OutboundJobQueuedResponse editMessage(long msgId, String text) {
        Objects.requireNonNull(text, "text must not be null");
        Map<String, Object> args = new HashMap<>();
        args.put("msg_id", msgId);
        args.put("text", text);
        return McpTransportSupport.callTool(
                client, jsonMapper, "edit_message", args, OutboundJobQueuedResponse.class);
    }

    public OutboundJobQueuedResponse deleteMessage(long msgId) {
        Map<String, Object> args = new HashMap<>();
        args.put("msg_id", msgId);
        return McpTransportSupport.callTool(
                client, jsonMapper, "delete_message", args, OutboundJobQueuedResponse.class);
    }

    @Override
    public OutboundJobQueuedResponse markAsRead(
            long upToMsgId,
            Double holdInChatSec,
            Double offlineDelaySec,
            Boolean startTyping,
            Double typingDelaySec,
            Double mediaIngestionSpeed) {
        validateNonNegativeDuration(holdInChatSec, "holdInChatSec");
        validateNonNegativeDuration(offlineDelaySec, "offlineDelaySec");
        validateNonNegativeDuration(typingDelaySec, "typingDelaySec");
        validatePositiveNumber(mediaIngestionSpeed, "mediaIngestionSpeed");
        Map<String, Object> args = new HashMap<>();
        args.put("up_to_msg_id", upToMsgId);
        putIfNonNull(args, "hold_in_chat_sec", holdInChatSec);
        putIfNonNull(args, "offline_delay_sec", offlineDelaySec);
        if (Boolean.TRUE.equals(startTyping)) {
            args.put("start_typing", true);
        }
        // Cadence Protocol v1.3 / v1.11 §4.3, ADR 0020 §3: runner-injected ingestion typing delay & media ingestion speed.
        putIfNonNull(args, "typing_delay_sec", typingDelaySec);
        putIfNonNull(args, "media_ingestion_speed", mediaIngestionSpeed);
        return McpTransportSupport.callTool(
                client, jsonMapper, "mark_as_read", args, OutboundJobQueuedResponse.class);
    }

    /**
     * Internal runner-only viewport hold trimmer (never exposed to LLM tool schemas; Cadence Protocol v1.1 §4.3).
     */
    @Override
    public LeaveChatResponse leaveChat() {
        return leaveChat(null, null);
    }

    /**
     * Internal runner-only viewport hold trimmer (never exposed to LLM tool schemas; Cadence Protocol v1.1 §4.3).
     */
    @Override
    public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
        validateNonNegativeDuration(afterSec, "afterSec");
        validateNonNegativeDuration(offlineDelaySec, "offlineDelaySec");
        Map<String, Object> args = new HashMap<>();
        putIfNonNull(args, "after_sec", afterSec);
        putIfNonNull(args, "offline_delay_sec", offlineDelaySec);
        return McpTransportSupport.callTool(
                client, jsonMapper, "leave_chat", args, LeaveChatResponse.class);
    }

    /**
     * Internal runner-only mechanical job cancellation and viewport close (never exposed to LLM tool schemas;
     * Cadence Protocol v1.2 §4.3, ADR 0006 §1).
     */
    @Override
    public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
        Map<String, Object> args = new HashMap<>();
        if (reason != null && !reason.isBlank()) {
            args.put("reason", reason.strip());
        }
        return McpTransportSupport.callTool(
                client, jsonMapper, "cancel_outbound_jobs", args, CancelOutboundJobsResponse.class);
    }

    /**
     * Internal runner-only polling tool (never exposed to LLM tool schemas; ADR 0004 §1, §4).
     */
    public OutboundJobRecord getJobStatus(String jobId) {
        Objects.requireNonNull(jobId, "jobId must not be null");
        Map<String, Object> args = new HashMap<>();
        args.put("job_id", jobId);
        return McpTransportSupport.callTool(
                client, jsonMapper, "get_job_status", args, OutboundJobRecord.class);
    }

    @Override
    public void close() {
        client.close();
    }

    private static void validateNonNegativeDuration(Double value, String name) {
        if (value != null && (!Double.isFinite(value) || value < 0.0)) {
            throw new IllegalArgumentException(name + " must be a finite non-negative number");
        }
    }

    private static void validatePositiveNumber(Double value, String name) {
        if (value != null && (!Double.isFinite(value) || value <= 0.0)) {
            throw new IllegalArgumentException(name + " must be a finite positive number");
        }
    }

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
