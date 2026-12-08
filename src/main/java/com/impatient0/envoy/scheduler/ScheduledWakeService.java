package com.impatient0.envoy.scheduler;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.PolicyChangeListener;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.HumanTakeoverWebhookPayload;
import com.impatient0.envoy.webhook.IncomingBurstDispatcher;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Persistent macro-availability scheduler and due-wake dispatcher (ADR 0004 §3).
 * Routes inbound webhook bursts into active-conversation immediate execution or persisted
 * {@code scheduled_wakes} rows, coalesces follow-up bursts, accelerates wakes asynchronously
 * via {@link LlmUrgencyClassifier}, and triggers immediate/sub-poll-interval fast-path wakeups
 * outside the per-chat lock while {@link SchedulerConfiguration.ScheduledWakePoller} remains the
 * durable safety net.
 */
public class ScheduledWakeService implements IncomingBurstDispatcher, AutoCloseable {

    public static final String REASON_INCOMING_BURST = "incoming_burst";

    private static final Set<String> AVAILABILITY_FIELD_PATHS = Set.of(
            "availability_windows",
            "allow_emergency_quiet_hours_bypass",
            "availability_jitter",
            "pickup_curve.availability_windows",
            "pickup_curve.allow_emergency_quiet_hours_bypass");

    private static final Logger log = LoggerFactory.getLogger(ScheduledWakeService.class);

    private final SchedulerProperties properties;
    private final PolicyResolver policyResolver;
    private final CacheSessionStore sessionStore;
    private final ScheduledWakeRepository wakeRepository;
    private final DialogActorCoordinator coordinator;
    private final FocusPacingEngine focusPacingEngine;
    private final MacroAvailabilityPlanner availabilityPlanner;
    private final LlmUrgencyClassifier urgencyClassifier;
    private final TgCadenceMcpProperties mcpProperties;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final WakeupScheduler wakeupScheduler;
    private final ContactSettingsService contactSettingsService;
    private final EnvoyMetrics metrics;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ComposingHoldRegistry composingHoldRegistry;
    private final TakeoverBlackoutRegistry takeoverBlackoutRegistry;
    private final ConnectorActivityCache connectorActivityCache;
    private final java.util.function.LongConsumer composingHoldReleaseListener = this::onComposingHoldReleased;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentHashMap<Long, Object> chatLocks = new ConcurrentHashMap<>();

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                null,
                EnvoyMetrics.noop());
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            ContactSettingsService contactSettingsService) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                contactSettingsService,
                EnvoyMetrics.noop());
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                contactSettingsService,
                metrics,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                contactSettingsService,
                metrics,
                liveMonitorEventBus,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                contactSettingsService,
                metrics,
                liveMonitorEventBus,
                composingHoldRegistry,
                null,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            ConnectorActivityCache connectorActivityCache) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                new DefaultWakeupScheduler(),
                contactSettingsService,
                metrics,
                liveMonitorEventBus,
                composingHoldRegistry,
                takeoverBlackoutRegistry,
                connectorActivityCache);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                wakeupScheduler,
                null,
                EnvoyMetrics.noop(),
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler,
            ContactSettingsService contactSettingsService) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                wakeupScheduler,
                contactSettingsService,
                EnvoyMetrics.noop(),
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                wakeupScheduler,
                contactSettingsService,
                metrics,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                wakeupScheduler,
                contactSettingsService,
                metrics,
                liveMonitorEventBus,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry) {
        this(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock,
                wakeupScheduler,
                contactSettingsService,
                metrics,
                liveMonitorEventBus,
                composingHoldRegistry,
                null,
                null);
    }

    public ScheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock,
            WakeupScheduler wakeupScheduler,
            ContactSettingsService contactSettingsService,
            EnvoyMetrics metrics,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            ConnectorActivityCache connectorActivityCache) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.wakeRepository = Objects.requireNonNull(wakeRepository, "wakeRepository must not be null");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.focusPacingEngine = Objects.requireNonNull(focusPacingEngine, "focusPacingEngine must not be null");
        this.availabilityPlanner = Objects.requireNonNull(availabilityPlanner, "availabilityPlanner must not be null");
        this.urgencyClassifier = Objects.requireNonNull(urgencyClassifier, "urgencyClassifier must not be null");
        this.mcpProperties = Objects.requireNonNull(mcpProperties, "mcpProperties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.wakeupScheduler = Objects.requireNonNull(wakeupScheduler, "wakeupScheduler must not be null");
        this.contactSettingsService = contactSettingsService;
        this.metrics = metrics == null ? EnvoyMetrics.noop() : metrics;
        this.liveMonitorEventBus = liveMonitorEventBus;
        this.composingHoldRegistry = composingHoldRegistry;
        this.takeoverBlackoutRegistry = takeoverBlackoutRegistry;
        this.connectorActivityCache = connectorActivityCache;
        if (this.composingHoldRegistry != null) {
            this.composingHoldRegistry.addReleaseListener(composingHoldReleaseListener);
        }
    }

    @Override
    public boolean submitIncomingBurst(IncomingBurstWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (!properties.isEnabled()) {
            return coordinator.submit(payload);
        }

        long chatId = payload.chatId();
        ContactSettings settings = contactSettingsService != null
                ? contactSettingsService.getOrDefault(chatId)
                : ContactSettings.defaultFor(chatId);
        if (settings.autonomyPaused()) {
            log.debug("Ignoring incoming_burst for chat_id={}: autonomy_paused=true", chatId);
            return true;
        }
        ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
        if (policy.mode() == PolicyMode.IGNORE || policy.mode() == PolicyMode.OBSERVE_ONLY) {
            log.debug("Ignoring incoming_burst for chat_id={} under mode={}", chatId, policy.mode());
            return true;
        }

        long wakeId;
        Instant persistedWakeAt;
        Instant persistedNow;
        List<WebhookBurstMessage> messagesToClassify;
        boolean skipUrgencyClassification;
        Object lock = lockFor(chatId);
        synchronized (lock) {
            Instant now = clock.instant();
            // ADR 0005 §2, ADR 0008 §1: Continuous probabilistic focus using chat's resolved 3-tier focus config.
            double focusBefore = focusPacingEngine.currentFocus(policy, chatId, now);
            double focus = focusPacingEngine.recordPeerMessages(
                    policy,
                    chatId,
                    payload.burstMessages().size(),
                    payload.daemonInChat(),
                    payload.lastDaemonInChatAt(),
                    now);

            Instant blackoutUntil = activeBlackoutUntil(chatId);
            boolean immediateInChat = payload.daemonInChat();
            boolean immediateZeroDelay = policy.pickupCurve().minDelay().isZero()
                    && policy.pickupCurve().maxDelay().isZero()
                    && availabilityPlanner.isAvailable(policy, chatId, now, blackoutUntil);
            // ADR 0010 §4: Never take the immediate bypass while a Dashboard composing hold is active;
            // persist/coalesce into scheduled_wakes so pollDueWakes holds it until release/expiry.
            boolean composingHoldActive = composingHoldRegistry != null && composingHoldRegistry.isHeld(chatId);

            if (!composingHoldActive && (immediateInChat || immediateZeroDelay)) {
                int cancelled = wakeRepository.cancelPendingByChatIdAndReason(chatId, REASON_INCOMING_BURST, now);
                metrics.recordWakeLifecycle("cancelled", cancelled);
                log.info(
                        "Immediate incoming_burst bypass chat_id={} daemon_in_chat={} zero_delay={} focus_before={} focus_after={}",
                        chatId,
                        immediateInChat,
                        immediateZeroDelay,
                        formatFocus(focusBefore),
                        formatFocus(focus));
                return coordinator.submit(payload);
            }

            List<ScheduledWake> existingPending =
                    wakeRepository.findPendingByChatIdAndReason(chatId, REASON_INCOMING_BURST);
            if (existingPending.isEmpty()) {
                Duration pickupDelay = focusPacingEngine.samplePickupDelay(policy, focus, false);
                Duration safeDelay = (pickupDelay == null || pickupDelay.isNegative()) ? Duration.ZERO : pickupDelay;
                Instant rawWakeAt = now.plus(safeDelay);
                Instant candidateWakeAt = availabilityPlanner.clampToAvailability(
                        policy, chatId, rawWakeAt, blackoutUntil);
                DelayedBurstWakePayload wakePayload = new DelayedBurstWakePayload(
                        defaultDialogMcpUrl(),
                        payload.burstMessages(),
                        payload.abortedDraft());
                wakeId = wakeRepository.insert(new ScheduledWake(
                        null,
                        chatId,
                        REASON_INCOMING_BURST,
                        candidateWakeAt,
                        rawWakeAt,
                        "pending",
                        WakeUrgency.NORMAL.dbValue(),
                        null,
                        null,
                        serializeDelayedPayload(wakePayload),
                        now,
                        now));
                persistedWakeAt = candidateWakeAt;
                messagesToClassify = payload.burstMessages();
                skipUrgencyClassification = false;
                metrics.recordWakeLifecycle("scheduled");
                log.info(
                        "Scheduled incoming_burst wake chat_id={} wake_id={} focus_before={} focus_after={} delay_sec={} wake_at={} urgency={}",
                        chatId,
                        wakeId,
                        formatFocus(focusBefore),
                        formatFocus(focus),
                        formatDelaySec(now, candidateWakeAt),
                        candidateWakeAt,
                        WakeUrgency.NORMAL.dbValue());
            } else {
                ScheduledWake existing = existingPending.getFirst();
                DelayedBurstWakePayload prev = deserializeDelayedPayload(existing.payloadJson());
                List<WebhookBurstMessage> mergedMessages = mergeBurstMessages(
                        prev.burstMessages(), payload.burstMessages());
                DelayedBurstWakePayload mergedPayload = new DelayedBurstWakePayload(
                        defaultDialogMcpUrl(),
                        mergedMessages,
                        payload.abortedDraft() != null ? payload.abortedDraft() : prev.abortedDraft());
                // ADR 0005 §2, ADR 0007 §3: Proportionally accelerate remaining delay against raw_wake_at
                // so pending-wake re-clamping preserves exact unclamped targets across availability edits.
                Instant existingRawWakeAt = existing.rawWakeAt() != null ? existing.rawWakeAt() : existing.wakeAt();
                Duration remaining = Duration.between(now, existingRawWakeAt);
                Duration acceleratedDelay = focusPacingEngine.acceleratePendingDelay(
                        policy, remaining, focusBefore, focus, false);
                Instant candidateRawWakeAt = now.plus(acceleratedDelay);
                Instant nextRawWakeAt = candidateRawWakeAt.isBefore(existingRawWakeAt)
                        ? candidateRawWakeAt
                        : existingRawWakeAt;
                Instant candidateWakeAt = availabilityPlanner.clampToAvailability(
                        policy, chatId, nextRawWakeAt, blackoutUntil);
                Instant effectiveWakeAt = (candidateWakeAt.isBefore(existing.wakeAt())
                        || (blackoutUntil != null && existing.wakeAt().isBefore(blackoutUntil)))
                        ? candidateWakeAt
                        : existing.wakeAt();
                wakeRepository.coalesceWake(
                        existing.id(),
                        effectiveWakeAt,
                        nextRawWakeAt,
                        existing.urgency(),
                        null,
                        null,
                        serializeDelayedPayload(mergedPayload),
                        now);
                wakeId = existing.id();
                persistedWakeAt = effectiveWakeAt;
                messagesToClassify = mergedMessages;
                // ADR 0005 §2: Skip duplicate classifier LLM calls once the pending wake is already EMERGENCY.
                skipUrgencyClassification = WakeUrgency.fromDbValue(existing.urgency()) == WakeUrgency.EMERGENCY;
                metrics.recordWakeLifecycle("coalesced");
                log.info(
                        "Coalesced incoming_burst wake chat_id={} wake_id={} focus_before={} focus_after={} delay_sec={} wake_at={} urgency={}",
                        chatId,
                        wakeId,
                        formatFocus(focusBefore),
                        formatFocus(focus),
                        formatDelaySec(now, effectiveWakeAt),
                        effectiveWakeAt,
                        existing.urgency());
            }
            persistedNow = now;
        }

        scheduleWakeupIfSoon(persistedWakeAt, persistedNow);
        publishSnapshotChanged(chatId);

        if (!skipUrgencyClassification && urgencyClassifier.isAvailable() && !messagesToClassify.isEmpty()) {
            List<WebhookBurstMessage> snapshot = List.copyOf(messagesToClassify);
            Thread.ofVirtual()
                    .name("envoy-urgency-classify-" + chatId + "-" + wakeId)
                    .start(() -> classifyAndAccelerate(wakeId, chatId, policy, snapshot));
        }
        return true;
    }

    @Override
    public void onHumanTakeover(HumanTakeoverWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        long chatId = payload.chatId();
        boolean cancelledAnyWake;
        boolean cancelledInFlightTurn;
        boolean activatedBlackout = false;
        // ADR 0005 §1, §2; ADR 0006 §4; ADR 0011 §3 (Invariant 1):
        // Cancel pending incoming_burst wakes, zero focus, cancel any pre-commit in-flight turn
        // with CancelReason.HUMAN_TAKEOVER, activate Envoy's 3-tier behavioral blackout when positive,
        // and clear autonomy_paused strictly on manual outgoing_message (never read_receipt or draft).
        synchronized (lockFor(chatId)) {
            Instant now = clock.instant();
            int cancelled = wakeRepository.cancelPendingByChatIdAndReason(
                    chatId, REASON_INCOMING_BURST, now);
            cancelledAnyWake = cancelled > 0;
            metrics.recordWakeLifecycle("cancelled", cancelled);
            focusPacingEngine.resetOnTakeover(chatId);
            cancelledInFlightTurn = coordinator.cancelIfPreemptible(
                    chatId, DialogTurnContext.CancelReason.HUMAN_TAKEOVER);

            ContactSettings settings = contactSettingsService != null
                    ? contactSettingsService.getOrDefault(chatId)
                    : ContactSettings.defaultFor(chatId);
            if (contactSettingsService != null
                    && payload.triggerReason() != null
                    && "outgoing_message".equalsIgnoreCase(payload.triggerReason().strip())) {
                contactSettingsService.resumeChat(chatId);
                settings = contactSettingsService.getOrDefault(chatId);
            }

            if (takeoverBlackoutRegistry != null) {
                ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
                Duration cooldown = policy.takeoverCooldownFor(payload.triggerReason());
                if (cooldown != null && !cooldown.isZero() && !cooldown.isNegative()) {
                    takeoverBlackoutRegistry.record(chatId, cooldown, payload.triggerReason());
                    activatedBlackout = true;
                }
            }
        }
        if (cancelledAnyWake || cancelledInFlightTurn || !activatedBlackout) {
            publishSnapshotChanged(chatId);
        }
    }

    /**
     * Schedules a proactive wake (used by M3.2b missions and standing directives).
     */
    public long scheduleProactiveWake(
            long chatId,
            String reason,
            Instant wakeAt,
            String urgency,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            String payloadJson) {
        return scheduleProactiveWake(
                chatId,
                reason,
                wakeAt,
                wakeAt,
                urgency,
                cachedDialogToken,
                tokenExpiresAt,
                payloadJson);
    }

    /**
     * Schedules a proactive wake persisting both materialized {@code wake_at} and unclamped
     * {@code raw_wake_at} so availability edits re-clamp accurately (ADR 0007 §3).
     */
    public long scheduleProactiveWake(
            long chatId,
            String reason,
            Instant wakeAt,
            Instant rawWakeAt,
            String urgency,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            String payloadJson) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chatId must be positive");
        }
        if (reason == null || reason.isBlank() || REASON_INCOMING_BURST.equals(reason.strip())) {
            throw new IllegalArgumentException("Proactive wake reason must be non-blank and not '" + REASON_INCOMING_BURST + "'");
        }
        Objects.requireNonNull(wakeAt, "wakeAt must not be null");
        Instant effectiveRawWakeAt = rawWakeAt != null ? rawWakeAt : wakeAt;
        WakeUrgency normalizedUrgency = WakeUrgency.fromDbValue(urgency);

        long wakeId;
        Instant now;
        synchronized (lockFor(chatId)) {
            now = clock.instant();
            wakeId = wakeRepository.insert(new ScheduledWake(
                    null,
                    chatId,
                    reason.strip(),
                    wakeAt,
                    effectiveRawWakeAt,
                    "pending",
                    normalizedUrgency.dbValue(),
                    cachedDialogToken,
                    tokenExpiresAt,
                    payloadJson,
                    now,
                    now));
            metrics.recordWakeLifecycle("scheduled");
            log.info(
                    "Scheduled proactive wake chat_id={} wake_id={} reason={} delay_sec={} wake_at={} urgency={}",
                    chatId,
                    wakeId,
                    reason.strip(),
                    formatDelaySec(now, wakeAt),
                    wakeAt,
                    normalizedUrgency.dbValue());
        }
        scheduleWakeupIfSoon(wakeAt, now);
        publishSnapshotChanged(chatId);
        return wakeId;
    }

    /**
     * Re-clamps all pending wakes for {@code chatId} against current availability policy using the
     * immutable {@code raw_wake_at} target (ADR 0007 §3).
     */
    public int reclampPendingWakes(long chatId) {
        if (chatId <= 0 || closed.get()) {
            return 0;
        }
        // Ensure any file mtime reload finishes before acquiring per-chat lock.
        policyResolver.catalogProvider().current();

        List<Instant> wakeupsToSchedule = new ArrayList<>();
        Instant now;
        int updatedCount = 0;
        synchronized (lockFor(chatId)) {
            now = clock.instant();
            List<ScheduledWake> pending = wakeRepository.findPendingByChatId(chatId);
            if (pending.isEmpty()) {
                return 0;
            }
            ContactSettings settings = contactSettingsService != null
                    ? contactSettingsService.getOrDefault(chatId)
                    : ContactSettings.defaultFor(chatId);
            ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
            Instant blackoutUntil = activeBlackoutUntil(chatId);

            for (ScheduledWake wake : pending) {
                Instant rawWakeAt = wake.rawWakeAt() != null ? wake.rawWakeAt() : wake.wakeAt();
                Instant baseInstant = rawWakeAt.isAfter(now) ? rawWakeAt : now;
                WakeUrgency urgency = WakeUrgency.fromDbValue(wake.urgency());
                boolean bypass = shouldBypassAvailability(wake.reason(), urgency, policy);
                Instant effectiveWakeAt = bypass
                        ? applyMechanicalFuseFloor(chatId, wake.reason(), baseInstant, now)
                        : availabilityPlanner.clampToAvailability(policy, chatId, baseInstant, blackoutUntil);
                if (!effectiveWakeAt.equals(wake.wakeAt())) {
                    if (wakeRepository.updatePendingWakeAt(wake.id(), effectiveWakeAt, now) > 0) {
                        updatedCount++;
                        wakeupsToSchedule.add(effectiveWakeAt);
                        log.info(
                                "Re-clamped pending wake chat_id={} wake_id={} raw_wake_at={} old_wake_at={} new_wake_at={}",
                                chatId,
                                wake.id(),
                                rawWakeAt,
                                wake.wakeAt(),
                                effectiveWakeAt);
                    }
                }
            }
        }
        for (Instant wakeAt : wakeupsToSchedule) {
            scheduleWakeupIfSoon(wakeAt, now);
        }
        if (updatedCount > 0) {
            publishSnapshotChanged(chatId);
        }
        return updatedCount;
    }

    /**
     * Re-clamps all pending wakes across all chats (used when global defaults, profiles, modifiers,
     * or {@code config/policies.yaml} change; ADR 0007 §3).
     */
    public int reclampAllPendingWakes() {
        if (closed.get()) {
            return 0;
        }
        List<ScheduledWake> allPending = wakeRepository.findAllPending();
        if (allPending.isEmpty()) {
            return 0;
        }
        Set<Long> chatIds = new LinkedHashSet<>();
        for (ScheduledWake wake : allPending) {
            chatIds.add(wake.chatId());
        }
        int totalUpdated = 0;
        for (long chatId : chatIds) {
            totalUpdated += reclampPendingWakes(chatId);
        }
        return totalUpdated;
    }

    public void onPolicyChanged(PolicyChangeListener.PolicyChangeEvent event) {
        if (event == null || closed.get()) {
            return;
        }
        if (event.kind() == PolicyChangeListener.PolicyChangeEvent.Kind.CATALOG_RELOADED) {
            reclampAllPendingWakes();
            return;
        }
        if (!affectsWakeAvailability(event.changedFieldPaths())) {
            return;
        }
        if (event.scopeType() == PolicyOverrideSchema.ScopeType.CHAT) {
            Long targetChatId = event.chatId();
            if (targetChatId == null && event.scopeKey() != null) {
                try {
                    targetChatId = Long.parseLong(event.scopeKey());
                } catch (NumberFormatException ignored) {
                    targetChatId = null;
                }
            }
            if (targetChatId != null && targetChatId > 0) {
                reclampPendingWakes(targetChatId);
                return;
            }
        }
        reclampAllPendingWakes();
    }

    private static boolean affectsWakeAvailability(Set<String> changedFieldPaths) {
        if (changedFieldPaths == null || changedFieldPaths.isEmpty()) {
            return true;
        }
        for (String path : changedFieldPaths) {
            if (AVAILABILITY_FIELD_PATHS.contains(path)) {
                return true;
            }
        }
        return false;
    }

    public int cancelPendingProactiveWakes(long chatId) {
        int cancelled;
        synchronized (lockFor(chatId)) {
            cancelled = wakeRepository.cancelPendingProactiveByChatId(chatId, clock.instant());
            metrics.recordWakeLifecycle("cancelled", cancelled);
        }
        if (cancelled > 0) {
            publishSnapshotChanged(chatId);
        }
        return cancelled;
    }

    public int cancelPendingByReason(long chatId, String reason) {
        if (reason == null || reason.isBlank()) {
            return 0;
        }
        int cancelled;
        synchronized (lockFor(chatId)) {
            cancelled = wakeRepository.cancelPendingByChatIdAndReason(chatId, reason.strip(), clock.instant());
            metrics.recordWakeLifecycle("cancelled", cancelled);
        }
        if (cancelled > 0) {
            publishSnapshotChanged(chatId);
        }
        return cancelled;
    }

    public int cancelAllPendingWakes(long chatId) {
        int cancelled;
        synchronized (lockFor(chatId)) {
            cancelled = wakeRepository.cancelAllPendingByChatId(chatId, clock.instant());
            metrics.recordWakeLifecycle("cancelled", cancelled);
        }
        if (cancelled > 0) {
            publishSnapshotChanged(chatId);
        }
        return cancelled;
    }

    /**
     * Cancels pending {@code incoming_burst} wakes for {@code chatId} whose buffered peer messages
     * all have {@code msg_id <= maxMsgId}, preserving any newer concurrent peer bursts and leaving
     * unrelated proactive mission wakes untouched (ADR 0010 §4).
     */
    public int cancelPendingIncomingBurstWakesUpTo(long chatId, long maxMsgId) {
        if (chatId <= 0) {
            return 0;
        }
        if (maxMsgId <= 0) {
            return cancelPendingByReason(chatId, REASON_INCOMING_BURST);
        }
        int cancelled = 0;
        synchronized (lockFor(chatId)) {
            Instant now = clock.instant();
            List<ScheduledWake> pending = wakeRepository.findPendingByChatIdAndReason(chatId, REASON_INCOMING_BURST);
            for (ScheduledWake wake : pending) {
                DelayedBurstWakePayload payload = deserializeDelayedPayload(wake.payloadJson());
                boolean hasNewerMessage = payload.burstMessages().stream()
                        .anyMatch(msg -> msg != null && msg.msgId() > maxMsgId);
                if (!hasNewerMessage) {
                    if (wakeRepository.updateStatus(wake.id(), "cancelled", now) > 0) {
                        cancelled++;
                    }
                }
            }
            metrics.recordWakeLifecycle("cancelled", cancelled);
        }
        if (cancelled > 0) {
            publishSnapshotChanged(chatId);
        }
        return cancelled;
    }

    /**
     * Kicks a fast-path due-wake poll whenever a composing hold releases or expires and {@code chatId}
     * has due pending wakes waiting (ADR 0010 §4).
     */
    public void onComposingHoldReleased(long chatId) {
        if (closed.get() || chatId <= 0) {
            return;
        }
        Instant now = clock.instant();
        List<ScheduledWake> pending = wakeRepository.findPendingByChatId(chatId);
        boolean hasDue = pending.stream().anyMatch(wake -> wake.wakeAt() != null && !wake.wakeAt().isAfter(now));
        if (hasDue) {
            wakeupScheduler.kickNow(this::runPollDueWakesSafely);
        }
    }

    /**
     * Immediately claims and dispatches the earliest pending wake for {@code chatId}, bypassing
     * quiet-hours clamping (ADR 0009 §1, §3).
     *
     * @return the claimed wake ID if a pending wake was dispatched, or empty if none existed.
     */
    public Optional<Long> forceDispatchPendingWake(long chatId, String steeringPayloadJson) {
        if (chatId <= 0 || closed.get()) {
            return Optional.empty();
        }
        ScheduledWake claimed;
        DialogTurnTrigger trigger;
        synchronized (lockFor(chatId)) {
            List<ScheduledWake> pending = wakeRepository.findPendingByChatId(chatId);
            if (pending.isEmpty()) {
                return Optional.empty();
            }
            ScheduledWake current = pending.getFirst();
            Instant claimTime = clock.instant();
            if (wakeRepository.claimPending(current.id(), claimTime) == 0) {
                return Optional.empty();
            }
            claimed = current;
            final long claimedWakeId = current.id();
            java.util.function.Consumer<DialogTurnTrigger.WakeTerminalStatus> completionCallback =
                    buildWakeCompletionCallback(claimedWakeId, current.chatId());
            if (REASON_INCOMING_BURST.equals(current.reason())) {
                DelayedBurstWakePayload delayed = deserializeDelayedPayload(current.payloadJson());
                trigger = new DialogTurnTrigger.DelayedBurstTrigger(
                        current.id(),
                        current.chatId(),
                        delayed.dialogMcpUrl(),
                        current.cachedDialogToken(),
                        current.tokenExpiresAt(),
                        delayed.burstMessages(),
                        delayed.abortedDraft(),
                        steeringPayloadJson,
                        completionCallback);
            } else {
                String mergedPayload = mergeSteeringPayload(current.payloadJson(), steeringPayloadJson);
                trigger = new DialogTurnTrigger.ProactiveWakeTrigger(
                        current.id(),
                        current.chatId(),
                        current.reason(),
                        mergedPayload,
                        defaultDialogMcpUrl(),
                        current.cachedDialogToken(),
                        current.tokenExpiresAt(),
                        completionCallback);
            }
        }
        if (coordinator.submit(trigger)) {
            metrics.recordWakeLifecycle("dispatched");
            publishSnapshotChanged(chatId);
            return Optional.of(claimed.id());
        }
        wakeRepository.resetDispatchedToPending(claimed.id(), clock.instant());
        return Optional.empty();
    }

    /**
     * Immediately dispatches a drained unsettled burst for {@code chatId} with an optional operator
     * steering payload in Block 4, updating focus and coalescing/cancelling any pending
     * {@code incoming_burst} wake row (ADR 0009 §3).
     */
    public boolean forceDispatchBurst(IncomingBurstWebhookPayload payload, String steeringPayloadJson) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (closed.get()) {
            return false;
        }
        long chatId = payload.chatId();
        List<WebhookBurstMessage> mergedMessages = payload.burstMessages();
        AbortedDraftSummary effectiveAbortedDraft = payload.abortedDraft();

        synchronized (lockFor(chatId)) {
            Instant now = clock.instant();
            ContactSettings settings = contactSettingsService != null
                    ? contactSettingsService.getOrDefault(chatId)
                    : ContactSettings.defaultFor(chatId);
            ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
            focusPacingEngine.recordPeerMessages(
                    policy,
                    chatId,
                    payload.burstMessages().size(),
                    payload.daemonInChat(),
                    payload.lastDaemonInChatAt(),
                    now);

            List<ScheduledWake> existingPending =
                    wakeRepository.findPendingByChatIdAndReason(chatId, REASON_INCOMING_BURST);
            if (!existingPending.isEmpty()) {
                ScheduledWake existing = existingPending.getFirst();
                DelayedBurstWakePayload prev = deserializeDelayedPayload(existing.payloadJson());
                mergedMessages = mergeBurstMessages(prev.burstMessages(), payload.burstMessages());
                if (effectiveAbortedDraft == null) {
                    effectiveAbortedDraft = prev.abortedDraft();
                }
                int cancelled = wakeRepository.cancelPendingByChatIdAndReason(chatId, REASON_INCOMING_BURST, now);
                metrics.recordWakeLifecycle("cancelled", cancelled);
            }
        }

        DialogTurnTrigger trigger = new DialogTurnTrigger.DelayedBurstTrigger(
                0L,
                chatId,
                defaultDialogMcpUrl(),
                null,
                null,
                mergedMessages,
                effectiveAbortedDraft,
                steeringPayloadJson,
                status -> {});
        return coordinator.submit(trigger);
    }

    /**
     * Submits a fresh proactive turn directly to {@link DialogActorCoordinator} without persisting a
     * {@code scheduled_wakes} row (used by Dashboard Force Wake on idle contacts; ADR 0009 §3).
     */
    public boolean dispatchImmediateProactiveTurn(long chatId, String reason, String payloadJson) {
        if (chatId <= 0 || closed.get()) {
            return false;
        }
        String effectiveReason = (reason == null || reason.isBlank()) ? "admin_force_wake" : reason.strip();
        DialogTurnTrigger trigger = new DialogTurnTrigger.ProactiveWakeTrigger(
                0L,
                chatId,
                effectiveReason,
                payloadJson,
                defaultDialogMcpUrl(),
                null,
                null,
                status -> {});
        return coordinator.submit(trigger);
    }

    /**
     * Polls {@code scheduled_wakes} for due pending rows, atomically claims each row as {@code dispatched},
     * and enqueues the corresponding {@link DialogTurnTrigger} on {@link DialogActorCoordinator}.
     *
     * @return number of wakes claimed and submitted during this tick.
     */
    public int pollDueWakes() {
        // Refresh catalog snapshot outside per-chat locks so direct policies.yaml mtime edits
        // recompose and re-clamp pending wakes before due-row scanning (ADR 0007 §3).
        policyResolver.catalogProvider().current();
        List<ScheduledWake> dueWakes = wakeRepository.findDuePending(clock.instant());
        if (dueWakes.isEmpty()) {
            return 0;
        }

        int dispatchedCount = 0;
        for (ScheduledWake wake : dueWakes) {
            DialogTurnTrigger trigger;
            Instant reclampedWakeAt = null;
            Instant reclampNow = null;
            Instant deferredHoldUntil = null;
            Instant deferredNow = null;
            synchronized (lockFor(wake.chatId())) {
                ScheduledWake current = wakeRepository.findById(wake.id()).orElse(null);
                if (current == null || !"pending".equals(current.status())) {
                    continue;
                }
                Instant claimTime = clock.instant();
                if (current.wakeAt().isAfter(claimTime)) {
                    continue;
                }
                // ADR 0010 §4: Defer claiming due wakes while a Dashboard composing hold is active on chat_id.
                Optional<Instant> holdUntil = composingHoldRegistry != null
                        ? composingHoldRegistry.activeExpiresAt(current.chatId())
                        : Optional.empty();
                if (holdUntil.isPresent()) {
                    deferredHoldUntil = holdUntil.get();
                    deferredNow = claimTime;
                    trigger = null;
                } else {
                // Dispatch-time availability guard: direct policies.yaml mtime edits tightening
                // quiet hours or active Envoy behavioral takeover blackouts re-clamp non-bypass
                // wakes; emergency bypass wakes still honor tg-cadence's ~5s mechanical fuse
                // (ADR 0007 §3, ADR 0009 §1, ADR 0011 §3 Invariant 2).
                ContactSettings settings = contactSettingsService != null
                        ? contactSettingsService.getOrDefault(current.chatId())
                        : ContactSettings.defaultFor(current.chatId());
                ResolvedPolicy policy = policyResolver.resolve(current.chatId(), settings.tags());
                WakeUrgency urgency = WakeUrgency.fromDbValue(current.urgency());
                boolean availabilityBypass = shouldBypassAvailability(current.reason(), urgency, policy);
                Instant blackoutUntil = activeBlackoutUntil(current.chatId());
                Instant mechanicalFuseFloor = availabilityBypass
                        ? activeMechanicalTakeoverFloor(current.chatId(), current.reason(), claimTime)
                        : null;
                if (mechanicalFuseFloor != null && claimTime.isBefore(mechanicalFuseFloor)) {
                    Instant rawWakeAt = current.rawWakeAt() != null ? current.rawWakeAt() : current.wakeAt();
                    Instant baseInstant = rawWakeAt.isAfter(claimTime) ? rawWakeAt : claimTime;
                    Instant reclamped = baseInstant.isBefore(mechanicalFuseFloor)
                            ? mechanicalFuseFloor
                            : baseInstant;
                    if (reclamped.isAfter(claimTime)) {
                        wakeRepository.updatePendingWakeAt(current.id(), reclamped, claimTime);
                        reclampedWakeAt = reclamped;
                        reclampNow = claimTime;
                        log.info(
                                "Deferred emergency wake behind connector mechanical fuse chat_id={} wake_id={} old_wake_at={} new_wake_at={}",
                                current.chatId(),
                                current.id(),
                                current.wakeAt(),
                                reclamped);
                    }
                } else if (!availabilityBypass
                        && !availabilityPlanner.isAvailable(policy, current.chatId(), claimTime, blackoutUntil)) {
                    Instant rawWakeAt = current.rawWakeAt() != null ? current.rawWakeAt() : current.wakeAt();
                    Instant baseInstant = rawWakeAt.isAfter(claimTime) ? rawWakeAt : claimTime;
                    Instant reclamped = availabilityPlanner.clampToAvailability(
                            policy, current.chatId(), baseInstant, blackoutUntil);
                    if (reclamped.isAfter(claimTime)) {
                        wakeRepository.updatePendingWakeAt(current.id(), reclamped, claimTime);
                        reclampedWakeAt = reclamped;
                        reclampNow = claimTime;
                        log.info(
                                "Re-clamped due wake outside availability at dispatch time chat_id={} wake_id={} old_wake_at={} new_wake_at={}",
                                current.chatId(),
                                current.id(),
                                current.wakeAt(),
                                reclamped);
                    }
                }
                if (reclampedWakeAt != null) {
                    // Skip claiming/dispatching; fast-path timer will schedule outside lock if soon.
                    trigger = null;
                } else {
                    if (wakeRepository.claimPending(current.id(), claimTime) == 0) {
                        continue;
                    }
                    final long claimedWakeId = current.id();
                    java.util.function.Consumer<DialogTurnTrigger.WakeTerminalStatus> completionCallback =
                            buildWakeCompletionCallback(claimedWakeId, current.chatId());
                    if (REASON_INCOMING_BURST.equals(current.reason())) {
                        DelayedBurstWakePayload delayed = deserializeDelayedPayload(current.payloadJson());
                        trigger = new DialogTurnTrigger.DelayedBurstTrigger(
                                current.id(),
                                current.chatId(),
                                delayed.dialogMcpUrl(),
                                current.cachedDialogToken(),
                                current.tokenExpiresAt(),
                                delayed.burstMessages(),
                                delayed.abortedDraft(),
                                completionCallback);
                    } else {
                        trigger = new DialogTurnTrigger.ProactiveWakeTrigger(
                                current.id(),
                                current.chatId(),
                                current.reason(),
                                current.payloadJson(),
                                defaultDialogMcpUrl(),
                                current.cachedDialogToken(),
                                current.tokenExpiresAt(),
                                completionCallback);
                    }
                }
                }
            }

            if (deferredHoldUntil != null) {
                scheduleWakeupIfSoon(deferredHoldUntil, deferredNow);
                continue;
            }

            if (reclampedWakeAt != null) {
                scheduleWakeupIfSoon(reclampedWakeAt, reclampNow);
                continue;
            }

            if (coordinator.submit(trigger)) {
                metrics.recordWakeLifecycle("dispatched");
                dispatchedCount++;
                publishSnapshotChanged(wake.chatId());
            } else {
                wakeRepository.resetDispatchedToPending(wake.id(), clock.instant());
            }
        }
        return dispatchedCount;
    }

    void classifyAndAccelerate(
            long wakeId,
            long chatId,
            ResolvedPolicy policy,
            List<WebhookBurstMessage> messages) {
        WakeUrgency classified = urgencyClassifier.classify(chatId, messages);
        if (classified == WakeUrgency.NORMAL) {
            return;
        }

        Instant effectiveWakeAt;
        Instant acceleratedAt;
        synchronized (lockFor(chatId)) {
            ScheduledWake current = wakeRepository.findById(wakeId).orElse(null);
            if (current == null || !"pending".equals(current.status())) {
                return;
            }
            Instant now = clock.instant();
            Instant existingRawWakeAt = current.rawWakeAt() != null ? current.rawWakeAt() : current.wakeAt();
            Instant acceleratedRaw = availabilityPlanner.sampleAcceleratedRawWake(policy, now, classified);
            Instant nextRawWakeAt = acceleratedRaw.isBefore(existingRawWakeAt)
                    ? acceleratedRaw
                    : existingRawWakeAt;
            WakeUrgency mergedUrgency = WakeUrgency.max(WakeUrgency.fromDbValue(current.urgency()), classified);
            Instant blackoutUntil = activeBlackoutUntil(chatId);
            boolean bypass = shouldBypassAvailability(current.reason(), mergedUrgency, policy);
            Instant fuseFloor = bypass
                    ? activeMechanicalTakeoverFloor(chatId, current.reason(), now)
                    : null;
            // ADR 0011 §3 (Invariant 2): Auto-detected EMERGENCY bypasses behavioral blackout/quiet hours
            // when enabled, but never schedules earlier than tg-cadence's ~5s mechanical takeover fuse.
            Instant candidateWakeAt = bypass
                    ? applyMechanicalFuseFloor(chatId, current.reason(), nextRawWakeAt, now)
                    : availabilityPlanner.clampToAvailability(policy, chatId, nextRawWakeAt, blackoutUntil);
            boolean currentBelowBlackout = !bypass && blackoutUntil != null && current.wakeAt().isBefore(blackoutUntil);
            boolean currentBelowFuse = fuseFloor != null && current.wakeAt().isBefore(fuseFloor);
            effectiveWakeAt = (candidateWakeAt.isBefore(current.wakeAt()) || currentBelowBlackout || currentBelowFuse)
                    ? candidateWakeAt
                    : current.wakeAt();
            acceleratedAt = now;
            wakeRepository.coalesceWake(
                    wakeId,
                    effectiveWakeAt,
                    nextRawWakeAt,
                    mergedUrgency.dbValue(),
                    null,
                    null,
                    null,
                    now);
            metrics.recordWakeLifecycle("accelerated");
            log.info(
                    "Accelerated pending wake wake_id={} chat_id={} urgency={} wake_at={}",
                    wakeId,
                    chatId,
                    mergedUrgency.dbValue(),
                    effectiveWakeAt);
        }
        scheduleWakeupIfSoon(effectiveWakeAt, acceleratedAt);
        publishSnapshotChanged(chatId);
    }

    private java.util.function.Consumer<DialogTurnTrigger.WakeTerminalStatus> buildWakeCompletionCallback(
            long wakeId, long chatId) {
        return status -> {
            if (status == DialogTurnTrigger.WakeTerminalStatus.DEFERRED) {
                deferDispatchedWake(wakeId, chatId);
                return;
            }
            wakeRepository.updateStatus(wakeId, status.dbValue(), clock.instant());
            if (status == DialogTurnTrigger.WakeTerminalStatus.CANCELLED) {
                metrics.recordWakeLifecycle("cancelled");
            }
            publishSnapshotChanged(chatId);
        };
    }

    /**
     * Reschedules a dispatched proactive wake back to {@code pending} after a transient
     * {@code human_active_in_chat_recently} guard so active missions/directives are not orphaned
     * (ADR 0004 §3, ADR 0009 §1).
     */
    private void deferDispatchedWake(long wakeId, long chatId) {
        if (closed.get()) {
            return;
        }
        Instant scheduledWakeAt = null;
        Instant scheduledNow = null;
        synchronized (lockFor(chatId)) {
            ScheduledWake current = wakeRepository.findById(wakeId).orElse(null);
            if (current == null || !"dispatched".equals(current.status())) {
                return;
            }
            Instant now = clock.instant();
            Instant nextRawWakeAt = now.plus(properties.getProactiveTakeoverDeferDelay());
            ContactSettings settings = contactSettingsService != null
                    ? contactSettingsService.getOrDefault(chatId)
                    : ContactSettings.defaultFor(chatId);
            ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
            WakeUrgency urgency = WakeUrgency.fromDbValue(current.urgency());
            Instant blackoutUntil = activeBlackoutUntil(chatId);
            Instant nextWakeAt = shouldBypassAvailability(current.reason(), urgency, policy)
                    ? nextRawWakeAt
                    : availabilityPlanner.clampToAvailability(policy, chatId, nextRawWakeAt, blackoutUntil);
            if (wakeRepository.rescheduleDispatchedToPending(wakeId, nextWakeAt, nextRawWakeAt, now) > 0) {
                metrics.recordWakeLifecycle("deferred");
                log.info(
                        "Deferred proactive wake chat_id={} wake_id={} reason={} delay_sec={} wake_at={} urgency={}",
                        chatId,
                        wakeId,
                        current.reason(),
                        formatDelaySec(now, nextWakeAt),
                        nextWakeAt,
                        urgency.dbValue());
                scheduledWakeAt = nextWakeAt;
                scheduledNow = now;
            }
        }
        if (scheduledWakeAt != null) {
            scheduleWakeupIfSoon(scheduledWakeAt, scheduledNow);
            publishSnapshotChanged(chatId);
        }
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
    }

    private Instant activeBlackoutUntil(long chatId) {
        return takeoverBlackoutRegistry != null
                ? takeoverBlackoutRegistry.activeUntil(chatId).orElse(null)
                : null;
    }

    private Instant activeMechanicalTakeoverFloor(long chatId, String reason, Instant now) {
        if (connectorActivityCache == null
                || reason == null
                || !REASON_INCOMING_BURST.equals(reason.strip())) {
            return null;
        }
        return connectorActivityCache.activeMechanicalTakeoverUntil(chatId, now).orElse(null);
    }

    private Instant applyMechanicalFuseFloor(
            long chatId, String reason, Instant targetInstant, Instant now) {
        Instant floor = activeMechanicalTakeoverFloor(chatId, reason, now);
        if (floor != null && floor.isAfter(targetInstant)) {
            return floor;
        }
        return targetInstant;
    }

    private static boolean shouldBypassAvailability(
            String reason, WakeUrgency urgency, ResolvedPolicy policy) {
        if (urgency != WakeUrgency.EMERGENCY) {
            return false;
        }
        // ADR 0009 §1, ADR 0011 §3: allow_emergency_quiet_hours_bypass governs auto-detected
        // incoming_burst emergencies (covering both quiet hours and behavioral takeover blackouts);
        // owner-initiated immediate wakes (reason != "incoming_burst") always bypass.
        if (reason != null && !reason.isBlank() && !REASON_INCOMING_BURST.equals(reason.strip())) {
            return true;
        }
        return policy.allowEmergencyQuietHoursBypass();
    }

    private static String formatFocus(double focus) {
        return String.format(Locale.ROOT, "%.3f", focus);
    }

    private static String formatDelaySec(Instant now, Instant wakeAt) {
        double delaySec = Math.max(0L, Duration.between(now, wakeAt).toMillis()) / 1000.0;
        return String.format(Locale.ROOT, "%.2f", delaySec);
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            if (composingHoldRegistry != null) {
                composingHoldRegistry.removeReleaseListener(composingHoldReleaseListener);
            }
            wakeupScheduler.close();
        }
    }

    private void scheduleWakeupIfSoon(Instant wakeAt, Instant now) {
        if (closed.get() || wakeAt == null || now == null) {
            return;
        }
        // ADR 0004 §3: bypass the 5s ScheduledWakePoller wait for immediate (wake_at <= now)
        // and sub-poll-interval wakes (0 < wake_at - now < pollInterval) outside the per-chat lock.
        if (!wakeAt.isAfter(now)) {
            wakeupScheduler.kickNow(this::runPollDueWakesSafely);
            return;
        }
        Duration delay = Duration.between(now, wakeAt);
        if (delay.compareTo(properties.getPollInterval()) < 0) {
            wakeupScheduler.scheduleOnce(wakeAt, delay, this::runPollDueWakesSafely);
        }
    }

    private void runPollDueWakesSafely() {
        if (closed.get()) {
            return;
        }
        try {
            pollDueWakes();
        } catch (RuntimeException ex) {
            log.warn("Fast-path due-wake poll failed; ScheduledWakePoller will retry", ex);
        }
    }

    private Object lockFor(long chatId) {
        return chatLocks.computeIfAbsent(chatId, id -> new Object());
    }

    private String mergeSteeringPayload(String existingPayloadJson, String steeringPayloadJson) {
        if (steeringPayloadJson == null || steeringPayloadJson.isBlank()) {
            return existingPayloadJson;
        }
        if (existingPayloadJson == null || existingPayloadJson.isBlank()) {
            return steeringPayloadJson;
        }
        try {
            JsonNode existingNode = jsonMapper.readTree(existingPayloadJson);
            JsonNode steeringNode = jsonMapper.readTree(steeringPayloadJson);
            if (existingNode instanceof ObjectNode existingObj && steeringNode instanceof ObjectNode steeringObj) {
                ObjectNode merged = existingObj.deepCopy();
                steeringObj.properties().forEach(entry -> merged.set(entry.getKey(), entry.getValue()));
                return jsonMapper.writeValueAsString(merged);
            }
        } catch (JacksonException ignored) {
            // Fall through to steering payload if existing payload is not a JSON object.
        }
        return steeringPayloadJson;
    }

    private String defaultDialogMcpUrl() {
        String base = mcpProperties.baseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/mcp/dialog";
    }

    private String serializeDelayedPayload(DelayedBurstWakePayload payload) {
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize DelayedBurstWakePayload", ex);
        }
    }

    private DelayedBurstWakePayload deserializeDelayedPayload(String json) {
        if (json == null || json.isBlank()) {
            return new DelayedBurstWakePayload(defaultDialogMcpUrl(), List.of(), null);
        }
        try {
            DelayedBurstWakePayload parsed = jsonMapper.readValue(json, DelayedBurstWakePayload.class);
            return parsed == null
                    ? new DelayedBurstWakePayload(defaultDialogMcpUrl(), List.of(), null)
                    : parsed;
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize scheduled_wakes payload_json; proceeding with empty burst metadata", ex);
            return new DelayedBurstWakePayload(defaultDialogMcpUrl(), List.of(), null);
        }
    }

    private static List<WebhookBurstMessage> mergeBurstMessages(
            List<WebhookBurstMessage> existing, List<WebhookBurstMessage> incoming) {
        Map<Long, WebhookBurstMessage> byMsgId = new LinkedHashMap<>();
        List<WebhookBurstMessage> merged = new ArrayList<>();
        if (existing != null) {
            for (WebhookBurstMessage msg : existing) {
                if (msg != null) {
                    byMsgId.put(msg.msgId(), msg);
                }
            }
        }
        if (incoming != null) {
            for (WebhookBurstMessage msg : incoming) {
                if (msg != null) {
                    byMsgId.put(msg.msgId(), msg);
                }
            }
        }
        merged.addAll(byMsgId.values());
        return List.copyOf(merged);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DelayedBurstWakePayload(
            @JsonProperty("dialog_mcp_url") String dialogMcpUrl,
            @JsonProperty("burst_messages") List<WebhookBurstMessage> burstMessages,
            @JsonProperty("aborted_draft") AbortedDraftSummary abortedDraft) {

        DelayedBurstWakePayload {
            burstMessages = burstMessages == null ? List.of() : List.copyOf(burstMessages);
        }
    }

    /**
     * Injectable fast-path wakeup seam for immediate virtual-thread kicks and sub-poll-interval one-shot timers.
     */
    public interface WakeupScheduler extends AutoCloseable {

        void kickNow(Runnable task);

        void scheduleOnce(Instant wakeAt, Duration delay, Runnable task);

        @Override
        default void close() {}
    }

    private static final class DefaultWakeupScheduler implements WakeupScheduler {

        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final ScheduledExecutorService timerExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "envoy-wake-timer");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public void kickNow(Runnable task) {
            if (closed.get()) {
                return;
            }
            Thread.ofVirtual().name("envoy-wake-kick").start(task);
        }

        @Override
        public void scheduleOnce(Instant wakeAt, Duration delay, Runnable task) {
            if (closed.get()) {
                return;
            }
            long delayNanos = Math.max(0L, delay.toNanos());
            try {
                timerExecutor.schedule(() -> kickNow(task), delayNanos, TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException ignored) {
                // Shutdown already in progress; persisted row remains protected by ScheduledWakePoller on restart.
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                timerExecutor.shutdownNow();
            }
        }
    }
}
