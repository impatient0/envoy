package com.impatient0.envoy.mission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SendHumanMessageResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live Contact Monitor observability and control service backing {@code /admin/api/live/**} and
 * {@code /admin/api/contacts/{chatId}/{live,messages,wake,cancel-turn,session}} (ADR 0009 §1–§3).
 */
public class LiveContactService {

    public static final int DEFAULT_MESSAGES_LIMIT = 30;
    public static final int MAX_MESSAGES_LIMIT = 100;
    public static final int MAX_STEERING_HINT_CHARS = 500;
    public static final int RECENT_DECISIONS_LIMIT = 10;

    public static final String CODE_CONTACT_IGNORED = "contact_ignored";
    public static final String CODE_CONTACT_OBSERVE_ONLY = "contact_observe_only";
    public static final String CODE_CONTACT_PAUSED = "contact_paused";
    public static final String CODE_TURN_ALREADY_RUNNING = "turn_already_running";
    public static final String CODE_HUMAN_ACTIVE_RECENTLY = "human_active_recently";
    public static final String CODE_COMPOSING_HOLD_ACTIVE = "composing_hold_active";

    private static final Logger log = LoggerFactory.getLogger(LiveContactService.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final ContactSettingsService contactSettingsService;
    private final PolicyResolver policyResolver;
    private final DialogActorCoordinator coordinator;
    private final ChatActivityTracker activityTracker;
    private final IncomingBurstSettler burstSettler;
    private final CacheSessionStore sessionStore;
    private final LastPromptSnapshotStore promptSnapshotStore;
    private final FocusPacingEngine focusPacingEngine;
    private final ScheduledWakeService wakeService;
    private final ScheduledWakeRepository wakeRepository;
    private final ShadowDraftRepository shadowDraftRepository;
    private final DirectiveRepository directiveRepository;
    private final TurnTelemetryRepository turnTelemetryRepository;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final TgCadenceControlClient controlClient;
    private final ConnectorActivityCache connectorActivityCache;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ComposingHoldRegistry composingHoldRegistry;
    private final TakeoverBlackoutRegistry takeoverBlackoutRegistry;
    private final MacroAvailabilityPlanner availabilityPlanner;
    private final RunnerProperties runnerProperties;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public LiveContactService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeService wakeService,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                contactSettingsService,
                policyResolver,
                coordinator,
                activityTracker,
                burstSettler,
                sessionStore,
                promptSnapshotStore,
                focusPacingEngine,
                wakeService,
                wakeRepository,
                shadowDraftRepository,
                directiveRepository,
                turnTelemetryRepository,
                mediaArtifactRepository,
                tgCadenceReadOnly,
                controlClient,
                null,
                null,
                runnerProperties,
                jsonMapper,
                clock);
    }

    public LiveContactService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeService wakeService,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                contactSettingsService,
                policyResolver,
                coordinator,
                activityTracker,
                burstSettler,
                sessionStore,
                promptSnapshotStore,
                focusPacingEngine,
                wakeService,
                wakeRepository,
                shadowDraftRepository,
                directiveRepository,
                turnTelemetryRepository,
                mediaArtifactRepository,
                tgCadenceReadOnly,
                controlClient,
                connectorActivityCache,
                liveMonitorEventBus,
                null,
                runnerProperties,
                jsonMapper,
                clock);
    }

    public LiveContactService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeService wakeService,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                contactSettingsService,
                policyResolver,
                coordinator,
                activityTracker,
                burstSettler,
                sessionStore,
                promptSnapshotStore,
                focusPacingEngine,
                wakeService,
                wakeRepository,
                shadowDraftRepository,
                directiveRepository,
                turnTelemetryRepository,
                mediaArtifactRepository,
                tgCadenceReadOnly,
                controlClient,
                connectorActivityCache,
                liveMonitorEventBus,
                composingHoldRegistry,
                null,
                null,
                runnerProperties,
                jsonMapper,
                clock);
    }

    public LiveContactService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeService wakeService,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            MacroAvailabilityPlanner availabilityPlanner,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.activityTracker = activityTracker;
        this.burstSettler = burstSettler;
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.promptSnapshotStore = promptSnapshotStore;
        this.focusPacingEngine = Objects.requireNonNull(focusPacingEngine, "focusPacingEngine must not be null");
        this.wakeService = wakeService;
        this.wakeRepository = Objects.requireNonNull(wakeRepository, "wakeRepository must not be null");
        this.shadowDraftRepository = Objects.requireNonNull(
                shadowDraftRepository, "shadowDraftRepository must not be null");
        this.directiveRepository = Objects.requireNonNull(
                directiveRepository, "directiveRepository must not be null");
        this.turnTelemetryRepository = Objects.requireNonNull(
                turnTelemetryRepository, "turnTelemetryRepository must not be null");
        this.mediaArtifactRepository = mediaArtifactRepository;
        this.tgCadenceReadOnly = tgCadenceReadOnly;
        this.controlClient = controlClient;
        this.connectorActivityCache = connectorActivityCache;
        this.liveMonitorEventBus = liveMonitorEventBus;
        this.composingHoldRegistry = composingHoldRegistry;
        this.takeoverBlackoutRegistry = takeoverBlackoutRegistry;
        this.availabilityPlanner = availabilityPlanner;
        this.runnerProperties = runnerProperties == null ? new RunnerProperties() : runnerProperties;
        this.jsonMapper = jsonMapper == null ? JsonMapper.builder().build() : jsonMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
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
        Map<Long, TakeoverBlackoutRegistry.BlackoutState> activeBlackouts = takeoverBlackoutRegistry != null
                ? takeoverBlackoutRegistry.activeEntries()
                : Map.of();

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
        Map<Long, ChatActivityTracker.ActiveTurnPhase> activePhases = activityTracker != null
                ? activityTracker.activePhases()
                : Map.of();
        Set<Long> unsettledBurstChats = burstSettler != null ? burstSettler.pendingChatIds() : Set.of();
        Set<Long> warmSessionChats = sessionStore.activeChatIds();
        // ADR 0010 §3: Enrich GlobalLiveSummary with cached connector motor/typing/outbound state with zero RPCs.
        Map<Long, ConnectorActivityCache.CachedConnectorState> activeConnectorStates = connectorActivityCache != null
                ? connectorActivityCache.activeEntries()
                : Map.of();
        Set<Long> composingHoldChats = composingHoldRegistry != null
                ? composingHoldRegistry.heldChatIds()
                : Set.of();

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
                            burstSettler != null ? burstSettler.peekPendingBurst(chatId).orElse(null) : null,
                            wakesByChat.getOrDefault(chatId, List.of()),
                            draftsByChat.getOrDefault(chatId, List.of()),
                            activeDirectivesCountByChat.getOrDefault(chatId, 0),
                            warmSessionChats.contains(chatId),
                            composingHoldChats.contains(chatId),
                            activeBlackouts.get(chatId),
                            connectorActivityCache != null
                                    ? connectorActivityCache.findByChatId(chatId).orElse(null)
                                    : null,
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
        requirePositiveChatId(chatId);

        ConnectorLiveState connector = fetchConnectorLiveStateBestEffort(chatId, true);
        return buildContactLiveSnapshot(chatId, connector, clock.instant());
    }

    /**
     * Builds a per-contact live snapshot for coalesced SSE push updates using
     * {@link ConnectorActivityCache} with zero {@code /mcp/ro read_chat} RPCs (ADR 0010 §3).
     */
    public ContactLiveSnapshot getContactLiveSnapshotCached(long chatId) {
        requirePositiveChatId(chatId);
        Instant now = clock.instant();
        ConnectorLiveState connector = connectorActivityCache != null
                ? connectorActivityCache.findByChatId(chatId)
                        .map(cached -> ConnectorLiveState.reachable(cached, now))
                        .orElseGet(() -> tgCadenceReadOnly == null
                                ? ConnectorLiveState.unreachable("tg-cadence /mcp/ro client is not configured")
                                : ConnectorLiveState.unreachable("Connector state pending initial read_chat"))
                : fetchConnectorLiveStateBestEffort(chatId, false);
        return buildContactLiveSnapshot(chatId, connector, now);
    }

    private ContactLiveSnapshot buildContactLiveSnapshot(
            long chatId, ConnectorLiveState connector, Instant now) {
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);

        boolean activeTurn = coordinator.isRunning(chatId);
        int pendingCoordinatorCount = coordinator.pendingCount(chatId);
        ChatActivityTracker.ChatActivity activity = activityTracker != null
                ? activityTracker.findByChatId(chatId).orElse(null)
                : null;
        ChatActivityTracker.ActiveTurnPhase activePhase = activity != null ? activity.activePhase() : null;
        IncomingBurstSettler.PendingBurstSnapshot pendingBurst = burstSettler != null
                ? burstSettler.peekPendingBurst(chatId).orElse(null)
                : null;

        // ADR 0010 §3: Merge pre-ingress peer_typing tracker with connector is_typing so Live Monitor
        // displays peer typing even on paused or observe_only contacts.
        Instant peerTypingExpiresAt = burstSettler != null
                ? burstSettler.activePeerTypingExpiresAt(chatId)
                : null;
        boolean peerTyping = peerTypingExpiresAt != null
                || (connector != null && connector.reachable() && connector.isTyping());

        TakeoverBlackoutRegistry.BlackoutState blackout = takeoverBlackoutRegistry != null
                ? takeoverBlackoutRegistry.activeBlackout(chatId).orElse(null)
                : null;
        List<PendingWakeSummary> pendingWakes = wakeRepository.findPendingByChatId(chatId).stream()
                .map(wake -> toPendingWakeSummary(wake, policy, blackout))
                .toList();
        List<PendingDraftSummary> pendingDrafts = shadowDraftRepository.findPendingByChatId(chatId).stream()
                .map(this::toPendingDraftSummary)
                .toList();
        List<ActiveDirectiveSummary> activeDirectives = directiveRepository.findActiveByChatId(chatId).stream()
                .map(LiveContactService::toActiveDirectiveSummary)
                .toList();
        List<TurnDecisionSummary> recentDecisions = turnTelemetryRepository
                .findRecentByChatId(chatId, RECENT_DECISIONS_LIMIT)
                .stream()
                .map(this::toTurnDecisionSummary)
                .toList();

        FocusPacingEngine.FocusSnapshot focus = connector.reachable()
                ? focusPacingEngine.snapshot(
                        policy, chatId, connector.daemonInChat(), connector.lastDaemonInChatAt(), now)
                : focusPacingEngine.snapshot(policy, chatId, now);

        WarmSessionSummary warmSession = sessionStore.peek(chatId)
                .map(session -> toWarmSessionSummary(session, policy, now))
                .orElse(null);

        boolean promptSnapshotAvailable = promptSnapshotStore != null
                && promptSnapshotStore.findByChatId(chatId).isPresent();

        Instant composingHoldExpiresAt = composingHoldRegistry != null
                ? composingHoldRegistry.activeExpiresAt(chatId).orElse(null)
                : null;
        boolean composingHoldActive = composingHoldExpiresAt != null;

        String derivedState = deriveState(
                policy.mode(),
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

    /**
     * Fetches stealth conversation history from {@code tg-cadence} {@code /mcp/ro read_chat} and
     * enriches returned messages on the fly from {@link MediaArtifactRepository} (ADR 0009 §2, §3).
     */
    public ContactMessagesPage getContactMessages(
            long chatId, Integer limit, Long beforeMsgId, Long afterMsgId) {
        requirePositiveChatId(chatId);
        int effectiveLimit = limit == null ? DEFAULT_MESSAGES_LIMIT : limit;
        if (effectiveLimit < 1 || effectiveLimit > MAX_MESSAGES_LIMIT) {
            throw new IllegalArgumentException(
                    "limit must be between 1 and " + MAX_MESSAGES_LIMIT);
        }
        if (beforeMsgId != null && beforeMsgId <= 0) {
            throw new IllegalArgumentException("before_msg_id must be a positive integer");
        }
        if (afterMsgId != null && afterMsgId <= 0) {
            throw new IllegalArgumentException("after_msg_id must be a positive integer");
        }
        if (tgCadenceReadOnly == null) {
            throw new IllegalStateException("tg-cadence /mcp/ro client is not configured");
        }

        Instant callStartedAt = clock.instant();
        ReadChatResponse response = tgCadenceReadOnly.readChat(
                chatId, effectiveLimit, beforeMsgId, null, afterMsgId);
        if (response == null) {
            throw new IllegalStateException("tg-cadence /mcp/ro read_chat returned null response");
        }
        if (connectorActivityCache != null) {
            connectorActivityCache.reconcileFromReadChat(chatId, response, callStartedAt);
        }
        if (response.lastHumanMessageAt() != null) {
            contactSettingsService.reconcileHumanMessage(
                    chatId, Instant.ofEpochSecond(response.lastHumanMessageAt()));
        }

        List<MessageRecord> rawMessages = response.messages();
        List<Long> msgIds = rawMessages.stream()
                .filter(Objects::nonNull)
                .map(MessageRecord::msgId)
                .filter(id -> id > 0)
                .toList();

        Map<Long, MediaArtifact> artifactsByMsgId = new LinkedHashMap<>();
        if (mediaArtifactRepository != null && !msgIds.isEmpty()) {
            for (MediaArtifact artifact : mediaArtifactRepository.findByChatIdAndMsgIds(chatId, msgIds)) {
                if (artifact != null) {
                    artifactsByMsgId.put(artifact.msgId(), artifact);
                }
            }
        }

        List<LiveChatMessage> enriched = new ArrayList<>(rawMessages.size());
        for (MessageRecord msg : rawMessages) {
            if (msg == null) {
                continue;
            }
            MediaArtifact artifact = artifactsByMsgId.get(msg.msgId());
            enriched.add(toLiveChatMessage(msg, artifact));
        }

        return new ContactMessagesPage(
                response.chatId(),
                response.displayName(),
                response.username(),
                response.unreadCount(),
                response.daemonInChat(),
                response.lastDaemonInChatAt(),
                response.humanActiveInChatRecently(),
                response.lastHumanMessageAt(),
                response.hasMore(),
                response.nextBeforeMsgId(),
                response.nextAfterMsgId(),
                response.activeOutboundJob(),
                response.lastAbortedDraft(),
                List.copyOf(enriched),
                response.humanTakeoverUntil());
    }

    /**
     * Immediately wakes a contact (bypassing quiet hours per ADR 0009 §1) by flushing any unsettled
     * burst, claiming/dispatching a pending wake, or submitting a fresh proactive turn with optional
     * uncached Block 4 steering hint (ADR 0009 §3).
     */
    public ForceWakeResult forceWake(long chatId, String steeringHint) {
        requirePositiveChatId(chatId);
        String normalizedHint = normalizeSteeringHint(steeringHint);

        ContactSettings initialSettings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy initialPolicy = policyResolver.resolve(chatId, initialSettings.tags());
        if (initialPolicy.mode() == PolicyMode.IGNORE) {
            throw new LiveControlConflictException(
                    CODE_CONTACT_IGNORED, "Cannot wake chat_id=" + chatId + ": policy mode is ignore");
        }
        if (initialPolicy.mode() == PolicyMode.OBSERVE_ONLY) {
            throw new LiveControlConflictException(
                    CODE_CONTACT_OBSERVE_ONLY,
                    "Cannot wake chat_id=" + chatId + ": policy mode is observe_only");
        }

        ConnectorLiveState connector = fetchConnectorLiveStateBestEffort(chatId, true);
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
        if (policy.mode() == PolicyMode.IGNORE) {
            throw new LiveControlConflictException(
                    CODE_CONTACT_IGNORED, "Cannot wake chat_id=" + chatId + ": policy mode is ignore");
        }
        if (policy.mode() == PolicyMode.OBSERVE_ONLY) {
            throw new LiveControlConflictException(
                    CODE_CONTACT_OBSERVE_ONLY,
                    "Cannot wake chat_id=" + chatId + ": policy mode is observe_only");
        }
        if (settings.autonomyPaused()) {
            throw new LiveControlConflictException(
                    CODE_CONTACT_PAUSED,
                    "Cannot wake chat_id=" + chatId + ": contact autonomy is paused");
        }
        if (coordinator.isRunning(chatId)) {
            throw new LiveControlConflictException(
                    CODE_TURN_ALREADY_RUNNING,
                    "Cannot wake chat_id=" + chatId + ": a turn is already running");
        }
        if (composingHoldRegistry != null && composingHoldRegistry.isHeld(chatId)) {
            throw new LiveControlConflictException(
                    CODE_COMPOSING_HOLD_ACTIVE,
                    "Cannot wake chat_id=" + chatId + ": a Dashboard composing hold is active");
        }
        if (connector.reachable() && connector.humanActiveInChatRecently()) {
            throw new LiveControlConflictException(
                    CODE_HUMAN_ACTIVE_RECENTLY,
                    "Cannot wake chat_id=" + chatId + ": owner was active in chat recently");
        }

        // ADR 0011 §3: Explicit operator Force Wake auto-clears Envoy's behavioral takeover blackout
        // (only tg-cadence's ~5s mechanical fuse rejects with 409 human_active_recently above).
        if (takeoverBlackoutRegistry != null) {
            takeoverBlackoutRegistry.clear(chatId);
        }

        // ADR 0009 §3: Any non-blank steering hint rides strictly in uncached Block 4 (proactivePayloadJson)
        // so Blocks 1-3 remain cache-identical.
        String steeringPayloadJson = normalizedHint == null ? null : serializeSteeringHint(normalizedHint);

        if (burstSettler != null && burstSettler.peekPendingBurst(chatId).isPresent()) {
            if (steeringPayloadJson == null) {
                if (burstSettler.flushNow(chatId)) {
                    Long claimedWakeId = null;
                    if (wakeService != null && !coordinator.isRunning(chatId)) {
                        claimedWakeId = wakeService.forceDispatchPendingWake(chatId, null).orElse(null);
                    }
                    publishSnapshotChanged(chatId);
                    return new ForceWakeResult(chatId, true, "flushed_burst", claimedWakeId, false);
                }
            } else {
                Optional<IncomingBurstWebhookPayload> drained = burstSettler.drainPendingBurst(chatId);
                if (drained.isPresent()) {
                    boolean dispatched = wakeService != null
                            ? wakeService.forceDispatchBurst(drained.get(), steeringPayloadJson)
                            : coordinator.submit(new com.impatient0.envoy.runner.DialogTurnTrigger.DelayedBurstTrigger(
                                    0L,
                                    chatId,
                                    null,
                                    null,
                                    null,
                                    drained.get().burstMessages(),
                                    drained.get().abortedDraft(),
                                    steeringPayloadJson,
                                    status -> {}));
                    publishSnapshotChanged(chatId);
                    return new ForceWakeResult(chatId, dispatched, "flushed_burst", null, true);
                }
            }
        }

        if (wakeService != null) {
            Optional<Long> claimedWakeId = wakeService.forceDispatchPendingWake(chatId, steeringPayloadJson);
            if (claimedWakeId.isPresent()) {
                publishSnapshotChanged(chatId);
                return new ForceWakeResult(
                        chatId, true, "pending_wake", claimedWakeId.get(), steeringPayloadJson != null);
            }
            boolean dispatched = wakeService.dispatchImmediateProactiveTurn(
                    chatId, "admin_force_wake", steeringPayloadJson);
            publishSnapshotChanged(chatId);
            return new ForceWakeResult(
                    chatId, dispatched, "proactive_turn", null, steeringPayloadJson != null);
        }

        // Fallback when wakeService is absent (e.g. standalone unit tests using WakeRepository directly).
        List<ScheduledWake> pending = wakeRepository.findPendingByChatId(chatId);
        if (!pending.isEmpty()) {
            ScheduledWake next = pending.getFirst();
            if (wakeRepository.claimPending(next.id(), clock.instant()) > 0) {
                boolean dispatched = coordinator.submit(
                        new com.impatient0.envoy.runner.DialogTurnTrigger.ProactiveWakeTrigger(
                                next.id(),
                                chatId,
                                next.reason(),
                                steeringPayloadJson != null ? steeringPayloadJson : next.payloadJson(),
                                null,
                                next.cachedDialogToken(),
                                next.tokenExpiresAt(),
                                status -> wakeRepository.updateStatus(
                                        next.id(), status.dbValue(), clock.instant())));
                if (!dispatched) {
                    wakeRepository.resetDispatchedToPending(next.id(), clock.instant());
                }
                publishSnapshotChanged(chatId);
                return new ForceWakeResult(
                        chatId, dispatched, "pending_wake", next.id(), steeringPayloadJson != null);
            }
        }

        boolean dispatched = coordinator.submit(
                new com.impatient0.envoy.runner.DialogTurnTrigger.ProactiveWakeTrigger(
                        0L,
                        chatId,
                        "admin_force_wake",
                        steeringPayloadJson,
                        null,
                        null,
                        null,
                        status -> {}));
        publishSnapshotChanged(chatId);
        return new ForceWakeResult(
                chatId, dispatched, "proactive_turn", null, steeringPayloadJson != null);
    }

    /**
     * Granularly cancels any unsettled burst, pending {@code scheduled_wakes}, active/queued
     * {@link DialogActorCoordinator} turn, and (when {@code cancelOutboundJob} is {@code true})
     * {@code tg-cadence} outbound jobs without latching {@code autonomy_paused = true} (ADR 0009 §3).
     */
    public CancelTurnResult cancelTurn(long chatId, boolean cancelOutboundJob) {
        requirePositiveChatId(chatId);

        boolean cancelledBurst = burstSettler != null && burstSettler.cancelPendingBurstIfPresent(chatId);
        int cancelledWakes = wakeService != null
                ? wakeService.cancelAllPendingWakes(chatId)
                : wakeRepository.cancelAllPendingByChatId(chatId, clock.instant());
        boolean cancelledInFlightTurn = coordinator.cancelChat(chatId);

        boolean cancelledOutboundJob = false;
        String outboundCancelError = null;
        if (cancelOutboundJob && controlClient != null) {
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
        requirePositiveChatId(chatId);
        if (composingHoldRegistry == null) {
            throw new IllegalStateException("ComposingHoldRegistry is not configured");
        }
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
        requirePositiveChatId(chatId);
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        if (replyToMsgId != null && replyToMsgId <= 0) {
            throw new IllegalArgumentException("reply_to_msg_id must be a positive integer");
        }
        if (controlClient == null) {
            throw new IllegalStateException("tg-cadence /mcp control client is not configured");
        }

        // Hold composing lock during the synchronous RPC so concurrent bursts/wakes cannot slip in.
        if (composingHoldRegistry != null) {
            composingHoldRegistry.acquireOrRefresh(chatId);
        }
        coordinator.cancelIfPreemptible(chatId, DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

        SendHumanMessageResponse sent = controlClient.sendHumanMessage(
                chatId, text.strip(), replyToMsgId, markRead, true);
        if (sent == null) {
            throw new IllegalStateException("tg-cadence /mcp send_human_message returned null response");
        }

        boolean cancelledBurst = burstSettler != null
                && burstSettler.cancelPendingBurstUpTo(chatId, sent.msgId());
        int cancelledWakes = wakeService != null
                ? wakeService.cancelPendingIncomingBurstWakesUpTo(chatId, sent.msgId())
                : wakeRepository.cancelPendingByChatIdAndReason(
                        chatId, ScheduledWakeService.REASON_INCOMING_BURST, clock.instant());
        coordinator.cancelIfPreemptible(chatId, DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

        Instant now = clock.instant();
        Instant connectorTs = sent.timestamp() > 0 ? Instant.ofEpochSecond(sent.timestamp()) : now;
        // ADR 0006 §4, ADR 0010 §4: Reconcile factual last_human_message_at (avoiding sub-second
        // epoch truncation misses when paused within the same second as the manual Dashboard send).
        Instant effectiveHumanAt = connectorTs.isBefore(now) ? now : connectorTs;
        boolean autoUnpaused = contactSettingsService.reconcileHumanMessage(chatId, effectiveHumanAt);

        if (composingHoldRegistry != null) {
            composingHoldRegistry.release(chatId);
        }
        if (liveMonitorEventBus != null && sent.msgId() > 0) {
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
        requirePositiveChatId(chatId);
        boolean cleared = takeoverBlackoutRegistry != null && takeoverBlackoutRegistry.clear(chatId);
        int reclampedWakes = wakeService != null ? wakeService.reclampPendingWakes(chatId) : 0;
        publishSnapshotChanged(chatId);
        return new ClearTakeoverBlackoutResult(chatId, cleared, reclampedWakes);
    }

    /**
     * Evicts any warm {@link CacheSession} for {@code chatId} (ADR 0009 §3).
     */
    public SessionEvictResult evictSession(long chatId) {
        requirePositiveChatId(chatId);
        boolean existed = sessionStore.peek(chatId).isPresent();
        sessionStore.evict(chatId);
        if (existed) {
            publishSnapshotChanged(chatId);
        }
        return new SessionEvictResult(chatId, existed);
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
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
        FocusPacingEngine.FocusSnapshot focusSnapshot = focusPacingEngine.snapshot(policy, chatId, now);
        ChatActivityTracker.ChatActivity activity = activityTracker != null
                ? activityTracker.findByChatId(chatId).orElse(null)
                : null;
        PendingWakeSummary earliestWake = pendingWakes.isEmpty() ? null : pendingWakes.getFirst();
        ConnectorLiveState cachedConnectorLive = (cachedConnector != null && cachedConnector.hasActiveConnectorWork())
                ? ConnectorLiveState.reachable(cachedConnector, now)
                : null;
        String derivedState = deriveState(
                policy.mode(),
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

    private ConnectorLiveState fetchConnectorLiveStateBestEffort(long chatId, boolean reconcileHumanMessage) {
        if (tgCadenceReadOnly == null) {
            return ConnectorLiveState.unreachable("tg-cadence /mcp/ro client is not configured");
        }
        try {
            Instant callStartedAt = clock.instant();
            ReadChatResponse response = tgCadenceReadOnly.readChat(chatId, 1, null, null, null);
            if (response == null) {
                return ConnectorLiveState.unreachable("tg-cadence /mcp/ro read_chat returned null response");
            }
            if (reconcileHumanMessage && response.lastHumanMessageAt() != null) {
                // ADR 0006 §4: Reconcile factual last_human_message_at whenever /mcp/ro read_chat succeeds.
                contactSettingsService.reconcileHumanMessage(
                        chatId, Instant.ofEpochSecond(response.lastHumanMessageAt()));
            }
            if (connectorActivityCache != null) {
                // ADR 0010 §3: Authoritatively reconcile cache from read_chat, preserving any webhook
                // daemon_activity transition received after callStartedAt.
                ConnectorActivityCache.CachedConnectorState reconciled =
                        connectorActivityCache.reconcileFromReadChat(chatId, response, callStartedAt);
                return ConnectorLiveState.reachable(reconciled, clock.instant());
            }
            return ConnectorLiveState.reachable(response);
        } catch (TgCadenceToolException ex) {
            log.warn("Best-effort /mcp/ro read_chat failed for chat_id={}: {}", chatId, ex.getMessage());
            return ConnectorLiveState.unreachable(ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("Best-effort /mcp/ro read_chat failed for chat_id={}: {}", chatId, ex.getMessage());
            return ConnectorLiveState.unreachable(ex.getMessage());
        }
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

    private static void requirePositiveChatId(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
    }

    private static String deriveState(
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
            return "ignored";
        }
        if (mode == PolicyMode.OBSERVE_ONLY) {
            return "observe_only";
        }
        if (autonomyPaused) {
            return "paused";
        }
        if (activeTurn) {
            return "active_turn";
        }
        if (composingHoldActive) {
            return "composing_hold";
        }
        if (connector != null && connector.reachable()) {
            if (connector.humanActiveInChatRecently()) {
                return "human_active";
            }
            if (connector.activeOutboundJob() != null) {
                return "sending_outbound";
            }
            if (connector.daemonInChat()) {
                return "in_chat_hold";
            }
        }
        if (hasPendingBurst) {
            return "settling_burst";
        }
        if (pendingWakes != null && !pendingWakes.isEmpty()) {
            return pendingWakes.getFirst().quietHoursClamped() ? "quiet_hours_clamped" : "waiting_wake";
        }
        if (hasPendingDraft) {
            return "pending_draft";
        }
        if (hasWarmSession) {
            return "warm_session";
        }
        return "idle";
    }

    private PendingWakeSummary toPendingWakeSummary(
            ScheduledWake wake,
            ResolvedPolicy policy,
            TakeoverBlackoutRegistry.BlackoutState blackout) {
        Instant raw = wake.rawWakeAt() != null ? wake.rawWakeAt() : wake.wakeAt();
        Instant blackoutUntil = blackout == null ? null : blackout.blackoutUntil();
        String clampReason;
        if (availabilityPlanner != null && policy != null) {
            clampReason = availabilityPlanner.classifyClampReason(
                    policy, wake.chatId(), raw, wake.wakeAt(), blackoutUntil);
        } else if (raw != null && wake.wakeAt() != null && wake.wakeAt().isAfter(raw)) {
            boolean blackoutApplied = blackoutUntil != null && raw.isBefore(blackoutUntil);
            clampReason = blackoutApplied
                    ? (wake.wakeAt().isAfter(blackoutUntil)
                            ? MacroAvailabilityPlanner.CLAMP_REASON_BOTH
                            : MacroAvailabilityPlanner.CLAMP_REASON_TAKEOVER_BLACKOUT)
                    : MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS;
        } else {
            clampReason = null;
        }
        boolean quietHoursClamped = MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS.equals(clampReason)
                || MacroAvailabilityPlanner.CLAMP_REASON_BOTH.equals(clampReason);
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

    private static LiveChatMessage toLiveChatMessage(MessageRecord msg, MediaArtifact artifact) {
        String origin = (msg.origin() != null && !msg.origin().isBlank())
                ? msg.origin().strip().toLowerCase(Locale.ROOT)
                : (msg.isOutgoing() ? "human" : "peer");
        MediaEnrichment enrichment = artifact == null
                ? null
                : new MediaEnrichment(
                        artifact.mediaType(),
                        artifact.mimeType(),
                        artifact.durationSec(),
                        artifact.transcript(),
                        artifact.toneNote(),
                        artifact.summaryText(),
                        artifact.extractedText());
        return new LiveChatMessage(
                msg.msgId(),
                msg.senderId(),
                msg.isOutgoing(),
                origin,
                msg.text(),
                msg.mediaType(),
                msg.mediaMeta(),
                msg.replyToMsgId(),
                msg.timestamp(),
                msg.editedAt(),
                msg.deletedAt(),
                msg.reactions(),
                msg.ingestedAt(),
                enrichment);
    }

    /**
     * Typed precondition conflict carrying a machine-readable {@code code} for HTTP {@code 409 Conflict}
     * mapping in {@code AdminExceptionHandler} (ADR 0009 §3).
     */
    public static final class LiveControlConflictException extends RuntimeException {

        private final String code;

        public LiveControlConflictException(String code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code must not be null");
        }

        public String code() {
            return code;
        }

        public String getCode() {
            return code;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GlobalLiveSummary(
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("active_chats") List<ActiveChatSummary> activeChats,
            @JsonProperty("pending_wakes") List<PendingWakeSummary> pendingWakes,
            @JsonProperty("pending_drafts") List<PendingDraftSummary> pendingDrafts) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActiveChatSummary(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
            @JsonProperty("state") String state,
            @JsonProperty("active_turn") boolean activeTurn,
            @JsonProperty("pending_coordinator_count") int pendingCoordinatorCount,
            @JsonProperty("active_phase") ChatActivityTracker.ActiveTurnPhase activePhase,
            @JsonProperty("pending_burst") IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
            @JsonProperty("next_pending_wake_at") Instant nextPendingWakeAt,
            @JsonProperty("next_wake_quiet_hours_clamped") boolean nextWakeQuietHoursClamped,
            @JsonProperty("pending_wake_count") int pendingWakeCount,
            @JsonProperty("pending_draft_count") int pendingDraftCount,
            @JsonProperty("active_directive_count") int activeDirectiveCount,
            @JsonProperty("warm_session") boolean warmSession,
            @JsonProperty("focus") double focus,
            @JsonProperty("last_noop_reason") String lastNoopReason,
            @JsonProperty("last_noop_at") Instant lastNoopAt,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("last_error_at") Instant lastErrorAt,
            @JsonProperty("last_interruption") String lastInterruption,
            @JsonProperty("last_interruption_at") Instant lastInterruptionAt,
            @JsonProperty("daemon_in_chat") boolean daemonInChat,
            @JsonProperty("daemon_typing") boolean daemonTyping,
            @JsonProperty("motor_phase") String motorPhase,
            @JsonProperty("sending_outbound") boolean sendingOutbound,
            @JsonProperty("viewport_hold_remaining_sec") Double viewportHoldRemainingSec,
            @JsonProperty("composing_hold_active") boolean composingHoldActive,
            @JsonProperty("takeover_blackout_until") Instant takeoverBlackoutUntil,
            @JsonProperty("takeover_blackout_reason") String takeoverBlackoutReason) {

        public ActiveChatSummary(
                long chatId,
                List<String> tags,
                String policyProfile,
                String policyMode,
                boolean autonomyPaused,
                String autonomyPausedReason,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                Instant nextPendingWakeAt,
                boolean nextWakeQuietHoursClamped,
                int pendingWakeCount,
                int pendingDraftCount,
                int activeDirectiveCount,
                boolean warmSession,
                double focus,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt,
                boolean daemonInChat,
                boolean daemonTyping,
                String motorPhase,
                boolean sendingOutbound,
                Double viewportHoldRemainingSec,
                boolean composingHoldActive) {
            this(
                    chatId,
                    tags,
                    policyProfile,
                    policyMode,
                    autonomyPaused,
                    autonomyPausedReason,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    pendingBurst,
                    nextPendingWakeAt,
                    nextWakeQuietHoursClamped,
                    pendingWakeCount,
                    pendingDraftCount,
                    activeDirectiveCount,
                    warmSession,
                    focus,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    daemonInChat,
                    daemonTyping,
                    motorPhase,
                    sendingOutbound,
                    viewportHoldRemainingSec,
                    composingHoldActive,
                    null,
                    null);
        }

        public ActiveChatSummary(
                long chatId,
                List<String> tags,
                String policyProfile,
                String policyMode,
                boolean autonomyPaused,
                String autonomyPausedReason,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                Instant nextPendingWakeAt,
                boolean nextWakeQuietHoursClamped,
                int pendingWakeCount,
                int pendingDraftCount,
                int activeDirectiveCount,
                boolean warmSession,
                double focus,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt,
                boolean daemonInChat,
                boolean daemonTyping,
                String motorPhase,
                boolean sendingOutbound,
                Double viewportHoldRemainingSec) {
            this(
                    chatId,
                    tags,
                    policyProfile,
                    policyMode,
                    autonomyPaused,
                    autonomyPausedReason,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    pendingBurst,
                    nextPendingWakeAt,
                    nextWakeQuietHoursClamped,
                    pendingWakeCount,
                    pendingDraftCount,
                    activeDirectiveCount,
                    warmSession,
                    focus,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    daemonInChat,
                    daemonTyping,
                    motorPhase,
                    sendingOutbound,
                    viewportHoldRemainingSec,
                    false);
        }

        public ActiveChatSummary(
                long chatId,
                List<String> tags,
                String policyProfile,
                String policyMode,
                boolean autonomyPaused,
                String autonomyPausedReason,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                Instant nextPendingWakeAt,
                boolean nextWakeQuietHoursClamped,
                int pendingWakeCount,
                int pendingDraftCount,
                int activeDirectiveCount,
                boolean warmSession,
                double focus,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt) {
            this(
                    chatId,
                    tags,
                    policyProfile,
                    policyMode,
                    autonomyPaused,
                    autonomyPausedReason,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    pendingBurst,
                    nextPendingWakeAt,
                    nextWakeQuietHoursClamped,
                    pendingWakeCount,
                    pendingDraftCount,
                    activeDirectiveCount,
                    warmSession,
                    focus,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    false,
                    false,
                    null,
                    false,
                    null,
                    false);
        }

        public ActiveChatSummary(
                long chatId,
                List<String> tags,
                String policyProfile,
                String policyMode,
                boolean autonomyPaused,
                String autonomyPausedReason,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                Instant nextPendingWakeAt,
                boolean nextWakeQuietHoursClamped,
                int pendingWakeCount,
                int pendingDraftCount,
                int activeDirectiveCount,
                boolean warmSession,
                double focus,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt) {
            this(
                    chatId,
                    tags,
                    policyProfile,
                    policyMode,
                    autonomyPaused,
                    autonomyPausedReason,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    pendingBurst,
                    nextPendingWakeAt,
                    nextWakeQuietHoursClamped,
                    pendingWakeCount,
                    pendingDraftCount,
                    activeDirectiveCount,
                    warmSession,
                    focus,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    null,
                    null,
                    false,
                    false,
                    null,
                    false,
                    null,
                    false);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactLiveSnapshot(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("configured") boolean configured,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
            @JsonProperty("mode_override") String modeOverride,
            @JsonProperty("external_peer_id") String externalPeerId,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
            @JsonProperty("paused_at") Instant pausedAt,
            @JsonProperty("typing_patience_baseline") double typingPatienceBaseline,
            @JsonProperty("state") String state,
            @JsonProperty("active_turn") boolean activeTurn,
            @JsonProperty("pending_coordinator_count") int pendingCoordinatorCount,
            @JsonProperty("active_phase") ChatActivityTracker.ActiveTurnPhase activePhase,
            @JsonProperty("focus") FocusPacingEngine.FocusSnapshot focus,
            @JsonProperty("pending_burst") IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
            @JsonProperty("peer_typing") boolean peerTyping,
            @JsonProperty("peer_typing_expires_at") Instant peerTypingExpiresAt,
            @JsonProperty("composing_hold_active") boolean composingHoldActive,
            @JsonProperty("composing_hold_expires_at") Instant composingHoldExpiresAt,
            @JsonProperty("pending_wakes") List<PendingWakeSummary> pendingWakes,
            @JsonProperty("warm_session") WarmSessionSummary warmSession,
            @JsonProperty("pending_drafts") List<PendingDraftSummary> pendingDrafts,
            @JsonProperty("active_directives") List<ActiveDirectiveSummary> activeDirectives,
            @JsonProperty("recent_decisions") List<TurnDecisionSummary> recentDecisions,
            @JsonProperty("recent_events") List<ChatActivityTracker.TurnEvent> recentEvents,
            @JsonProperty("prompt_snapshot_available") boolean promptSnapshotAvailable,
            @JsonProperty("last_noop_reason") String lastNoopReason,
            @JsonProperty("last_noop_at") Instant lastNoopAt,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("last_error_at") Instant lastErrorAt,
            @JsonProperty("last_interruption") String lastInterruption,
            @JsonProperty("last_interruption_at") Instant lastInterruptionAt,
            @JsonProperty("connector") ConnectorLiveState connector,
            @JsonProperty("takeover_blackout_until") Instant takeoverBlackoutUntil,
            @JsonProperty("takeover_blackout_reason") String takeoverBlackoutReason) {

        public ContactLiveSnapshot {
            recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
        }

        public ContactLiveSnapshot(
                long chatId,
                Instant timestamp,
                boolean configured,
                List<String> tags,
                String policyProfile,
                String policyMode,
                String modeOverride,
                String externalPeerId,
                boolean autonomyPaused,
                String autonomyPausedReason,
                Instant pausedAt,
                double typingPatienceBaseline,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                FocusPacingEngine.FocusSnapshot focus,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                boolean peerTyping,
                Instant peerTypingExpiresAt,
                boolean composingHoldActive,
                Instant composingHoldExpiresAt,
                List<PendingWakeSummary> pendingWakes,
                WarmSessionSummary warmSession,
                List<PendingDraftSummary> pendingDrafts,
                List<ActiveDirectiveSummary> activeDirectives,
                List<TurnDecisionSummary> recentDecisions,
                List<ChatActivityTracker.TurnEvent> recentEvents,
                boolean promptSnapshotAvailable,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt,
                ConnectorLiveState connector) {
            this(
                    chatId,
                    timestamp,
                    configured,
                    tags,
                    policyProfile,
                    policyMode,
                    modeOverride,
                    externalPeerId,
                    autonomyPaused,
                    autonomyPausedReason,
                    pausedAt,
                    typingPatienceBaseline,
                    state,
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
                    recentEvents,
                    promptSnapshotAvailable,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    connector,
                    null,
                    null);
        }

        public ContactLiveSnapshot(
                long chatId,
                Instant timestamp,
                boolean configured,
                List<String> tags,
                String policyProfile,
                String policyMode,
                String modeOverride,
                String externalPeerId,
                boolean autonomyPaused,
                String autonomyPausedReason,
                Instant pausedAt,
                double typingPatienceBaseline,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                FocusPacingEngine.FocusSnapshot focus,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                boolean peerTyping,
                Instant peerTypingExpiresAt,
                List<PendingWakeSummary> pendingWakes,
                WarmSessionSummary warmSession,
                List<PendingDraftSummary> pendingDrafts,
                List<ActiveDirectiveSummary> activeDirectives,
                List<TurnDecisionSummary> recentDecisions,
                List<ChatActivityTracker.TurnEvent> recentEvents,
                boolean promptSnapshotAvailable,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt,
                ConnectorLiveState connector) {
            this(
                    chatId,
                    timestamp,
                    configured,
                    tags,
                    policyProfile,
                    policyMode,
                    modeOverride,
                    externalPeerId,
                    autonomyPaused,
                    autonomyPausedReason,
                    pausedAt,
                    typingPatienceBaseline,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    focus,
                    pendingBurst,
                    peerTyping,
                    peerTypingExpiresAt,
                    false,
                    null,
                    pendingWakes,
                    warmSession,
                    pendingDrafts,
                    activeDirectives,
                    recentDecisions,
                    recentEvents,
                    promptSnapshotAvailable,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    connector);
        }

        public ContactLiveSnapshot(
                long chatId,
                Instant timestamp,
                boolean configured,
                List<String> tags,
                String policyProfile,
                String policyMode,
                String modeOverride,
                String externalPeerId,
                boolean autonomyPaused,
                String autonomyPausedReason,
                Instant pausedAt,
                double typingPatienceBaseline,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                FocusPacingEngine.FocusSnapshot focus,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                List<PendingWakeSummary> pendingWakes,
                WarmSessionSummary warmSession,
                List<PendingDraftSummary> pendingDrafts,
                List<ActiveDirectiveSummary> activeDirectives,
                List<TurnDecisionSummary> recentDecisions,
                List<ChatActivityTracker.TurnEvent> recentEvents,
                boolean promptSnapshotAvailable,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                String lastInterruption,
                Instant lastInterruptionAt,
                ConnectorLiveState connector) {
            this(
                    chatId,
                    timestamp,
                    configured,
                    tags,
                    policyProfile,
                    policyMode,
                    modeOverride,
                    externalPeerId,
                    autonomyPaused,
                    autonomyPausedReason,
                    pausedAt,
                    typingPatienceBaseline,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    focus,
                    pendingBurst,
                    connector != null && connector.reachable() && connector.isTyping(),
                    null,
                    pendingWakes,
                    warmSession,
                    pendingDrafts,
                    activeDirectives,
                    recentDecisions,
                    recentEvents,
                    promptSnapshotAvailable,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    lastInterruption,
                    lastInterruptionAt,
                    connector);
        }

        public ContactLiveSnapshot(
                long chatId,
                Instant timestamp,
                boolean configured,
                List<String> tags,
                String policyProfile,
                String policyMode,
                String modeOverride,
                String externalPeerId,
                boolean autonomyPaused,
                String autonomyPausedReason,
                Instant pausedAt,
                double typingPatienceBaseline,
                String state,
                boolean activeTurn,
                int pendingCoordinatorCount,
                ChatActivityTracker.ActiveTurnPhase activePhase,
                FocusPacingEngine.FocusSnapshot focus,
                IncomingBurstSettler.PendingBurstSnapshot pendingBurst,
                List<PendingWakeSummary> pendingWakes,
                WarmSessionSummary warmSession,
                List<PendingDraftSummary> pendingDrafts,
                List<ActiveDirectiveSummary> activeDirectives,
                List<TurnDecisionSummary> recentDecisions,
                boolean promptSnapshotAvailable,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt,
                ConnectorLiveState connector) {
            this(
                    chatId,
                    timestamp,
                    configured,
                    tags,
                    policyProfile,
                    policyMode,
                    modeOverride,
                    externalPeerId,
                    autonomyPaused,
                    autonomyPausedReason,
                    pausedAt,
                    typingPatienceBaseline,
                    state,
                    activeTurn,
                    pendingCoordinatorCount,
                    activePhase,
                    focus,
                    pendingBurst,
                    connector != null && connector.reachable() && connector.isTyping(),
                    null,
                    pendingWakes,
                    warmSession,
                    pendingDrafts,
                    activeDirectives,
                    recentDecisions,
                    List.of(),
                    promptSnapshotAvailable,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    null,
                    null,
                    connector);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConnectorLiveState(
            @JsonProperty("reachable") boolean reachable,
            @JsonProperty("error") String error,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("online_status") String onlineStatus,
            @JsonProperty("last_seen") Long lastSeen,
            @JsonProperty("is_typing") boolean isTyping,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("daemon_in_chat") boolean daemonInChat,
            @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
            @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
            @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
            @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
            @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
            @JsonProperty("daemon_typing") boolean daemonTyping,
            @JsonProperty("motor_phase") String motorPhase,
            @JsonProperty("viewport_hold_remaining_sec") Double viewportHoldRemainingSec,
            // ADR 0011 §1: Connector mechanical takeover fuse deadline (Unix epoch seconds).
            @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {

        public ConnectorLiveState(
                boolean reachable,
                String error,
                String displayName,
                String username,
                String onlineStatus,
                Long lastSeen,
                boolean isTyping,
                int unreadCount,
                boolean daemonInChat,
                Long lastDaemonInChatAt,
                boolean humanActiveInChatRecently,
                Long lastHumanMessageAt,
                OutboundJobRecord activeOutboundJob,
                AbortedDraftSummary lastAbortedDraft) {
            this(
                    reachable,
                    error,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    daemonInChat,
                    lastDaemonInChatAt,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    activeOutboundJob,
                    lastAbortedDraft,
                    false,
                    null,
                    null,
                    null);
        }

        public ConnectorLiveState(
                boolean reachable,
                String error,
                String displayName,
                String username,
                String onlineStatus,
                Long lastSeen,
                boolean isTyping,
                int unreadCount,
                boolean daemonInChat,
                Long lastDaemonInChatAt,
                boolean humanActiveInChatRecently,
                Long lastHumanMessageAt,
                OutboundJobRecord activeOutboundJob,
                AbortedDraftSummary lastAbortedDraft,
                boolean daemonTyping,
                String motorPhase,
                Double viewportHoldRemainingSec) {
            this(
                    reachable,
                    error,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    daemonInChat,
                    lastDaemonInChatAt,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    activeOutboundJob,
                    lastAbortedDraft,
                    daemonTyping,
                    motorPhase,
                    viewportHoldRemainingSec,
                    null);
        }

        static ConnectorLiveState reachable(ReadChatResponse r) {
            return new ConnectorLiveState(
                    true,
                    null,
                    r.displayName(),
                    r.username(),
                    r.onlineStatus(),
                    r.lastSeen(),
                    r.isTyping(),
                    r.unreadCount(),
                    r.daemonInChat(),
                    r.lastDaemonInChatAt(),
                    r.humanActiveInChatRecently(),
                    r.lastHumanMessageAt(),
                    r.activeOutboundJob(),
                    r.lastAbortedDraft(),
                    r.daemonTyping(),
                    r.motorPhase(),
                    r.viewportHoldRemainingSec(),
                    r.humanTakeoverUntil());
        }

        static ConnectorLiveState reachable(ConnectorActivityCache.CachedConnectorState c, Instant now) {
            return new ConnectorLiveState(
                    true,
                    null,
                    c.displayName(),
                    c.username(),
                    c.onlineStatus(),
                    c.lastSeen(),
                    c.isTyping(),
                    c.unreadCount(),
                    c.daemonInChat(),
                    c.lastDaemonInChatAt(),
                    // ADR 0011 §1: Decay mechanical fuse flag once now >= human_takeover_until.
                    c.effectiveHumanActiveInChatRecently(now),
                    c.lastHumanMessageAt(),
                    c.activeOutboundJob(),
                    c.lastAbortedDraft(),
                    c.daemonTyping(),
                    c.motorPhase(),
                    c.effectiveViewportHoldRemainingSec(now),
                    c.humanTakeoverUntil());
        }

        static ConnectorLiveState unreachable(String error) {
            String msg = (error == null || error.isBlank()) ? "tg-cadence connector unreachable" : error.strip();
            return new ConnectorLiveState(
                    false, msg, null, null, null, null, false, 0, false, null, false, null, null, null,
                    false, null, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingWakeSummary(
            @JsonProperty("id") Long id,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("reason") String reason,
            @JsonProperty("urgency") String urgency,
            @JsonProperty("wake_at") Instant wakeAt,
            @JsonProperty("raw_wake_at") Instant rawWakeAt,
            @JsonProperty("quiet_hours_clamped") boolean quietHoursClamped,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("clamp_reason") String clampReason) {

        public PendingWakeSummary(
                Long id,
                long chatId,
                String reason,
                String urgency,
                Instant wakeAt,
                Instant rawWakeAt,
                boolean quietHoursClamped,
                Instant createdAt) {
            this(
                    id,
                    chatId,
                    reason,
                    urgency,
                    wakeAt,
                    rawWakeAt,
                    quietHoursClamped,
                    createdAt,
                    quietHoursClamped ? MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS : null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WarmSessionSummary(
            @JsonProperty("session_key") String sessionKey,
            @JsonProperty("last_active_at") Instant lastActiveAt,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("turn_count") int turnCount,
            @JsonProperty("wake_baseline_tokens") int wakeBaselineTokens,
            @JsonProperty("estimated_tokens") int estimatedTokens,
            @JsonProperty("last_reconciled_msg_id") long lastReconciledMsgId,
            @JsonProperty("expired") boolean expired) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingDraftSummary(
            @JsonProperty("draft_id") String draftId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("bubbles") List<String> bubbles,
            @JsonProperty("notes") String notes,
            @JsonProperty("trigger_msg_id") Long triggerMsgId,
            @JsonProperty("created_at") Instant createdAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActiveDirectiveSummary(
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("instruction") String instruction,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("one_shot") boolean oneShot,
            @JsonProperty("wrap_up_only") boolean wrapUpOnly,
            @JsonProperty("deadline_at") Instant deadlineAt,
            @JsonProperty("created_at") Instant createdAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnDecisionSummary(
            @JsonProperty("id") Long id,
            @JsonProperty("session_key") String sessionKey,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("model") String model,
            @JsonProperty("cache_ttl") String cacheTtl,
            @JsonProperty("terminal_action") String terminalAction,
            @JsonProperty("executed_actions") List<String> executedActions,
            @JsonProperty("input_tokens") int inputTokens,
            @JsonProperty("output_tokens") int outputTokens,
            @JsonProperty("cache_creation_input_tokens") int cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") int cacheReadInputTokens,
            @JsonProperty("reasoning_tokens") int reasoningTokens,
            @JsonProperty("tool_rounds") int toolRounds,
            @JsonProperty("cost_usd") Double costUsd,
            @JsonProperty("cost_rub") Double costRub,
            @JsonProperty("latency_ms") long latencyMs,
            @JsonProperty("focus_after") Double focusAfter,
            @JsonProperty("hold_in_chat_sec") Double holdInChatSec,
            @JsonProperty("pacing_dwell") String pacingDwell,
            @JsonProperty("pacing_patience") Double pacingPatience,
            @JsonProperty("pacing_llm_classified") Boolean pacingLlmClassified,
            @JsonProperty("created_at") Instant createdAt) {

        public TurnDecisionSummary {
            executedActions = (executedActions == null || executedActions.isEmpty())
                    ? (terminalAction == null || terminalAction.isBlank() ? List.of() : List.of(terminalAction))
                    : List.copyOf(executedActions);
        }

        public TurnDecisionSummary(
                Long id,
                String sessionKey,
                String policyProfile,
                String model,
                String cacheTtl,
                String terminalAction,
                int inputTokens,
                int outputTokens,
                int cacheCreationInputTokens,
                int cacheReadInputTokens,
                int reasoningTokens,
                int toolRounds,
                Double costUsd,
                Double costRub,
                long latencyMs,
                Double focusAfter,
                Double holdInChatSec,
                String pacingDwell,
                Double pacingPatience,
                Boolean pacingLlmClassified,
                Instant createdAt) {
            this(
                    id,
                    sessionKey,
                    policyProfile,
                    model,
                    cacheTtl,
                    terminalAction,
                    null,
                    inputTokens,
                    outputTokens,
                    cacheCreationInputTokens,
                    cacheReadInputTokens,
                    reasoningTokens,
                    toolRounds,
                    costUsd,
                    costRub,
                    latencyMs,
                    focusAfter,
                    holdInChatSec,
                    pacingDwell,
                    pacingPatience,
                    pacingLlmClassified,
                    createdAt);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactMessagesPage(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("daemon_in_chat") boolean daemonInChat,
            @JsonProperty("last_daemon_in_chat_at") Long lastDaemonInChatAt,
            @JsonProperty("human_active_in_chat_recently") boolean humanActiveInChatRecently,
            @JsonProperty("last_human_message_at") Long lastHumanMessageAt,
            @JsonProperty("has_more") boolean hasMore,
            @JsonProperty("next_before_msg_id") Long nextBeforeMsgId,
            @JsonProperty("next_after_msg_id") Long nextAfterMsgId,
            @JsonProperty("active_outbound_job") OutboundJobRecord activeOutboundJob,
            @JsonProperty("last_aborted_draft") AbortedDraftSummary lastAbortedDraft,
            @JsonProperty("messages") List<LiveChatMessage> messages,
            // ADR 0011 §1: Connector mechanical takeover fuse deadline (Unix epoch seconds).
            @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {

        public ContactMessagesPage(
                long chatId,
                String displayName,
                String username,
                int unreadCount,
                boolean daemonInChat,
                Long lastDaemonInChatAt,
                boolean humanActiveInChatRecently,
                Long lastHumanMessageAt,
                boolean hasMore,
                Long nextBeforeMsgId,
                Long nextAfterMsgId,
                OutboundJobRecord activeOutboundJob,
                AbortedDraftSummary lastAbortedDraft,
                List<LiveChatMessage> messages) {
            this(
                    chatId,
                    displayName,
                    username,
                    unreadCount,
                    daemonInChat,
                    lastDaemonInChatAt,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    hasMore,
                    nextBeforeMsgId,
                    nextAfterMsgId,
                    activeOutboundJob,
                    lastAbortedDraft,
                    messages,
                    null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LiveChatMessage(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("sender_id") Long senderId,
            @JsonProperty("is_outgoing") boolean isOutgoing,
            @JsonProperty("origin") String origin,
            @JsonProperty("text") String text,
            @JsonProperty("media_type") String mediaType,
            @JsonProperty("media_meta") MediaMetadata mediaMeta,
            @JsonProperty("reply_to_msg_id") Long replyToMsgId,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("edited_at") Long editedAt,
            @JsonProperty("deleted_at") Long deletedAt,
            @JsonProperty("reactions") List<MessageReaction> reactions,
            @JsonProperty("ingested_at") long ingestedAt,
            @JsonProperty("media_enrichment") MediaEnrichment mediaEnrichment) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MediaEnrichment(
            @JsonProperty("media_type") String mediaType,
            @JsonProperty("mime_type") String mimeType,
            @JsonProperty("duration_sec") Double durationSec,
            @JsonProperty("transcript") String transcript,
            @JsonProperty("tone_note") String toneNote,
            @JsonProperty("summary_text") String summaryText,
            @JsonProperty("extracted_text") String extractedText) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ForceWakeResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("dispatched") boolean dispatched,
            @JsonProperty("source") String source,
            @JsonProperty("wake_id") Long wakeId,
            @JsonProperty("steering_hint_applied") boolean steeringHintApplied) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CancelTurnResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("cancelled_burst") boolean cancelledBurst,
            @JsonProperty("cancelled_wakes") int cancelledWakes,
            @JsonProperty("cancelled_in_flight_turn") boolean cancelledInFlightTurn,
            @JsonProperty("cancelled_outbound_job") boolean cancelledOutboundJob,
            @JsonProperty("outbound_cancel_error") String outboundCancelError) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionEvictResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("evicted") boolean evicted) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ComposeHoldResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("active") boolean active,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("ttl_sec") long ttlSec,
            @JsonProperty("cancelled_in_flight_turn") boolean cancelledInFlightTurn) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClearTakeoverBlackoutResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("cleared") boolean cleared,
            @JsonProperty("reclamped_wakes") int reclampedWakes) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SendHumanMessageResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("origin") String origin,
            @JsonProperty("cancelled_jobs") int cancelledJobs,
            @JsonProperty("cancelled_burst") boolean cancelledBurst,
            @JsonProperty("cancelled_wakes") int cancelledWakes,
            @JsonProperty("auto_unpaused") boolean autoUnpaused) {}
}
