package com.impatient0.envoy.webhook;

import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Inbound {@code tg-cadence} V2 HMAC webhook receiver (Cadence Protocol v1.1 §3, ADR 0005 §1).
 * Verifies signatures against raw body bytes, dispatches raw {@code peer_message},
 * {@code peer_typing}, and {@code human_takeover} events asynchronously to {@link CadenceWebhookHandler},
 * and returns {@code 202 Accepted} immediately within {@code tg-cadence}'s 10-second timeout.
 */
@RestController
public class TgCadenceWebhookController {

    private static final Logger log = LoggerFactory.getLogger(TgCadenceWebhookController.class);
    private static final String EVENT_PEER_MESSAGE = "peer_message";
    private static final String EVENT_PEER_TYPING = "peer_typing";
    private static final String EVENT_HUMAN_TAKEOVER = "human_takeover";
    private static final String EVENT_DAEMON_ACTIVITY = "daemon_activity";

    private final WebhookSignatureVerifier verifier;
    private final JsonMapper jsonMapper;
    private final CadenceWebhookHandler webhookHandler;

    public TgCadenceWebhookController(
            WebhookSignatureVerifier verifier,
            JsonMapper jsonMapper,
            CadenceWebhookHandler webhookHandler) {
        this.verifier = Objects.requireNonNull(verifier, "verifier must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.webhookHandler = Objects.requireNonNull(webhookHandler, "webhookHandler must not be null");
    }

    @PostMapping("/webhooks/tg-cadence")
    public ResponseEntity<Map<String, Object>> receiveWebhook(
            @RequestHeader(value = WebhookSignatureVerifier.TIMESTAMP_HEADER, required = false)
                    String timestamp,
            @RequestHeader(value = WebhookSignatureVerifier.SIGNATURE_V2_HEADER, required = false)
                    String signatureV2,
            @RequestBody(required = false) byte[] rawBody) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        WebhookSignatureVerifier.VerificationResult verification =
                verifier.verify(timestamp, signatureV2, body);

        if (verification == WebhookSignatureVerifier.VerificationResult.UNCONFIGURED) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of(
                            "error", "webhook_not_configured",
                            "detail", "Webhook secret is not configured"));
        }
        if (verification != WebhookSignatureVerifier.VerificationResult.VALID) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of(
                            "error", "unauthorized",
                            "detail", "Invalid or expired webhook signature"));
        }

        if (body.length == 0) {
            return badRequest("Webhook body must not be empty");
        }

        JsonNode root;
        try {
            root = jsonMapper.readTree(body);
        } catch (JacksonException ex) {
            return badRequest("Malformed JSON webhook payload");
        }
        if (root == null || !root.isObject()) {
            return badRequest("Webhook payload must be a JSON object");
        }

        JsonNode eventNode = root.get("event");
        if (eventNode == null || !eventNode.isString()) {
            return badRequest("Unsupported webhook event");
        }
        String event = eventNode.asString();

        return switch (event) {
            case EVENT_PEER_MESSAGE -> handlePeerMessage(root);
            case EVENT_PEER_TYPING -> handlePeerTyping(root);
            case EVENT_HUMAN_TAKEOVER -> handleHumanTakeover(root);
            case EVENT_DAEMON_ACTIVITY -> handleDaemonActivity(root);
            default -> badRequest("Unsupported webhook event");
        };
    }

    private ResponseEntity<Map<String, Object>> handlePeerMessage(JsonNode root) {
        String validationError = validatePeerMessageJson(root);
        if (validationError != null) {
            return badRequest(validationError);
        }

        PeerMessageWebhookPayload payload;
        try {
            payload = jsonMapper.treeToValue(root, PeerMessageWebhookPayload.class);
        } catch (JacksonException ex) {
            return badRequest("Malformed peer_message webhook payload");
        }
        if (payload == null) {
            return badRequest("Payload must not be null");
        }

        if (!webhookHandler.submitPeerMessage(payload)) {
            return shuttingDown();
        }

        log.debug(
                "Accepted peer_message webhook for chat_id={} (msg_id={}, edited={}, unread_count={})",
                payload.chatId(),
                payload.message().msgId(),
                payload.message().edited(),
                payload.unreadCount());

        return accepted(payload.chatId());
    }

    private ResponseEntity<Map<String, Object>> handlePeerTyping(JsonNode root) {
        String validationError = validatePeerTypingJson(root);
        if (validationError != null) {
            return badRequest(validationError);
        }

        PeerTypingWebhookPayload payload;
        try {
            payload = jsonMapper.treeToValue(root, PeerTypingWebhookPayload.class);
        } catch (JacksonException ex) {
            return badRequest("Malformed peer_typing webhook payload");
        }
        if (payload == null) {
            return badRequest("Payload must not be null");
        }

        if (!webhookHandler.submitPeerTyping(payload)) {
            return shuttingDown();
        }

        log.debug(
                "Accepted peer_typing webhook for chat_id={} (typing={}, expires_in_sec={})",
                payload.chatId(),
                payload.typing(),
                payload.expiresInSec());

        return accepted(payload.chatId());
    }

    private ResponseEntity<Map<String, Object>> handleHumanTakeover(JsonNode root) {
        String validationError = validateHumanTakeoverJson(root);
        if (validationError != null) {
            return badRequest(validationError);
        }

        HumanTakeoverWebhookPayload payload;
        try {
            payload = jsonMapper.treeToValue(root, HumanTakeoverWebhookPayload.class);
        } catch (JacksonException ex) {
            return badRequest("Malformed human_takeover webhook payload");
        }
        if (payload == null) {
            return badRequest("Payload must not be null");
        }

        if (!webhookHandler.submitHumanTakeover(payload)) {
            return shuttingDown();
        }

        log.debug(
                "Accepted human_takeover webhook for chat_id={} (trigger_reason={}, last_human_activity_at={}, human_takeover_until={})",
                payload.chatId(),
                payload.triggerReason(),
                payload.lastHumanActivityAt(),
                payload.humanTakeoverUntil());

        return accepted(payload.chatId());
    }

    // Cadence Protocol v1.5 §3.4, ADR 0010 §3: Non-blocking live-motor push webhook.
    private ResponseEntity<Map<String, Object>> handleDaemonActivity(JsonNode root) {
        String validationError = validateDaemonActivityJson(root);
        if (validationError != null) {
            return badRequest(validationError);
        }

        DaemonActivityWebhookPayload payload;
        try {
            payload = jsonMapper.treeToValue(root, DaemonActivityWebhookPayload.class);
        } catch (JacksonException ex) {
            return badRequest("Malformed daemon_activity webhook payload");
        }
        if (payload == null) {
            return badRequest("Payload must not be null");
        }

        if (!webhookHandler.submitDaemonActivity(payload)) {
            return shuttingDown();
        }

        log.debug(
                "Accepted daemon_activity webhook for chat_id={} (daemon_in_chat={}, daemon_typing={}, motor_phase={})",
                payload.chatId(),
                payload.daemonInChat(),
                payload.daemonTyping(),
                payload.motorPhase());

        return accepted(payload.chatId());
    }

    private static String validatePeerMessageJson(JsonNode root) {
        JsonNode chatIdNode = root.get("chat_id");
        if (!isIntegral(chatIdNode) || !chatIdNode.canConvertToLong() || chatIdNode.asLong() <= 0) {
            return "chat_id must be a positive integer";
        }
        JsonNode displayNameNode = root.get("display_name");
        if (displayNameNode == null || !displayNameNode.isString()) {
            return "display_name is required";
        }
        JsonNode unreadNode = root.get("unread_count");
        if (!isIntegral(unreadNode) || !unreadNode.canConvertToInt() || unreadNode.asInt() < 0) {
            return "unread_count must be non-negative";
        }
        JsonNode messageNode = root.get("message");
        if (messageNode == null || !messageNode.isObject()) {
            return "message object is required";
        }
        JsonNode msgIdNode = messageNode.get("msg_id");
        if (!isIntegral(msgIdNode) || !msgIdNode.canConvertToLong() || msgIdNode.asLong() <= 0) {
            return "message.msg_id must be a positive integer";
        }
        JsonNode daemonInChatNode = root.get("daemon_in_chat");
        if (daemonInChatNode != null && !daemonInChatNode.isNull() && !daemonInChatNode.isBoolean()) {
            return "daemon_in_chat must be a boolean";
        }
        JsonNode lastDaemonNode = root.get("last_daemon_in_chat_at");
        if (lastDaemonNode != null
                && !lastDaemonNode.isNull()
                && (!isIntegral(lastDaemonNode) || !lastDaemonNode.canConvertToLong())) {
            return "last_daemon_in_chat_at must be an integer";
        }
        return null;
    }

    private static String validatePeerTypingJson(JsonNode root) {
        JsonNode chatIdNode = root.get("chat_id");
        if (!isIntegral(chatIdNode) || !chatIdNode.canConvertToLong() || chatIdNode.asLong() <= 0) {
            return "chat_id must be a positive integer";
        }
        JsonNode typingNode = root.get("typing");
        if (typingNode == null || !typingNode.isBoolean()) {
            return "typing must be a boolean";
        }
        JsonNode expiresNode = root.get("expires_in_sec");
        if (expiresNode == null || !expiresNode.isNumber()) {
            return "expires_in_sec must be a finite non-negative number";
        }
        double expires = expiresNode.asDouble();
        if (!Double.isFinite(expires) || expires < 0.0) {
            return "expires_in_sec must be a finite non-negative number";
        }
        return null;
    }

    private static String validateHumanTakeoverJson(JsonNode root) {
        JsonNode chatIdNode = root.get("chat_id");
        if (!isIntegral(chatIdNode) || !chatIdNode.canConvertToLong() || chatIdNode.asLong() <= 0) {
            return "chat_id must be a positive integer";
        }
        JsonNode reasonNode = root.get("trigger_reason");
        if (reasonNode == null || !reasonNode.isString() || reasonNode.asString().isBlank()) {
            return "trigger_reason is required";
        }
        JsonNode lastActivityNode = root.get("last_human_activity_at");
        if (!isIntegral(lastActivityNode)
                || !lastActivityNode.canConvertToLong()
                || lastActivityNode.asLong() < 0) {
            return "last_human_activity_at must be a non-negative integer";
        }
        // Cadence Protocol v1.6 §3.3, ADR 0011 §1: Optional mechanical fuse expiry timestamp.
        JsonNode takeoverUntilNode = root.get("human_takeover_until");
        if (takeoverUntilNode != null
                && !takeoverUntilNode.isNull()
                && (!isIntegral(takeoverUntilNode)
                        || !takeoverUntilNode.canConvertToLong()
                        || takeoverUntilNode.asLong() < 0)) {
            return "human_takeover_until must be a non-negative integer";
        }
        return null;
    }

    private static String validateDaemonActivityJson(JsonNode root) {
        JsonNode chatIdNode = root.get("chat_id");
        if (!isIntegral(chatIdNode) || !chatIdNode.canConvertToLong() || chatIdNode.asLong() <= 0) {
            return "chat_id must be a positive integer";
        }
        JsonNode daemonInChatNode = root.get("daemon_in_chat");
        if (daemonInChatNode == null || !daemonInChatNode.isBoolean()) {
            return "daemon_in_chat must be a boolean";
        }
        JsonNode daemonTypingNode = root.get("daemon_typing");
        if (daemonTypingNode == null || !daemonTypingNode.isBoolean()) {
            return "daemon_typing must be a boolean";
        }
        JsonNode motorPhaseNode = root.get("motor_phase");
        if (motorPhaseNode == null || !motorPhaseNode.isString() || motorPhaseNode.asString().isBlank()) {
            return "motor_phase is required";
        }
        JsonNode timestampNode = root.get("timestamp");
        if (!isIntegral(timestampNode) || !timestampNode.canConvertToLong() || timestampNode.asLong() < 0) {
            return "timestamp must be a non-negative integer";
        }
        JsonNode viewportHoldNode = root.get("viewport_hold_remaining_sec");
        if (viewportHoldNode != null && !viewportHoldNode.isNull()) {
            if (!viewportHoldNode.isNumber()) {
                return "viewport_hold_remaining_sec must be a finite non-negative number";
            }
            double holdSec = viewportHoldNode.asDouble();
            if (!Double.isFinite(holdSec) || holdSec < 0.0) {
                return "viewport_hold_remaining_sec must be a finite non-negative number";
            }
        }
        JsonNode lastDaemonNode = root.get("last_daemon_in_chat_at");
        if (lastDaemonNode != null
                && !lastDaemonNode.isNull()
                && (!isIntegral(lastDaemonNode)
                        || !lastDaemonNode.canConvertToLong()
                        || lastDaemonNode.asLong() < 0)) {
            return "last_daemon_in_chat_at must be a non-negative integer";
        }
        JsonNode activeJobNode = root.get("active_outbound_job");
        if (activeJobNode != null && !activeJobNode.isNull() && !activeJobNode.isObject()) {
            return "active_outbound_job must be an object";
        }
        JsonNode latestMsgIdNode = root.get("latest_msg_id");
        if (latestMsgIdNode != null
                && !latestMsgIdNode.isNull()
                && (!isIntegral(latestMsgIdNode)
                        || !latestMsgIdNode.canConvertToLong()
                        || latestMsgIdNode.asLong() <= 0)) {
            return "latest_msg_id must be a positive integer";
        }
        return null;
    }

    private static boolean isIntegral(JsonNode node) {
        return node != null && !node.isNull() && node.isIntegralNumber();
    }

    private static ResponseEntity<Map<String, Object>> accepted(long chatId) {
        return ResponseEntity.accepted()
                .body(Map.of(
                        "status", "accepted",
                        "chat_id", chatId));
    }

    private static ResponseEntity<Map<String, Object>> shuttingDown() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of(
                        "error", "shutting_down",
                        "detail", "Envoy coordinator is shutting down"));
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String detail) {
        return ResponseEntity.badRequest()
                .body(Map.of(
                        "error", "invalid_payload",
                        "detail", detail));
    }
}
