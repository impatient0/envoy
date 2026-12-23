package com.impatient0.envoy.testsupport;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;

import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.state.DirectiveRepository;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import com.impatient0.envoy.webhook.HumanTakeoverWebhookPayload;
import com.impatient0.envoy.webhook.IncomingBurstDispatcher;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.impatient0.envoy.webhook.WebhookProperties;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.jdbi.v3.core.Jdbi;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only factories and builders for {@code com.impatient0.envoy.state} and
 * {@code com.impatient0.envoy.webhook} records and services, keeping test convenience out of
 * {@code src/main} constructors.
 */
public final class StateWebhookFixtures {

    private StateWebhookFixtures() {}

    public static ChatPragmaticsProfile chatPragmaticsProfile(
            long chatId,
            String stickersJson,
            String emojisJson,
            String status,
            int sourceSampleMsgs,
            Long sourceLatestMsgId,
            String curatedModel,
            Instant curatedAt,
            boolean pinned,
            Instant updatedAt) {
        return new ChatPragmaticsProfile(
                chatId,
                stickersJson,
                emojisJson,
                null,
                status,
                sourceSampleMsgs,
                sourceLatestMsgId,
                curatedModel,
                curatedAt,
                pinned,
                updatedAt);
    }

    public static CuratedPragmaticsProfile curatedPragmaticsProfile(
            List<CuratedStickerEntry> stickers, List<CuratedEmojiEntry> emojis) {
        return new CuratedPragmaticsProfile(stickers, emojis, List.of());
    }

    public static Directive directive(
            String directiveId,
            String missionId,
            long chatId,
            String displayName,
            String instruction,
            String definitionOfDone,
            String status,
            String outcomeSummary,
            Long evidenceMsgId,
            String evidenceQuote,
            boolean wrapUpOnly,
            Instant deadlineAt,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt) {
        return new Directive(
                directiveId,
                missionId,
                chatId,
                displayName,
                instruction,
                definitionOfDone,
                false,
                status,
                outcomeSummary,
                evidenceMsgId,
                evidenceQuote,
                wrapUpOnly,
                false,
                deadlineAt,
                createdAt,
                updatedAt,
                resolvedAt);
    }

    public static Directive directive(
            String directiveId,
            String missionId,
            long chatId,
            String instruction,
            String status,
            String outcomeSummary,
            Instant deadlineAt,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt) {
        return new Directive(
                directiveId,
                missionId,
                chatId,
                null,
                instruction,
                "infer from objective",
                false,
                status,
                outcomeSummary,
                null,
                null,
                false,
                false,
                deadlineAt,
                createdAt,
                updatedAt,
                resolvedAt);
    }

    public static Mission mission(
            String missionId,
            String objective,
            String contextNotes,
            String status,
            Instant deadlineAt,
            String reportSummary,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {
        return new Mission(
                missionId,
                objective,
                "infer from objective",
                "collect_all",
                null,
                "normal",
                false,
                contextNotes,
                status,
                deadlineAt,
                reportSummary,
                createdAt,
                updatedAt,
                completedAt);
    }

    public static ScheduledWake scheduledWake(
            Long id,
            long chatId,
            String reason,
            Instant wakeAt,
            String status,
            String urgency,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            String payloadJson,
            Instant createdAt,
            Instant updatedAt) {
        return new ScheduledWake(
                id,
                chatId,
                reason,
                wakeAt,
                wakeAt,
                status,
                urgency,
                cachedDialogToken,
                tokenExpiresAt,
                payloadJson,
                createdAt,
                updatedAt);
    }

    public static TurnTelemetry turnTelemetry(
            Long id,
            long chatId,
            String sessionKey,
            String policyProfile,
            String model,
            String cacheTtl,
            String terminalAction,
            int inputTokens,
            int outputTokens,
            int cacheCreationInputTokens,
            int cacheReadInputTokens,
            Double costRub,
            long latencyMs,
            Instant createdAt,
            Double costUsd,
            int reasoningTokens,
            int toolRounds,
            Double focusAfter,
            Double holdInChatSec,
            String pacingDwell,
            Double pacingPatience,
            Boolean pacingLlmClassified) {
        return new TurnTelemetry(
                id,
                chatId,
                sessionKey,
                policyProfile,
                model,
                cacheTtl,
                terminalAction,
                inputTokens,
                outputTokens,
                cacheCreationInputTokens,
                cacheReadInputTokens,
                costRub,
                latencyMs,
                createdAt,
                costUsd,
                reasoningTokens,
                toolRounds,
                focusAfter,
                holdInChatSec,
                pacingDwell,
                pacingPatience,
                pacingLlmClassified,
                null);
    }

    public static TurnTelemetry turnTelemetry(
            Long id,
            long chatId,
            String sessionKey,
            String policyProfile,
            String model,
            String cacheTtl,
            String terminalAction,
            int inputTokens,
            int outputTokens,
            int cacheCreationInputTokens,
            int cacheReadInputTokens,
            Double costRub,
            long latencyMs,
            Instant createdAt) {
        return new TurnTelemetry(
                id,
                chatId,
                sessionKey,
                policyProfile,
                model,
                cacheTtl,
                terminalAction,
                inputTokens,
                outputTokens,
                cacheCreationInputTokens,
                cacheReadInputTokens,
                costRub,
                latencyMs,
                createdAt,
                null,
                0,
                0,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    public static HumanTakeoverWebhookPayload humanTakeover(
            String event, long chatId, String triggerReason, long lastHumanActivityAt) {
        return new HumanTakeoverWebhookPayload(
                event, chatId, triggerReason, lastHumanActivityAt, null);
    }

    public static IncomingBurstWebhookPayload incomingBurst(
            String event,
            long chatId,
            String displayName,
            String username,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft,
            boolean daemonInChat,
            Long lastDaemonInChatAt) {
        return new IncomingBurstWebhookPayload(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                burstMessages,
                abortedDraft,
                daemonInChat,
                lastDaemonInChatAt,
                null);
    }

    public static IncomingBurstWebhookPayload incomingBurst(
            String event,
            long chatId,
            String displayName,
            String username,
            int unreadCount,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft) {
        return new IncomingBurstWebhookPayload(
                event,
                chatId,
                displayName,
                username,
                unreadCount,
                burstMessages,
                abortedDraft,
                false,
                null,
                null);
    }

    public static WebhookProperties webhookProperties(String secret, Duration replayWindow) {
        return new WebhookProperties(secret, replayWindow, null);
    }

    public static WebhookProperties.BurstSettleConfig burstSettleConfig(
            Duration baseMin, Duration baseMax, Duration typingExtend, Duration maxWait) {
        return new WebhookProperties.BurstSettleConfig(
                baseMin,
                baseMax,
                typingExtend,
                maxWait,
                WebhookProperties.BurstSettleConfig.DEFAULT_MEDIA_GRACE);
    }

    public static ComposingHoldRegistry composingHoldRegistry(
            Duration defaultTtl, Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        return new ComposingHoldRegistry(
                defaultTtl, clock, liveMonitorEventBus, ComposingHoldRegistry.defaultExpiryScheduler());
    }

    public static ComposingHoldRegistry composingHoldRegistry(Clock clock) {
        return composingHoldRegistry(
                ComposingHoldRegistry.DEFAULT_TTL, clock, new LiveMonitorEventBus());
    }

    public static TakeoverBlackoutRegistry takeoverBlackoutRegistry(Clock clock) {
        return new TakeoverBlackoutRegistry(clock, new LiveMonitorEventBus());
    }

    public static ConnectorActivityCache connectorActivityCache(Clock clock) {
        return new ConnectorActivityCache(ConnectorActivityCache.DEFAULT_MAX_ENTRIES, clock);
    }

    public static HermesWebhookClient hermesWebhookClient(
            HermesWebhookProperties properties,
            HttpClient httpClient,
            JsonMapper jsonMapper,
            Clock clock) {
        return new HermesWebhookClient(properties, httpClient, jsonMapper, clock, Thread::sleep);
    }

    public static ContactSettingsService contactSettingsService(
            Jdbi jdbi, PolicyCatalog baselineCatalog, JsonMapper jsonMapper, Clock clock) {
        return contactSettingsService(jdbi, baselineCatalog, jsonMapper, clock, ignored -> {});
    }

    public static ContactSettingsService contactSettingsService(
            Jdbi jdbi,
            PolicyCatalog baselineCatalog,
            JsonMapper jsonMapper,
            Clock clock,
            LongConsumer tagsChangedListener) {
        PolicyLoader loader = new PolicyLoader();
        PolicyOverrideRepository overrideRepo = jdbi.onDemand(PolicyOverrideRepository.class);
        StyleLibraryRepository styleLibraryRepo = jdbi.onDemand(StyleLibraryRepository.class);
        CompositePolicyCatalogProvider catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(baselineCatalog),
                overrideRepo,
                styleLibraryRepo,
                loader,
                jsonMapper,
                clock);
        PolicyOverrideService overrideService = new PolicyOverrideService(
                catalogProvider, overrideRepo, loader, jdbi, jsonMapper, clock);
        return new ContactSettingsService(
                jdbi.onDemand(ChatSettingsRepository.class),
                new PolicyResolver(catalogProvider),
                overrideService,
                jdbi,
                jsonMapper,
                clock,
                tagsChangedListener);
    }

    public static ContactSettingsService contactSettingsService(
            ChatSettingsRepository repository,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock) {
        return new ContactSettingsService(
                repository, policyResolver, policyOverrideService, jdbi, jsonMapper, clock, ignored -> {});
    }

    public static ContactSettingsService permissiveContactSettingsService() {
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        ResolvedPolicy friendPolicy = PolicyResolver.forStaticCatalog(catalog)
                .resolve(1L, List.of("friend"));
        ResolvedPolicy autonomousDefault = PolicyFixtures.resolvedPolicyBuilder(friendPolicy)
                .mode(PolicyMode.AUTONOMOUS)
                .build();
        ContactSettingsService mockService = mock(ContactSettingsService.class);
        when(mockService.getOrDefault(anyLong())).thenAnswer(inv -> {
            long chatId = inv.getArgument(0);
            return ContactSettings.defaultFor(chatId);
        });
        when(mockService.resolvePolicy(anyLong())).thenAnswer(inv -> {
            long chatId = inv.getArgument(0);
            return PolicyFixtures.resolvedPolicyBuilder(autonomousDefault).chatId(chatId).build();
        });
        return mockService;
    }

    public static IncomingBurstSettlerBuilder incomingBurstSettlerBuilder(
            IncomingBurstDispatcher burstDispatcher,
            Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
            Clock clock) {
        return new IncomingBurstSettlerBuilder(burstDispatcher, configSupplier, clock);
    }

    public static final class IncomingBurstSettlerBuilder {
        private final IncomingBurstDispatcher burstDispatcher;
        private final Supplier<WebhookProperties.BurstSettleConfig> configSupplier;
        private final Clock clock;
        private DoubleSupplier randomDouble = () -> ThreadLocalRandom.current().nextDouble();
        private IncomingBurstSettler.SettleScheduler settleScheduler;
        private ContactSettingsService contactSettingsService;
        private EffectiveModeResolver effectiveModeResolver;
        private LongConsumer peerMessagePreemptor = ignored -> {};
        private ConnectorActivityCache connectorActivityCache;
        private LiveMonitorEventBus liveMonitorEventBus;
        private ComposingHoldRegistry composingHoldRegistry;

        private IncomingBurstSettlerBuilder(
                IncomingBurstDispatcher burstDispatcher,
                Supplier<WebhookProperties.BurstSettleConfig> configSupplier,
                Clock clock) {
            this.burstDispatcher = Objects.requireNonNull(burstDispatcher, "burstDispatcher must not be null");
            this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier must not be null");
            this.clock = Objects.requireNonNull(clock, "clock must not be null");
        }

        public IncomingBurstSettlerBuilder randomDouble(DoubleSupplier randomDouble) {
            this.randomDouble = randomDouble;
            return this;
        }

        public IncomingBurstSettlerBuilder settleScheduler(IncomingBurstSettler.SettleScheduler settleScheduler) {
            this.settleScheduler = settleScheduler;
            return this;
        }

        public IncomingBurstSettlerBuilder contactSettingsService(ContactSettingsService contactSettingsService) {
            this.contactSettingsService = contactSettingsService;
            return this;
        }

        public IncomingBurstSettlerBuilder effectiveModeResolver(EffectiveModeResolver effectiveModeResolver) {
            this.effectiveModeResolver = effectiveModeResolver;
            return this;
        }

        public IncomingBurstSettlerBuilder peerMessagePreemptor(LongConsumer peerMessagePreemptor) {
            this.peerMessagePreemptor = peerMessagePreemptor;
            return this;
        }

        public IncomingBurstSettlerBuilder connectorActivityCache(ConnectorActivityCache connectorActivityCache) {
            this.connectorActivityCache = connectorActivityCache;
            return this;
        }

        public IncomingBurstSettlerBuilder liveMonitorEventBus(LiveMonitorEventBus liveMonitorEventBus) {
            this.liveMonitorEventBus = liveMonitorEventBus;
            return this;
        }

        public IncomingBurstSettlerBuilder composingHoldRegistry(ComposingHoldRegistry composingHoldRegistry) {
            this.composingHoldRegistry = composingHoldRegistry;
            return this;
        }

        public IncomingBurstSettler build() {
            LiveMonitorEventBus bus = liveMonitorEventBus != null
                    ? liveMonitorEventBus
                    : new LiveMonitorEventBus();
            ComposingHoldRegistry holdRegistry = composingHoldRegistry != null
                    ? composingHoldRegistry
                    : StateWebhookFixtures.composingHoldRegistry(ComposingHoldRegistry.DEFAULT_TTL, clock, bus);
            return new IncomingBurstSettler(
                    burstDispatcher,
                    configSupplier,
                    clock,
                    randomDouble,
                    settleScheduler != null ? settleScheduler : IncomingBurstSettler.defaultSettleScheduler(),
                    contactSettingsService != null
                            ? contactSettingsService
                            : permissiveContactSettingsService(),
                    effectiveModeResolver != null
                            ? effectiveModeResolver
                            : new EffectiveModeResolver(
                                    mock(DirectiveRepository.class), clock, Duration.ofMinutes(30)),
                    peerMessagePreemptor,
                    connectorActivityCache != null
                            ? connectorActivityCache
                            : StateWebhookFixtures.connectorActivityCache(clock),
                    bus,
                    holdRegistry);
        }
    }
}
