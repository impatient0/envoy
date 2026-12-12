package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only builders and defaults for {@link LiveContactService} and its wire DTO records,
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class LiveContactFixtures {

    private LiveContactFixtures() {}

    public static ActiveChatSummaryBuilder activeChatSummary(long chatId) {
        return new ActiveChatSummaryBuilder(chatId);
    }

    public static ContactLiveSnapshotBuilder contactLiveSnapshot(long chatId, Instant timestamp) {
        return new ContactLiveSnapshotBuilder(chatId, timestamp);
    }

    public static ConnectorLiveStateBuilder connectorLiveState(boolean reachable) {
        return new ConnectorLiveStateBuilder(reachable);
    }

    public static LiveContactService.PendingWakeSummary pendingWakeSummary(
            Long id,
            long chatId,
            String reason,
            String urgency,
            Instant wakeAt,
            Instant rawWakeAt,
            boolean quietHoursClamped,
            Instant createdAt) {
        return new LiveContactService.PendingWakeSummary(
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

    public static LiveContactService.TurnDecisionSummary turnDecisionSummary(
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
        return new LiveContactService.TurnDecisionSummary(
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

    public static LiveContactService.ContactMessagesPage contactMessagesPage(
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
            List<LiveContactService.LiveChatMessage> messages) {
        return new LiveContactService.ContactMessagesPage(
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

    public static TgCadenceReadOnlyOperations unsupportedReadOnly() {
        return new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException("get_inbox_status not stubbed in test");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException("read_chat not stubbed in test");
            }
        };
    }

    public static TgCadenceControlClient unconfiguredControlClient(JsonMapper jsonMapper) {
        return TgCadenceControlClient.fromProperties(
                new TgCadenceMcpProperties(
                        "http://127.0.0.1:1", "ro", "ctrl", Duration.ofMillis(200), Duration.ofMillis(200)),
                jsonMapper);
    }

    public static LiveContactServiceBuilder serviceBuilder() {
        return new LiveContactServiceBuilder();
    }

    public static final class ActiveChatSummaryBuilder {
        private final long chatId;
        private List<String> tags = List.of();
        private String policyProfile = "default";
        private String policyMode = "autonomous";
        private boolean autonomyPaused;
        private String autonomyPausedReason;
        private String state = "idle";
        private boolean activeTurn;
        private int pendingCoordinatorCount;
        private ChatActivityTracker.ActiveTurnPhase activePhase;
        private IncomingBurstSettler.PendingBurstSnapshot pendingBurst;
        private Instant nextPendingWakeAt;
        private boolean nextWakeQuietHoursClamped;
        private int pendingWakeCount;
        private int pendingDraftCount;
        private int activeDirectiveCount;
        private boolean warmSession;
        private double focus;
        private String lastNoopReason;
        private Instant lastNoopAt;
        private String lastError;
        private Instant lastErrorAt;
        private String lastInterruption;
        private Instant lastInterruptionAt;
        private boolean daemonInChat;
        private boolean daemonTyping;
        private String motorPhase;
        private boolean sendingOutbound;
        private Double viewportHoldRemainingSec;
        private boolean composingHoldActive;
        private Instant takeoverBlackoutUntil;
        private String takeoverBlackoutReason;

        private ActiveChatSummaryBuilder(long chatId) {
            this.chatId = chatId;
        }

        public ActiveChatSummaryBuilder tags(List<String> tags) {
            this.tags = tags;
            return this;
        }

        public ActiveChatSummaryBuilder policyProfile(String policyProfile) {
            this.policyProfile = policyProfile;
            return this;
        }

        public ActiveChatSummaryBuilder policyMode(String policyMode) {
            this.policyMode = policyMode;
            return this;
        }

        public ActiveChatSummaryBuilder autonomyPaused(boolean paused, String reason) {
            this.autonomyPaused = paused;
            this.autonomyPausedReason = reason;
            return this;
        }

        public ActiveChatSummaryBuilder state(String state) {
            this.state = state;
            return this;
        }

        public ActiveChatSummaryBuilder activeTurn(boolean activeTurn, int pendingCoordinatorCount) {
            this.activeTurn = activeTurn;
            this.pendingCoordinatorCount = pendingCoordinatorCount;
            return this;
        }

        public ActiveChatSummaryBuilder activePhase(ChatActivityTracker.ActiveTurnPhase activePhase) {
            this.activePhase = activePhase;
            return this;
        }

        public ActiveChatSummaryBuilder pendingBurst(IncomingBurstSettler.PendingBurstSnapshot pendingBurst) {
            this.pendingBurst = pendingBurst;
            return this;
        }

        public ActiveChatSummaryBuilder nextWake(Instant wakeAt, boolean quietHoursClamped, int pendingWakeCount) {
            this.nextPendingWakeAt = wakeAt;
            this.nextWakeQuietHoursClamped = quietHoursClamped;
            this.pendingWakeCount = pendingWakeCount;
            return this;
        }

        public ActiveChatSummaryBuilder counts(int pendingDraftCount, int activeDirectiveCount) {
            this.pendingDraftCount = pendingDraftCount;
            this.activeDirectiveCount = activeDirectiveCount;
            return this;
        }

        public ActiveChatSummaryBuilder warmSession(boolean warmSession) {
            this.warmSession = warmSession;
            return this;
        }

        public ActiveChatSummaryBuilder focus(double focus) {
            this.focus = focus;
            return this;
        }

        public ActiveChatSummaryBuilder lastInterruption(String message, Instant at) {
            this.lastInterruption = message;
            this.lastInterruptionAt = at;
            return this;
        }

        public LiveContactService.ActiveChatSummary build() {
            return new LiveContactService.ActiveChatSummary(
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
                    takeoverBlackoutUntil,
                    takeoverBlackoutReason);
        }
    }

    public static final class ContactLiveSnapshotBuilder {
        private final long chatId;
        private final Instant timestamp;
        private boolean configured = true;
        private List<String> tags = List.of();
        private String policyProfile = "default";
        private String policyMode = "autonomous";
        private String modeOverride;
        private String externalPeerId;
        private boolean autonomyPaused;
        private String autonomyPausedReason;
        private Instant pausedAt;
        private double typingPatienceBaseline = 0.55;
        private String state = "idle";
        private boolean activeTurn;
        private int pendingCoordinatorCount;
        private ChatActivityTracker.ActiveTurnPhase activePhase;
        private FocusPacingEngine.FocusSnapshot focus = new FocusPacingEngine.FocusSnapshot(0.65, 2.0, 15.0, 18.0);
        private IncomingBurstSettler.PendingBurstSnapshot pendingBurst;
        private boolean peerTyping;
        private Instant peerTypingExpiresAt;
        private boolean composingHoldActive;
        private Instant composingHoldExpiresAt;
        private List<LiveContactService.PendingWakeSummary> pendingWakes = List.of();
        private LiveContactService.WarmSessionSummary warmSession;
        private List<LiveContactService.PendingDraftSummary> pendingDrafts = List.of();
        private List<LiveContactService.ActiveDirectiveSummary> activeDirectives = List.of();
        private List<LiveContactService.TurnDecisionSummary> recentDecisions = List.of();
        private List<ChatActivityTracker.TurnEvent> recentEvents = List.of();
        private boolean promptSnapshotAvailable;
        private String lastNoopReason;
        private Instant lastNoopAt;
        private String lastError;
        private Instant lastErrorAt;
        private String lastInterruption;
        private Instant lastInterruptionAt;
        private LiveContactService.ConnectorLiveState connector;
        private Instant takeoverBlackoutUntil;
        private String takeoverBlackoutReason;

        private ContactLiveSnapshotBuilder(long chatId, Instant timestamp) {
            this.chatId = chatId;
            this.timestamp = timestamp;
        }

        public ContactLiveSnapshotBuilder tags(List<String> tags) {
            this.tags = tags;
            return this;
        }

        public ContactLiveSnapshotBuilder policyProfile(String policyProfile) {
            this.policyProfile = policyProfile;
            return this;
        }

        public ContactLiveSnapshotBuilder policyMode(String policyMode) {
            this.policyMode = policyMode;
            return this;
        }

        public ContactLiveSnapshotBuilder state(String state) {
            this.state = state;
            return this;
        }

        public ContactLiveSnapshotBuilder focus(FocusPacingEngine.FocusSnapshot focus) {
            this.focus = focus;
            return this;
        }

        public ContactLiveSnapshotBuilder peerTyping(boolean peerTyping, Instant expiresAt) {
            this.peerTyping = peerTyping;
            this.peerTypingExpiresAt = expiresAt;
            return this;
        }

        public ContactLiveSnapshotBuilder warmSession(LiveContactService.WarmSessionSummary warmSession) {
            this.warmSession = warmSession;
            return this;
        }

        public ContactLiveSnapshotBuilder recentDecisions(List<LiveContactService.TurnDecisionSummary> recentDecisions) {
            this.recentDecisions = recentDecisions;
            return this;
        }

        public ContactLiveSnapshotBuilder recentEvents(List<ChatActivityTracker.TurnEvent> recentEvents) {
            this.recentEvents = recentEvents;
            return this;
        }

        public ContactLiveSnapshotBuilder promptSnapshotAvailable(boolean available) {
            this.promptSnapshotAvailable = available;
            return this;
        }

        public ContactLiveSnapshotBuilder lastInterruption(String message, Instant at) {
            this.lastInterruption = message;
            this.lastInterruptionAt = at;
            return this;
        }

        public ContactLiveSnapshotBuilder connector(LiveContactService.ConnectorLiveState connector) {
            this.connector = connector;
            return this;
        }

        public LiveContactService.ContactLiveSnapshot build() {
            return new LiveContactService.ContactLiveSnapshot(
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
                    takeoverBlackoutUntil,
                    takeoverBlackoutReason);
        }
    }

    public static final class ConnectorLiveStateBuilder {
        private final boolean reachable;
        private String error;
        private String displayName;
        private String username;
        private String onlineStatus;
        private Long lastSeen;
        private boolean isTyping;
        private int unreadCount;
        private boolean daemonInChat;
        private Long lastDaemonInChatAt;
        private boolean humanActiveInChatRecently;
        private Long lastHumanMessageAt;
        private OutboundJobRecord activeOutboundJob;
        private AbortedDraftSummary lastAbortedDraft;
        private boolean daemonTyping;
        private String motorPhase;
        private Double viewportHoldRemainingSec;
        private Long humanTakeoverUntil;

        private ConnectorLiveStateBuilder(boolean reachable) {
            this.reachable = reachable;
        }

        public ConnectorLiveStateBuilder error(String error) {
            this.error = error;
            return this;
        }

        public ConnectorLiveStateBuilder identity(String displayName, String username) {
            this.displayName = displayName;
            this.username = username;
            return this;
        }

        public ConnectorLiveStateBuilder presence(String onlineStatus, Long lastSeen, boolean isTyping, int unreadCount) {
            this.onlineStatus = onlineStatus;
            this.lastSeen = lastSeen;
            this.isTyping = isTyping;
            this.unreadCount = unreadCount;
            return this;
        }

        public ConnectorLiveStateBuilder daemon(
                boolean daemonInChat, Long lastDaemonInChatAt, boolean daemonTyping, String motorPhase, Double viewportHoldRemainingSec) {
            this.daemonInChat = daemonInChat;
            this.lastDaemonInChatAt = lastDaemonInChatAt;
            this.daemonTyping = daemonTyping;
            this.motorPhase = motorPhase;
            this.viewportHoldRemainingSec = viewportHoldRemainingSec;
            return this;
        }

        public ConnectorLiveStateBuilder human(boolean activeRecently, Long lastHumanMessageAt, Long takeoverUntil) {
            this.humanActiveInChatRecently = activeRecently;
            this.lastHumanMessageAt = lastHumanMessageAt;
            this.humanTakeoverUntil = takeoverUntil;
            return this;
        }

        public ConnectorLiveStateBuilder outbound(OutboundJobRecord job, AbortedDraftSummary lastAbortedDraft) {
            this.activeOutboundJob = job;
            this.lastAbortedDraft = lastAbortedDraft;
            return this;
        }

        public LiveContactService.ConnectorLiveState build() {
            return new LiveContactService.ConnectorLiveState(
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
                    humanTakeoverUntil);
        }
    }

    public static final class LiveContactServiceBuilder {
        private ContactSettingsService contactSettingsService;
        private PolicyResolver policyResolver;
        private DialogActorCoordinator coordinator;
        private ChatActivityTracker activityTracker;
        private IncomingBurstSettler burstSettler;
        private CacheSessionStore sessionStore;
        private LastPromptSnapshotStore promptSnapshotStore;
        private FocusPacingEngine focusPacingEngine;
        private ScheduledWakeService wakeService;
        private ScheduledWakeRepository wakeRepository;
        private ShadowDraftRepository shadowDraftRepository;
        private DirectiveRepository directiveRepository;
        private TurnTelemetryRepository turnTelemetryRepository;
        private MediaArtifactRepository mediaArtifactRepository;
        private TgCadenceReadOnlyOperations tgCadenceReadOnly;
        private TgCadenceControlClient controlClient;
        private ConnectorActivityCache connectorActivityCache;
        private LiveMonitorEventBus liveMonitorEventBus;
        private ComposingHoldRegistry composingHoldRegistry;
        private TakeoverBlackoutRegistry takeoverBlackoutRegistry;
        private MacroAvailabilityPlanner availabilityPlanner;
        private RunnerProperties runnerProperties;
        private JsonMapper jsonMapper;
        private Clock clock;

        public LiveContactServiceBuilder contactSettingsService(ContactSettingsService v) {
            this.contactSettingsService = v;
            return this;
        }

        public LiveContactServiceBuilder policyResolver(PolicyResolver v) {
            this.policyResolver = v;
            return this;
        }

        public LiveContactServiceBuilder coordinator(DialogActorCoordinator v) {
            this.coordinator = v;
            return this;
        }

        public LiveContactServiceBuilder activityTracker(ChatActivityTracker v) {
            this.activityTracker = v;
            return this;
        }

        public LiveContactServiceBuilder burstSettler(IncomingBurstSettler v) {
            this.burstSettler = v;
            return this;
        }

        public LiveContactServiceBuilder sessionStore(CacheSessionStore v) {
            this.sessionStore = v;
            return this;
        }

        public LiveContactServiceBuilder promptSnapshotStore(LastPromptSnapshotStore v) {
            this.promptSnapshotStore = v;
            return this;
        }

        public LiveContactServiceBuilder focusPacingEngine(FocusPacingEngine v) {
            this.focusPacingEngine = v;
            return this;
        }

        public LiveContactServiceBuilder wakeService(ScheduledWakeService v) {
            this.wakeService = v;
            return this;
        }

        public LiveContactServiceBuilder wakeRepository(ScheduledWakeRepository v) {
            this.wakeRepository = v;
            return this;
        }

        public LiveContactServiceBuilder shadowDraftRepository(ShadowDraftRepository v) {
            this.shadowDraftRepository = v;
            return this;
        }

        public LiveContactServiceBuilder directiveRepository(DirectiveRepository v) {
            this.directiveRepository = v;
            return this;
        }

        public LiveContactServiceBuilder turnTelemetryRepository(TurnTelemetryRepository v) {
            this.turnTelemetryRepository = v;
            return this;
        }

        public LiveContactServiceBuilder mediaArtifactRepository(MediaArtifactRepository v) {
            this.mediaArtifactRepository = v;
            return this;
        }

        public LiveContactServiceBuilder tgCadenceReadOnly(TgCadenceReadOnlyOperations v) {
            this.tgCadenceReadOnly = v;
            return this;
        }

        public LiveContactServiceBuilder controlClient(TgCadenceControlClient v) {
            this.controlClient = v;
            return this;
        }

        public LiveContactServiceBuilder connectorActivityCache(ConnectorActivityCache v) {
            this.connectorActivityCache = v;
            return this;
        }

        public LiveContactServiceBuilder liveMonitorEventBus(LiveMonitorEventBus v) {
            this.liveMonitorEventBus = v;
            return this;
        }

        public LiveContactServiceBuilder composingHoldRegistry(ComposingHoldRegistry v) {
            this.composingHoldRegistry = v;
            return this;
        }

        public LiveContactServiceBuilder takeoverBlackoutRegistry(TakeoverBlackoutRegistry v) {
            this.takeoverBlackoutRegistry = v;
            return this;
        }

        public LiveContactServiceBuilder availabilityPlanner(MacroAvailabilityPlanner v) {
            this.availabilityPlanner = v;
            return this;
        }

        public LiveContactServiceBuilder runnerProperties(RunnerProperties v) {
            this.runnerProperties = v;
            return this;
        }

        public LiveContactServiceBuilder jsonMapper(JsonMapper v) {
            this.jsonMapper = v;
            return this;
        }

        public LiveContactServiceBuilder clock(Clock v) {
            this.clock = v;
            return this;
        }

        public LiveContactService build() {
            Clock effectiveClock = clock != null ? clock : Clock.systemUTC();
            JsonMapper effectiveMapper = jsonMapper != null ? jsonMapper : JsonMapper.builder().build();
            RunnerProperties effectiveRunnerProps = runnerProperties != null ? runnerProperties : new RunnerProperties();
            LiveMonitorEventBus effectiveBus = liveMonitorEventBus != null
                    ? liveMonitorEventBus
                    : new LiveMonitorEventBus();
            ConnectorActivityCache effectiveCache = connectorActivityCache != null
                    ? connectorActivityCache
                    : new ConnectorActivityCache(effectiveClock);
            ComposingHoldRegistry effectiveHold = composingHoldRegistry != null
                    ? composingHoldRegistry
                    : new ComposingHoldRegistry(Duration.ofSeconds(30), effectiveClock, effectiveBus);
            TakeoverBlackoutRegistry effectiveBlackout = takeoverBlackoutRegistry != null
                    ? takeoverBlackoutRegistry
                    : new TakeoverBlackoutRegistry(effectiveClock, effectiveBus);
            MacroAvailabilityPlanner effectivePlanner = availabilityPlanner != null
                    ? availabilityPlanner
                    : new MacroAvailabilityPlanner(
                            Objects.requireNonNull(policyResolver, "policyResolver must be set").catalogProvider(),
                            effectiveRunnerProps);
            TgCadenceReadOnlyOperations effectiveRo = tgCadenceReadOnly != null
                    ? tgCadenceReadOnly
                    : unsupportedReadOnly();
            TgCadenceControlClient effectiveControl = controlClient != null
                    ? controlClient
                    : unconfiguredControlClient(effectiveMapper);

            return new LiveContactService(
                    contactSettingsService,
                    policyResolver,
                    coordinator,
                    activityTracker != null ? activityTracker : new ChatActivityTracker(effectiveClock),
                    burstSettler,
                    sessionStore != null ? sessionStore : new CacheSessionStore(),
                    promptSnapshotStore != null ? promptSnapshotStore : new LastPromptSnapshotStore(),
                    focusPacingEngine,
                    wakeService,
                    wakeRepository,
                    shadowDraftRepository,
                    directiveRepository,
                    turnTelemetryRepository,
                    mediaArtifactRepository,
                    effectiveRo,
                    effectiveControl,
                    effectiveCache,
                    effectiveBus,
                    effectiveHold,
                    effectiveBlackout,
                    effectivePlanner,
                    effectiveRunnerProps,
                    effectiveMapper,
                    effectiveClock);
        }
    }
}
