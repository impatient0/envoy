package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.StringNode;

class DialogTurnRunnerStyleLibraryTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;

    @BeforeEach
    void resetWireMock() {
        wireMock.resetAll();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void coldWakeRoutesAcrossOffLibraryAndUnexpectedMissingSlugWithoutStyleRpcsOrBackgroundCuration()
            throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("style-library-runner.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        PolicyOverrideRepository overrideRepo = stateConfig.policyOverrideRepository(jdbi);
        ChatSettingsRepository chatSettingsRepo = stateConfig.chatSettingsRepository(jdbi);
        StickerVisualCacheRepository visualCacheRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        StyleLibraryRepository styleLibraryRepo = stateConfig.styleLibraryRepository(jdbi);

        PolicyLoader loader = new PolicyLoader();
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog baseline = PolicyFixtures.withDefaults(
                base,
                base.defaults().withStyleCurator(PolicyFixtures.styleCuratorBuilder()
                        .model("curator-model")
                        .build()));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        CompositePolicyCatalogProvider catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(baseline),
                overrideRepo,
                styleLibraryRepo,
                loader,
                JSON_MAPPER,
                clock);
        PolicyOverrideService overrideService = new PolicyOverrideService(
                catalogProvider, overrideRepo, loader, jdbi, JSON_MAPPER, clock);
        PolicyResolver policyResolver = new PolicyResolver(catalogProvider);
        ContactSettingsService contactSettingsService = StateWebhookFixtures.contactSettingsService(
                chatSettingsRepo, policyResolver, overrideService, jdbi, JSON_MAPPER, clock);
        CacheSessionStore sessionStore = new CacheSessionStore();
        StyleLibraryService styleLibraryService = new StyleLibraryService(
                styleLibraryRepo,
                catalogProvider,
                overrideRepo,
                chatSettingsRepo,
                visualCacheRepo,
                sessionStore,
                jdbi,
                JSON_MAPPER,
                clock);

        styleLibraryService.create(
                "client-voice",
                new StyleLibraryService.SaveRequest(
                        "Client Voice",
                        "Formal template",
                        new CuratedStyleProfile(
                                List.of("Crisp, polite client responses"),
                                List.of(new CuratedStyleExcerpt(
                                        "ex1",
                                        "reply",
                                        "status",
                                        List.of(
                                                McpFixtures.styleCandidateMessage(1L, "peer", 100L, "update on [Project]?", null, null, null, List.of()),
                                                McpFixtures.styleCandidateMessage(2L, "owner", 110L, "on track for Friday!", 1L, null, null, List.of())))),
                                List.of("🙂"),
                                List.of("👍")),
                        null,
                        new CuratedPragmaticsProfile(
                                List.of(new CuratedStickerEntry(
                                        "stk_disabled", "pack", "🙈", false, 2, "disabled", "dry", true)),
                                List.of(
                                        new CuratedEmojiEntry("🙂", 5, "Warm polite smile", false),
                                        new CuratedEmojiEntry("💀", 1, "Disabled", true)),
                                List.of(new CuratedReactionEntry("👍", 4, "Ack", false))),
                        null,
                        "manual"));

        long chatLibrary = 9101L;
        long chatOff = 9102L;
        long chatMissing = 9103L;
        contactSettingsService.updateSettings(chatLibrary, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(chatOff, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(chatMissing, List.of("friend"), null, true, null, true, "test");

        overrideService.patchScope(
                ScopeType.CHAT, Long.toString(chatLibrary),
                Map.of("style_profile", StringNode.valueOf("library:client-voice")), "admin");
        overrideService.patchScope(
                ScopeType.CHAT, Long.toString(chatOff),
                Map.of("style_profile", StringNode.valueOf("off")), "admin");

        // Create and then delete-raw behind the back of PolicyCatalog to exercise runtime missing-slug degradation.
        styleLibraryService.create(
                "vanished-voice",
                new StyleLibraryService.SaveRequest(
                        "Vanished Voice", "", new CuratedStyleProfile(List.of("temp"), List.of(), List.of(), List.of()),
                        null, null, null, null));
        overrideService.patchScope(
                ScopeType.CHAT, Long.toString(chatMissing),
                Map.of("style_profile", StringNode.valueOf("library:vanished-voice")), "admin");
        styleLibraryRepo.deleteBySlug("vanished-voice");

        AtomicInteger roStyleCalls = new AtomicInteger();
        TgCadenceReadOnlyOperations roOps = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(long id, Integer limit, Long before, Long around, Long after) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<StyleProfile> getStyleProfile(
                    long id,
                    Integer lookbackDays,
                    Integer maxCandidates,
                    Integer maxPromptGapSec,
                    Integer maxExchangeTurns) {
                roStyleCalls.incrementAndGet();
                return Optional.empty();
            }
        };

        StyleProfileCuratorService curatorMock = mock(StyleProfileCuratorService.class);
        StickerEmojiPragmaticsService pragmaticsMock = mock(StickerEmojiPragmaticsService.class);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "turn-ok",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "tc_1",
                                        "type": "function",
                                        "function": { "name": "noop", "arguments": "{\\"reason\\":\\"ack\\"}" }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }]
                                }
                                """)));

        Map<Long, FakeDialogClient> clients = Map.of(
                chatLibrary, new FakeDialogClient(chatLibrary),
                chatOff, new FakeDialogClient(chatOff),
                chatMissing, new FakeDialogClient(chatMissing));

        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        new ToolpackShaper(catalogProvider),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> {
                            long cid = Long.parseLong(token);
                            return clients.get(cid);
                        },
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Baked rules", null),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, displayName) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter((id, mode, ttl) -> new MintedDialogTokenResponse(
                        id, mode, NOW.plusSeconds(ttl).getEpochSecond(), "http://localhost/mcp/dialog", Long.toString(id)))
                .tgCadenceReadOnly(roOps)
                .defaultDialogMcpBaseUrl("http://localhost")
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine((PolicyCatalogProvider) catalogProvider))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(catalogProvider))
                .contactSettingsService(contactSettingsService)
                .policyOverrideService(overrideService)
                .styleCuratorService(curatorMock)
                .pragmaticsService(pragmaticsMock)
                .styleLibraryService(styleLibraryService)
                .build();

        for (long cid : List.of(chatLibrary, chatOff, chatMissing)) {
            clients.get(cid).nextMessages = List.of(new MessageRecord(
                    cid, 300L, cid, false, "peer", "hello", null, null, null, 1_764_330_000L, null, null, List.of(), 1_764_330_000L));
            IncomingBurstWebhookPayload burst = StateWebhookFixtures.incomingBurst(
                    "incoming_burst", cid, "Contact " + cid, "u" + cid, 1,
                    List.of(new WebhookBurstMessage(300L, "hello", null, null, null, "2026-12-13T12:00:00Z", false, null)),
                    null, false, null);
            runner.handle(RunnerFixtures.dialogTurnContext(cid, burst, List.of(burst), () -> false));
        }

        // Zero get_style_profile RPCs and zero background curation across all three modes!
        assertThat(roStyleCalls.get()).isZero();
        verify(curatorMock, never()).resolveCuratedForBlock2(anyLong());
        verify(curatorMock, never()).maybeTriggerBackgroundCurationOnColdWake(anyLong(), any(), any());
        verify(pragmaticsMock, never()).resolvePragmaticsForBlock2(anyLong());
        verify(pragmaticsMock, never()).maybeTriggerBackgroundCurationOnColdWake(anyLong(), any());

        // Inspect captured LLM requests (WireMock returns newest first: 9103, 9102, 9101).
        List<ServeEvent> events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(3);
        JsonNode reqLib = JSON_MAPPER.readTree(events.get(2).getRequest().getBodyAsString());
        JsonNode reqOff = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());
        JsonNode reqMissing = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());

        String block2Lib = reqLib.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2Lib)
                .contains("## Owner's Writing Style (Reference Template: Client Voice)")
                .contains("NEVER copy names, placeholders, or topics from these reference examples into the current chat")
                .contains("Crisp, polite client responses")
                .contains("Warm polite smile")
                .doesNotContain("Disabled")
                .doesNotContain("stk_disabled");
        // Disabled sticker -> send_sticker must not be offered even on friend toolpack.
        java.util.List<String> libToolNames = new java.util.ArrayList<>();
        for (JsonNode tool : reqLib.get("tools")) {
            libToolNames.add(tool.path("function").path("name").asString());
        }
        assertThat(libToolNames).doesNotContain("send_sticker");

        String block2Off = reqOff.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2Off)
                .contains("cold-start fallback voice notes:")
                .doesNotContain("Reference Template");

        String block2Missing = reqMissing.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2Missing)
                .contains("cold-start fallback voice notes:")
                .doesNotContain("Reference Template");
    }

    private static final class FakeDialogClient implements DialogClient {
        private final long chatId;
        List<MessageRecord> nextMessages = List.of();

        FakeDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            return McpFixtures.readChatResponse(
                    chatId, "Contact", "user", "offline", null, false, 1, false,
                    null, null, nextMessages, false, null, null);
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(chatId, query, List.of());
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                List<OutboundBubble> bubbles,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double typingCreditSec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-1", 1);
        }

        @Override
        public OutboundJobQueuedResponse sendReaction(
                long msgId,
                String emoji,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-2", 1);
        }

        @Override
        public OutboundJobQueuedResponse sendSticker(
                String stickerId,
                Long replyToMsgId,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-s", 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            return new OutboundJobQueuedResponse("queued", "job-3", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            return new OutboundJobQueuedResponse("queued", "job-4", 1);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-5", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            return new LeaveChatResponse("closed", chatId, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", chatId, 0, false);
        }

        @Override
        public void close() {}
    }
}
