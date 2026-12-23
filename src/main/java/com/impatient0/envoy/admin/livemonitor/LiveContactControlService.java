package com.impatient0.envoy.admin.livemonitor;

import com.impatient0.envoy.admin.AdminConflictException;
import com.impatient0.envoy.admin.livemonitor.dto.CancelTurnResult;
import com.impatient0.envoy.admin.livemonitor.dto.ClearTakeoverBlackoutResult;
import com.impatient0.envoy.admin.livemonitor.dto.ComposeHoldResult;
import com.impatient0.envoy.admin.livemonitor.dto.ConnectorLiveState;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeResult;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeSource;
import com.impatient0.envoy.admin.livemonitor.dto.SendHumanMessageResult;
import com.impatient0.envoy.admin.livemonitor.dto.SessionEvictResult;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.SendHumanMessageResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Operator control-plane actions for Live Contact Monitor: Force Wake, Cancel Turn, Compose Hold,
 * Send Human Message, Clear Takeover Blackout, and Evict Session (ADR 0009 §1, §3, ADR 0010 §4,
 * ADR 0011 §3).
 */
public class LiveContactControlService {

    public static final int MAX_STEERING_HINT_CHARS = 500;

    public static final String CODE_CONTACT_IGNORED = "contact_ignored";
    public static final String CODE_CONTACT_OBSERVE_ONLY = "contact_observe_only";
    public static final String CODE_CONTACT_PAUSED = "contact_paused";
    public static final String CODE_TURN_ALREADY_RUNNING = "turn_already_running";
    public static final String CODE_HUMAN_ACTIVE_RECENTLY = "human_active_recently";
    public static final String CODE_COMPOSING_HOLD_ACTIVE = "composing_hold_active";

    private static final Logger log = LoggerFactory.getLogger(LiveContactControlService.class);

    private final ContactSettingsService contactSettingsService;
    private final PolicyResolver policyResolver;
    private final EffectiveModeResolver effectiveModeResolver;
    private final DialogActorCoordinator coordinator;
    private final IncomingBurstSettler burstSettler;
    private final CacheSessionStore sessionStore;
    private final ScheduledWakeService wakeService;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final TgCadenceControlClient controlClient;
    private final ConnectorActivityCache connectorActivityCache;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ComposingHoldRegistry composingHoldRegistry;
    private final TakeoverBlackoutRegistry takeoverBlackoutRegistry;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public LiveContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            EffectiveModeResolver effectiveModeResolver,
            DialogActorCoordinator coordinator,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            ScheduledWakeService wakeService,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            JsonMapper jsonMapper,
            Clock clock) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.effectiveModeResolver = Objects.requireNonNull(
                effectiveModeResolver, "effectiveModeResolver must not be null");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.burstSettler = Objects.requireNonNull(burstSettler, "burstSettler must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.wakeService = Objects.requireNonNull(wakeService, "wakeService must not be null");
        this.tgCadenceReadOnly = Objects.requireNonNull(
                tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.controlClient = Objects.requireNonNull(controlClient, "controlClient must not be null");
        this.connectorActivityCache = Objects.requireNonNull(
                connectorActivityCache, "connectorActivityCache must not be null");
        this.liveMonitorEventBus = Objects.requireNonNull(
                liveMonitorEventBus, "liveMonitorEventBus must not be null");
        this.composingHoldRegistry = Objects.requireNonNull(
                composingHoldRegistry, "composingHoldRegistry must not be null");
        this.takeoverBlackoutRegistry = Objects.requireNonNull(
                takeoverBlackoutRegistry, "takeoverBlackoutRegistry must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Immediately wakes a contact (bypassing quiet hours per ADR 0009 §1) by flushing any unsettled
     * burst, claiming/dispatching a pending wake, or submitting a fresh proactive turn with optional
     * uncached Block 4 steering hint (ADR 0009 §3).
     */
    public ForceWakeResult forceWake(long chatId, String steeringHint) {
        LiveContactSupport.requirePositiveChatId(chatId);
        String normalizedHint = normalizeSteeringHint(steeringHint);

        ContactSettings initialSettings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy initialPolicy = policyResolver.resolve(chatId, initialSettings.tags());
        // ADR 0022 §2, §5: Enforce Force Wake eligibility against effective_mode (base + active temporary_autonomy).
        assertWakeableMode(chatId, initialPolicy.mode(), initialSettings.autonomyPaused());

        ConnectorLiveState connector = LiveContactSupport.fetchConnectorLiveStateBestEffort(
                tgCadenceReadOnly, contactSettingsService, connectorActivityCache, clock, chatId, true);
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
        assertWakeableMode(chatId, policy.mode(), settings.autonomyPaused());
        if (settings.autonomyPaused()) {
            throw new AdminConflictException(
                    CODE_CONTACT_PAUSED,
                    "Cannot wake chat_id=" + chatId + ": contact autonomy is paused");
        }
        if (coordinator.isRunning(chatId)) {
            throw new AdminConflictException(
                    CODE_TURN_ALREADY_RUNNING,
                    "Cannot wake chat_id=" + chatId + ": a turn is already running");
        }
        if (composingHoldRegistry.isHeld(chatId)) {
            throw new AdminConflictException(
                    CODE_COMPOSING_HOLD_ACTIVE,
                    "Cannot wake chat_id=" + chatId + ": a Dashboard composing hold is active");
        }
        if (connector.reachable() && connector.humanActiveInChatRecently()) {
            throw new AdminConflictException(
                    CODE_HUMAN_ACTIVE_RECENTLY,
                    "Cannot wake chat_id=" + chatId + ": owner was active in chat recently");
        }

        // ADR 0011 §3: Explicit operator Force Wake auto-clears Envoy's behavioral takeover blackout
        // (only tg-cadence's ~5s mechanical fuse rejects with 409 human_active_recently above).
        takeoverBlackoutRegistry.clear(chatId);

        // ADR 0009 §3: Any non-blank steering hint rides strictly in uncached Block 4 (proactivePayloadJson)
        // so Blocks 1-3 remain cache-identical.
        String steeringPayloadJson = normalizedHint == null ? null : serializeSteeringHint(normalizedHint);

        if (burstSettler.peekPendingBurst(chatId).isPresent()) {
            if (steeringPayloadJson == null) {
                if (burstSettler.flushNow(chatId)) {
                    Long claimedWakeId = null;
                    if (!coordinator.isRunning(chatId)) {
                        claimedWakeId = wakeService.forceDispatchPendingWake(chatId, null).orElse(null);
                    }
                    publishSnapshotChanged(chatId);
                    return new ForceWakeResult(
                            chatId, true, ForceWakeSource.FLUSHED_BURST, claimedWakeId, false);
                }
            } else {
                Optional<IncomingBurstWebhookPayload> drained = burstSettler.drainPendingBurst(chatId);
                if (drained.isPresent()) {
                    boolean dispatched = wakeService.forceDispatchBurst(drained.get(), steeringPayloadJson);
                    publishSnapshotChanged(chatId);
                    return new ForceWakeResult(
                            chatId, dispatched, ForceWakeSource.FLUSHED_BURST, null, true);
                }
            }
        }

        Optional<Long> claimedWakeId = wakeService.forceDispatchPendingWake(chatId, steeringPayloadJson);
        if (claimedWakeId.isPresent()) {
            publishSnapshotChanged(chatId);
            return new ForceWakeResult(
                    chatId, true, ForceWakeSource.PENDING_WAKE, claimedWakeId.get(), steeringPayloadJson != null);
        }
        boolean dispatched = wakeService.dispatchImmediateProactiveTurn(
                chatId, "admin_force_wake", steeringPayloadJson);
        publishSnapshotChanged(chatId);
        return new ForceWakeResult(
                chatId, dispatched, ForceWakeSource.PROACTIVE_TURN, null, steeringPayloadJson != null);
    }

    /**
     * Granularly cancels any unsettled burst, pending {@code scheduled_wakes}, active/queued
     * {@link DialogActorCoordinator} turn, and (when {@code cancelOutboundJob} is {@code true})
     * {@code tg-cadence} outbound jobs without latching {@code autonomy_paused = true} (ADR 0009 §3).
     */
    public CancelTurnResult cancelTurn(long chatId, boolean cancelOutboundJob) {
        LiveContactSupport.requirePositiveChatId(chatId);

        boolean cancelledBurst = burstSettler.cancelPendingBurstIfPresent(chatId);
        int cancelledWakes = wakeService.cancelAllPendingWakes(chatId);
        boolean cancelledInFlightTurn = coordinator.cancelChat(chatId);

        boolean cancelledOutboundJob = false;
        String outboundCancelError = null;
        if (cancelOutboundJob) {
            try {
                CancelOutboundJobsResponse response = controlClient.cancelOutboundJobs(chatId, "admin_cancel");
                cancelledOutboundJob = response != null && response.cancelledJobs() > 0;
            } catch (TgCadenceToolException ex) {
                if (ex.isSilentAbort()) {
                    log.info(
                            "cancel_outbound_jobs reported [{}] for chat_id={} during cancel_turn; continuing cleanly",
                            ex.reason().code(),
                            chatId);
                } else {
                    log.warn(
                            "cancel_outbound_jobs failed for chat_id={} during cancel_turn: {}",
                            chatId,
                            ex.getMessage());
                    outboundCancelError = ex.getMessage();
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "cancel_outbound_jobs failed for chat_id={} during cancel_turn: {}",
                        chatId,
                        ex.getMessage());
                outboundCancelError = ex.getMessage();
            }
        }

        publishSnapshotChanged(chatId);
        return new CancelTurnResult(
                chatId,
                cancelledBurst,
                cancelledWakes,
                cancelledInFlightTurn,
                cancelledOutboundJob,
                outboundCancelError);
    }

    /**
     * Acquires/refreshes or releases the in-memory Dashboard composing hold for {@code chatId}
     * without latching {@code autonomy_paused} (ADR 0010 §4). When activating, cancels any
     * pre-commit in-flight turn with {@link DialogTurnContext.CancelReason#OPERATOR_CANCELLED}.
     */
    public ComposeHoldResult setComposeHold(long chatId, boolean active) {
        LiveContactSupport.requirePositiveChatId(chatId);
        if (active) {
            ComposingHoldRegistry.HoldSnapshot hold = composingHoldRegistry.acquireOrRefresh(chatId);
            boolean cancelledInFlightTurn = coordinator.cancelIfPreemptible(
                    chatId, DialogTurnContext.CancelReason.OPERATOR_CANCELLED);
            return new ComposeHoldResult(
                    chatId, hold.active(), hold.expiresAt(), hold.ttlSec(), cancelledInFlightTurn);
        }
        ComposingHoldRegistry.HoldSnapshot hold = composingHoldRegistry.release(chatId);
        return new ComposeHoldResult(chatId, hold.active(), hold.expiresAt(), hold.ttlSec(), false);
    }

    /**
     * Synchronously sends a brief manual takeover message as {@code origin = "human"} via
     * {@code tg-cadence} {@code /mcp send_human_message(suppress_takeover_cooldown = true)},
     * clears stale pre-send bursts and delayed-burst wakes ({@code msg_id <= sent.msgId()}),
     * reconciles {@code last_human_message_at} (auto-unpausing paused chats per ADR 0006 §4),
     * releases the composing hold on success, and emits immediate SSE notifications (ADR 0010 §4).
     */
    public SendHumanMessageResult sendHumanMessage(
            long chatId, String text, Long replyToMsgId, boolean markRead) {
        LiveContactSupport.requirePositiveChatId(chatId);
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (replyToMsgId != null && replyToMsgId <= 0) {
            throw new IllegalArgumentException("reply_to_msg_id must be a positive integer");
        }

        // Hold composing lock during the synchronous RPC so concurrent bursts/wakes cannot slip in.
        composingHoldRegistry.acquireOrRefresh(chatId);
        coordinator.cancelIfPreemptible(chatId, DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

        SendHumanMessageResponse sent = controlClient.sendHumanMessage(
                chatId, text.strip(), replyToMsgId, markRead, true);
        if (sent == null) {
            throw new IllegalStateException("tg-cadence /mcp send_human_message returned null response");
        }

        boolean cancelledBurst = burstSettler.cancelPendingBurstUpTo(chatId, sent.msgId());
        int cancelledWakes = wakeService.cancelPendingIncomingBurstWakesUpTo(chatId, sent.msgId());
        coordinator.cancelIfPreemptible(chatId, DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

        Instant now = clock.instant();
        Instant connectorTs = sent.timestamp() > 0 ? Instant.ofEpochSecond(sent.timestamp()) : now;
        // ADR 0006 §4, ADR 0010 §4: Reconcile factual last_human_message_at (avoiding sub-second
        // epoch truncation misses when paused within the same second as the manual Dashboard send).
        Instant effectiveHumanAt = connectorTs.isBefore(now) ? now : connectorTs;
        boolean autoUnpaused = contactSettingsService.reconcileHumanMessage(chatId, effectiveHumanAt);

        composingHoldRegistry.release(chatId);
        if (sent.msgId() > 0) {
            liveMonitorEventBus.publishMessagesHint(chatId, sent.msgId());
        }
        publishSnapshotChanged(chatId);

        long effectiveChatId = sent.chatId() > 0 ? sent.chatId() : chatId;
        String origin = (sent.origin() == null || sent.origin().isBlank()) ? "human" : sent.origin();
        return new SendHumanMessageResult(
                effectiveChatId,
                sent.msgId(),
                sent.timestamp(),
                origin,
                sent.cancelledJobs(),
                cancelledBurst,
                cancelledWakes,
                autoUnpaused);
    }

    /**
     * Clears any active behavioral takeover blackout for {@code chatId}, re-clamps pending wakes
     * against current recurring availability windows, and publishes an SSE snapshot update
     * (ADR 0011 §3, §5).
     */
    public ClearTakeoverBlackoutResult clearTakeoverBlackout(long chatId) {
        LiveContactSupport.requirePositiveChatId(chatId);
        boolean cleared = takeoverBlackoutRegistry.clear(chatId);
        int reclampedWakes = wakeService.reclampPendingWakes(chatId);
        publishSnapshotChanged(chatId);
        return new ClearTakeoverBlackoutResult(chatId, cleared, reclampedWakes);
    }

    /**
     * Evicts any warm {@link CacheSession} for {@code chatId} (ADR 0009 §3).
     */
    public SessionEvictResult evictSession(long chatId) {
        LiveContactSupport.requirePositiveChatId(chatId);
        boolean existed = sessionStore.peek(chatId).isPresent();
        sessionStore.evict(chatId);
        if (existed) {
            publishSnapshotChanged(chatId);
        }
        return new SessionEvictResult(chatId, existed);
    }

    private void assertWakeableMode(long chatId, PolicyMode baseMode, boolean autonomyPaused) {
        EffectiveModeResolver.Resolution resolution =
                effectiveModeResolver.resolve(chatId, baseMode, autonomyPaused);
        if (resolution.effectiveMode() == PolicyMode.IGNORE) {
            throw new AdminConflictException(
                    CODE_CONTACT_IGNORED, "Cannot wake chat_id=" + chatId + ": policy mode is ignore");
        }
        if (resolution.effectiveMode() == PolicyMode.OBSERVE_ONLY) {
            if (autonomyPaused && effectiveModeResolver.hasActiveTemporaryAutonomy(chatId, baseMode, false)) {
                throw new AdminConflictException(
                        CODE_CONTACT_PAUSED,
                        "Cannot wake chat_id=" + chatId + ": contact autonomy is paused");
            }
            throw new AdminConflictException(
                    CODE_CONTACT_OBSERVE_ONLY,
                    "Cannot wake chat_id=" + chatId + ": policy mode is observe_only");
        }
    }

    private void publishSnapshotChanged(long chatId) {
        liveMonitorEventBus.publishSnapshotChanged(chatId);
    }

    private String serializeSteeringHint(String hint) {
        try {
            return jsonMapper.writeValueAsString(Map.of("operator_steering_hint", hint));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize operator steering hint", ex);
        }
    }

    private static String normalizeSteeringHint(String steeringHint) {
        if (steeringHint == null) {
            return null;
        }
        String trimmed = steeringHint.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_STEERING_HINT_CHARS) {
            throw new IllegalArgumentException(
                    "steering_hint must not exceed " + MAX_STEERING_HINT_CHARS + " characters");
        }
        return trimmed;
    }
}
