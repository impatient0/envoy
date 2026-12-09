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
import com.impatient0.envoy.observability.EnvoyMetrics;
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
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import java.time.Duration;
import java.util.function.LongPredicate;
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
    public PromptResourceLoader promptResourceLoader(RunnerProperties properties) {
        return PromptResourceLoader.loadFromConfig(properties.getOwnerProfilePath());
    }

    @Bean
    public DialogToolCatalog dialogToolCatalog() {
        return new DialogToolCatalog();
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
            ObjectProvider<ChatStyleProfileRepository> styleProfileRepositoryProvider,
            ObjectProvider<TgCadenceReadOnlyOperations> readOnlyClientProvider,
            ObjectProvider<LlmRouter> llmRouterProvider,
            ObjectProvider<PolicyCatalogProvider> catalogProviderProvider,
            CacheSessionStore sessionStore,
            StyleCuratorProperties styleCuratorProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        ChatStyleProfileRepository repo = styleProfileRepositoryProvider.getIfAvailable();
        PolicyCatalogProvider catalogProvider = catalogProviderProvider.getIfAvailable();
        if (repo == null || catalogProvider == null) {
            return null;
        }
        return new StyleProfileCuratorService(
                repo,
                readOnlyClientProvider.getIfAvailable(),
                llmRouterProvider.getIfAvailable(),
                catalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                styleCuratorProperties.getTimeout(),
                styleCuratorProperties.getMaxOutputTokens());
    }

    @Bean
    @ConditionalOnMissingBean(StickerEmojiPragmaticsService.class)
    public StickerEmojiPragmaticsService stickerEmojiPragmaticsService(
            ObjectProvider<StickerVisualCacheRepository> visualCacheRepositoryProvider,
            ObjectProvider<ChatPragmaticsProfileRepository> pragmaticsProfileRepositoryProvider,
            ObjectProvider<TgCadenceReadOnlyOperations> readOnlyClientProvider,
            ObjectProvider<TgCadenceControlClient> controlClientProvider,
            ObjectProvider<TgCadenceMediaClient> mediaClientProvider,
            ObjectProvider<VideoMediaProcessor> videoMediaProcessorProvider,
            ObjectProvider<LlmRouter> llmRouterProvider,
            ObjectProvider<PolicyCatalogProvider> catalogProviderProvider,
            CacheSessionStore sessionStore,
            StyleCuratorProperties styleCuratorProperties,
            ObjectProvider<MediaProperties> mediaPropertiesProvider,
            @Value("${envoy.scheduler.token-ttl-sec:900}") int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        StickerVisualCacheRepository visualRepo = visualCacheRepositoryProvider.getIfAvailable();
        ChatPragmaticsProfileRepository pragmaticsRepo = pragmaticsProfileRepositoryProvider.getIfAvailable();
        PolicyCatalogProvider catalogProvider = catalogProviderProvider.getIfAvailable();
        if (visualRepo == null || pragmaticsRepo == null || catalogProvider == null) {
            return null;
        }
        TgCadenceControlClient controlClient = controlClientProvider.getIfAvailable();
        DialogTurnRunner.DialogTokenMinter tokenMinter = controlClient == null
                ? null
                : (chatId, mode, ttlSec) -> controlClient.mintDialogToken(chatId, mode, ttlSec);
        MediaProperties mediaProperties = mediaPropertiesProvider.getIfAvailable();
        Duration visionTimeout = mediaProperties != null
                ? mediaProperties.getVisionSummary().getTimeout()
                : styleCuratorProperties.getTimeout();
        return new StickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                readOnlyClientProvider.getIfAvailable(),
                tokenMinter,
                mediaClientProvider.getIfAvailable(),
                videoMediaProcessorProvider.getIfAvailable(),
                llmRouterProvider.getIfAvailable(),
                catalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                styleCuratorProperties.getTimeout(),
                styleCuratorProperties.getMaxOutputTokens(),
                styleCuratorProperties.getMaxVisionSummariesPerRun(),
                visionTimeout,
                tokenTtlSec);
    }

    @Bean
    public LastPromptSnapshotStore lastPromptSnapshotStore() {
        return new LastPromptSnapshotStore();
    }

    @Bean
    public ChatActivityTracker chatActivityTracker(
            Clock clock, ObjectProvider<LiveMonitorEventBus> liveMonitorEventBusProvider) {
        return new ChatActivityTracker(clock, liveMonitorEventBusProvider.getIfAvailable());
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
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            ObjectProvider<ContactSettingsService> contactSettingsServiceProvider,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            ObjectProvider<ScheduledWakeService> wakeServiceProvider,
            Clock clock) {
        // Resolve settler & wake service lazily at escalation time to avoid Spring constructor cycles.
        return new StealthEscalationHandler(
                hermesWebhookClient,
                runnerProperties,
                contactSettingsServiceProvider.getIfAvailable(),
                chatId -> {
                    IncomingBurstSettler settler = burstSettlerProvider.getIfAvailable();
                    if (settler != null) {
                        settler.cancelPendingBurst(chatId);
                    }
                    ScheduledWakeService wakeService = wakeServiceProvider.getIfAvailable();
                    if (wakeService != null) {
                        wakeService.cancelAllPendingWakes(chatId);
                    }
                },
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(ShadowDraftNotifier.class)
    public ShadowDraftNotifier hermesShadowDraftNotifier(
            HermesWebhookClient hermesWebhookClient,
            JsonMapper jsonMapper,
            Clock clock) {
        return new HermesShadowDraftNotifier(hermesWebhookClient, jsonMapper, clock);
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
            ObjectProvider<JailedDocumentStore> jailedDocumentStoreProvider,
            ObjectProvider<WebSearchClient> webSearchClientProvider,
            ObjectProvider<TgCadenceControlClient> controlClientProvider,
            ObjectProvider<TgCadenceReadOnlyOperations> readOnlyClientProvider,
            ObjectProvider<TgCadenceMcpProperties> mcpPropertiesProvider,
            ObjectProvider<DirectiveOutcomeRecorder> directiveOutcomeRecorderProvider,
            ObjectProvider<InboundMediaPipeline> inboundMediaPipelineProvider,
            ObjectProvider<MediaArtifactRepository> mediaArtifactRepositoryProvider,
            ObjectProvider<FocusPacingEngine> focusPacingEngineProvider,
            ObjectProvider<TurnPacingClassifier> turnPacingClassifierProvider,
            ObjectProvider<ContactSettingsService> contactSettingsServiceProvider,
            ObjectProvider<EnvoyMetrics> envoyMetricsProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<PolicyOverrideService> policyOverrideServiceProvider,
            ObjectProvider<ChatActivityTracker> activityTrackerProvider,
            ObjectProvider<IncomingBurstSettler> burstSettlerProvider,
            ObjectProvider<StyleProfileCuratorService> styleCuratorServiceProvider,
            ObjectProvider<StickerEmojiPragmaticsService> pragmaticsServiceProvider,
            @Value("${envoy.scheduler.token-refresh-margin:60s}") Duration tokenRefreshMargin,
            @Value("${envoy.scheduler.token-ttl-sec:900}") int tokenTtlSec,
            JsonMapper jsonMapper,
            Clock clock) {
        TgCadenceControlClient controlClient = controlClientProvider.getIfAvailable();
        DialogTurnRunner.DialogTokenMinter tokenMinter = controlClient == null
                ? null
                : (chatId, mode, ttlSec) -> controlClient.mintDialogToken(chatId, mode, ttlSec);
        String defaultBaseUrl = mcpPropertiesProvider.getIfAvailable() != null
                ? mcpPropertiesProvider.getIfAvailable().baseUrl()
                : "http://127.0.0.1:8765";
        DirectiveOutcomeRecorder lazyOutcomeRecorder = (directiveId, status, summary, evidenceMsgId, evidenceQuote) -> {
            DirectiveOutcomeRecorder delegate = directiveOutcomeRecorderProvider.getIfAvailable();
            if (delegate != null) {
                return delegate.recordOutcome(directiveId, status, summary, evidenceMsgId, evidenceQuote);
            }
            java.time.Instant now = clock.instant();
            directiveRepository.resolveWithEvidence(
                    directiveId, status, summary, evidenceMsgId, evidenceQuote, now, now);
            String missionId = directiveRepository.findById(directiveId).map(com.impatient0.envoy.state.Directive::missionId).orElse(null);
            return new DirectiveOutcomeRecorder.Result(directiveId, missionId, status, null, false);
        };
        InboundMediaPipeline mediaPipeline = inboundMediaPipelineProvider.getIfAvailable(
                () -> InboundMediaPipeline.metadataOnly(new MediaPolicyEvaluator(), new MediaProperties(), clock));
        // Resolve IncomingBurstSettler lazily during pre-commit freshness checks to avoid Spring constructor cycles.
        LongPredicate pendingBurstChecker = chatId -> {
            IncomingBurstSettler settler = burstSettlerProvider.getIfAvailable();
            return settler != null && settler.hasPendingBurst(chatId);
        };
        return new DialogTurnRunner(
                policyResolver,
                toolpackShaper,
                toolCatalog,
                dialogClientFactory::open,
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
                jailedDocumentStoreProvider.getIfAvailable(JailedDocumentStore::disabled),
                webSearchClientProvider.getIfAvailable(WebSearchClient::disabled),
                tokenMinter,
                readOnlyClientProvider.getIfAvailable(),
                defaultBaseUrl,
                tokenRefreshMargin,
                tokenTtlSec,
                lazyOutcomeRecorder,
                mediaPipeline,
                mediaArtifactRepositoryProvider.getIfAvailable(),
                focusPacingEngineProvider.getIfAvailable(),
                turnPacingClassifierProvider.getIfAvailable(),
                contactSettingsServiceProvider.getIfAvailable(),
                envoyMetricsProvider.getIfAvailable(EnvoyMetrics::noop),
                promptSnapshotStoreProvider.getIfAvailable(),
                policyOverrideServiceProvider.getIfAvailable(),
                activityTrackerProvider.getIfAvailable(),
                pendingBurstChecker,
                styleCuratorServiceProvider.getIfAvailable(),
                pragmaticsServiceProvider.getIfAvailable(),
                jsonMapper,
                clock);
    }

    @Bean
    public DialogActorCoordinator dialogActorCoordinator(TurnHandler turnHandler) {
        return new DialogActorCoordinator(turnHandler);
    }
}
