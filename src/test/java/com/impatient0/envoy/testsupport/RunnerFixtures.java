package com.impatient0.envoy.testsupport;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.TurnMediaProcessor;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogClientOpener;
import com.impatient0.envoy.runner.DialogRunnerCapabilities;
import com.impatient0.envoy.runner.DialogRunnerPrompting;
import com.impatient0.envoy.runner.DialogRunnerRuntime;
import com.impatient0.envoy.runner.DialogRunnerState;
import com.impatient0.envoy.runner.DialogRunnerTransport;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.DirectiveOutcomeRecorder;
import com.impatient0.envoy.runner.EscalationHandler;
import com.impatient0.envoy.runner.EscalationRequest;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.PragmaticsPort;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.ResolvedPragmaticsProfile;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.ShadowDraftNotifier;
import com.impatient0.envoy.runner.StealthEscalationHandler;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleCurationPort;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.runner.TurnHandler;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesEventSink;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only factories and convenience defaults for {@code com.impatient0.envoy.runner}
 * records and services, keeping test convenience out of {@code src/main} constructors.
 */
public final class RunnerFixtures {

    private RunnerFixtures() {}

    public static ChatActivityTracker chatActivityTracker(Clock clock) {
        return new ChatActivityTracker(
                ChatActivityTracker.DEFAULT_MAX_ENTRIES, clock, new LiveMonitorEventBus());
    }

    public static ChatActivityTracker chatActivityTracker(int maxEntries, Clock clock) {
        return new ChatActivityTracker(maxEntries, clock, new LiveMonitorEventBus());
    }

    public static LastPromptSnapshotStore lastPromptSnapshotStore() {
        return new LastPromptSnapshotStore(LastPromptSnapshotStore.DEFAULT_MAX_ENTRIES);
    }

    public static LastPromptSnapshotStore.LastPromptSnapshot promptSnapshot(
            long chatId,
            Instant assembledAt,
            String sessionKey,
            ResolvedPolicy policy,
            List<LlmToolDefinition> toolDefs,
            String block1Text,
            String block2Text,
            List<LlmMessage> block3History,
            String block4Suffix,
            int toolRounds,
            String terminalAction,
            LlmUsage usage,
            JsonMapper jsonMapper) {
        return LastPromptSnapshotStore.capture(
                chatId,
                assembledAt,
                sessionKey,
                policy,
                toolDefs,
                block1Text,
                List.of(),
                block2Text,
                List.of(),
                block3History,
                block4Suffix,
                List.of(),
                Map.of(),
                toolRounds,
                terminalAction,
                null,
                usage,
                jsonMapper);
    }

    public static DialogActorCoordinator dialogActorCoordinator(TurnHandler turnHandler) {
        return new DialogActorCoordinator(turnHandler, DialogActorCoordinator.DEFAULT_SHUTDOWN_TIMEOUT);
    }

    public static StealthEscalationHandler stealthEscalationHandler(
            HermesEventSink hermesEventSink,
            RunnerProperties runnerProperties,
            Clock clock,
            StealthEscalationHandler.Sleeper sleeper) {
        return new StealthEscalationHandler(
                hermesEventSink,
                runnerProperties,
                StateWebhookFixtures.permissiveContactSettingsService(),
                chatId -> {},
                clock,
                sleeper);
    }

    public static StealthEscalationHandler stealthEscalationHandler(
            HermesEventSink hermesEventSink,
            RunnerProperties runnerProperties,
            ContactSettingsService contactSettingsService,
            LongConsumer pendingTimerCanceller,
            Clock clock) {
        return new StealthEscalationHandler(
                hermesEventSink,
                runnerProperties,
                contactSettingsService,
                pendingTimerCanceller,
                clock,
                Thread::sleep);
    }

    public static StyleProfileCuratorService styleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock) {
        return styleProfileCuratorService(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                StyleProfileCuratorService.DEFAULT_REQUEST_TIMEOUT,
                StyleProfileCuratorService.DEFAULT_MAX_OUTPUT_TOKENS);
    }

    public static StyleProfileCuratorService styleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens) {
        return new StyleProfileCuratorService(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                maxOutputTokens,
                StyleProfileCuratorService.defaultContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt());
    }

    public static StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock) {
        return stickerEmojiPragmaticsService(
                visualCacheRepository,
                pragmaticsRepository,
                tgCadenceReadOnly,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                StickerEmojiPragmaticsService.DEFAULT_REQUEST_TIMEOUT,
                StickerEmojiPragmaticsService.DEFAULT_MAX_OUTPUT_TOKENS,
                StickerEmojiPragmaticsService.DEFAULT_MAX_VISION_SUMMARIES_PER_RUN,
                StickerEmojiPragmaticsService.DEFAULT_VISION_SUMMARY_TIMEOUT);
    }

    public static StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens,
            int maxVisionSummariesPerRun,
            Duration visionSummaryTimeout) {
        return new StickerEmojiPragmaticsService(
                visualCacheRepository,
                pragmaticsRepository,
                tgCadenceReadOnly,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                maxOutputTokens,
                maxVisionSummariesPerRun,
                visionSummaryTimeout,
                StickerEmojiPragmaticsService.DEFAULT_TOKEN_TTL_SEC,
                StickerEmojiPragmaticsService.defaultContractPrompt(),
                StickerEmojiPragmaticsService.defaultVisionSystemPrompt());
    }

    public static DialogTurnTrigger.DelayedBurstTrigger delayedBurstTrigger(
            long wakeId,
            long chatId,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft) {
        return new DialogTurnTrigger.DelayedBurstTrigger(
                wakeId,
                chatId,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                burstMessages,
                abortedDraft,
                null,
                status -> {});
    }

    public static DialogTurnTrigger.DelayedBurstTrigger delayedBurstTrigger(
            long wakeId,
            long chatId,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft,
            Consumer<DialogTurnTrigger.WakeTerminalStatus> completionCallback) {
        return new DialogTurnTrigger.DelayedBurstTrigger(
                wakeId,
                chatId,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                burstMessages,
                abortedDraft,
                null,
                completionCallback);
    }

    public static DialogTurnTrigger.ProactiveWakeTrigger proactiveWakeTrigger(
            long wakeId,
            long chatId,
            String reason,
            String payloadJson,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt) {
        return new DialogTurnTrigger.ProactiveWakeTrigger(
                wakeId,
                chatId,
                reason,
                payloadJson,
                dialogMcpUrl,
                cachedDialogToken,
                tokenExpiresAt,
                status -> {});
    }

    public static EscalationRequest escalationRequest(
            long chatId,
            String displayName,
            ResolvedPolicy policy,
            int unreadCount,
            String reason,
            String summary,
            String suggestedReply,
            List<String> softStallBubbles,
            double typingPatience,
            HermesWebhookEvent.MediaThumbnail mediaThumbnail) {
        return new EscalationRequest(
                chatId,
                displayName,
                policy,
                unreadCount,
                reason,
                summary,
                suggestedReply,
                softStallBubbles,
                typingPatience,
                mediaThumbnail,
                false);
    }

    public static ResolvedPragmaticsProfile resolvedPragmaticsProfile(
            List<ResolvedPragmaticsProfile.ResolvedSticker> stickers,
            List<CuratedEmojiEntry> emojis) {
        return new ResolvedPragmaticsProfile(stickers, emojis, List.of(), false, null);
    }

    public static CacheSession cacheSession(
            long chatId,
            String sessionKey,
            String stickySessionId,
            CacheSession.SessionFingerprint fingerprint,
            StyleProfile frozenStyleProfile,
            String block1Text,
            String block2Text,
            Long windowStartMsgId,
            long lastReconciledMsgId,
            Long lastTimestampSec,
            Map<Long, CacheSession.MessageSnapshot> seenSnapshots,
            List<LlmMessage> initialHistory,
            Instant createdAt) {
        return new CacheSession(
                chatId,
                sessionKey,
                stickySessionId,
                fingerprint,
                frozenStyleProfile,
                Set.of(),
                block1Text,
                List.of(),
                block2Text,
                List.of(),
                List.of(),
                Map.of(),
                windowStartMsgId,
                lastReconciledMsgId,
                lastTimestampSec,
                seenSnapshots,
                initialHistory,
                createdAt);
    }

    public static DialogTurnContext dialogTurnContext(
            long chatId,
            IncomingBurstWebhookPayload latestBurst,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal) {
        Objects.requireNonNull(latestBurst, "latestBurst must not be null");
        if (chatId != latestBurst.chatId()) {
            throw new IllegalArgumentException("chatId must match latestBurst.chatId()");
        }
        return dialogTurnContext(
                new DialogTurnTrigger.IncomingBurstTrigger(latestBurst), coalescedBursts, cancelledSignal);
    }

    public static DialogTurnContext dialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal) {
        AtomicBoolean committed = new AtomicBoolean(false);
        BooleanSupplier markCommitted = () -> {
            synchronized (committed) {
                if (cancelledSignal.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                committed.set(true);
                return true;
            }
        };
        return new DialogTurnContext(
                trigger, coalescedBursts, cancelledSignal, markCommitted, committed::get, () -> null);
    }

    public static DialogTurnContext dialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal,
            BooleanSupplier markCommittedSignal,
            BooleanSupplier committedSignal) {
        return dialogTurnContext(
                trigger, coalescedBursts, cancelledSignal, markCommittedSignal, committedSignal, () -> null);
    }

    public static DialogTurnContext dialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal,
            BooleanSupplier markCommittedSignal,
            BooleanSupplier committedSignal,
            Supplier<DialogTurnContext.CancelReason> cancelReasonSignal) {
        AtomicBoolean committed = new AtomicBoolean(false);
        BooleanSupplier effectiveMark = markCommittedSignal != null
                ? markCommittedSignal
                : () -> {
                    synchronized (committed) {
                        if (cancelledSignal.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                            return false;
                        }
                        committed.set(true);
                        return true;
                    }
                };
        BooleanSupplier effectiveCommitted = committedSignal != null ? committedSignal : committed::get;
        Supplier<DialogTurnContext.CancelReason> effectiveCancelReason =
                cancelReasonSignal != null ? cancelReasonSignal : () -> null;
        return new DialogTurnContext(
                trigger, coalescedBursts, cancelledSignal, effectiveMark, effectiveCommitted, effectiveCancelReason);
    }

    public static DialogTurnRunnerBuilder dialogTurnRunnerBuilder(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogClientOpener dialogClientOpener,
            LlmRouter llmRouter,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            CacheSessionStore sessionStore,
            ContactMemoryProvider memoryProvider,
            EscalationHandler escalationHandler,
            ShadowDraftNotifier shadowDraftNotifier,
            DirectiveRepository directiveRepository,
            SurfacedAbortRepository surfacedAbortRepository,
            ShadowDraftRepository shadowDraftRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new DialogTurnRunnerBuilder(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientOpener,
                llmRouter,
                promptAssembler,
                promptResources,
                sessionStore,
                memoryProvider,
                escalationHandler,
                shadowDraftNotifier,
                directiveRepository,
                surfacedAbortRepository,
                shadowDraftRepository,
                turnTelemetryRepository,
                runnerProperties,
                jsonMapper,
                clock);
    }

    public static final class DialogTurnRunnerBuilder {
        private final PolicyResolver policyResolver;
        private final ToolpackShaper toolpackShaper;
        private final DialogToolCatalog toolCatalog;
        private final DialogClientOpener dialogClientOpener;
        private final LlmRouter llmRouter;
        private final PromptAssembler promptAssembler;
        private final PromptResourceLoader promptResources;
        private final CacheSessionStore sessionStore;
        private final ContactMemoryProvider memoryProvider;
        private final EscalationHandler escalationHandler;
        private final ShadowDraftNotifier shadowDraftNotifier;
        private final DirectiveRepository directiveRepository;
        private final SurfacedAbortRepository surfacedAbortRepository;
        private final ShadowDraftRepository shadowDraftRepository;
        private final TurnTelemetryRepository turnTelemetryRepository;
        private final RunnerProperties runnerProperties;
        private final JsonMapper jsonMapper;
        private final Clock clock;

        private JailedDocumentStore jailedDocumentStore = JailedDocumentStore.disabled();
        private WebSearchClient webSearchClient = WebSearchClient.disabled();
        private DialogTurnRunner.DialogTokenMinter tokenMinter;
        private TgCadenceReadOnlyOperations tgCadenceReadOnly;
        private String defaultDialogMcpBaseUrl = "http://127.0.0.1:8765";
        private Duration tokenRefreshMargin = Duration.ofSeconds(60);
        private int tokenTtlSec = 900;
        private DirectiveOutcomeRecorder directiveOutcomeRecorder;
        private TurnMediaProcessor inboundMediaPipeline;
        private MediaArtifactRepository mediaArtifactRepository;
        private FocusPacingEngine focusPacingEngine;
        private TurnPacingClassifier turnPacingClassifier;
        private ContactSettingsService contactSettingsService;
        private EffectiveModeResolver effectiveModeResolver;
        private EnvoyMetrics metrics = EnvoyMetrics.noop();
        private LastPromptSnapshotStore promptSnapshotStore;
        private PolicyOverrideService policyOverrideService;
        private ChatActivityTracker activityTracker;
        private LongPredicate pendingBurstChecker = ignored -> false;
        private StyleCurationPort styleCuratorService;
        private PragmaticsPort pragmaticsService;
        private StyleLibraryService styleLibraryService;

        private DialogTurnRunnerBuilder(
                PolicyResolver policyResolver,
                ToolpackShaper toolpackShaper,
                DialogToolCatalog toolCatalog,
                DialogClientOpener dialogClientOpener,
                LlmRouter llmRouter,
                PromptAssembler promptAssembler,
                PromptResourceLoader promptResources,
                CacheSessionStore sessionStore,
                ContactMemoryProvider memoryProvider,
                EscalationHandler escalationHandler,
                ShadowDraftNotifier shadowDraftNotifier,
                DirectiveRepository directiveRepository,
                SurfacedAbortRepository surfacedAbortRepository,
                ShadowDraftRepository shadowDraftRepository,
                TurnTelemetryRepository turnTelemetryRepository,
                RunnerProperties runnerProperties,
                JsonMapper jsonMapper,
                Clock clock) {
            this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
            this.toolpackShaper = Objects.requireNonNull(toolpackShaper, "toolpackShaper must not be null");
            this.toolCatalog = Objects.requireNonNull(toolCatalog, "toolCatalog must not be null");
            this.dialogClientOpener = Objects.requireNonNull(dialogClientOpener, "dialogClientOpener must not be null");
            this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
            this.promptAssembler = Objects.requireNonNull(promptAssembler, "promptAssembler must not be null");
            this.promptResources = Objects.requireNonNull(promptResources, "promptResources must not be null");
            this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
            this.memoryProvider = Objects.requireNonNull(memoryProvider, "memoryProvider must not be null");
            this.escalationHandler = Objects.requireNonNull(escalationHandler, "escalationHandler must not be null");
            this.shadowDraftNotifier = Objects.requireNonNull(shadowDraftNotifier, "shadowDraftNotifier must not be null");
            this.directiveRepository = Objects.requireNonNull(directiveRepository, "directiveRepository must not be null");
            this.surfacedAbortRepository =
                    Objects.requireNonNull(surfacedAbortRepository, "surfacedAbortRepository must not be null");
            this.shadowDraftRepository =
                    Objects.requireNonNull(shadowDraftRepository, "shadowDraftRepository must not be null");
            this.turnTelemetryRepository =
                    Objects.requireNonNull(turnTelemetryRepository, "turnTelemetryRepository must not be null");
            this.runnerProperties = Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
            this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
            this.clock = Objects.requireNonNull(clock, "clock must not be null");
        }

        public DialogTurnRunnerBuilder jailedDocumentStore(JailedDocumentStore jailedDocumentStore) {
            this.jailedDocumentStore = jailedDocumentStore;
            return this;
        }

        public DialogTurnRunnerBuilder webSearchClient(WebSearchClient webSearchClient) {
            this.webSearchClient = webSearchClient;
            return this;
        }

        public DialogTurnRunnerBuilder tokenMinter(DialogTurnRunner.DialogTokenMinter tokenMinter) {
            this.tokenMinter = tokenMinter;
            return this;
        }

        public DialogTurnRunnerBuilder tgCadenceReadOnly(TgCadenceReadOnlyOperations tgCadenceReadOnly) {
            this.tgCadenceReadOnly = tgCadenceReadOnly;
            return this;
        }

        public DialogTurnRunnerBuilder defaultDialogMcpBaseUrl(String defaultDialogMcpBaseUrl) {
            this.defaultDialogMcpBaseUrl = defaultDialogMcpBaseUrl;
            return this;
        }

        public DialogTurnRunnerBuilder tokenRefreshMargin(Duration tokenRefreshMargin) {
            this.tokenRefreshMargin = tokenRefreshMargin;
            return this;
        }

        public DialogTurnRunnerBuilder tokenTtlSec(int tokenTtlSec) {
            this.tokenTtlSec = tokenTtlSec;
            return this;
        }

        public DialogTurnRunnerBuilder directiveOutcomeRecorder(DirectiveOutcomeRecorder directiveOutcomeRecorder) {
            this.directiveOutcomeRecorder = directiveOutcomeRecorder;
            return this;
        }

        public DialogTurnRunnerBuilder inboundMediaPipeline(TurnMediaProcessor inboundMediaPipeline) {
            this.inboundMediaPipeline = inboundMediaPipeline;
            return this;
        }

        public DialogTurnRunnerBuilder mediaArtifactRepository(MediaArtifactRepository mediaArtifactRepository) {
            this.mediaArtifactRepository = mediaArtifactRepository;
            return this;
        }

        public DialogTurnRunnerBuilder focusPacingEngine(FocusPacingEngine focusPacingEngine) {
            this.focusPacingEngine = focusPacingEngine;
            return this;
        }

        public DialogTurnRunnerBuilder turnPacingClassifier(TurnPacingClassifier turnPacingClassifier) {
            this.turnPacingClassifier = turnPacingClassifier;
            return this;
        }

        public DialogTurnRunnerBuilder contactSettingsService(ContactSettingsService contactSettingsService) {
            this.contactSettingsService = contactSettingsService;
            return this;
        }

        public DialogTurnRunnerBuilder effectiveModeResolver(EffectiveModeResolver effectiveModeResolver) {
            this.effectiveModeResolver = effectiveModeResolver;
            return this;
        }

        public DialogTurnRunnerBuilder metrics(EnvoyMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public DialogTurnRunnerBuilder promptSnapshotStore(LastPromptSnapshotStore promptSnapshotStore) {
            this.promptSnapshotStore = promptSnapshotStore;
            return this;
        }

        public DialogTurnRunnerBuilder policyOverrideService(PolicyOverrideService policyOverrideService) {
            this.policyOverrideService = policyOverrideService;
            return this;
        }

        public DialogTurnRunnerBuilder activityTracker(ChatActivityTracker activityTracker) {
            this.activityTracker = activityTracker;
            return this;
        }

        public DialogTurnRunnerBuilder pendingBurstChecker(LongPredicate pendingBurstChecker) {
            this.pendingBurstChecker = pendingBurstChecker;
            return this;
        }

        public DialogTurnRunnerBuilder styleCuratorService(StyleCurationPort styleCuratorService) {
            this.styleCuratorService = styleCuratorService;
            return this;
        }

        public DialogTurnRunnerBuilder pragmaticsService(PragmaticsPort pragmaticsService) {
            this.pragmaticsService = pragmaticsService;
            return this;
        }

        public DialogTurnRunnerBuilder styleLibraryService(StyleLibraryService styleLibraryService) {
            this.styleLibraryService = styleLibraryService;
            return this;
        }

        public DialogTurnRunner build() {
            DialogTurnRunner.DialogTokenMinter effectiveMinter = tokenMinter != null
                    ? tokenMinter
                    : (chatId, mode, ttlSec) -> {
                        throw new IllegalStateException(
                                "DialogTokenMinter is required to mint or refresh "
                                        + mode
                                        + " dialog token for chat_id="
                                        + chatId);
                    };
            DirectiveOutcomeRecorder effectiveRecorder = directiveOutcomeRecorder != null
                    ? directiveOutcomeRecorder
                    : (directiveId, status, summary, evidenceMsgId, evidenceQuote) -> {
                        Instant now = clock.instant();
                        directiveRepository.resolveWithEvidence(
                                directiveId, status, summary, evidenceMsgId, evidenceQuote, now, now);
                        String missionId = directiveRepository
                                .findById(directiveId)
                                .map(Directive::missionId)
                                .orElse(null);
                        return new DirectiveOutcomeRecorder.Result(directiveId, missionId, status, null, false);
                    };
            PolicyOverrideService effectiveOverrideService = policyOverrideService;
            if (effectiveOverrideService == null) {
                effectiveOverrideService = mock(PolicyOverrideService.class);
                when(effectiveOverrideService.resolvePromptPolicyOrigins(anyLong(), any()))
                        .thenReturn(new PolicyOverrideService.PromptPolicyOrigins(Map.of(), List.of()));
            }
            return new DialogTurnRunner(
                    new DialogRunnerPrompting(
                            policyResolver,
                            effectiveOverrideService,
                            toolpackShaper,
                            toolCatalog,
                            llmRouter,
                            promptAssembler,
                            promptResources,
                            sessionStore),
                    new DialogRunnerCapabilities(
                            memoryProvider,
                            inboundMediaPipeline != null ? inboundMediaPipeline : TurnMediaProcessor.noop(),
                            jailedDocumentStore != null ? jailedDocumentStore : JailedDocumentStore.disabled(),
                            webSearchClient != null ? webSearchClient : WebSearchClient.disabled(),
                            styleCuratorService != null ? styleCuratorService : StyleCurationPort.noop(),
                            pragmaticsService != null ? pragmaticsService : PragmaticsPort.noop(),
                            styleLibraryService != null ? styleLibraryService : mock(StyleLibraryService.class)),
                    new DialogRunnerTransport(
                            dialogClientOpener,
                            effectiveMinter,
                            tgCadenceReadOnly != null ? tgCadenceReadOnly : mock(TgCadenceReadOnlyOperations.class),
                            defaultDialogMcpBaseUrl,
                            tokenRefreshMargin,
                            tokenTtlSec),
                    new DialogRunnerState(
                            directiveRepository,
                            effectiveRecorder,
                            surfacedAbortRepository,
                            shadowDraftRepository,
                            turnTelemetryRepository,
                            mediaArtifactRepository != null
                                    ? mediaArtifactRepository
                                    : mock(MediaArtifactRepository.class),
                            contactSettingsService != null
                                    ? contactSettingsService
                                    : StateWebhookFixtures.permissiveContactSettingsService(),
                            effectiveModeResolver != null
                                    ? effectiveModeResolver
                                    : new EffectiveModeResolver(directiveRepository, clock, Duration.ofMinutes(30)),
                            escalationHandler,
                            shadowDraftNotifier),
                    new DialogRunnerRuntime(
                            runnerProperties,
                            focusPacingEngine != null
                                    ? focusPacingEngine
                                    : SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()),
                            turnPacingClassifier != null
                                    ? turnPacingClassifier
                                    : TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()),
                            pendingBurstChecker != null ? pendingBurstChecker : ignored -> false,
                            metrics != null ? metrics : EnvoyMetrics.noop(),
                            promptSnapshotStore != null ? promptSnapshotStore : lastPromptSnapshotStore(),
                            activityTracker != null ? activityTracker : chatActivityTracker(clock),
                            jsonMapper,
                            clock));
        }
    }
}
