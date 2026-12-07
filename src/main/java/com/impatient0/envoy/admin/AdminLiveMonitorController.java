package com.impatient0.envoy.admin;

import com.impatient0.envoy.mission.LiveContactService;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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

    private final LiveContactService liveContactService;
    private final LiveMonitorSseHub sseHub;

    public AdminLiveMonitorController(LiveContactService liveContactService) {
        this(liveContactService, (LiveMonitorSseHub) null);
    }

    @Autowired
    public AdminLiveMonitorController(
            LiveContactService liveContactService, ObjectProvider<LiveMonitorSseHub> sseHubProvider) {
        this(liveContactService, sseHubProvider == null ? null : sseHubProvider.getIfAvailable());
    }

    public AdminLiveMonitorController(LiveContactService liveContactService, LiveMonitorSseHub sseHub) {
        this.liveContactService = Objects.requireNonNull(
                liveContactService, "liveContactService must not be null");
        this.sseHub = sseHub;
    }

    /**
     * Global Envoy-local live summary with zero {@code tg-cadence} connector calls (ADR 0009 §3).
     */
    @GetMapping("/live/summary")
    public LiveContactService.GlobalLiveSummary getGlobalLiveSummary() {
        return liveContactService.getGlobalLiveSummary();
    }

    /**
     * Per-contact live runtime snapshot degrading gracefully when {@code tg-cadence} is unreachable
     * (ADR 0009 §3).
     */
    @GetMapping("/contacts/{chatId}/live")
    public LiveContactService.ContactLiveSnapshot getContactLive(@PathVariable("chatId") long chatId) {
        return liveContactService.getContactLive(chatId);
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
        if (sseHub == null) {
            throw new IllegalStateException("Live Monitor SSE hub is not configured");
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
    public LiveContactService.ContactMessagesPage getContactMessages(
            @PathVariable("chatId") long chatId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "before_msg_id", required = false) Long beforeMsgId,
            @RequestParam(value = "after_msg_id", required = false) Long afterMsgId) {
        return liveContactService.getContactMessages(chatId, limit, beforeMsgId, afterMsgId);
    }

    /**
     * Immediately wakes a contact (bypassing quiet hours) with an optional uncached Block 4
     * steering hint (ADR 0009 §1, §3).
     */
    @PostMapping("/contacts/{chatId}/wake")
    public LiveContactService.ForceWakeResult forceWake(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        String steeringHint = parseSteeringHint(body);
        return liveContactService.forceWake(chatId, steeringHint);
    }

    /**
     * Cancels any unsettled burst, pending wake, in-flight turn, and optionally outbound jobs
     * without latching {@code autonomy_paused} (ADR 0009 §3).
     */
    @PostMapping("/contacts/{chatId}/cancel-turn")
    public LiveContactService.CancelTurnResult cancelTurn(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) JsonNode body) {
        boolean cancelOutboundJob = parseCancelOutboundJob(body);
        return liveContactService.cancelTurn(chatId, cancelOutboundJob);
    }

    /**
     * Evicts any warm {@code CacheSession} for {@code chatId} (ADR 0009 §3).
     */
    @DeleteMapping("/contacts/{chatId}/session")
    public LiveContactService.SessionEvictResult evictSession(@PathVariable("chatId") long chatId) {
        return liveContactService.evictSession(chatId);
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
