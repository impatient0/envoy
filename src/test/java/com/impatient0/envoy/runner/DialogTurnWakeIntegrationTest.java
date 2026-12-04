package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.StyleSampleTurn;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DialogTurnWakeIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private DirectiveRepository directiveRepo;
    private TurnTelemetryRepository telemetryRepo;
    private FakeDialogClient fakeDialog;
    private List<String> openedTokens;
    private List<String> mintedModes;
    private AtomicInteger mintCalls;
    private Map<Long, Optional<StyleProfile>> stubbedStyles;
    private List<Long> styleFetchCalls;
    private ContactSettingsService contactSettingsService;
    private DialogTurnRunner runner;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("wake-runner-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        SurfacedAbortRepository abortRepo = stateConfig.surfacedAbortRepository(jdbi);
        ShadowDraftRepository draftRepo = stateConfig.shadowDraftRepository(jdbi);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        HttpClient httpClient = HttpClient.newHttpClient();
        LlmRouter llmRouter = new LlmRouter(
                llmProps,
                new OpenAiCompletionsLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(10)),
                new AnthropicMessagesLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(10)));

        PolicyResolver policyResolver = new PolicyResolver(catalog);
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        contactSettingsService = new ContactSettingsService(
                stateConfig.chatSettingsRepository(jdbi), policyResolver, JSON_MAPPER, fixedClock);
        contactSettingsService.updateSettings(4101L, List.of("friend"), null, true, "alice_ext", false);
        contactSettingsService.updateSettings(4102L, List.of("friend"), null, true, null, true);
        contactSettingsService.updateSettings(4201L, List.of("friend"), null, true, null, true);
        contactSettingsService.updateSettings(4301L, List.of("unknown_tag"), null, true, null, true);
        contactSettingsService.updateSettings(4302L, List.of(), null, true, null, true);
        contactSettingsService.updateSettings(4303L, List.of("random_tag"), null, true, null, true);
        contactSettingsService.updateSettings(4304L, List.of("friend"), null, true, null, true);

        fakeDialog = new FakeDialogClient();
        openedTokens = new ArrayList<>();
        mintedModes = new ArrayList<>();
        mintCalls = new AtomicInteger();
        stubbedStyles = new LinkedHashMap<>();
        styleFetchCalls = new ArrayList<>();

        TgCadenceReadOnlyOperations roOps = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<StyleProfile> getStyleProfile(long chatId) {
                styleFetchCalls.add(chatId);
                return stubbedStyles.getOrDefault(chatId, Optional.empty());
            }
        };

        DialogTurnRunner.DialogTokenMinter minter = (chatId, mode, ttlSec) -> {
            int n = mintCalls.incrementAndGet();
            mintedModes.add(mode);
            return new MintedDialogTokenResponse(
                    chatId,
                    mode,
                    NOW.plusSeconds(ttlSec).getEpochSecond(),
                    "http://tg-cadence:8765/mcp/dialog",
                    "fresh-token-" + chatId + "-" + mode + "-" + n);
        };

        runner = new DialogTurnRunner(
                policyResolver,
                new ToolpackShaper(catalog),
                new DialogToolCatalog(),
                (url, token) -> {
                    openedTokens.add(token);
                    return fakeDialog;
                },
                llmRouter,
                new PromptAssembler(),
                new PromptResourceLoader("Baked runtime rules.", "Name: Ivan"),
                new CacheSessionStore(),
                ContactMemoryProvider.noop(),
                (req, client) -> client.cancelOutboundJobs(req.reason()),
                (draft, policy, displayName) -> {},
                directiveRepo,
                abortRepo,
                draftRepo,
                telemetryRepo,
                new RunnerProperties(),
                JailedDocumentStore.disabled(),
                WebSearchClient.disabled(),
                minter,
                roOps,
                "http://tg-cadence:8765",
                Duration.ofSeconds(60),
                900,
                null,
                com.impatient0.envoy.media.InboundMediaPipeline.metadataOnly(
                        new com.impatient0.envoy.policy.MediaPolicyEvaluator(),
                        new com.impatient0.envoy.media.MediaProperties(),
                        fixedClock),
                stateConfig.mediaArtifactRepository(jdbi),
                new com.impatient0.envoy.scheduler.FocusPacingEngine(catalog),
                com.impatient0.envoy.scheduler.TurnPacingClassifier.deterministicOnly(
                        com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog)),
                contactSettingsService,
                JSON_MAPPER,
                fixedClock);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void delayedBurstMintsExpiringTokenFetchesStyleProfileAndCompletesTurn() throws Exception {
        long chatId = 4101L;
        stubbedStyles.put(
                chatId,
                Optional.of(new StyleProfile(
                        6,
                        List.of("warm", "lowercase"),
                        List.of("🙌"),
                        List.of(),
                        List.of(new StyleSampleTurn("morning", List.of("gm!"))))));
        fakeDialog.nextReadChat = new ReadChatResponse(
                chatId,
                "Alice",
                "alice",
                "offline",
                null,
                false,
                1,
                false,
                null,
                null,
                List.of(new MessageRecord(
                        chatId, 100L, chatId, false, "peer", "morning! still good for coffee?",
                        null, null, null, 1_764_320_000L, null, null, List.of(), 1_764_320_000L)),
                false,
                null,
                null);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"text\":[\"yep! 11am?\"]}")));

        // Token expires within 30s (< 60s margin), so runner must mint a fresh token via DialogTokenMinter.
        var trigger = new DialogTurnTrigger.DelayedBurstTrigger(
                1L,
                chatId,
                "http://tg-cadence:8765/mcp/dialog",
                "stale-cached-token",
                NOW.plusSeconds(30),
                List.of(new WebhookBurstMessage(
                        100L, "morning! still good for coffee?", null, null, null, "2026-11-28T09:50:00Z", false, null)),
                null);
        DialogTurnContext ctx = new DialogTurnContext(trigger, List.of(), () -> false);
        runner.handle(ctx);

        assertThat(mintCalls.get()).isEqualTo(1);
        assertThat(mintedModes).containsExactly("rw");
        assertThat(openedTokens).containsExactly("fresh-token-4101-rw-1");
        assertThat(styleFetchCalls).containsExactly(chatId);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("yep! 11am?"));
        assertThat(ctx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).hasSize(1);

        JsonNode llmReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(llmReq.get("tools").toString()).doesNotContain("\"recall_memory\"");
        assertThat(llmReq.get("messages").get(0).get("content").get(1).get("text").asString())
                .contains("warm; lowercase")
                .contains("gm!");
    }

    @Test
    void delayedBurstReusesFreshTokenAndSilentlyCancelsOnHumanActiveOrZeroUnread() throws Exception {
        long chatId = 4102L;
        Instant validExpiry = NOW.plusSeconds(300);

        // 1. human_active_in_chat_recently == true -> silently cancel, zero LLM calls, zero telemetry
        fakeDialog.nextReadChat = new ReadChatResponse(
                chatId, "Bob", "bob", "online", null, false, 2, true,
                null, null, List.of(), false, null, null);
        var humanActiveTrigger = new DialogTurnTrigger.DelayedBurstTrigger(
                2L, chatId, "http://tg-cadence:8765/mcp/dialog", "cached-valid-token", validExpiry,
                List.of(), null);
        DialogTurnContext ctx1 = new DialogTurnContext(humanActiveTrigger, List.of(), () -> false);
        runner.handle(ctx1);

        assertThat(mintCalls.get()).isZero();
        assertThat(openedTokens).containsExactly("cached-valid-token");
        assertThat(ctx1.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).isEmpty();

        // 2. unread_count == 0 (owner already replied from phone) -> silently cancel
        fakeDialog.nextReadChat = new ReadChatResponse(
                chatId, "Bob", "bob", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        DialogTurnContext ctx2 = new DialogTurnContext(humanActiveTrigger, List.of(), () -> false);
        runner.handle(ctx2);

        assertThat(ctx2.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).isEmpty();
    }

    @Test
    void proactiveWakeProceedsWithZeroUnreadIncludesWakeReasonInBlock4AndCancelsWhenAutonomyPaused() throws Exception {
        long chatId = 4201L;
        directiveRepo.insert(new Directive(
                "dir-outreach-1", null, chatId, "Ask Alice if she can join Saturday dinner.",
                "active", null, null, NOW, NOW, null));

        // 1. Envoy-owned autonomy_paused == true -> opens with "ro" and silently cancels
        contactSettingsService.pauseChat(chatId, "paused by owner");
        fakeDialog.nextReadChat = new ReadChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        var pausedTrigger = new DialogTurnTrigger.ProactiveWakeTrigger(
                10L, chatId, "mission_outreach", "{\"mission_id\":\"m1\"}",
                null, null, null);
        DialogTurnContext pausedCtx = new DialogTurnContext(pausedTrigger, List.of(), () -> false);
        runner.handle(pausedCtx);

        assertThat(pausedCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(mintedModes).containsExactly("ro");
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        // 2. Clear pause; unread_count == 0, autonomy_paused == false -> upgrades/mints "rw" and proceeds
        contactSettingsService.resumeChat(chatId);
        fakeDialog.nextReadChat = new ReadChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"text\":[\"hey! u free sat for dinner?\"]}")));

        DialogTurnContext activeCtx = new DialogTurnContext(pausedTrigger, List.of(), () -> false);
        runner.handle(activeCtx);

        assertThat(activeCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(mintedModes).containsExactly("ro", "rw");
        assertThat(styleFetchCalls).containsExactly(chatId);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("hey! u free sat for dinner?"));

        JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        String block2 = req.get("messages").get(0).get("content").get(1).get("text").asString();
        String block4 = req.get("messages").get(req.get("messages").size() - 1).get("content").get(0).get("text").asString();
        assertThat(block2).contains("cold-start fallback voice notes").contains("Ask Alice if she can join Saturday dinner.");
        assertThat(block4)
                .contains("turn_trigger: proactive_wake")
                .contains("wake_reason: mission_outreach")
                .contains("unread_count: 0");
    }

    @Test
    void scheduledWakeResolvesPolicyPreReadAndReconcilesHumanMessageUnpauseWithTokenModeUpgrade() throws Exception {
        // 1. DelayedBurstTrigger for unknown_tag (IGNORE) cancels BEFORE minting token or calling read_chat.
        long ignoredChat = 4301L;
        var ignoredTrigger = new DialogTurnTrigger.DelayedBurstTrigger(
                20L, ignoredChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx1 = new DialogTurnContext(ignoredTrigger, List.of(), () -> false);
        runner.handle(ctx1);

        assertThat(ctx1.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();
        assertThat(mintCalls.get()).isZero();

        // 2. Untagged chat cancels pre-read without contacting tg-cadence.
        long untaggedChat = 4302L;
        var legacyTrigger = new DialogTurnTrigger.DelayedBurstTrigger(
                21L, untaggedChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx2 = new DialogTurnContext(legacyTrigger, List.of(), () -> false);
        runner.handle(ctx2);

        assertThat(ctx2.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();

        // 3. ProactiveWakeTrigger for ignored chat cancels pre-read.
        long proactiveIgnoredChat = 4303L;
        var proactiveIgnored = new DialogTurnTrigger.ProactiveWakeTrigger(
                22L, proactiveIgnoredChat, "mission_outreach", "{\"mission_id\":\"m1\"}", null, null, null);
        DialogTurnContext ctx3 = new DialogTurnContext(proactiveIgnored, List.of(), () -> false);
        runner.handle(ctx3);

        assertThat(ctx3.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();

        // 4. ADR 0006 §1, §4: Paused chat opens "ro", reconciles lastHumanMessageAt > pausedAt, upgrades to "rw", and executes.
        long reconciledChat = 4304L;
        contactSettingsService.pauseChat(reconciledChat, "old_stall");
        fakeDialog.nextReadChat = new ReadChatResponse(
                reconciledChat, "Eve", "eve", "offline", null, false, 1, false,
                NOW.plusSeconds(10).getEpochSecond(), null, null,
                List.of(new MessageRecord(
                        reconciledChat, 10L, reconciledChat, false, "peer", "hey", null, null, null,
                        NOW.plusSeconds(12).getEpochSecond(), null, null, List.of(), NOW.plusSeconds(12).getEpochSecond())),
                false, null, null, false, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"text\":[\"back now!\"]}")));
        var reconciledTrigger = new DialogTurnTrigger.DelayedBurstTrigger(
                23L, reconciledChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx4 = new DialogTurnContext(reconciledTrigger, List.of(), () -> false);
        runner.handle(ctx4);

        assertThat(ctx4.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(contactSettingsService.getOrDefault(reconciledChat).autonomyPaused()).isFalse();
        assertThat(mintedModes).containsExactly("ro", "rw");
        assertThat(fakeDialog.readChatCalls).isEqualTo(1);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("back now!"));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder toolCallResponse(
            String toolName, String argsJson) {
        String escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {
                          "id": "resp-1",
                          "model": "test-model",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "tool_calls": [{
                                "id": "call_1",
                                "type": "function",
                                "function": { "name": "%s", "arguments": "%s" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 500, "completion_tokens": 20 }
                        }
                        """.formatted(toolName, escapedArgs));
    }

    private static final class FakeDialogClient implements DialogClient {
        ReadChatResponse nextReadChat;
        int readChatCalls;
        final List<List<String>> sentBubbles = new ArrayList<>();

        @Override
        public ReadChatResponse readChat() {
            readChatCalls++;
            return nextReadChat;
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            readChatCalls++;
            return nextReadChat;
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(0L, query, List.of());
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                String text, Boolean markRead, Double patience, Long replyToMsgId) {
            return sendMessage(List.of(text), markRead, patience, replyToMsgId);
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                List<String> bubbles, Boolean markRead, Double patience, Long replyToMsgId) {
            sentBubbles.add(List.copyOf(bubbles));
            return new OutboundJobQueuedResponse("job-1", "queued", bubbles.size());
        }

        @Override
        public OutboundJobQueuedResponse sendReaction(long msgId, String emoji, Boolean markRead, Double patience) {
            return new OutboundJobQueuedResponse("job-react", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            return new OutboundJobQueuedResponse("job-edit", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            return new OutboundJobQueuedResponse("job-del", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(long upToMsgId) {
            return new OutboundJobQueuedResponse("job-read", "queued", 1);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return new OutboundJobRecord(
                    jobId, 0L, "send_message", List.of(), null, null, true, null, null,
                    "sent", List.of(), null, 0L, 0L);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", 0L, 0, false);
        }

        @Override
        public void close() {}
    }
}
