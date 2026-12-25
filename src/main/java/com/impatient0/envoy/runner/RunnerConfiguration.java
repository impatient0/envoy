package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.DialogMcpClientFactory;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ConfigOverrideRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesEventSink;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import java.time.Duration;
import java.util.function.LongPredicate;
import org.jdbi.v3.core.Jdbi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires Envoy's per-{@code chat_id} virtual-thread actor coordinator, 4-block prompt assembler,
 * {@link CacheSessionStore}, extension SPIs (M2.2/M3.1), and {@link DialogTurnRunner}.
 */
@Configuration
@EnableConfigurationProperties({RunnerProperties.class, StyleCuratorProperties.class})
public class RunnerConfiguration {

    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock envoyClock() {
        return Clock.systemUTC();
    }

    @Bean
    public ConfigOverrideRepository configOverrideRepository(Jdbi jdbi) {
        return jdbi.onDemand(ConfigOverrideRepository.class);
    }

    @Bean
    public OwnerProfileService ownerProfileService(
            ConfigOverrideRepository configOverrideRepository,
            RunnerProperties properties,
            CacheSessionStore sessionStore,
            Clock clock) {
        return new OwnerProfileService(configOverrideRepository, properties, sessionStore, clock);
    }

    @Bean
    public PromptResourceLoader promptResourceLoader(OwnerProfileService ownerProfileService) {
        String rules = PromptResourceLoader.loadClasspathResource(PromptResourceLoader.RUNTIME_RULES_CLASSPATH);
        return new PromptResourceLoader(rules, ownerProfileService::resolveEffective);
    }

    @Bean
    public DialogToolCatalog dialogToolCatalog() {
        return DialogToolCatalog.loadDefault();
    }

    @Bean
    public PromptAssembler promptAssembler() {
        return new PromptAssembler();
    }

    @Bean
    public CacheSessionStore cacheSessionStore() {
        return new CacheSessionStore();
    }

    @Bean
    @ConditionalOnMissingBean(StyleProfileCuratorService.class)
    public StyleProfileCuratorService styleProfileCuratorService(
            ChatStyleProfileRepository styleProfileRepository,
            TgCadenceReadOnlyOperations readOnlyClient,
            LlmRouter llmRouter,
            PolicyCatalogProvider catalogProvider,
            CacheSessionStore sessionStore,
            StyleCuratorProperties styleCuratorProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new StyleProfileCuratorService(
                styleProfileRepository,
                readOnlyClient,
                llmRouter,
                catalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                styleCuratorProperties.getTimeout(),
                styleCuratorProperties.getMaxOutputTokens(),
                StyleProfileCuratorService.defaultContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt());
    }

    @Bean
    @ConditionalOnMissingBean(StickerEmojiPragmaticsService.class)
    public StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsProfileRepository,
            TgCadenceReadOnlyOperations readOnlyClient,
            TgCadenceControlClient controlClient,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider catalogProvider,
            CacheSessionStore sessionStore,
            StyleCuratorProperties styleCuratorProperties,
            MediaProperties mediaProperties,
            @Value("${envoy.scheduler.token-ttl-sec:900}") int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        DialogTurnRunner.DialogTokenMinter tokenMinter =
                (chatId, mode, ttlSec) -> controlClient.mintDialogToken(chatId, mode, ttlSec);
        return new StickerEmojiPragmaticsService(
                visualCacheRepository,
                pragmaticsProfileRepository,
                readOnlyClient,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                catalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                styleCuratorProperties.getTimeout(),
                styleCuratorProperties.getMaxOutputTokens(),
                styleCuratorProperties.getMaxVisionSummariesPerRun(),
                mediaProperties.getVisionSummary().getTimeout(),
                tokenTtlSec,
                StickerEmojiPragmaticsService.defaultContractPrompt(),
                StickerEmojiPragmaticsService.defaultVisionSystemPrompt());
    }

    @Bean
    @ConditionalOnMissingBean(StyleLibraryService.class)
    public StyleLibraryService styleLibraryService(
            StyleLibraryRepository styleLibraryRepository,
            PolicyCatalogProvider policyCatalogProvider,
            PolicyOverrideRepository policyOverrideRepository,
            ChatSettingsRepository chatSettingsRepository,
            StickerVisualCacheRepository visualCacheRepository,
            CacheSessionStore sessionStore,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock) {
        if (!(policyCatalogProvider instanceof CompositePolicyCatalogProvider composite)) {
            throw new IllegalStateException(
                    "StyleLibraryService requires CompositePolicyCatalogProvider, got: "
                            + policyCatalogProvider.getClass().getName());
        }
        return new StyleLibraryService(
                styleLibraryRepository,
                composite,
                policyOverrideRepository,
                chatSettingsRepository,
                visualCacheRepository,
                sessionStore,
                jdbi,
                jsonMapper,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(StyleProfileExtractorService.class)
    public StyleProfileExtractorService styleProfileExtractorService(
            TgCadenceReadOnlyOperations readOnlyClient,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            PolicyResolver policyResolver,
            ChatSettingsRepository chatSettingsRepository,
            StickerEmojiPragmaticsService pragmaticsService,
            StyleCuratorProperties styleCuratorProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new StyleProfileExtractorService(
                readOnlyClient,
                llmRouter,
                policyCatalogProvider,
                policyResolver,
                chatSettingsRepository,
                pragmaticsService,
                jsonMapper,
                clock,
                styleCuratorProperties.getTimeout(),
                styleCuratorProperties.getMaxOutputTokens(),
                StyleProfileExtractorService.defaultStyleContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt(),
                StyleProfileExtractorService.defaultPragmaticsContractPrompt());
    }

    @Bean
    @ConditionalOnMissingBean(StyleLibraryTransferService.class)
    public StyleLibraryTransferService styleLibraryTransferService(
            StyleLibraryService styleLibraryService,
            TgCadenceMediaClient mediaClient,
            TgCadenceMcpProperties cadenceProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new StyleLibraryTransferService(
                styleLibraryService,
                mediaClient,
                cadenceProperties,
                jsonMapper,
                clock);
    }

    @Bean
    public LastPromptSnapshotStore lastPromptSnapshotStore() {
        return new LastPromptSnapshotStore(LastPromptSnapshotStore.DEFAULT_MAX_ENTRIES);
    }

    @Bean
    public ChatActivityTracker chatActivityTracker(
            Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        return new ChatActivityTracker(
                ChatActivityTracker.DEFAULT_MAX_ENTRIES, clock, liveMonitorEventBus);
    }

    @Bean
    @ConditionalOnMissingBean(ContactMemoryProvider.class)
    @ConditionalOnProperty(prefix = "envoy.honcho", name = "enabled", havingValue = "false", matchIfMissing = true)
    public ContactMemoryProvider defaultContactMemoryProvider() {
        return ContactMemoryProvider.noop();
    }

    @Bean
    @ConditionalOnMissingBean(EscalationHandler.class)
    public EscalationHandler stealthEscalationHandler(
            HermesEventSink hermesEventSink,
            RunnerProperties runnerProperties,
            ContactSettingsService contactSettingsService,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            Clock clock) {
        // Resolve settler & wake service lazily at escalation time to avoid Spring constructor cycles.
        return new StealthEscalationHandler(
                hermesEventSink,
                runnerProperties,
                contactSettingsService,
                chatId -> {
                    burstSettlerProvider.getObject().cancelPendingBurst(chatId);
                    wakeServiceProvider.getObject().cancelAllPendingWakes(chatId);
                },
                clock,
                Thread::sleep);
    }

    @Bean
    @ConditionalOnMissingBean(ShadowDraftNotifier.class)
    public ShadowDraftNotifier hermesShadowDraftNotifier(
            HermesEventSink hermesEventSink,
            JsonMapper jsonMapper,
            Clock clock) {
        return new HermesShadowDraftNotifier(hermesEventSink, jsonMapper, clock);
    }

    @Bean
    @ConditionalOnMissingBean(TurnHandler.class)
    public TurnHandler dialogTurnRunner(
            PolicyResolver policyResolver,
            ToolpackShaper toolpackShaper,
            DialogToolCatalog toolCatalog,
            DialogMcpClientFactory dialogClientFactory,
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
            JailedDocumentStore jailedDocumentStore,
            WebSearchClient webSearchClient,
            TgCadenceControlClient controlClient,
            TgCadenceReadOnlyOperations readOnlyClient,
            TgCadenceMcpProperties mcpProperties,
            ObjectProvider<DirectiveOutcomeRecorder> directiveOutcomeRecorderProvider,
            InboundMediaPipeline inboundMediaPipeline,
            MediaArtifactRepository mediaArtifactRepository,
            FocusPacingEngine focusPacingEngine,
            TurnPacingClassifier turnPacingClassifier,
            ContactSettingsService contactSettingsService,
            EffectiveModeResolver effectiveModeResolver,
            EnvoyMetrics envoyMetrics,
            LastPromptSnapshotStore promptSnapshotStore,
            PolicyOverrideService policyOverrideService,
            ChatActivityTracker activityTracker,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            StyleProfileCuratorService styleCuratorService,
            StickerEmojiPragmaticsService pragmaticsService,
            StyleLibraryService styleLibraryService,
            @Value("${envoy.scheduler.token-refresh-margin:60s}") Duration tokenRefreshMargin,
            @Value("${envoy.scheduler.token-ttl-sec:900}") int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        DialogTurnRunner.DialogTokenMinter tokenMinter = controlClient::mintDialogToken;
        // Resolve DirectiveOutcomeRecorder and IncomingBurstSettler lazily to break Spring constructor cycles.
        DirectiveOutcomeRecorder lazyOutcomeRecorder = (directiveId, status, summary, evidenceMsgId, evidenceQuote) ->
                directiveOutcomeRecorderProvider
                        .getObject()
                        .recordOutcome(directiveId, status, summary, evidenceMsgId, evidenceQuote);
        LongPredicate pendingBurstChecker =
                chatId -> burstSettlerProvider.getObject().hasPendingBurst(chatId);
        return new DialogTurnRunner(
                new DialogRunnerPrompting(
                        policyResolver,
                        policyOverrideService,
                        toolpackShaper,
                        toolCatalog,
                        llmRouter,
                        promptAssembler,
                        promptResources,
                        sessionStore),
                new DialogRunnerCapabilities(
                        memoryProvider,
                        inboundMediaPipeline,
                        jailedDocumentStore,
                        webSearchClient,
                        styleCuratorService,
                        pragmaticsService,
                        styleLibraryService),
                new DialogRunnerTransport(
                        dialogClientFactory::open,
                        tokenMinter,
                        readOnlyClient,
                        mcpProperties.baseUrl(),
                        tokenRefreshMargin,
                        tokenTtlSec),
                new DialogRunnerState(
                        directiveRepository,
                        lazyOutcomeRecorder,
                        surfacedAbortRepository,
                        shadowDraftRepository,
                        turnTelemetryRepository,
                        mediaArtifactRepository,
                        contactSettingsService,
                        effectiveModeResolver,
                        escalationHandler,
                        shadowDraftNotifier),
                new DialogRunnerRuntime(
                        runnerProperties,
                        focusPacingEngine,
                        turnPacingClassifier,
                        pendingBurstChecker,
                        envoyMetrics,
                        promptSnapshotStore,
                        activityTracker,
                        jsonMapper,
                        clock));
    }

    @Bean
    public DialogActorCoordinator dialogActorCoordinator(TurnHandler turnHandler) {
        return new DialogActorCoordinator(turnHandler, DialogActorCoordinator.DEFAULT_SHUTDOWN_TIMEOUT);
    }
}
