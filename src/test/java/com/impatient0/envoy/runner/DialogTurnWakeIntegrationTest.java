package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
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
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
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
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, fixedClock);
        contactSettingsService.updateSettings(4101L, List.of("friend"), null, true, "alice_ext", false, "test");
        contactSettingsService.updateSettings(4102L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(4201L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(4301L, List.of("unknown_tag"), null, true, null, true, "test");
        contactSettingsService.updateSettings(4302L, List.of(), null, true, null, true, "test");
        contactSettingsService.updateSettings(4303L, List.of("random_tag"), null, true, null, true, "test");
        contactSettingsService.updateSettings(4304L, List.of("friend"), null, true, null, true, "test");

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
            public Optional<StyleProfile> getStyleProfile(
                    long chatId,
                    Integer lookbackDays,
                    Integer maxCandidates,
                    Integer maxPromptGapSec,
                    Integer maxExchangeTurns) {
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

        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setOutboundSendWaitPollInterval(Duration.ofMillis(10));
        runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> {
                            openedTokens.add(token);
                            return fakeDialog;
                        },
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Baked runtime rules.", "Name: Ivan"),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        abortRepo,
                        draftRepo,
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        fixedClock)
                .tokenMinter(minter)
                .tgCadenceReadOnly(roOps)
                .defaultDialogMcpBaseUrl("http://tg-cadence:8765")
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(com.impatient0.envoy.testsupport.SchedulerFixtures.focusPacingEngine(catalog))
                .turnPacingClassifier(com.impatient0.envoy.scheduler.TurnPacingClassifier.deterministicOnly(
                        com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog)))
                .contactSettingsService(contactSettingsService)
                .build();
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
                        51L,
                        List.of("🙌"),
                        List.of(),
                        new StyleMetrics(1.5, 10, 0.9, 0.0, 0.1, 0.0, 0.0),
                        List.of(new StyleCandidateSnippet(
                                "s1",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(50L, "peer", 1_764_310_000L, "morning", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(51L, "owner", 1_764_310_010L, "gm!", null, null, null, List.of())))))));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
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
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"yep! 11am?\"}]}")));

        // Token expires within 30s (< 60s margin), so runner must mint a fresh token via DialogTokenMinter.
        var trigger = RunnerFixtures.delayedBurstTrigger(
                1L,
                chatId,
                "http://tg-cadence:8765/mcp/dialog",
                "stale-cached-token",
                NOW.plusSeconds(30),
                List.of(new WebhookBurstMessage(
                        100L, "morning! still good for coffee?", null, null, null, "2026-11-28T09:50:00Z", false, null)),
                null);
        DialogTurnContext ctx = RunnerFixtures.dialogTurnContext(trigger, List.of(), () -> false);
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
                .contains("## Owner's Writing Style in This Chat (Imitate This Voice)")
                .contains("Observed baseline (6 authentic owner turns):")
                .contains("gm!");
    }

    @Test
    void delayedBurstReusesFreshTokenAndSilentlyCancelsOnHumanActiveOrZeroUnread() throws Exception {
        long chatId = 4102L;
        Instant validExpiry = NOW.plusSeconds(300);

        // 1. human_active_in_chat_recently == true -> silently cancel, zero LLM calls, zero telemetry
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Bob", "bob", "online", null, false, 2, true,
                null, null, List.of(), false, null, null);
        var humanActiveTrigger = RunnerFixtures.delayedBurstTrigger(
                2L, chatId, "http://tg-cadence:8765/mcp/dialog", "cached-valid-token", validExpiry,
                List.of(), null);
        DialogTurnContext ctx1 = RunnerFixtures.dialogTurnContext(humanActiveTrigger, List.of(), () -> false);
        runner.handle(ctx1);

        assertThat(mintCalls.get()).isZero();
        assertThat(openedTokens).containsExactly("cached-valid-token");
        assertThat(ctx1.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).isEmpty();

        // 2. unread_count == 0 (owner already replied from phone) -> silently cancel
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Bob", "bob", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        DialogTurnContext ctx2 = RunnerFixtures.dialogTurnContext(humanActiveTrigger, List.of(), () -> false);
        runner.handle(ctx2);

        assertThat(ctx2.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).isEmpty();
    }

    @Test
    void proactiveWakeProceedsWithZeroUnreadIncludesWakeReasonInBlock4AndCancelsWhenAutonomyPaused() throws Exception {
        long chatId = 4201L;
        directiveRepo.insert(StateWebhookFixtures.directive(
                "dir-outreach-1", null, chatId, "Ask Alice if she can join Saturday dinner.",
                "active", null, null, NOW, NOW, null));

        // 1. Envoy-owned autonomy_paused == true -> opens with "ro" and silently cancels
        contactSettingsService.pauseChat(chatId, "paused by owner");
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        var pausedTrigger = RunnerFixtures.proactiveWakeTrigger(
                10L, chatId, "mission_outreach", "{\"mission_id\":\"m1\"}",
                null, null, null);
        DialogTurnContext pausedCtx = RunnerFixtures.dialogTurnContext(pausedTrigger, List.of(), () -> false);
        runner.handle(pausedCtx);

        assertThat(pausedCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(mintedModes).containsExactly("ro");
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        // 2. Clear pause; unread_count == 0, autonomy_paused == false -> upgrades/mints "rw" and proceeds
        contactSettingsService.resumeChat(chatId);
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"hey! u free sat for dinner?\"}]}")));

        DialogTurnContext activeCtx = RunnerFixtures.dialogTurnContext(pausedTrigger, List.of(), () -> false);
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
        var ignoredTrigger = RunnerFixtures.delayedBurstTrigger(
                20L, ignoredChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx1 = RunnerFixtures.dialogTurnContext(ignoredTrigger, List.of(), () -> false);
        runner.handle(ctx1);

        assertThat(ctx1.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();
        assertThat(mintCalls.get()).isZero();

        // 2. Untagged chat cancels pre-read without contacting tg-cadence.
        long untaggedChat = 4302L;
        var legacyTrigger = RunnerFixtures.delayedBurstTrigger(
                21L, untaggedChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx2 = RunnerFixtures.dialogTurnContext(legacyTrigger, List.of(), () -> false);
        runner.handle(ctx2);

        assertThat(ctx2.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();

        // 3. ProactiveWakeTrigger for ignored chat cancels pre-read.
        long proactiveIgnoredChat = 4303L;
        var proactiveIgnored = RunnerFixtures.proactiveWakeTrigger(
                22L, proactiveIgnoredChat, "mission_outreach", "{\"mission_id\":\"m1\"}", null, null, null);
        DialogTurnContext ctx3 = RunnerFixtures.dialogTurnContext(proactiveIgnored, List.of(), () -> false);
        runner.handle(ctx3);

        assertThat(ctx3.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(fakeDialog.readChatCalls).isZero();

        // 4. ADR 0006 §1, §4: Paused chat opens "ro", reconciles lastHumanMessageAt > pausedAt, upgrades to "rw", and executes.
        long reconciledChat = 4304L;
        contactSettingsService.pauseChat(reconciledChat, "old_stall");
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                reconciledChat, "Eve", "eve", "offline", null, false, 1, false,
                NOW.plusSeconds(10).getEpochSecond(), null, null,
                List.of(new MessageRecord(
                        reconciledChat, 10L, reconciledChat, false, "peer", "hey", null, null, null,
                        NOW.plusSeconds(12).getEpochSecond(), null, null, List.of(), NOW.plusSeconds(12).getEpochSecond())),
                false, null, null, false, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"back now!\"}]}")));
        var reconciledTrigger = RunnerFixtures.delayedBurstTrigger(
                23L, reconciledChat, "http://tg-cadence:8765/mcp/dialog", null, null, List.of(), null);
        DialogTurnContext ctx4 = RunnerFixtures.dialogTurnContext(reconciledTrigger, List.of(), () -> false);
        runner.handle(ctx4);

        assertThat(ctx4.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(contactSettingsService.getOrDefault(reconciledChat).autonomyPaused()).isFalse();
        assertThat(mintedModes).containsExactly("ro", "rw");
        assertThat(fakeDialog.readChatCalls).isEqualTo(1);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("back now!"));
    }

    @Test
    void delayedBurstWithZeroUnreadWaitsForActiveOutboundSendAndProceedsWhenNoNewerHumanReply() throws Exception {
        long chatId = 4401L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false, "test");
        long burstTs = NOW.minusSeconds(20).getEpochSecond();
        OutboundJobRecord activeJob = new OutboundJobRecord(
                "job-out-1", chatId, "send_message", List.of(OutboundBubble.plain("one sec")), null, null, true, null,
                "in_progress", List.of(), null, NOW.minusSeconds(15).getEpochSecond(), NOW.minusSeconds(15).getEpochSecond());

        fakeDialog.readChatQueue.add(McpFixtures.readChatResponse(
                chatId, "Carol", "carol", "online", null, false, 0, false,
                NOW.minusSeconds(120).getEpochSecond(), activeJob, null,
                List.of(
                        msg(chatId, 90L, true, "human", "earlier reply", NOW.minusSeconds(120).getEpochSecond()),
                        msg(chatId, 100L, false, "peer", "hey u there?", burstTs)),
                false, null, null, false, null));
        fakeDialog.readChatQueue.add(McpFixtures.readChatResponse(
                chatId, "Carol", "carol", "offline", null, false, 0, false,
                NOW.minusSeconds(120).getEpochSecond(), null, null,
                List.of(
                        msg(chatId, 90L, true, "human", "earlier reply", NOW.minusSeconds(120).getEpochSecond()),
                        msg(chatId, 100L, false, "peer", "hey u there?", burstTs),
                        msg(chatId, 101L, true, "daemon", "one sec", NOW.minusSeconds(5).getEpochSecond())),
                false, null, null, false, null));
        fakeDialog.jobStatusQueue.add(new OutboundJobRecord(
                "job-out-1", chatId, "send_message", List.of(OutboundBubble.plain("one sec")), null, null, true, null,
                "in_progress", List.of(), null, NOW.minusSeconds(15).getEpochSecond(), NOW.minusSeconds(10).getEpochSecond()));
        fakeDialog.jobStatusQueue.add(new OutboundJobRecord(
                "job-out-1", chatId, "send_message", List.of(OutboundBubble.plain("one sec")), null, null, true, null,
                "sent", List.of(101L), null, NOW.minusSeconds(15).getEpochSecond(), NOW.minusSeconds(5).getEpochSecond()));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"back now, what's up?\"}]}")));

        var trigger = RunnerFixtures.delayedBurstTrigger(
                30L,
                chatId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(new WebhookBurstMessage(
                        100L, "hey u there?", null, null, null, NOW.minusSeconds(20).toString(), false, null)),
                null);
        DialogTurnContext ctx = RunnerFixtures.dialogTurnContext(trigger, List.of(), () -> false);
        runner.handle(ctx);

        assertThat(fakeDialog.readChatCalls).isEqualTo(2);
        assertThat(fakeDialog.polledJobIds).containsExactly("job-out-1", "job-out-1");
        assertThat(ctx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("back now, what's up?"));
        assertThat(telemetryRepo.findRecentByChatId(chatId, 5)).hasSize(1);
    }

    @Test
    void delayedBurstWithZeroUnreadProceedsOnLiveViewportAckAndRespectsBurstTimestampBoundary() throws Exception {
        // 1. daemon_in_chat == true with no newer human reply -> proceeds
        long inChatId = 4402L;
        contactSettingsService.updateSettings(inChatId, List.of("friend"), null, false, null, false, "test");
        long burstTs1 = NOW.minusSeconds(10).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                inChatId, "Dave", "dave", "online", null, false, 0, false,
                NOW.minusSeconds(60).getEpochSecond(), null, null,
                List.of(
                        msg(inChatId, 190L, true, "human", "earlier", NOW.minusSeconds(60).getEpochSecond()),
                        msg(inChatId, 200L, false, "peer", "quick question", burstTs1)),
                false, null, null, true, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"sure, shoot\"}]}")));

        var inChatTrigger = RunnerFixtures.delayedBurstTrigger(
                31L,
                inChatId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(new WebhookBurstMessage(
                        200L, "quick question", null, null, null, NOW.minusSeconds(10).toString(), false, null)),
                null);
        DialogTurnContext ctxInChat = RunnerFixtures.dialogTurnContext(inChatTrigger, List.of(), () -> false);
        runner.handle(ctxInChat);

        assertThat(ctxInChat.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("sure, shoot"));

        // 2. daemon_in_chat == false, last_daemon_in_chat_at == newest burst timestamp -> proceeds
        long recentViewportId = 4403L;
        contactSettingsService.updateSettings(recentViewportId, List.of("friend"), null, false, null, false, "test");
        long olderBurstTs = NOW.minusSeconds(15).getEpochSecond();
        long newestBurstTs = NOW.minusSeconds(10).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                recentViewportId, "Erin", "erin", "offline", null, false, 0, false,
                null, null, null,
                List.of(
                        msg(recentViewportId, 300L, false, "peer", "part 1", olderBurstTs),
                        msg(recentViewportId, 301L, false, "peer", "part 2", newestBurstTs)),
                false, null, null, false, newestBurstTs);

        var recentViewportTrigger = RunnerFixtures.delayedBurstTrigger(
                32L,
                recentViewportId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(
                        new WebhookBurstMessage(
                                300L, "part 1", null, null, null, NOW.minusSeconds(15).toString(), false, null),
                        new WebhookBurstMessage(
                                301L, "part 2", null, null, null, NOW.minusSeconds(10).toString(), false, null)),
                null);
        DialogTurnContext ctxRecentViewport = RunnerFixtures.dialogTurnContext(recentViewportTrigger, List.of(), () -> false);
        runner.handle(ctxRecentViewport);

        assertThat(ctxRecentViewport.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(fakeDialog.sentBubbles).hasSize(2);

        // 3. daemon_in_chat == false, last_daemon_in_chat_at < newest burst timestamp -> phone read it, cancels
        long staleViewportId = 4404L;
        contactSettingsService.updateSettings(staleViewportId, List.of("friend"), null, false, null, false, "test");
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                staleViewportId, "Frank", "frank", "offline", null, false, 0, false,
                null, null, null,
                List.of(msg(staleViewportId, 302L, false, "peer", "you saw this?", newestBurstTs)),
                false, null, null, false, newestBurstTs - 1);

        var staleViewportTrigger = RunnerFixtures.delayedBurstTrigger(
                33L,
                staleViewportId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(new WebhookBurstMessage(
                        302L, "you saw this?", null, null, null, NOW.minusSeconds(10).toString(), false, null)),
                null);
        DialogTurnContext ctxStaleViewport = RunnerFixtures.dialogTurnContext(staleViewportTrigger, List.of(), () -> false);
        runner.handle(ctxStaleViewport);

        assertThat(ctxStaleViewport.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).hasSize(2);
        assertThat(telemetryRepo.findRecentByChatId(staleViewportId, 5)).isEmpty();
    }

    @Test
    void delayedBurstWithZeroUnreadCancelsWhenNewerHumanReplyPostdatesBurst() throws Exception {
        // 1. daemon_in_chat == true, but outgoing origin=="human" message postdates the burst -> cancels
        long viewportChatId = 4405L;
        contactSettingsService.updateSettings(viewportChatId, List.of("friend"), null, false, null, false, "test");
        long burstTs = NOW.minusSeconds(20).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                viewportChatId, "Gina", "gina", "online", null, false, 0, false,
                NOW.minusSeconds(5).getEpochSecond(), null, null,
                List.of(
                        msg(viewportChatId, 400L, false, "peer", "still on for 5?", burstTs),
                        msg(viewportChatId, 401L, true, "human", "yep see u at 5", NOW.minusSeconds(5).getEpochSecond())),
                false, null, null, true, null);

        var viewportTrigger = RunnerFixtures.delayedBurstTrigger(
                34L,
                viewportChatId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(new WebhookBurstMessage(
                        400L, "still on for 5?", null, null, null, NOW.minusSeconds(20).toString(), false, null)),
                null);
        DialogTurnContext ctxViewport = RunnerFixtures.dialogTurnContext(viewportTrigger, List.of(), () -> false);
        runner.handle(ctxViewport);

        assertThat(ctxViewport.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(viewportChatId, 5)).isEmpty();

        // 2. outboundWait.waited() == true, but refreshed read has outgoing origin=="human" newer than burst -> cancels
        long outboundChatId = 4406L;
        contactSettingsService.updateSettings(outboundChatId, List.of("friend"), null, false, null, false, "test");
        OutboundJobRecord activeJob = new OutboundJobRecord(
                "job-out-2", outboundChatId, "send_message", List.of(OutboundBubble.plain("checking")), null, null, true, null,
                "in_progress", List.of(), null, NOW.minusSeconds(18).getEpochSecond(), NOW.minusSeconds(18).getEpochSecond());

        fakeDialog.readChatQueue.add(McpFixtures.readChatResponse(
                outboundChatId, "Hank", "hank", "offline", null, false, 0, false,
                null, activeJob, null,
                List.of(msg(outboundChatId, 410L, false, "peer", "nvm figured it out?", burstTs)),
                false, null, null, false, null));
        fakeDialog.readChatQueue.add(McpFixtures.readChatResponse(
                outboundChatId, "Hank", "hank", "offline", null, false, 0, false,
                NOW.minusSeconds(2).getEpochSecond(), null, null,
                List.of(
                        msg(outboundChatId, 410L, false, "peer", "nvm figured it out?", burstTs),
                        msg(outboundChatId, 411L, true, "daemon", "checking", NOW.minusSeconds(15).getEpochSecond()),
                        msg(outboundChatId, 412L, true, "human", "handled manually", NOW.minusSeconds(2).getEpochSecond())),
                false, null, null, false, null));
        fakeDialog.jobStatusQueue.add(new OutboundJobRecord(
                "job-out-2", outboundChatId, "send_message", List.of(OutboundBubble.plain("checking")), null, null, true, null,
                "sent", List.of(411L), null, NOW.minusSeconds(18).getEpochSecond(), NOW.minusSeconds(15).getEpochSecond()));

        var outboundTrigger = RunnerFixtures.delayedBurstTrigger(
                35L,
                outboundChatId,
                "http://tg-cadence:8765/mcp/dialog",
                "cached-valid-token",
                NOW.plusSeconds(300),
                List.of(new WebhookBurstMessage(
                        410L, "nvm figured it out?", null, null, null, NOW.minusSeconds(20).toString(), false, null)),
                null);
        DialogTurnContext ctxOutbound = RunnerFixtures.dialogTurnContext(outboundTrigger, List.of(), () -> false);
        runner.handle(ctxOutbound);

        assertThat(fakeDialog.readChatCalls).isEqualTo(3);
        assertThat(fakeDialog.polledJobIds).containsExactly("job-out-2");
        assertThat(ctxOutbound.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        assertThat(wireMock.getAllServeEvents()).isEmpty();
        assertThat(telemetryRepo.findRecentByChatId(outboundChatId, 5)).isEmpty();
    }

    @Test
    void block4TimeSinceLastMessageEmitsForIdleAndTrailingSyntheticTurnsAndOmitsForRecentOrIncomingBursts()
            throws Exception {
        // 1. Cold proactive wake into idle chat ending on trailing v4 synthetic ASSISTANT + TOOL_RESULT (>= 300s)
        long idleSyntheticChat = 4501L;
        contactSettingsService.updateSettings(idleSyntheticChat, List.of("friend"), null, false, null, false, "test");
        long oldPeerTs = NOW.minusSeconds(1200).getEpochSecond();
        long oldOwnerTs = NOW.minusSeconds(900).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                idleSyntheticChat, "Ivy", "ivy", "offline", null, false, 0, false,
                null, null, List.of(
                        msg(idleSyntheticChat, 1L, false, "peer", "let me know later", oldPeerTs),
                        msg(idleSyntheticChat, 2L, true, "human", "sounds good, will check", oldOwnerTs)),
                false, null, null);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"already replied\"}")));

        var proactiveTrigger = RunnerFixtures.proactiveWakeTrigger(
                40L, idleSyntheticChat, "mission_followup", "{\"mission_id\":\"m1\"}", null, null, null);
        DialogTurnContext idleCtx = RunnerFixtures.dialogTurnContext(proactiveTrigger, List.of(), () -> false);
        runner.handle(idleCtx);
        assertThat(idleCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);

        JsonNode req0 = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getLast().getRequest().getBodyAsString());
        JsonNode req0Msgs = req0.get("messages");
        // Block 3 ends on synthetic v4 TOOL_RESULT turn, and Block 4 surfaces time_since_last_message: 15m
        assertThat(req0Msgs.get(req0Msgs.size() - 2).get("role").asString()).isEqualTo("tool");
        String block4Idle = req0Msgs.get(req0Msgs.size() - 1).get("content").get(0).get("text").asString();
        assertThat(block4Idle).contains("time_since_last_message: 15m");

        // 2. Warm proactive wake into same idle chat with empty read_chat delta -> still surfaces 15m
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                idleSyntheticChat, "Ivy", "ivy", "offline", null, false, 0, false,
                null, null, List.of(), false, null, null);
        DialogTurnContext warmIdleCtx = RunnerFixtures.dialogTurnContext(
                RunnerFixtures.proactiveWakeTrigger(
                        41L, idleSyntheticChat, "mission_followup", "{\"mission_id\":\"m1\"}", null, null, null),
                List.of(),
                () -> false);
        runner.handle(warmIdleCtx);
        assertThat(warmIdleCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);

        JsonNode reqWarm = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode reqWarmMsgs = reqWarm.get("messages");
        String block4Warm = reqWarmMsgs.get(reqWarmMsgs.size() - 1).get("content").get(0).get("text").asString();
        assertThat(block4Warm).contains("time_since_last_message: 15m");

        // 3. Idle proactive wake when last message is < 300s ago -> time_since_last_message omitted
        long recentChat = 4502L;
        contactSettingsService.updateSettings(recentChat, List.of("friend"), null, false, null, false, "test");
        long recentTs = NOW.minusSeconds(120).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                recentChat, "Jay", "jay", "offline", null, false, 0, false,
                null, null, List.of(msg(recentChat, 10L, false, "peer", "ping", recentTs)),
                false, null, null);
        DialogTurnContext recentCtx = RunnerFixtures.dialogTurnContext(
                RunnerFixtures.proactiveWakeTrigger(
                        42L, recentChat, "mission_followup", "{\"mission_id\":\"m1\"}", null, null, null),
                List.of(),
                () -> false);
        runner.handle(recentCtx);
        assertThat(recentCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);

        JsonNode reqRecent = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode reqRecentMsgs = reqRecent.get("messages");
        String block4Recent = reqRecentMsgs.get(reqRecentMsgs.size() - 1).get("content").get(0).get("text").asString();
        assertThat(block4Recent).doesNotContain("time_since_last_message:");

        // 4. Normal incoming peer burst (even delayed >= 300s) -> time_since_last_message omitted
        long burstChat = 4503L;
        contactSettingsService.updateSettings(burstChat, List.of("friend"), null, false, null, false, "test");
        long delayedBurstTs = NOW.minusSeconds(600).getEpochSecond();
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                burstChat, "Kim", "kim", "offline", null, false, 1, false,
                null, null, List.of(msg(burstChat, 20L, false, "peer", "are you around?", delayedBurstTs)),
                false, null, null);
        DialogTurnContext burstCtx = RunnerFixtures.dialogTurnContext(
                RunnerFixtures.delayedBurstTrigger(
                        43L,
                        burstChat,
                        "http://tg-cadence:8765/mcp/dialog",
                        "cached-valid-token",
                        NOW.plusSeconds(300),
                        List.of(new WebhookBurstMessage(
                                20L, "are you around?", null, null, null,
                                NOW.minusSeconds(600).toString(), false, null)),
                        null),
                List.of(),
                () -> false);
        runner.handle(burstCtx);
        assertThat(burstCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);

        JsonNode reqBurst = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode reqBurstMsgs = reqBurst.get("messages");
        String block4Burst = reqBurstMsgs.get(reqBurstMsgs.size() - 1).get("content").get(0).get("text").asString();
        assertThat(block4Burst).doesNotContain("time_since_last_message:");

        // 5. Direct unit checks on resolveBlock4TimeSinceLastMessageSec edge cases
        CacheSession.SessionFingerprint fp = new CacheSession.SessionFingerprint(
                "friend", "autonomous", "test", "full", "5m", "curator", List.of(), List.of());
        CacheSession syntheticTailSession = RunnerFixtures.cacheSession(
                99L, "s-syn", "s-syn", fp, null, "b1", "b2", 1L, 2L, NOW.minusSeconds(400).getEpochSecond(),
                Map.of(),
                List.of(
                        LlmMessage.userText("hi"),
                        new LlmMessage(LlmMessage.Role.ASSISTANT,
                                List.of(new LlmContentPart.ToolUsePart("c1", "send_message", Map.of(), null, true)),
                                false, null, List.of()),
                        new LlmMessage(LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart("c1", "send_message", "{\"status\":\"queued\"}", false)),
                                false, null, List.of())),
                NOW.minusSeconds(400));
        assertThat(DialogTurnRunner.resolveBlock4TimeSinceLastMessageSec(
                syntheticTailSession.lastTimestampSec(),
                syntheticTailSession.appendOnlyHistory(),
                NOW,
                List.of(),
                List.of())).isEqualTo(400L);
        assertThat(DialogTurnRunner.resolveBlock4TimeSinceLastMessageSec(
                syntheticTailSession.lastTimestampSec(),
                syntheticTailSession.appendOnlyHistory(),
                NOW.minusSeconds(200),
                List.of(),
                List.of())).isNull();

        CacheSession userTailSession = RunnerFixtures.cacheSession(
                99L, "s-usr", "s-usr", fp, null, "b1", "b2", 1L, 1L, NOW.minusSeconds(400).getEpochSecond(),
                Map.of(), List.of(LlmMessage.userText("hi")), NOW.minusSeconds(400));
        assertThat(DialogTurnRunner.resolveBlock4TimeSinceLastMessageSec(
                userTailSession.lastTimestampSec(),
                userTailSession.appendOnlyHistory(),
                NOW,
                List.of(new WebhookBurstMessage(1L, "hi", null, null, null, null, false, null)),
                List.of(msg(99L, 1L, false, "peer", "hi", NOW.minusSeconds(400).getEpochSecond())))).isNull();
    }

    private static MessageRecord msg(
            long chatId, long msgId, boolean outgoing, String origin, String text, long timestampSec) {
        return new MessageRecord(
                chatId,
                msgId,
                outgoing ? 1L : chatId,
                outgoing,
                origin,
                text,
                null,
                null,
                null,
                timestampSec,
                null,
                null,
                List.of(),
                timestampSec);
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
        final Deque<ReadChatResponse> readChatQueue = new ArrayDeque<>();
        final Deque<OutboundJobRecord> jobStatusQueue = new ArrayDeque<>();
        final List<String> polledJobIds = new ArrayList<>();
        int readChatCalls;
        final List<List<String>> sentBubbles = new ArrayList<>();

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            readChatCalls++;
            return readChatQueue.isEmpty() ? nextReadChat : readChatQueue.removeFirst();
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(0L, query, List.of());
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
            sentBubbles.add(bubbles.stream().map(OutboundBubble::text).toList());
            return new OutboundJobQueuedResponse("job-1", "queued", bubbles.size());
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
            return new OutboundJobQueuedResponse("job-react", "queued", 1);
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
            return new OutboundJobQueuedResponse("job-sticker", "queued", 1);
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
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("job-read", "queued", 1);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            polledJobIds.add(jobId);
            if (!jobStatusQueue.isEmpty()) {
                return jobStatusQueue.removeFirst();
            }
            return new OutboundJobRecord(
                    jobId, 0L, "send_message", List.of(), null, null, true, null,
                    "sent", List.of(), null, 0L, 0L);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            return new LeaveChatResponse("closed", 0L, false);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", 0L, 0, false);
        }

        @Override
        public void close() {}
    }
}
