package com.impatient0.envoy.mcp;

import io.modelcontextprotocol.client.McpSyncClient;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * Static {@code /mcp} control client scoped strictly to {@code mint_dialog_token(chat_id, mode, ttl_sec)},
 * {@code cancel_outbound_jobs(chat_id, reason)}, and {@code send_human_message(...)}
 * (Cadence Protocol v1.2–v1.5 §4.1, ADR 0006 §1, ADR 0010 §4).
 * Lazily initializes on first use so tests and Spring contexts without live {@code tg-cadence} boot cleanly.
 */
public class TgCadenceControlClient implements AutoCloseable {

    private final JsonMapper jsonMapper;
    private final McpTransportSupport.ManagedMcpSession session;

    public TgCadenceControlClient(TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.session = new McpTransportSupport.ManagedMcpSession(
                "TgCadenceControlClient", () -> openControlClient(properties, this.jsonMapper));
    }

    TgCadenceControlClient(JsonMapper jsonMapper, Supplier<McpSyncClient> clientOpener) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.session = new McpTransportSupport.ManagedMcpSession("TgCadenceControlClient", clientOpener);
    }

    public MintedDialogTokenResponse mintDialogToken(long chatId) {
        return mintDialogToken(chatId, "ro", null);
    }

    public MintedDialogTokenResponse mintDialogToken(long chatId, Integer ttlSec) {
        return mintDialogToken(chatId, "ro", ttlSec);
    }

    public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        // Cadence Protocol v1.2 §4.1 / ADR 0006 §1: default fail-closed to read-only "ro".
        String normalizedMode = (mode == null || mode.isBlank()) ? "ro" : mode.strip().toLowerCase(Locale.ROOT);
        if (!"ro".equals(normalizedMode) && !"rw".equals(normalizedMode)) {
            throw new IllegalArgumentException("mode must be 'ro' or 'rw'");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        args.put("mode", normalizedMode);
        if (ttlSec != null) {
            args.put("ttl_sec", ttlSec);
        }
        return session.executeWithStaleSessionRetry(
                "mint_dialog_token",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "mint_dialog_token", args, MintedDialogTokenResponse.class));
    }

    public CancelOutboundJobsResponse cancelOutboundJobs(long chatId) {
        return cancelOutboundJobs(chatId, null);
    }

    public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        if (reason != null && !reason.isBlank()) {
            args.put("reason", reason.strip());
        }
        return session.executeWithStaleSessionRetry(
                "cancel_outbound_jobs",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "cancel_outbound_jobs", args, CancelOutboundJobsResponse.class));
    }

    /**
     * Synchronously sends a manual owner message ({@code origin = "human"}) via {@code /mcp}
     * {@code send_human_message} without exposing human-origin writes to {@code /mcp/dialog}
     * (Cadence Protocol v1.5 §4.1, ADR 0010 §4).
     */
    public SendHumanMessageResponse sendHumanMessage(
            long chatId,
            String text,
            Long replyToMsgId,
            Boolean markRead,
            Boolean suppressTakeoverCooldown) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (replyToMsgId != null && replyToMsgId <= 0) {
            throw new IllegalArgumentException("replyToMsgId must be positive when provided");
        }
        Map<String, Object> args = new HashMap<>();
        args.put("chat_id", chatId);
        args.put("text", text.strip());
        if (replyToMsgId != null) {
            args.put("reply_to_msg_id", replyToMsgId);
        }
        args.put("mark_read", markRead == null || markRead);
        args.put("suppress_takeover_cooldown", suppressTakeoverCooldown == null || suppressTakeoverCooldown);
        return session.executeWithStaleSessionRetry(
                "send_human_message",
                client -> McpTransportSupport.callTool(
                        client, jsonMapper, "send_human_message", args, SendHumanMessageResponse.class));
    }

    private static McpSyncClient openControlClient(TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        if (!properties.hasControlToken()) {
            throw new IllegalStateException(
                    "envoy.tg-cadence.control-token (TG_CADENCE_CONTROL_TOKEN) is not configured");
        }
        String mcpUrl = McpTransportSupport.joinEndpointUrl(properties.baseUrl(), "/mcp");
        return McpTransportSupport.openClient(
                mcpUrl,
                properties.controlToken(),
                jsonMapper,
                properties.connectTimeout(),
                properties.requestTimeout());
    }

    @PreDestroy
    @Override
    public void close() {
        session.close();
    }
}
