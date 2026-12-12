package com.impatient0.envoy.admin;

import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.LiveContactMessagesService;
import com.impatient0.envoy.admin.livemonitor.LiveContactQueryService;
import com.impatient0.envoy.admin.livemonitor.dto.CancelTurnResult;
import com.impatient0.envoy.admin.livemonitor.dto.ComposeHoldResult;
import com.impatient0.envoy.admin.livemonitor.dto.ContactLiveSnapshot;
import com.impatient0.envoy.admin.livemonitor.dto.ContactMessagesPage;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeResult;
import com.impatient0.envoy.admin.livemonitor.dto.GlobalLiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.SendHumanMessageResult;
import com.impatient0.envoy.admin.livemonitor.dto.SessionEvictResult;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;

/**
 * Authenticated Admin REST endpoints for Live Contact Monitor observability and granular
 * runtime controls under {@code /admin/api/live/**} and {@code /admin/api/contacts/{chatId}/...}
 * (ADR 0009 §3).
 */
@RestController
@RequestMapping("/admin/api")
public class AdminLiveMonitorController {

    private static final Set<String> WAKE_FIELDS = Set.of("steering_hint");
    private static final Set<String> CANCEL_TURN_FIELDS = Set.of("cancel_outbound_job");
    private static final Set<String> COMPOSE_HOLD_FIELDS = Set.of("active");
    private static final Set<String> SEND_HUMAN_FIELDS = Set.of("text", "reply_to_msg_id", "mark_read");

    private final LiveContactQueryService liveContactQueryService;
    private final LiveContactMessagesService liveContactMessagesService;
    private final LiveContactControlService liveContactControlService;
    private final LiveMonitorSseHub sseHub;

    public AdminLiveMonitorController(
            LiveContactQueryService liveContactQueryService,
            LiveContactMessagesService liveContactMessagesService,
            LiveContactControlService liveContactControlService,
            LiveMonitorSseHub sseHub) {
        this.liveContactQueryService = Objects.requireNonNull(
                liveContactQueryService, "liveContactQueryService must not be null");
        this.liveContactMessagesService = Objects.requireNonNull(
                liveContactMessagesService, "liveContactMessagesService must not be null");
        this.liveContactControlService = Objects.requireNonNull(
                liveContactControlService, "liveContactControlService must not be null");
        this.sseHub = Objects.requireNonNull(sseHub, "sseHub must not be null");
    }

    /**
     * Global Envoy-local live summary with zero {@code tg-cadence} connector calls (ADR 0009 §3).
     */
    @GetMapping("/live/summary")
    public GlobalLiveSummary getGlobalLiveSummary() {
        return liveContactQueryService.getGlobalLiveSummary();
    }

    /**
     * Per-contact live runtime snapshot degrading gracefully when {@code tg-cadence} is unreachable
     * (ADR 0009 §3).
     */
    @GetMapping("/contacts/{chatId}/live")
    public ContactLiveSnapshot getContactLive(@PathVariable("chatId") long chatId) {
        return liveContactQueryService.getContactLive(chatId);
    }

    /**
     * Snapshot-based SSE stream emitting {@code live_snapshot}, {@code messages_hint}, and
     * {@code heartbeat} events for a single contact (ADR 0010 §3).
     */
    @GetMapping(path = "/contacts/{chatId}/live/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamContactLive(
            @PathVariable("chatId") long chatId, HttpServletResponse response) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        // ADR 0010 §3: Disable reverse-proxy buffering and caching on live SSE streams.
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-store");
        return sseHub.subscribe(chatId);
    }

    /**
     * Stealth conversation history stream proxying {@code /mcp/ro read_chat} with on-the-fly
     * local media enrichment (ADR 0009 §2, §3).
     */
    @GetMapping("/contacts/{chatId}/messages")
    public ContactMessagesPage getContactMessages(
            @PathVariable("chatId") long chatId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "before_msg_id", required = false) Long beforeMsgId,
            @RequestParam(value = "after_msg_id", required = false) Long afterMsgId) {
        return liveContactMessagesService.getContactMessages(chatId, limit, beforeMsgId, afterMsgId);
    }

    /**
     * Immediately wakes a contact (bypassing quiet hours) with an optional uncached Block 4
     * steering hint (ADR 0009 §1, §3).
     */
    @PostMapping("/contacts/{chatId}/wake")
    public ForceWakeResult forceWake(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        String steeringHint = parseSteeringHint(body);
        return liveContactControlService.forceWake(chatId, steeringHint);
    }

    /**
     * Cancels any unsettled burst, pending wake, in-flight turn, and optionally outbound jobs
     * without latching {@code autonomy_paused} (ADR 0009 §3).
     */
    @PostMapping("/contacts/{chatId}/cancel-turn")
    public CancelTurnResult cancelTurn(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        boolean cancelOutboundJob = parseCancelOutboundJob(body);
        return liveContactControlService.cancelTurn(chatId, cancelOutboundJob);
    }

    /**
     * Acquires/refreshes or releases the in-memory composing hold for {@code chatId} without
     * latching {@code autonomy_paused} (ADR 0010 §4).
     */
    @PostMapping("/contacts/{chatId}/compose-hold")
    public ComposeHoldResult setComposeHold(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        boolean active = parseComposeHoldActive(body);
        return liveContactControlService.setComposeHold(chatId, active);
    }

    /**
     * Synchronously sends a brief manual takeover message as {@code origin = "human"} via
     * {@code tg-cadence} {@code /mcp send_human_message(suppress_takeover_cooldown = true)},
     * releasing the composing hold, cancelling stale pre-send bursts/wakes, and auto-unpausing
     * paused chats per ADR 0006 §4 (ADR 0010 §4).
     */
    @PostMapping("/contacts/{chatId}/send-human")
    public SendHumanMessageResult sendHumanMessage(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        SendHumanPayload parsed = parseSendHumanPayload(body);
        return liveContactControlService.sendHumanMessage(
                chatId, parsed.text(), parsed.replyToMsgId(), parsed.markRead());
    }

    /**
     * Evicts any warm {@code CacheSession} for {@code chatId} (ADR 0009 §3).
     */
    @DeleteMapping("/contacts/{chatId}/session")
    public SessionEvictResult evictSession(@PathVariable("chatId") long chatId) {
        return liveContactControlService.evictSession(chatId);
    }

    private static String parseSteeringHint(JsonNode body) {
        JsonNode obj = validateOptionalObject(body, WAKE_FIELDS);
        if (obj == null || !obj.has("steering_hint")) {
            return null;
        }
        JsonNode val = obj.get("steering_hint");
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isString()) {
            throw new IllegalArgumentException("steering_hint must be a string");
        }
        return val.asString();
    }

    private static boolean parseCancelOutboundJob(JsonNode body) {
        JsonNode obj = validateOptionalObject(body, CANCEL_TURN_FIELDS);
        if (obj == null || !obj.has("cancel_outbound_job")) {
            return true;
        }
        JsonNode val = obj.get("cancel_outbound_job");
        if (val == null || val.isNull()) {
            return true;
        }
        if (!val.isBoolean()) {
            throw new IllegalArgumentException("cancel_outbound_job must be a boolean");
        }
        return val.asBoolean();
    }

    private static boolean parseComposeHoldActive(JsonNode body) {
        JsonNode obj = validateOptionalObject(body, COMPOSE_HOLD_FIELDS);
        if (obj == null || !obj.has("active")) {
            throw new IllegalArgumentException("active is required and must be a boolean");
        }
        JsonNode val = obj.get("active");
        if (val == null || val.isNull() || !val.isBoolean()) {
            throw new IllegalArgumentException("active must be a boolean");
        }
        return val.asBoolean();
    }

    private static SendHumanPayload parseSendHumanPayload(JsonNode body) {
        JsonNode obj = validateOptionalObject(body, SEND_HUMAN_FIELDS);
        if (obj == null || !obj.has("text")) {
            throw new IllegalArgumentException("text is required and must be a non-blank string");
        }
        JsonNode textNode = obj.get("text");
        if (textNode == null || textNode.isNull() || !textNode.isString() || textNode.asString().isBlank()) {
            throw new IllegalArgumentException("text must be a non-blank string");
        }
        Long replyToMsgId = null;
        if (obj.has("reply_to_msg_id")) {
            JsonNode replyNode = obj.get("reply_to_msg_id");
            if (replyNode != null && !replyNode.isNull()) {
                if (!replyNode.isIntegralNumber()) {
                    throw new IllegalArgumentException("reply_to_msg_id must be a positive integer");
                }
                long parsed = replyNode.asLong();
                if (parsed <= 0) {
                    throw new IllegalArgumentException("reply_to_msg_id must be a positive integer");
                }
                replyToMsgId = parsed;
            }
        }
        boolean markRead = true;
        if (obj.has("mark_read")) {
            JsonNode markReadNode = obj.get("mark_read");
            if (markReadNode != null && !markReadNode.isNull()) {
                if (!markReadNode.isBoolean()) {
                    throw new IllegalArgumentException("mark_read must be a boolean");
                }
                markRead = markReadNode.asBoolean();
            }
        }
        return new SendHumanPayload(textNode.asString(), replyToMsgId, markRead);
    }

    private record SendHumanPayload(String text, Long replyToMsgId, boolean markRead) {}

    static JsonNode validateOptionalObject(JsonNode body, Set<String> allowedFields) {
        if (body == null || body.isNull()) {
            return null;
        }
        if (!body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
        for (String key : body.propertyNames()) {
            if (!allowedFields.contains(key)) {
                throw new IllegalArgumentException("Unexpected request property '" + key + "'");
            }
        }
        return body;
    }
}
