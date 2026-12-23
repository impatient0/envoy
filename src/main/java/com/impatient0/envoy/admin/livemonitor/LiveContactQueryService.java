package com.impatient0.envoy.admin.livemonitor;

import com.impatient0.envoy.admin.livemonitor.dto.ActiveChatSummary;
import com.impatient0.envoy.admin.livemonitor.dto.ActiveDirectiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.ConnectorLiveState;
import com.impatient0.envoy.admin.livemonitor.dto.ContactLiveSnapshot;
import com.impatient0.envoy.admin.livemonitor.dto.GlobalLiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.LiveContactState;
import com.impatient0.envoy.admin.livemonitor.dto.PendingDraftSummary;
import com.impatient0.envoy.admin.livemonitor.dto.PendingWakeSummary;
import com.impatient0.envoy.admin.livemonitor.dto.TurnDecisionSummary;
import com.impatient0.envoy.admin.livemonitor.dto.WakeClampReason;
import com.impatient0.envoy.admin.livemonitor.dto.WarmSessionSummary;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Read-model query service for Live Contact Monitor global summaries and per-contact runtime
 * snapshots backing {@code /admin/api/live/summary}, {@code /admin/api/contacts/{chatId}/live},
 * and {@code LiveMonitorSseHub} (ADR 0009 §3, ADR 0010 §3, ADR 0011 §2).
 */
public class LiveContactQueryService {

    public static final int RECENT_DECISIONS_LIMIT = 10;

    private static final Logger log = LoggerFactory.getLogger(LiveContactQueryService.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final ContactSettingsService contactSettingsService;
    private final PolicyResolver policyResolver;
    private final EffectiveModeResolver effectiveModeResolver;
    private final DialogActorCoordinator coordinator;
    private final ChatActivityTracker activityTracker;
    private final IncomingBurstSettler burstSettler;
    private final CacheSessionStore sessionStore;
    private final LastPromptSnapshotStore promptSnapshotStore;
    private final FocusPacingEngine focusPacingEngine;
    private final ScheduledWakeRepository wakeRepository;
    private final ShadowDraftRepository shadowDraftRepository;
    private final DirectiveRepository directiveRepository;
    private final TurnTelemetryRepository turnTelemetryRepository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final ConnectorActivityCache connectorActivityCache;
    private final ComposingHoldRegistry composingHoldRegistry;
    private final TakeoverBlackoutRegistry takeoverBlackoutRegistry;
    private final MacroAvailabilityPlanner availabilityPlanner;
    private final RunnerProperties runnerProperties;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public LiveContactQueryService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            EffectiveModeResolver effectiveModeResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ConnectorActivityCache connectorActivityCache,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            MacroAvailabilityPlanner availabilityPlanner,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.effectiveModeResolver = Objects.requireNonNull(
                effectiveModeResolver, "effectiveModeResolver must not be null");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.activityTracker = Objects.requireNonNull(activityTracker, "activityTracker must not be null");
        this.burstSettler = Objects.requireNonNull(burstSettler, "burstSettler must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.promptSnapshotStore = Objects.requireNonNull(
                promptSnapshotStore, "promptSnapshotStore must not be null");
        this.focusPacingEngine = Objects.requireNonNull(focusPacingEngine, "focusPacingEngine must not be null");
        this.wakeRepository = Objects.requireNonNull(wakeRepository, "wakeRepository must not be null");
        this.shadowDraftRepository = Objects.requireNonNull(
                shadowDraftRepository, "shadowDraftRepository must not be null");
        this.directiveRepository = Objects.requireNonNull(
                directiveRepository, "directiveRepository must not be null");
        this.turnTelemetryRepository = Objects.requireNonNull(
                turnTelemetryRepository, "turnTelemetryRepository must not be null");
        this.tgCadenceReadOnly = Objects.requireNonNull(
                tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.connectorActivityCache = Objects.requireNonNull(
                connectorActivityCache, "connectorActivityCache must not be null");
        this.composingHoldRegistry = Objects.requireNonNull(
                composingHoldRegistry, "composingHoldRegistry must not be null");
        this.takeoverBlackoutRegistry = Objects.requireNonNull(
                takeoverBlackoutRegistry, "takeoverBlackoutRegistry must not be null");
        this.availabilityPlanner = Objects.requireNonNull(
                availabilityPlanner, "availabilityPlanner must not be null");
        this.runnerProperties = Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Aggregates strictly Envoy-local live state across active actors, unsettled bursts, pending wakes,
     * pending shadow drafts, active directives, and warm cache sessions with zero {@code tg-cadence}
     * connector calls (ADR 0009 §3).
     */
    public GlobalLiveSummary getGlobalLiveSummary() {
        Instant now = clock.instant();

        Map<Long, ContactSettings> settingsByChat = new LinkedHashMap<>();
        for (ContactSettings settings : contactSettingsService.listAll()) {
            settingsByChat.put(settings.chatId(), settings);
        }
        Map<Long, ResolvedPolicy> resolvedPoliciesByChat = new LinkedHashMap<>();

        // ADR 0011 §2, §5: Include chats with active behavioral blackouts in GlobalLiveSummary with zero RPCs.
        Map<Long, TakeoverBlackoutRegistry.BlackoutState> activeBlackouts =
                takeoverBlackoutRegistry.activeEntries();

        List<ScheduledWake> pendingWakeRows = wakeRepository.findAllPending();
        Map<Long, List<PendingWakeSummary>> wakesByChat = new LinkedHashMap<>();
        List<PendingWakeSummary> pendingWakeSummaries = new ArrayList<>(pendingWakeRows.size());
        for (ScheduledWake wake : pendingWakeRows) {
            ContactSettings wakeSettings = settingsByChat.getOrDefault(
                    wake.chatId(), ContactSettings.defaultFor(wake.chatId()));
            ResolvedPolicy wakePolicy = resolvedPoliciesByChat.computeIfAbsent(
                    wake.chatId(), id -> policyResolver.resolve(id, wakeSettings.tags()));
            PendingWakeSummary summary = toPendingWakeSummary(
                    wake, wakePolicy, activeBlackouts.get(wake.chatId()));
            pendingWakeSummaries.add(summary);
            wakesByChat.computeIfAbsent(wake.chatId(), k -> new ArrayList<>()).add(summary);
        }

        List<ShadowDraft> pendingDraftRows = shadowDraftRepository.findAllPending();
        Map<Long, List<PendingDraftSummary>> draftsByChat = new LinkedHashMap<>();
        List<PendingDraftSummary> pendingDraftSummaries = new ArrayList<>(pendingDraftRows.size());
        for (ShadowDraft draft : pendingDraftRows) {
            PendingDraftSummary summary = toPendingDraftSummary(draft);
            pendingDraftSummaries.add(summary);
            draftsByChat.computeIfAbsent(draft.chatId(), k -> new ArrayList<>()).add(summary);
        }

        Map<Long, Integer> activeDirectivesCountByChat = new LinkedHashMap<>();
        for (Directive directive : directiveRepository.findAllActive()) {
            activeDirectivesCountByChat.merge(directive.chatId(), 1, Integer::sum);
        }

        Set<Long> activeActors = coordinator.activeChatIds();
        Map<Long, ChatActivityTracker.ActiveTurnPhase> activePhases = activityTracker.activePhases();
        Set<Long> unsettledBurstChats = burstSettler.pendingChatIds();
        Set<Long> warmSessionChats = sessionStore.activeChatIds();
        // ADR 0010 §3: Enrich GlobalLiveSummary with cached connector motor/typing/outbound state with zero RPCs.
        Map<Long, ConnectorActivityCache.CachedConnectorState> activeConnectorStates =
                connectorActivityCache.activeEntries();
        Set<Long> composingHoldChats = composingHoldRegistry.heldChatIds();

        Set<Long> allActiveIds = new LinkedHashSet<>();
        allActiveIds.addAll(activeActors);
        allActiveIds.addAll(activePhases.keySet());
        allActiveIds.addAll(unsettledBurstChats);
        allActiveIds.addAll(wakesByChat.keySet());
        allActiveIds.addAll(draftsByChat.keySet());
        allActiveIds.addAll(warmSessionChats);
        allActiveIds.addAll(activeConnectorStates.keySet());
        allActiveIds.addAll(composingHoldChats);
        allActiveIds.addAll(activeBlackouts.keySet());

        List<ActiveChatSummary> activeChats = allActiveIds.stream()
                .sorted()
                .map(chatId -> {
                    ContactSettings chatSettings = settingsByChat.getOrDefault(
                            chatId, ContactSettings.defaultFor(chatId));
                    ResolvedPolicy chatPolicy = resolvedPoliciesByChat.computeIfAbsent(
                            chatId, id -> policyResolver.resolve(id, chatSettings.tags()));
                    return buildActiveChatSummary(
                            chatId,
                            chatSettings,
                            chatPolicy,
                            activeActors.contains(chatId),
                            activePhases.get(chatId),
                            burstSettler.peekPendingBurst(chatId).orElse(null),
                            wakesByChat.getOrDefault(chatId, List.of()),
                            draftsByChat.getOrDefault(chatId, List.of()),
                            activeDirectivesCountByChat.getOrDefault(chatId, 0),
                            warmSessionChats.contains(chatId),
                            composingHoldChats.contains(chatId),
                            activeBlackouts.get(chatId),
                            connectorActivityCache.findByChatId(chatId).orElse(null),
                            now);
                })
                .toList();

        return new GlobalLiveSummary(
                now,
                activeChats,
                List.copyOf(pendingWakeSummaries),
                List.copyOf(pendingDraftSummaries));
    }

    /**
     * Builds the full per-contact live snapshot combining Envoy-local runtime state with best-effort
     * {@code /mcp/ro read_chat(chatId, 1)} metadata, degrading gracefully when {@code tg-cadence}
     * is unreachable (ADR 0009 §3, ADR 0010 §3).
     */
    public ContactLiveSnapshot getContactLive(long chatId) {
        LiveContactSupport.requirePositiveChatId(chatId);

        ConnectorLiveState connector = LiveContactSupport.fetchConnectorLiveStateBestEffort(
                tgCadenceReadOnly, contactSettingsService, connectorActivityCache, clock, chatId, true);
        return buildContactLiveSnapshot(chatId, connector, clock.instant());
    }

    /**
     * Builds a per-contact live snapshot for coalesced SSE push updates using
     * {@link ConnectorActivityCache} with zero {@code /mcp/ro read_chat} RPCs (ADR 0010 §3).
     */
    public ContactLiveSnapshot getContactLiveSnapshotCached(long chatId) {
        LiveContactSupport.requirePositiveChatId(chatId);
        Instant now = clock.instant();
        ConnectorLiveState connector = connectorActivityCache.findByChatId(chatId)
                .map(cached -> ConnectorLiveState.reachable(cached, now))
                .orElseGet(() -> ConnectorLiveState.unreachable("Connector state pending initial read_chat"));
        return buildContactLiveSnapshot(chatId, connector, now);
    }

    private ContactLiveSnapshot buildContactLiveSnapshot(
            long chatId, ConnectorLiveState connector, Instant now) {
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);

        boolean activeTurn = coordinator.isRunning(chatId);
        int pendingCoordinatorCount = coordinator.pendingCount(chatId);
        ChatActivityTracker.ChatActivity activity = activityTracker.findByChatId(chatId).orElse(null);
        ChatActivityTracker.ActiveTurnPhase activePhase = activity != null ? activity.activePhase() : null;
        IncomingBurstSettler.PendingBurstSnapshot pendingBurst =
                burstSettler.peekPendingBurst(chatId).orElse(null);

        // ADR 0010 §3: Merge pre-ingress peer_typing tracker with connector is_typing so Live Monitor
        // displays peer typing even on paused or observe_only contacts.
        Instant peerTypingExpiresAt = burstSettler.activePeerTypingExpiresAt(chatId);
        boolean peerTyping = peerTypingExpiresAt != null
                || (connector != null && connector.reachable() && connector.isTyping());

        TakeoverBlackoutRegistry.BlackoutState blackout =
                takeoverBlackoutRegistry.activeBlackout(chatId).orElse(null);
        List<PendingWakeSummary> pendingWakes = wakeRepository.findPendingByChatId(chatId).stream()
                .map(wake -> toPendingWakeSummary(wake, policy, blackout))
                .toList();
        List<PendingDraftSummary> pendingDrafts = shadowDraftRepository.findPendingByChatId(chatId).stream()
                .map(this::toPendingDraftSummary)
                .toList();
        List<ActiveDirectiveSummary> activeDirectives = directiveRepository.findActiveByChatId(chatId).stream()
                .map(LiveContactQueryService::toActiveDirectiveSummary)
                .toList();
        List<TurnDecisionSummary> recentDecisions = turnTelemetryRepository
                .findRecentByChatId(chatId, RECENT_DECISIONS_LIMIT)
                .stream()
                .map(this::toTurnDecisionSummary)
                .toList();

        FocusPacingEngine.FocusSnapshot focus = connector.reachable()
                ? focusPacingEngine.snapshot(
                        policy, chatId, connector.daemonInChat(), connector.lastDaemonInChatAt(), now)
                : focusPacingEngine.snapshot(policy, chatId, false, null, now);

        WarmSessionSummary warmSession = sessionStore.peek(chatId)
                .map(session -> toWarmSessionSummary(session, policy, now))
                .orElse(null);

        boolean promptSnapshotAvailable = promptSnapshotStore.findByChatId(chatId).isPresent();

        Instant composingHoldExpiresAt = composingHoldRegistry.activeExpiresAt(chatId).orElse(null);
        boolean composingHoldActive = composingHoldExpiresAt != null;

        // ADR 0022 §1–§2, §5: Keep policy_mode strictly as base mode while deriving live state from effective_mode.
        EffectiveModeResolver.Resolution modeResolution =
                effectiveModeResolver.resolve(chatId, policy.mode(), settings.autonomyPaused());
        LiveContactState derivedState = deriveState(
                modeResolution.effectiveMode(),
                settings.autonomyPaused(),
                activeTurn || activePhase != null,
                composingHoldActive,
                connector,
                pendingBurst != null,
                pendingWakes,
                !pendingDrafts.isEmpty(),
                warmSession != null);

        return new ContactLiveSnapshot(
                chatId,
                now,
                settings.configured(),
                settings.tags(),
                policy.primaryTag(),
                policy.mode().yamlValue(),
                modeResolution.effectiveMode().yamlValue(),
                modeResolution.temporaryAutonomyActive(),
                activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                settings.externalPeerId(),
                settings.autonomyPaused(),
                settings.autonomyPausedReason(),
                settings.pausedAt(),
                policy.typingPatience(),
                derivedState,
                activeTurn,
                pendingCoordinatorCount,
                activePhase,
                focus,
                pendingBurst,
                peerTyping,
                peerTypingExpiresAt,
                composingHoldActive,
                composingHoldExpiresAt,
                pendingWakes,
                warmSession,
                pendingDrafts,
                activeDirectives,
                recentDecisions,
                activity == null ? List.of() : activity.recentEvents(),
                promptSnapshotAvailable,
                activity == null ? null : activity.lastNoopReason(),
                activity == null ? null : activity.lastNoopAt(),
                activity == null ? null : activity.lastError(),
                activity == null ? null : activity.lastErrorAt(),
                activity == null ? null : activity.lastInterruption(),
                activity == null ? null : activity.lastInterruptionAt(),
                connector,
                blackout == null ? null : blackout.blackoutUntil(),
                blackout == null ? null : blackout.triggerReason());
    }

    private ActiveChatSummary buildActiveChatSummary(
            long chatId,
            ContactSettings settings,
            ResolvedPolicy policy,
            boolean activeTurn,
            ChatActivityTracker.ActiveTurnPhase activePhase,
            IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
            List<PendingWakeSummary> pendingWakes,
            List<PendingDraftSummary> pendingDrafts,
            int activeDirectiveCount,
            boolean warmSession,
            boolean composingHoldActive,
            TakeoverBlackoutRegistry.BlackoutState blackout,
            ConnectorActivityCache.CachedConnectorState cachedConnector,
            Instant now) {
        // ADR 0018 §2: Apply cached viewport floor so summary rows match getContactLiveSnapshotCached.
        FocusPacingEngine.FocusSnapshot focusSnapshot = cachedConnector != null
                ? focusPacingEngine.snapshot(
                        policy, chatId, cachedConnector.daemonInChat(), cachedConnector.lastDaemonInChatAt(), now)
                : focusPacingEngine.snapshot(policy, chatId, false, null, now);
        ChatActivityTracker.ChatActivity activity = activityTracker.findByChatId(chatId).orElse(null);
        PendingWakeSummary earliestWake = pendingWakes.isEmpty() ? null : pendingWakes.getFirst();
        ConnectorLiveState cachedConnectorLive = (cachedConnector != null && cachedConnector.hasActiveConnectorWork())
                ? ConnectorLiveState.reachable(cachedConnector, now)
                : null;
        // ADR 0022 §1–§2, §5: Keep policy_mode strictly as base mode while deriving live state from effective_mode.
        EffectiveModeResolver.Resolution modeResolution =
                effectiveModeResolver.resolve(chatId, policy.mode(), settings.autonomyPaused());
        LiveContactState derivedState = deriveState(
                modeResolution.effectiveMode(),
                settings.autonomyPaused(),
                activeTurn || activePhase != null,
                composingHoldActive,
                cachedConnectorLive,
                pendingBurst != null,
                pendingWakes,
                !pendingDrafts.isEmpty(),
                warmSession);

        boolean daemonInChat = cachedConnector != null && cachedConnector.daemonInChat();
        boolean daemonTyping = cachedConnector != null && cachedConnector.daemonTyping();
        String motorPhase = cachedConnector == null ? null : cachedConnector.motorPhase();
        boolean sendingOutbound = cachedConnector != null && cachedConnector.activeOutboundJob() != null;
        Double viewportHoldRemainingSec = cachedConnector == null
                ? null
                : cachedConnector.effectiveViewportHoldRemainingSec(now);

        return new ActiveChatSummary(
                chatId,
                settings.tags(),
                policy.primaryTag(),
                policy.mode().yamlValue(),
                modeResolution.effectiveMode().yamlValue(),
                modeResolution.temporaryAutonomyActive(),
                settings.autonomyPaused(),
                settings.autonomyPausedReason(),
                derivedState,
                activeTurn,
                coordinator.pendingCount(chatId),
                activePhase,
                pendingBurst,
                earliestWake == null ? null : earliestWake.wakeAt(),
                earliestWake != null && earliestWake.quietHoursClamped(),
                pendingWakes.size(),
                pendingDrafts.size(),
                activeDirectiveCount,
                warmSession,
                focusSnapshot.focus(),
                activity == null ? null : activity.lastNoopReason(),
                activity == null ? null : activity.lastNoopAt(),
                activity == null ? null : activity.lastError(),
                activity == null ? null : activity.lastErrorAt(),
                activity == null ? null : activity.lastInterruption(),
                activity == null ? null : activity.lastInterruptionAt(),
                daemonInChat,
                daemonTyping,
                motorPhase,
                sendingOutbound,
                viewportHoldRemainingSec,
                composingHoldActive,
                blackout == null ? null : blackout.blackoutUntil(),
                blackout == null ? null : blackout.triggerReason());
    }

    private WarmSessionSummary toWarmSessionSummary(
            CacheSession session, ResolvedPolicy policy, Instant now) {
        Instant expiresAt = session.lastActiveAt().plus(policy.sessionIdleTtl());
        boolean expired = now.isAfter(expiresAt)
                || session.turnCount() >= runnerProperties.getMaxSessionTurns()
                || session.estimatedTokens()
                        >= (long) session.wakeBaselineTokens() + policy.dynamicContextBudgetTokens();
        return new WarmSessionSummary(
                session.sessionKey(),
                session.lastActiveAt(),
                expiresAt,
                session.turnCount(),
                session.wakeBaselineTokens(),
                session.estimatedTokens(),
                session.lastReconciledMsgId(),
                expired);
    }

    private PendingDraftSummary toPendingDraftSummary(ShadowDraft draft) {
        return new PendingDraftSummary(
                draft.draftId(),
                draft.chatId(),
                parseBubbles(draft.bubblesJson()),
                draft.notes(),
                draft.triggerMsgId(),
                draft.createdAt());
    }

    private List<String> parseBubbles(String bubblesJson) {
        if (bubblesJson == null || bubblesJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = jsonMapper.readValue(bubblesJson, STRING_LIST_TYPE);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    static LiveContactState deriveState(
            PolicyMode mode,
            boolean autonomyPaused,
            boolean activeTurn,
            boolean composingHoldActive,
            ConnectorLiveState connector,
            boolean hasPendingBurst,
            List<PendingWakeSummary> pendingWakes,
            boolean hasPendingDraft,
            boolean hasWarmSession) {
        if (mode == PolicyMode.IGNORE) {
            return LiveContactState.IGNORED;
        }
        if (mode == PolicyMode.OBSERVE_ONLY) {
            return LiveContactState.OBSERVE_ONLY;
        }
        if (autonomyPaused) {
            return LiveContactState.PAUSED;
        }
        if (activeTurn) {
            return LiveContactState.ACTIVE_TURN;
        }
        if (composingHoldActive) {
            return LiveContactState.COMPOSING_HOLD;
        }
        if (connector != null && connector.reachable()) {
            if (connector.humanActiveInChatRecently()) {
                return LiveContactState.HUMAN_ACTIVE;
            }
            if (connector.activeOutboundJob() != null) {
                return LiveContactState.SENDING_OUTBOUND;
            }
            if (connector.daemonInChat()) {
                return LiveContactState.IN_CHAT_HOLD;
            }
        }
        if (hasPendingBurst) {
            return LiveContactState.SETTLING_BURST;
        }
        if (pendingWakes != null && !pendingWakes.isEmpty()) {
            return pendingWakes.getFirst().quietHoursClamped()
                    ? LiveContactState.QUIET_HOURS_CLAMPED
                    : LiveContactState.WAITING_WAKE;
        }
        if (hasPendingDraft) {
            return LiveContactState.PENDING_DRAFT;
        }
        if (hasWarmSession) {
            return LiveContactState.WARM_SESSION;
        }
        return LiveContactState.IDLE;
    }

    private PendingWakeSummary toPendingWakeSummary(
            ScheduledWake wake,
            ResolvedPolicy policy,
            TakeoverBlackoutRegistry.BlackoutState blackout) {
        Instant raw = wake.rawWakeAt() != null ? wake.rawWakeAt() : wake.wakeAt();
        Instant blackoutUntil = blackout == null ? null : blackout.blackoutUntil();
        WakeClampReason clampReason = WakeClampReason.fromWireValue(
                availabilityPlanner.classifyClampReason(policy, wake.chatId(), raw, wake.wakeAt(), blackoutUntil));
        boolean quietHoursClamped =
                clampReason == WakeClampReason.QUIET_HOURS || clampReason == WakeClampReason.BOTH;
        return new PendingWakeSummary(
                wake.id(),
                wake.chatId(),
                wake.reason(),
                wake.urgency(),
                wake.wakeAt(),
                raw,
                quietHoursClamped,
                wake.createdAt(),
                clampReason);
    }

    private static ActiveDirectiveSummary toActiveDirectiveSummary(Directive d) {
        return new ActiveDirectiveSummary(
                d.directiveId(),
                d.missionId(),
                d.instruction(),
                d.definitionOfDone(),
                d.oneShot(),
                d.wrapUpOnly(),
                d.temporaryAutonomy(),
                d.deadlineAt(),
                d.createdAt());
    }

    private TurnDecisionSummary toTurnDecisionSummary(TurnTelemetry t) {
        List<String> executedActions = parseExecutedActions(t.executedActionsJson(), t.terminalAction());
        return new TurnDecisionSummary(
                t.id(),
                t.sessionKey(),
                t.policyProfile(),
                t.model(),
                t.cacheTtl(),
                t.terminalAction(),
                executedActions,
                t.inputTokens(),
                t.outputTokens(),
                t.cacheCreationInputTokens(),
                t.cacheReadInputTokens(),
                t.reasoningTokens(),
                t.toolRounds(),
                t.costUsd(),
                t.costRub(),
                t.latencyMs(),
                t.focusAfter(),
                t.holdInChatSec(),
                t.pacingDwell(),
                t.pacingPatience(),
                t.pacingLlmClassified(),
                t.createdAt());
    }

    private List<String> parseExecutedActions(String executedActionsJson, String terminalAction) {
        // ADR 0016 §4: Legacy V1-V10 rows (null executed_actions_json) fall back to [terminal_action].
        if (executedActionsJson != null && !executedActionsJson.isBlank()) {
            try {
                List<String> parsed = jsonMapper.readValue(executedActionsJson, STRING_LIST_TYPE);
                if (parsed != null && !parsed.isEmpty()) {
                    List<String> nonBlank = parsed.stream()
                            .filter(s -> s != null && !s.isBlank())
                            .map(String::strip)
                            .toList();
                    if (!nonBlank.isEmpty()) {
                        return nonBlank;
                    }
                }
            } catch (JacksonException ex) {
                log.debug("Malformed executed_actions_json on turn_telemetry, falling back to terminal_action", ex);
            }
        }
        return (terminalAction == null || terminalAction.isBlank()) ? List.of() : List.of(terminalAction);
    }
}
