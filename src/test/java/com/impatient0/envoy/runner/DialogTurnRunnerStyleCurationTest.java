package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class DialogTurnRunnerStyleCurationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-08T14:00:00Z");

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
    void coldWakeUsesMechanicalFallbackWithoutBlockingThenUpgradesAndEvictsSessionAsync() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("style-wake-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        ChatStyleProfileRepository styleRepo = stateConfig.chatStyleProfileRepository(jdbi);

        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = PolicyFixtures.withDefaults(
                base,
                base.defaults().withStyleCurator(PolicyFixtures.styleCuratorBuilder()
                        .model("curator-model")
                        .build()));

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        CountDownLatch releaseCuratorLlm = new CountDownLatch(1);
        LlmRouter llmRouter = LlmFixtures.interceptingRouter(
                llmProps,
                Duration.ofSeconds(20),
                (request, delegate) -> {
                    if ("curator-model".equals(request.model())) {
                        assertThat(releaseCuratorLlm.await(15, TimeUnit.SECONDS)).isTrue();
                    }
                    return delegate.complete(request);
                });

        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        ContactSettingsService contactSettingsService = StateWebhookFixtures.contactSettingsService(
                jdbi, catalog, JSON_MAPPER, clock);
        long chatId = 8101L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true);

        StyleProfile rawStyle = new StyleProfile(
                35,
                202L,
                List.of("😂"),
                List.of("👍"),
                new StyleMetrics(2.0, 14, 0.9, 0.0, 0.05, 0.0, 0.15),
                List.of(new StyleCandidateSnippet(
                        "s1",
                        "quote_reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(201L, "peer", 1_764_320_000L, "still down for ramen?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(202L, "owner", 1_764_320_010L, "yessir!!", 201L, null, null, List.of(new MessageReaction("👍", 1, false)))))));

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
                    long id, Integer lookbackDays, Integer maxCandidates, Integer maxPromptGapSec) {
                roStyleCalls.incrementAndGet();
                return Optional.of(rawStyle);
            }
        };

        CacheSessionStore sessionStore = new CacheSessionStore();
        PolicyCatalogProvider catalogProvider = PolicyCatalogProvider.staticCatalog(catalog);
        AtomicReference<CompletableFuture<StyleProfileCuratorService.CurationResult>> curationFutureRef =
                new AtomicReference<>();
        AtomicBoolean sessionPresentWhenCurationTriggered = new AtomicBoolean(false);
        StyleProfileCuratorService curatorService = new StyleProfileCuratorService(
                styleRepo,
                roOps,
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock,
                StyleProfileCuratorService.DEFAULT_REQUEST_TIMEOUT,
                StyleProfileCuratorService.DEFAULT_MAX_OUTPUT_TOKENS,
                StyleProfileCuratorService.defaultContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt()) {
            @Override
            public Optional<CompletableFuture<CurationResult>> maybeTriggerBackgroundCurationOnColdWake(
                    long id, ResolvedPolicy policy, StyleProfile initialProfileOrNull) {
                sessionPresentWhenCurationTriggered.set(sessionStore.peek(id).isPresent());
                Optional<CompletableFuture<CurationResult>> triggered =
                        super.maybeTriggerBackgroundCurationOnColdWake(id, policy, initialProfileOrNull);
                triggered.ifPresent(curationFutureRef::set);
                return triggered;
            }
        };

        FakeDialogClient dialogClient = new FakeDialogClient(chatId);
        RunnerProperties runnerProps = new RunnerProperties();
        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> dialogClient,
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
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((id, mode, ttl) -> new MintedDialogTokenResponse(
                        id, mode, NOW.plusSeconds(ttl).getEpochSecond(), "http://localhost/mcp/dialog", "tok"))
                .tgCadenceReadOnly(roOps)
                .defaultDialogMcpBaseUrl("http://localhost")
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine(catalog))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(catalogProvider))
                .contactSettingsService(contactSettingsService)
                .styleCuratorService(curatorService)
                .build();

        // Dialog LLM stub returns noop; curator LLM stub returns curated JSON (gated on releaseCuratorLlm).
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing("still down for ramen?"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-async",
                                  "model": "curator-model",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"Uses enthusiastic slang like yessir!! with quote-replies\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[201,202],\\"slot\\":\\"quote_reply\\",\\"why\\":\\"authentic voice\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing("Baked rules"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "turn-1",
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

        // Turn 1 cold wake: renders mechanical fallback immediately without waiting for gated curation.
        dialogClient.nextMessages = List.of(new MessageRecord(
                chatId, 300L, chatId, false, "peer", "yo", null, null, null, 1_764_330_000L, null, null, List.of(), 1_764_330_000L));
        IncomingBurstWebhookPayload burst1 = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Alice", "alice", 1,
                List.of(new WebhookBurstMessage(300L, "yo", null, null, null, "2026-12-08T14:00:00Z", false, null)),
                null, false, null);
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst1, List.of(burst1), () -> false));

        // Background curation must have been triggered strictly after sessionStore.put(session),
        // and Turn 1 completed without blocking while curator LLM remained gated.
        assertThat(sessionPresentWhenCurationTriggered.get()).isTrue();
        assertThat(sessionStore.peek(chatId)).isPresent();
        CompletableFuture<StyleProfileCuratorService.CurationResult> curationFuture = curationFutureRef.get();
        assertThat(curationFuture).isNotNull();

        // Release gated curator LLM and deterministically await completion (saveReady + sessionStore.evict).
        releaseCuratorLlm.countDown();
        StyleProfileCuratorService.CurationResult curationResult = curationFuture.get(15, TimeUnit.SECONDS);
        assertThat(curationResult.outcome()).isEqualTo(StyleProfileCuratorService.CurationOutcome.READY);
        assertThat(curationResult.sessionEvicted()).isTrue();
        assertThat(styleRepo.findByChatId(chatId)).isPresent()
                .get()
                .extracting(com.impatient0.envoy.state.ChatStyleProfile::status)
                .isEqualTo("ready");
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(roStyleCalls.get()).isEqualTo(1);

        // Turn 2 wakes with curated Block 2 directly from SQLite without another /mcp/ro get_style_profile RPC!
        dialogClient.nextMessages = List.of(new MessageRecord(
                chatId, 301L, chatId, false, "peer", "hello?", null, null, null, 1_764_330_030L, null, null, List.of(), 1_764_330_030L));
        IncomingBurstWebhookPayload burst2 = StateWebhookFixtures.incomingBurst(
                "incoming_burst", chatId, "Alice", "alice", 1,
                List.of(new WebhookBurstMessage(301L, "hello?", null, null, null, "2026-12-08T14:00:30Z", false, null)),
                null, false, null);
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst2, List.of(burst2), () -> false));

        assertThat(roStyleCalls.get()).isEqualTo(1);
        List<JsonNode> dialogRequests = wireMock.getAllServeEvents().stream()
                .map(ServeEvent::getRequest)
                .map(req -> JSON_MAPPER.readTree(req.getBodyAsString()))
                .filter(body -> body.toString().contains("Baked rules"))
                .toList();
        assertThat(dialogRequests).hasSize(2);
        // WireMock returns newest-first: index 1 is Turn 1 (mechanical fallback), index 0 is Turn 2 (curated).
        String turn1Block2 = dialogRequests.get(1).get("messages").get(0).get("content").get(1).get("text").asString();
        String turn2Block2 = dialogRequests.get(0).get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(turn1Block2).doesNotContain("Voice & pragmatic notes:");
        assertThat(turn2Block2)
                .contains("Voice & pragmatic notes:")
                .contains("Uses enthusiastic slang like yessir!! with quote-replies")
                .contains("send_message(bubbles=[{\"text\":\"yessir!!\",\"reply_to_msg_id\":201}]) [reactions: 👍 (peer)]");
    }

    private static final class FakeDialogClient implements DialogClient {
        private final long chatId;
        List<MessageRecord> nextMessages = List.of();

        FakeDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat() {
            return readChat(null, null, null, null);
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            return McpFixtures.readChatResponse(
                    chatId, "Alice", "alice", "offline", null, false, 1, false,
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
