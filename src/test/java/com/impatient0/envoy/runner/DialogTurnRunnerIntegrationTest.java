package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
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
import com.impatient0.envoy.mcp.SearchMatch;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.TavilyWebSearchClient;
import com.impatient0.envoy.media.ToolsProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.MediaFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

class DialogTurnRunnerIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private DirectiveRepository directiveRepo;
    private SurfacedAbortRepository surfacedAbortRepo;
    private ShadowDraftRepository shadowDraftRepo;
    private TurnTelemetryRepository telemetryRepo;
    private MutableClock clock;
    private CacheSessionStore sessionStore;
    private LastPromptSnapshotStore promptSnapshotStore;
    private FakeDialogClient fakeDialog;
    private List<ShadowDraft> notifiedDrafts;
    private ContactSettingsService contactSettingsService;
    private java.util.Map<Long, StyleProfile> stubbedStyles;
    private DialogTurnRunner.DialogTokenMinter tokenMinter;
    private TgCadenceReadOnlyOperations stubbedRoOps;
    private List<String> mintedModes;
    private AtomicBoolean pendingBurstPreempted;
    private DialogTurnRunner runner;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("runner-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        surfacedAbortRepo = stateConfig.surfacedAbortRepository(jdbi);
        shadowDraftRepo = stateConfig.shadowDraftRepository(jdbi);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        ToolpackShaper shaper = ToolpackShaper.forStaticCatalog(catalog);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);

        HttpClient httpClient = HttpClient.newHttpClient();
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
        sessionStore = new CacheSessionStore();
        promptSnapshotStore = RunnerFixtures.lastPromptSnapshotStore();
        fakeDialog = new FakeDialogClient();
        notifiedDrafts = new ArrayList<>();
        stubbedStyles = new java.util.LinkedHashMap<>();
        mintedModes = new ArrayList<>();
        pendingBurstPreempted = new AtomicBoolean(false);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        seedDefaultContacts();

        tokenMinter = (cid, mode, ttlSec) -> {
            mintedModes.add(cid + ":" + mode);
            return new MintedDialogTokenResponse(
                    cid, mode, clock.instant().plusSeconds(ttlSec).getEpochSecond(),
                    "http://127.0.0.1:8765/mcp/dialog", "tok-" + cid + "-" + mode);
        };
        stubbedRoOps = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<StyleProfile> getStyleProfile(
                    long chatId,
                    Integer lookbackDays,
                    Integer maxCandidates,
                    Integer maxPromptGapSec,
                    Integer maxExchangeTurns) {
                return Optional.ofNullable(stubbedStyles.get(chatId));
            }
        };

        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        PromptResourceLoader resources = PromptResourceLoader.forStatic(
                "Baked runtime rules.", "Name: Ivan\nNever commit to loans.");

        EscalationHandler escalationHandler = (req, client) -> {
            if (req.policy().mode() == PolicyMode.AUTONOMOUS) {
                contactSettingsService.pauseChat(req.chatId(), req.reason());
                client.cancelOutboundJobs(req.reason());
            }
        };

        runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        shaper,
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        resources,
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        escalationHandler,
                        (draft, policy, displayName) -> notifiedDrafts.add(draft),
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();
    }

    private void seedDefaultContacts() {
        contactSettingsService.updateSettings(5001L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(6001L, List.of("friend", "1h_cache", "shadow"), null, true, null, true, "test");
        contactSettingsService.updateSettings(7001L, List.of("client"), null, true, null, true, "test");
        contactSettingsService.updateSettings(8001L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9001L, List.of(), null, true, null, true, "test");
        contactSettingsService.updateSettings(9101L, List.of("client"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9102L, List.of("client"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9201L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9202L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9203L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9204L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9205L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9301L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9302L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9303L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9501L, List.of("client"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9502L, List.of("friend", "shadow"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9601L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9602L, List.of("friend"), null, true, null, true, "test");
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void freezesStyleProfileAppendsHistoryReconcilesAfterMsgIdDeduplicatesAbortAndLogsTelemetry() throws Exception {
        long chatId = 5001L;
        directiveRepo.insert(StateWebhookFixtures.directive(
                "dir-1", null, chatId, "Ask if they can make it at 7pm.", "active", null, null,
                clock.instant(), clock.instant(), null));

        StyleProfile styleV1 = new StyleProfile(
                12,
                52L,
                List.of("😅"),
                List.of("👍"),
                new StyleMetrics(2.0, 8, 1.0, 0.0, 0.1, 0.0, 0.2),
                List.of(new StyleCandidateSnippet(
                        "s1",
                        "reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(50L, "peer", 1_764_310_000L, "u free?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(51L, "owner", 1_764_310_010L, "yeah", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(52L, "owner", 1_764_310_012L, "wbu", null, null, null, List.of())))));
        StyleProfile styleV2ShouldBeIgnored = new StyleProfile(
                20,
                99L,
                List.of(),
                List.of(),
                new StyleMetrics(1.0, 16, 0.0, 1.0, 0.0, 0.0, 0.0),
                List.of(new StyleCandidateSnippet(
                        "s2",
                        "owner_initiated",
                        List.of(McpFixtures.styleCandidateMessage(99L, "owner", 1_764_315_000L, "FORMAL UPPERCASE", null, null, null, List.of())))));
        stubbedStyles.put(chatId, styleV1);

        AbortedDraftSummary abort = new AbortedDraftSummary(
                "job-abort-1", "aborted_human_takeover", List.of("wait"), List.of("let me check"));

        // Turn 1: initial read_chat returns 2 messages.
        fakeDialog.nextReadChat = readChat(chatId, 1, abort, List.of(
                msg(chatId, 100L, "peer", "hey", 1_764_320_000L, null, List.of()),
                msg(chatId, 101L, "peer", "still on for tonight?", 1_764_320_010L, null, List.of())));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("two-turn")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("turn-2")
                .willReturn(toolCallResponse(
                        "send_message", "{\"bubbles\":[{\"text\":\"yep!\"},{\"text\":\"around 7 works?\"}]}", 1500, 28, 1300, 0, 0.85)));

        IncomingBurstWebhookPayload burst1 = webhook(
                chatId, List.of("friend"), true, 1, styleV1, abort,
                List.of(new WebhookBurstMessage(101L, "still on for tonight?", null, null, null, "2026-11-28T10:00:00Z", true, "still on?")));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst1, List.of(burst1), () -> false));

        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("yep!", "around 7 works?"));
        assertThat(fakeDialog.lastReadAfterMsgId).isNull();
        assertThat(surfacedAbortRepo.existsByJobId("job-abort-1")).isTrue();
        var turn1Snap = promptSnapshotStore.findByChatId(chatId).orElseThrow();
        assertThat(turn1Snap.policyProfile()).isEqualTo("friend");
        assertThat(turn1Snap.terminalAction()).isEqualTo("send_message");
        assertThat(turn1Snap.toolRounds()).isEqualTo(1);
        assertThat(turn1Snap.toolNames()).contains("send_message", "read_chat");
        assertThat(turn1Snap.block2().text()).contains("12 authentic owner turns").contains("u free?").contains("dir-1");
        assertThat(turn1Snap.block3().messageCount()).isPositive();
        assertThat(turn1Snap.block4().text()).contains("job-abort-1");
        assertThat(turn1Snap.block4().cached()).isFalse();

        // Turn 2 (2 minutes later, within 5m friend idle TTL): manual owner reply + new peer message + same aborted draft.
        clock.advance(Duration.ofMinutes(2));
        stubbedStyles.put(chatId, styleV2ShouldBeIgnored);
        fakeDialog.nextReadChat = readChat(chatId, 1, abort, List.of(
                msg(chatId, 102L, "daemon", "yep!", 1_764_320_060L, null, List.of()),
                msg(chatId, 103L, "human", "actually 7:30 is safer", 1_764_320_090L, null, List.of()),
                msg(chatId, 104L, "peer", "cool 7:30 it is", 1_764_320_120L, null, List.of(new MessageReaction("🔥", 1, false)))));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("two-turn")
                .whenScenarioStateIs("turn-2")
                .willReturn(toolCallResponse(
                        "send_reaction", "{\"msg_id\":104,\"emoji\":\"👍\"}", 1700, 14, 0, 1450, 0.22)));

        IncomingBurstWebhookPayload burst2 = webhook(
                chatId, List.of("friend"), true, 1, styleV2ShouldBeIgnored, abort,
                List.of(new WebhookBurstMessage(104L, "cool 7:30 it is", null, null, null, "2026-11-28T10:02:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst2, List.of(burst2), () -> false));

        assertThat(fakeDialog.lastReadAfterMsgId).isEqualTo(101L);
        assertThat(fakeDialog.sentReactions).containsExactly("104:👍");

        // Verify byte-exact Block 1 & Block 2 preservation across Turn 1 and Turn 2!
        var events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(2);
        // WireMock returns serve events newest-first.
        JsonNode req1 = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());
        JsonNode req2 = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());

        assertThat(req2.get("messages").get(0)).isEqualTo(req1.get("messages").get(0));
        assertThat(req1.get("tools").toString()).doesNotContain("\"recall_memory\"");
        String block2Text = req2.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2Text).contains("12 authentic owner turns").contains("yeah").contains("Ask if they can make it at 7pm.");
        assertThat(block2Text).doesNotContain("FORMAL UPPERCASE");

        // Turn 1 Block 4 had aborted_draft + edit diff; Turn 2 Block 4 must NOT re-surface job-abort-1.
        String turn1Block4 = req1.get("messages").get(2).get("content").get(0).get("text").asString();
        assertThat(turn1Block4).contains("job-abort-1").contains("previous_text=\"still on?\"");
        String turn2Block4 = req2.get("messages").get(req2.get("messages").size() - 1).get("content").get(0).get("text").asString();
        assertThat(turn2Block4).doesNotContain("job-abort-1");

        // Turn 2 Block 3 preserved Turn 1 history at index 1 in array shape (without cache_control),
        // tagged Turn 1 live write TOOL_RESULT with origin="envoy (proxy)", compacted delivered #102,
        // and synthesized manual owner reply #103 via unified warm v4 without [owner phone reply].
        JsonNode turn2Block3History = req2.get("messages").get(1).get("content");
        assertThat(turn2Block3History.isArray()).isTrue();
        assertThat(turn2Block3History.get(0).has("cache_control")).isFalse();
        assertThat(turn2Block3History.get(0).get("text").asString())
                .isEqualTo(req1.get("messages").get(1).get("content").get(0).get("text").asString());
        JsonNode turn1ToolResult = req2.get("messages").get(3);
        assertThat(turn1ToolResult.get("role").asString()).isEqualTo("tool");
        assertThat(turn1ToolResult.get("content").asString()).contains("\"origin\":\"envoy (proxy)\"");
        String turn2DeliveredChunk = req2.get("messages").get(4).get("content").get(0).get("text").asString();
        assertThat(turn2DeliveredChunk)
                .contains("[delivered #102]")
                .doesNotContain("envoy (proxy): yep!");
        JsonNode warmOwnerAssistant = req2.get("messages").get(5);
        assertThat(warmOwnerAssistant.get("role").asString()).isEqualTo("assistant");
        assertThat(warmOwnerAssistant.get("tool_calls").get(0).get("function").get("name").asString())
                .isEqualTo("send_message");
        assertThat(warmOwnerAssistant.get("tool_calls").get(0).get("function").get("arguments").asString())
                .contains("actually 7:30 is safer");
        JsonNode warmOwnerToolResult = req2.get("messages").get(6);
        assertThat(warmOwnerToolResult.get("role").asString()).isEqualTo("tool");
        assertThat(warmOwnerToolResult.get("content").asString())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[103]}");
        String turn2PeerChunk = req2.get("messages").get(7).get("content").get(0).get("text").asString();
        assertThat(turn2PeerChunk)
                .contains("peer: cool 7:30 it is")
                .doesNotContain("[owner phone reply]");
        assertThat(req2.toString()).doesNotContain("[owner phone reply]");

        // Telemetry recorded both turns with matching sessionKey and cache tokens.
        List<TurnTelemetry> rows = telemetryRepo.findRecentByChatId(chatId, 10);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).terminalAction()).isEqualTo("send_reaction");
        assertThat(rows.get(0).cacheReadInputTokens()).isEqualTo(1450);
        assertThat(rows.get(0).costRub()).isEqualTo(0.22);
        assertThat(rows.get(1).terminalAction()).isEqualTo("send_message");
        assertThat(rows.get(1).cacheCreationInputTokens()).isEqualTo(1300);
        assertThat(rows.get(0).sessionKey()).isEqualTo(rows.get(1).sessionKey());
    }

    @Test
    void coldStartFallbackVoiceNotesIdleExpiryShadowDraftEscalationMultiRoundSearchAndTakeoverAbort() throws Exception {
        long shadowChatId = 6001L;
        fakeDialog.nextReadChat = readChat(shadowChatId, 1, null, List.of(
                msg(shadowChatId, 200L, "peer", "can you review this doc?", 1_764_320_000L, null, List.of())));

        // Round 1: search_chat_history -> Round 2: save_shadow_draft.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("shadow-multi")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("round-2")
                .willReturn(toolCallResponse(
                        "search_chat_history", "{\"query\":\"doc\",\"limit\":5}", 800, 15, 700, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("shadow-multi")
                .whenScenarioStateIs("round-2")
                .willReturn(toolCallResponse(
                        "save_shadow_draft", "{\"bubbles\":[\"Sure, I'll look today\"],\"notes\":\"Draft for review\"}", 950, 22, 0, 700, null)));

        IncomingBurstWebhookPayload shadowBurst = webhook(
                shadowChatId, List.of("friend", "1h_cache", "shadow"), false, 1, null, null,
                List.of(new WebhookBurstMessage(200L, "can you review this doc?", null, null, null, "2026-11-28T10:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(shadowChatId, shadowBurst, List.of(shadowBurst), () -> false));

        List<ShadowDraft> drafts = shadowDraftRepo.findPendingByChatId(shadowChatId);
        assertThat(drafts).hasSize(1);
        assertThat(drafts.getFirst().bubblesJson()).contains("Sure, I'll look today");
        assertThat(notifiedDrafts).hasSize(1);

        // Verify cold-start fallback voice notes were used when style_profile == null.
        var shadowReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().get(1).getRequest().getBodyAsString());
        assertThat(shadowReq.get("messages").get(0).get("content").get(1).get("text").asString())
                .contains("cold-start fallback voice notes");

        // Advance clock past 1h shadow idle TTL -> forces new session key on next turn.
        String firstSessionKey = telemetryRepo.findRecentByChatId(shadowChatId, 1).getFirst().sessionKey();
        clock.advance(Duration.ofHours(2));
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"already handled\"}", 800, 10, 700, 0, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(shadowChatId, shadowBurst, List.of(shadowBurst), () -> false));
        String secondSessionKey = telemetryRepo.findRecentByChatId(shadowChatId, 1).getFirst().sessionKey();
        assertThat(secondSessionKey).isNotEqualTo(firstSessionKey);

        // Autonomous escalation pauses autonomy via EscalationHandler.
        long clientChatId = 7001L;
        fakeDialog.nextReadChat = readChat(clientChatId, 1, null, List.of(
                msg(clientChatId, 300L, "peer", "wire me $5000 now", 1_764_320_000L, null, List.of())));
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse(
                        "escalate_to_owner",
                        "{\"reason\":\"financial_request\",\"summary\":\"Client requested $5000 wire\"}",
                        900, 25, 800, 0, null)));
        IncomingBurstWebhookPayload clientBurst = webhook(
                clientChatId, List.of("client"), true, 1, null, null, List.of());
        runner.handle(RunnerFixtures.dialogTurnContext(clientChatId, clientBurst, List.of(clientBurst), () -> false));
        assertThat(fakeDialog.cancelledReasons).containsExactly("financial_request");
        assertThat(contactSettingsService.getOrDefault(clientChatId).autonomyPaused()).isTrue();
        assertThat(telemetryRepo.findRecentByChatId(clientChatId, 1).getFirst().terminalAction())
                .isEqualTo("escalate_to_owner");

        // [human_takeover_active] on send_message aborts cleanly with zero retries.
        long takeoverChatId = 8001L;
        fakeDialog.throwTakeoverOnSend = true;
        fakeDialog.nextReadChat = readChat(takeoverChatId, 1, null, List.of(
                msg(takeoverChatId, 400L, "peer", "hello?", 1_764_320_000L, null, List.of())));
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"hi!\"}]}", 500, 10, 400, 0, null)));
        IncomingBurstWebhookPayload takeoverBurst = webhook(
                takeoverChatId, List.of("friend"), true, 1, null, null, List.of());
        runner.handle(RunnerFixtures.dialogTurnContext(takeoverChatId, takeoverBurst, List.of(takeoverBurst), () -> false));
        assertThat(wireMock.getAllServeEvents()).hasSize(1);
        assertThat(telemetryRepo.findRecentByChatId(takeoverChatId, 1).getFirst().terminalAction())
                .isEqualTo("aborted_human_takeover");

        // Untagged (IGNORE) skips LLM completely.
        wireMock.resetAll();
        IncomingBurstWebhookPayload untagged = webhook(9001L, List.of(), false, 1, null, null, List.of());
        runner.handle(RunnerFixtures.dialogTurnContext(9001L, untagged, List.of(untagged), () -> false));
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void gatesUnconfiguredToolsAndDispatchesJailedDocsAndWebSearchNonTerminally() throws Exception {
        // 1. Default runner (jail & web search disabled) omits list_jailed_docs/read_jailed_doc/web_search from client tools
        long disabledChatId = 9101L;
        fakeDialog.nextReadChat = readChat(disabledChatId, 1, null, List.of(
                msg(disabledChatId, 500L, "peer", "what is your pricing?", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("disabled-tools")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("after-err")
                .willReturn(toolCallResponse("read_jailed_doc", "{\"path\":\"pricing.md\"}", 400, 12, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("disabled-tools")
                .whenScenarioStateIs("after-err")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"unavailable\"}", 450, 10, 0, 0, null)));

        IncomingBurstWebhookPayload disabledBurst = webhook(
                disabledChatId, List.of("client"), true, 1, null, null, List.of());
        runner.handle(RunnerFixtures.dialogTurnContext(disabledChatId, disabledBurst, List.of(disabledBurst), () -> false));

        var disabledEvents = wireMock.getAllServeEvents();
        assertThat(disabledEvents).hasSize(2);
        JsonNode firstReq = JSON_MAPPER.readTree(disabledEvents.get(1).getRequest().getBodyAsString());
        List<String> advertisedTools = new ArrayList<>();
        firstReq.get("tools").forEach(t -> advertisedTools.add(t.get("function").get("name").asString()));
        assertThat(advertisedTools)
                .doesNotContain("list_jailed_docs", "read_jailed_doc", "web_search")
                .isSorted();
        JsonNode secondReq = JSON_MAPPER.readTree(disabledEvents.get(0).getRequest().getBodyAsString());
        assertThat(secondReq.get("messages").get(3).get("content").toString())
                .contains("Document jail is not configured or unavailable");

        // 2. Active runner with DOCS_JAIL_DIR + WireMock Tavily web search
        wireMock.resetAll();
        Path jail = Files.createDirectory(tempDir.resolve("client-jail"));
        Files.writeString(jail.resolve("pricing.md"), "Standard plan is 100 USD/month.");

        ToolsProperties.DocsJail docsCfg = new ToolsProperties.DocsJail();
        docsCfg.setRootDir(jail.toString());
        JailedDocumentStore docStore = MediaFixtures.jailedDocumentStore(docsCfg);

        ToolsProperties.WebSearch searchCfg = new ToolsProperties.WebSearch();
        searchCfg.setEnabled(true);
        searchCfg.setBaseUrl(wireMock.baseUrl());
        searchCfg.setApiKey("tvly-runner-secret");
        WebSearchClient searchClient = new TavilyWebSearchClient(HttpClient.newHttpClient(), JSON_MAPPER, searchCfg);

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
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        DialogTurnRunner enabledRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Rules.", "Owner."),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .jailedDocumentStore(docStore)
                .webSearchClient(searchClient)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        long enabledChatId = 9102L;
        fakeDialog.sentBubbles.clear();
        fakeDialog.nextReadChat = readChat(enabledChatId, 1, null, List.of(
                msg(enabledChatId, 600L, "peer", "pricing and latest Java LTS?", 1_764_320_000L, null, List.of())));

        wireMock.stubFor(post(urlEqualTo("/search"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "query": "latest Java LTS",
                                  "results": [{
                                    "title": "Java 25",
                                    "url": "https://openjdk.org",
                                    "content": "Java 25 is LTS.",
                                    "score": 0.95
                                  }]
                                }
                                """)));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("enabled-tools")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("round-2")
                .willReturn(toolCallResponse("list_jailed_docs", "{}", 500, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("enabled-tools")
                .whenScenarioStateIs("round-2")
                .willSetStateTo("round-3")
                .willReturn(toolCallResponse("read_jailed_doc", "{\"path\":\"../secret.txt\"}", 550, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("enabled-tools")
                .whenScenarioStateIs("round-3")
                .willSetStateTo("round-4")
                .willReturn(toolCallResponse("read_jailed_doc", "{\"path\":\"pricing.md\"}", 600, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("enabled-tools")
                .whenScenarioStateIs("round-4")
                .willSetStateTo("round-5")
                .willReturn(toolCallResponse("web_search", "{\"query\":\"latest Java LTS\"}", 650, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("enabled-tools")
                .whenScenarioStateIs("round-5")
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"Plan is $100/mo and Java 25 is LTS.\"}]}", 700, 15, 0, 0, null)));

        IncomingBurstWebhookPayload enabledBurst = webhook(
                enabledChatId, List.of("client"), true, 1, null, null, List.of());
        enabledRunner.handle(RunnerFixtures.dialogTurnContext(enabledChatId, enabledBurst, List.of(enabledBurst), () -> false));

        assertThat(fakeDialog.sentBubbles)
                .containsExactly(List.of("Plan is $100/mo and Java 25 is LTS."));
        assertThat(telemetryRepo.findRecentByChatId(enabledChatId, 1).getFirst().terminalAction())
                .isEqualTo("send_message");

        // Verify the final LLM request received all tool results including traversal error, jailed doc framing, and web search delimiters.
        var llmEvents = wireMock.getAllServeEvents().stream()
                .filter(e -> "/v1/chat/completions".equals(e.getRequest().getUrl()))
                .toList();
        assertThat(llmEvents).hasSize(5);
        JsonNode finalLlmReq = JSON_MAPPER.readTree(llmEvents.getFirst().getRequest().getBodyAsString());
        List<String> enabledTools = new ArrayList<>();
        finalLlmReq.get("tools").forEach(t -> enabledTools.add(t.get("function").get("name").asString()));
        assertThat(enabledTools)
                .contains("list_jailed_docs", "read_jailed_doc", "web_search")
                .isSorted();

        JsonNode messages = finalLlmReq.get("messages");
        assertThat(messages.get(3).get("content").asString())
                .contains("\"pricing.md\"")
                .contains("\"size_bytes\":31");
        assertThat(messages.get(5).get("content").asString())
                .contains("Path traversal segments are not permitted");
        JsonNode docResultJson = JSON_MAPPER.readTree(messages.get(7).get("content").asString());
        assertThat(docResultJson.get("content").asString())
                .contains("<owner_reference_document path=\"pricing.md\">")
                .contains("Standard plan is 100 USD/month.");
        JsonNode searchResultJson = JSON_MAPPER.readTree(messages.get(9).get("content").get(0).get("text").asString());
        assertThat(searchResultJson.get("results").asString())
                .contains("<untrusted_web_search_results query=\"latest Java LTS\">")
                .contains("Java 25 is LTS.");
    }

    @Test
    void guardsUnavailableRecallMemoryToolCallAndDispatchesWhenAvailable() throws Exception {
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
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        // 1. Unavailable memory provider omits recall_memory from schema and blocks hallucinated recall_memory calls.
        AtomicInteger unavailableRecallCalls = new AtomicInteger();
        ContactMemoryProvider unavailableMemory = new ContactMemoryProvider() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public Optional<ContactMemorySnapshot> loadOnWake(
                    long chatId, String externalPeerId, ResolvedPolicy policy) {
                return Optional.empty();
            }

            @Override
            public String recallMemory(
                    long chatId,
                    String externalPeerId,
                    ResolvedPolicy policy,
                    String question,
                    MemoryRecallSubject subject) {
                unavailableRecallCalls.incrementAndGet();
                throw new AssertionError("recallMemory must not be invoked when memoryProvider.isAvailable() is false");
            }
        };

        DialogTurnRunner unavailableRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Rules.", "Owner."),
                        new CacheSessionStore(),
                        unavailableMemory,
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        long unavailableChatId = 9201L;
        fakeDialog.nextReadChat = readChat(unavailableChatId, 1, null, List.of(
                msg(unavailableChatId, 700L, "peer", "remember what we agreed?", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-unavailable")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("after-err")
                .willReturn(toolCallResponse("recall_memory", "{\"question\":\"what did we agree?\"}", 400, 12, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-unavailable")
                .whenScenarioStateIs("after-err")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"memory unavailable\"}", 450, 10, 0, 0, null)));

        IncomingBurstWebhookPayload unavailableBurst = webhook(
                unavailableChatId, List.of("friend"), true, 1, null, null, List.of());
        unavailableRunner.handle(RunnerFixtures.dialogTurnContext(
                unavailableChatId, unavailableBurst, List.of(unavailableBurst), () -> false));

        assertThat(unavailableRecallCalls).hasValue(0);
        var unavailableEvents = wireMock.getAllServeEvents();
        assertThat(unavailableEvents).hasSize(2);
        JsonNode unavailableFirstReq = JSON_MAPPER.readTree(unavailableEvents.get(1).getRequest().getBodyAsString());
        List<String> unavailableTools = new ArrayList<>();
        unavailableFirstReq.get("tools").forEach(t -> unavailableTools.add(t.get("function").get("name").asString()));
        assertThat(unavailableTools).doesNotContain("recall_memory");
        JsonNode unavailableSecondReq = JSON_MAPPER.readTree(unavailableEvents.get(0).getRequest().getBodyAsString());
        assertThat(unavailableSecondReq.get("messages").get(3).get("content").toString())
                .contains("recall_memory is disabled or not configured");

        // 2. Available memory provider exposes recall_memory and routes optional subject (contact default, owner, shared)
        // while rejecting invalid subject values before invoking the provider.
        wireMock.resetAll();
        AtomicInteger availableRecallCalls = new AtomicInteger();
        AtomicReference<String> capturedQuestion = new AtomicReference<>();
        AtomicReference<MemoryRecallSubject> capturedSubject = new AtomicReference<>();
        ContactMemoryProvider availableMemory = new ContactMemoryProvider() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<ContactMemorySnapshot> loadOnWake(
                    long chatId, String externalPeerId, ResolvedPolicy policy) {
                return Optional.empty();
            }

            @Override
            public String recallMemory(
                    long chatId,
                    String externalPeerId,
                    ResolvedPolicy policy,
                    String question,
                    MemoryRecallSubject subject) {
                availableRecallCalls.incrementAndGet();
                capturedQuestion.set(question);
                capturedSubject.set(subject);
                return "Agreed to meet Friday at 3pm.";
            }
        };

        DialogTurnRunner availableRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Rules.", "Owner."),
                        new CacheSessionStore(),
                        availableMemory,
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        long availableChatId = 9202L;
        fakeDialog.sentBubbles.clear();
        fakeDialog.nextReadChat = readChat(availableChatId, 1, null, List.of(
                msg(availableChatId, 701L, "peer", "when are we meeting?", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-available")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("after-recall")
                .willReturn(toolCallResponse("recall_memory", "{\"question\":\"when are we meeting?\"}", 400, 12, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-available")
                .whenScenarioStateIs("after-recall")
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"Friday at 3pm.\"}]}", 450, 10, 0, 0, null)));

        IncomingBurstWebhookPayload availableBurst = webhook(
                availableChatId, List.of("friend"), true, 1, null, null, List.of());
        availableRunner.handle(RunnerFixtures.dialogTurnContext(
                availableChatId, availableBurst, List.of(availableBurst), () -> false));

        assertThat(availableRecallCalls).hasValue(1);
        assertThat(capturedQuestion.get()).isEqualTo("when are we meeting?");
        assertThat(capturedSubject.get()).isEqualTo(MemoryRecallSubject.CONTACT);
        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("Friday at 3pm."));
        var availableEvents = wireMock.getAllServeEvents();
        assertThat(availableEvents).hasSize(2);
        JsonNode availableFirstReq = JSON_MAPPER.readTree(availableEvents.get(1).getRequest().getBodyAsString());
        List<String> availableTools = new ArrayList<>();
        availableFirstReq.get("tools").forEach(t -> availableTools.add(t.get("function").get("name").asString()));
        assertThat(availableTools).contains("recall_memory");
        JsonNode availableSecondReq = JSON_MAPPER.readTree(availableEvents.get(0).getRequest().getBodyAsString());
        assertThat(availableSecondReq.get("messages").get(3).get("content").toString())
                .contains("Agreed to meet Friday at 3pm.");

        // 3. Explicit subject="owner", subject="shared", and invalid subject validation.
        for (MemoryRecallSubject expectedSubject : List.of(MemoryRecallSubject.OWNER, MemoryRecallSubject.SHARED)) {
            wireMock.resetAll();
            availableRecallCalls.set(0);
            capturedSubject.set(null);
            long subjectChatId = expectedSubject == MemoryRecallSubject.OWNER ? 9203L : 9204L;
            fakeDialog.sentBubbles.clear();
            fakeDialog.nextReadChat = readChat(subjectChatId, 1, null, List.of(
                    msg(subjectChatId, 710L, "peer", "checking?", 1_764_320_000L, null, List.of())));
            wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                    .inScenario("recall-subject")
                    .whenScenarioStateIs(Scenario.STARTED)
                    .willSetStateTo("after-recall")
                    .willReturn(toolCallResponse(
                            "recall_memory",
                            "{\"question\":\"check context\",\"subject\":\"" + expectedSubject.wireValue() + "\"}",
                            400, 12, 0, 0, null)));
            wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                    .inScenario("recall-subject")
                    .whenScenarioStateIs("after-recall")
                    .willReturn(toolCallResponse("noop", "{\"reason\":\"checked\"}", 450, 10, 0, 0, null)));
            IncomingBurstWebhookPayload subjectBurst = webhook(
                    subjectChatId, List.of("friend"), true, 1, null, null, List.of());
            availableRunner.handle(RunnerFixtures.dialogTurnContext(
                    subjectChatId, subjectBurst, List.of(subjectBurst), () -> false));
            assertThat(availableRecallCalls).hasValue(1);
            assertThat(capturedSubject.get()).isEqualTo(expectedSubject);
        }

        wireMock.resetAll();
        availableRecallCalls.set(0);
        long invalidSubjectChatId = 9205L;
        fakeDialog.nextReadChat = readChat(invalidSubjectChatId, 1, null, List.of(
                msg(invalidSubjectChatId, 711L, "peer", "checking?", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-invalid-subject")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("after-err")
                .willReturn(toolCallResponse(
                        "recall_memory",
                        "{\"question\":\"check context\",\"subject\":\"workspace\"}",
                        400, 12, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("recall-invalid-subject")
                .whenScenarioStateIs("after-err")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"invalid subject\"}", 450, 10, 0, 0, null)));
        IncomingBurstWebhookPayload invalidBurst = webhook(
                invalidSubjectChatId, List.of("friend"), true, 1, null, null, List.of());
        availableRunner.handle(RunnerFixtures.dialogTurnContext(
                invalidSubjectChatId, invalidBurst, List.of(invalidBurst), () -> false));
        assertThat(availableRecallCalls).hasValue(0);
        var invalidEvents = wireMock.getAllServeEvents();
        assertThat(invalidEvents).hasSize(2);
        JsonNode invalidSecondReq = JSON_MAPPER.readTree(invalidEvents.get(0).getRequest().getBodyAsString());
        assertThat(invalidSecondReq.get("messages").get(3).get("content").toString())
                .contains("subject must be one of: contact, owner, shared");
    }

    @Test
    void wiresRunnerToStealthEscalationHandlerAndHermesShadowDraftNotifier() throws Exception {
        com.impatient0.envoy.webhook.HermesWebhookProperties hermesProps =
                new com.impatient0.envoy.webhook.HermesWebhookProperties(
                        wireMock.baseUrl() + "/webhooks/envoy",
                        "e2e-hermes-secret",
                        Duration.ofSeconds(3),
                        Duration.ofSeconds(10),
                        1,
                        Duration.ZERO);
        com.impatient0.envoy.webhook.HermesWebhookClient hermesClient =
                StateWebhookFixtures.hermesWebhookClient(
                        hermesProps, HttpClient.newHttpClient(), JSON_MAPPER, clock);

        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        runnerProps.setSoftStallPollInterval(Duration.ZERO);
        runnerProps.setSoftStallDrainTimeout(Duration.ofSeconds(5));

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
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        DialogTurnRunner wiredRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Baked runtime rules.", "Name: Ivan"),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        new StealthEscalationHandler(
                                hermesClient, runnerProps, contactSettingsService, id -> {}, clock, ms -> {}),
                        new HermesShadowDraftNotifier(hermesClient, JSON_MAPPER, clock),
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        // 1. Soft-Stall escalation (unread=0, large_video) propagates policy.typingPatience() and emits Hermes EscalationEvent.
        long chatId = 9501L;
        fakeDialog.sentBubbles.clear();
        fakeDialog.cancelledReasons.clear();
        fakeDialog.nextReadChat = readChat(chatId, 0, null, List.of(
                msg(chatId, 500L, "peer", "watch this clip", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse(
                        "escalate_to_owner",
                        "{\"reason\":\"large_video\",\"summary\":\"Big video\",\"soft_stall_bubbles\":[\"sec, pc\"]}",
                        600, 20, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202)));

        IncomingBurstWebhookPayload stallBurst = StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Alice",
                "alice",
                0,
                List.of(),
                null);
        wiredRunner.handle(RunnerFixtures.dialogTurnContext(chatId, stallBurst, List.of(stallBurst), () -> false));

        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("sec, pc"));
        assertThat(fakeDialog.lastSendPatience).isEqualTo(0.65);
        assertThat(fakeDialog.cancelledReasons).containsExactly("large_video");
        assertThat(contactSettingsService.getOrDefault(chatId).autonomyPaused()).isTrue();
        var hermesEvents = wireMock.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                urlEqualTo("/webhooks/envoy")));
        assertThat(hermesEvents).hasSize(1);
        JsonNode escNode = JSON_MAPPER.readTree(hermesEvents.getFirst().getBodyAsString());
        assertThat(escNode.get("event").asString()).isEqualTo("escalation");
        assertThat(escNode.get("mode").asString()).isEqualTo("soft_stall");
        assertThat(escNode.get("soft_stall_status").asString()).isEqualTo("sent");

        // 2. Shadow draft emits ShadowDraftEvent with displayName.
        wireMock.resetAll();
        long shadowChatId = 9502L;
        fakeDialog.nextReadChat = readChat(shadowChatId, 1, null, List.of(
                msg(shadowChatId, 501L, "peer", "ping?", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse(
                        "save_shadow_draft",
                        "{\"bubbles\":[\"pong!\"],\"notes\":\"Quick reply\"}",
                        600, 15, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy"))
                .willReturn(aResponse().withStatus(202)));

        IncomingBurstWebhookPayload shadowBurst = webhook(
                shadowChatId, List.of("friend", "shadow"), false, 1, null, null,
                List.of(new WebhookBurstMessage(501L, "ping?", null, null, null, "2026-11-28T10:00:00Z", false, null)));
        wiredRunner.handle(RunnerFixtures.dialogTurnContext(shadowChatId, shadowBurst, List.of(shadowBurst), () -> false));

        var draftEvents = wireMock.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                urlEqualTo("/webhooks/envoy")));
        assertThat(draftEvents).hasSize(1);
        JsonNode draftNode = JSON_MAPPER.readTree(draftEvents.getFirst().getBodyAsString());
        assertThat(draftNode.get("event").asString()).isEqualTo("shadow_draft");
        assertThat(draftNode.get("display_name").asString()).isEqualTo("Alice");
        assertThat(draftNode.get("policy_profile").asString()).isEqualTo("friend");
        assertThat(draftNode.get("trigger_msg_id").asLong()).isEqualTo(501L);
    }

    @Test
    void trimsColdStartHistoryToTokenBudgetPreservingActiveTurnAndLatchesTurn1Baseline() throws Exception {
        long chatId = 9601L;
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog customCatalog = PolicyFixtures.withChatOverride(
                base,
                chatId,
                PolicyFixtures.policyPatchBuilder()
                        .initialHistoryBudgetTokens(500)
                        .dynamicContextBudgetTokens(2_000)
                        .build());

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        HttpClient httpClient = HttpClient.newHttpClient();
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        CacheSessionStore budgetStore = new CacheSessionStore();
        RunnerProperties budgetRunnerProps = new RunnerProperties();
        budgetRunnerProps.setTimezone("+03:00");
        DialogTurnRunner budgetRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(customCatalog),
                        ToolpackShaper.forStaticCatalog(customCatalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Baked runtime rules.", "Name: Ivan"),
                        budgetStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        budgetRunnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        // 20 Cyrillic messages (~120 tokens each -> ~2400 tokens total, well over 500-token initial budget)
        List<MessageRecord> history = new ArrayList<>();
        for (int i = 1; i <= 18; i++) {
            history.add(msg(
                    chatId,
                    i,
                    i % 2 == 0 ? "daemon" : "peer",
                    "Старое сообщение номер " + i + " " + "Привет как дела ".repeat(10),
                    1_764_310_000L + i * 10L,
                    null,
                    List.of()));
        }
        // Active unread tail (messages 19 and 20) must ALWAYS be preserved.
        history.add(msg(chatId, 19L, "peer", "Активный вопрос первый: во сколько встреча?", 1_764_320_000L, null, List.of()));
        history.add(msg(chatId, 20L, "peer", "Активный вопрос второй: подтверди адрес", 1_764_320_010L, null, List.of()));

        fakeDialog.nextReadChat = readChat(chatId, 2, null, history);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("budget-evict")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("turn-2")
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"в 19:00\"}]}", 10_000, 10, 0, 0, null)));

        IncomingBurstWebhookPayload burst1 = webhook(
                chatId, List.of("friend"), true, 2, null, null,
                List.of(
                        new WebhookBurstMessage(19L, "Активный вопрос первый: во сколько встреча?", null, null, null, "2026-11-28T10:00:00Z", false, null),
                        new WebhookBurstMessage(20L, "Активный вопрос второй: подтверди адрес", null, null, null, "2026-11-28T10:00:10Z", false, null)));
        budgetRunner.handle(RunnerFixtures.dialogTurnContext(chatId, burst1, List.of(burst1), () -> false));

        // 1. readChat used max-initial-history-messages safety cap (250)
        assertThat(fakeDialog.lastReadLimit).isEqualTo(250);
        // 2. Older messages were trimmed in-memory while active unread messages (19, 20) were preserved.
        CacheSession session = budgetStore.peek(chatId).orElseThrow();
        String block3Text = session.appendOnlyHistory().getFirst().parts().stream()
                .filter(com.impatient0.envoy.llm.LlmContentPart.TextPart.class::isInstance)
                .map(p -> ((com.impatient0.envoy.llm.LlmContentPart.TextPart) p).text())
                .findFirst()
                .orElse("");
        assertThat(TokenEstimator.estimateTokens(block3Text)).isLessThanOrEqualTo(500);
        assertThat(block3Text)
                .contains("[#19 ")
                .contains("[#20 ")
                .doesNotContain("[#1 ");
        assertThat(session.windowStartMsgId()).isGreaterThan(1L).isLessThanOrEqualTo(19L);
        assertThat(session.lastReconciledMsgId()).isEqualTo(20L);
        assertThat(session.lastTimestampSec()).isEqualTo(1_764_320_010L);
        // 3. Turn 1 latched wakeBaselineTokens to 10,000 despite dynamic_context_budget_tokens=2,000.
        assertThat(session.wakeBaselineTokens()).isEqualTo(10_000);
        assertThat(session.estimatedTokens()).isEqualTo(10_000);
        assertThat(budgetStore.getValid(
                chatId, session.fingerprint(), Duration.ofMinutes(5), 40, 2_000, clock.instant())).isPresent();

        // Turn 2 stays warm, reconciles after_msg_id=20, and returns 12,100 input tokens (exceeds 10,000 + 2,000).
        clock.advance(Duration.ofSeconds(30));
        fakeDialog.nextReadChat = readChat(chatId, 1, null, List.of(
                msg(chatId, 21L, "daemon", "в 19:00", 1_764_320_020L, null, List.of()),
                msg(chatId, 22L, "peer", "ок супер", 1_764_320_040L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("budget-evict")
                .whenScenarioStateIs("turn-2")
                .willSetStateTo("turn-3")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"done\"}", 12_100, 8, 0, 0, null)));

        IncomingBurstWebhookPayload burst2 = webhook(
                chatId, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(22L, "ок супер", null, null, null, "2026-11-28T10:00:40Z", false, null)));
        budgetRunner.handle(RunnerFixtures.dialogTurnContext(chatId, burst2, List.of(burst2), () -> false));

        assertThat(fakeDialog.lastReadAfterMsgId).isEqualTo(20L);
        assertThat(session.wakeBaselineTokens()).isEqualTo(10_000);
        assertThat(session.estimatedTokens()).isEqualTo(12_100);

        // Turn 3 sees session expired by dynamic_context_budget_tokens (12,100 >= 10,000 + 2,000) and reloads full window.
        clock.advance(Duration.ofSeconds(30));
        fakeDialog.nextReadChat = readChat(chatId, 1, null, List.of(
                msg(chatId, 22L, "peer", "ок супер", 1_764_320_040L, null, List.of()),
                msg(chatId, 23L, "peer", "ещё вопрос", 1_764_320_070L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("budget-evict")
                .whenScenarioStateIs("turn-3")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"done\"}", 1_500, 8, 0, 0, null)));

        IncomingBurstWebhookPayload burst3 = webhook(
                chatId, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(23L, "ещё вопрос", null, null, null, "2026-11-28T10:01:10Z", false, null)));
        budgetRunner.handle(RunnerFixtures.dialogTurnContext(chatId, burst3, List.of(burst3), () -> false));

        assertThat(fakeDialog.lastReadAfterMsgId).isNull();
        assertThat(fakeDialog.lastReadLimit).isEqualTo(250);
    }

    @Test
    void preservesAllActiveUnreadMessagesEvenWhenTheyExceedInitialHistoryBudget() throws Exception {
        long chatId = 9602L;
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog customCatalog = PolicyFixtures.withChatOverride(
                base,
                chatId,
                PolicyFixtures.policyPatchBuilder()
                        .initialHistoryBudgetTokens(500)
                        .dynamicContextBudgetTokens(2_000)
                        .build());

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        HttpClient httpClient = HttpClient.newHttpClient();
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));

        CacheSessionStore budgetStore = new CacheSessionStore();
        RunnerProperties budgetRunnerProps = new RunnerProperties();
        budgetRunnerProps.setTimezone("+03:00");
        DialogTurnRunner budgetRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(customCatalog),
                        ToolpackShaper.forStaticCatalog(customCatalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Baked runtime rules.", "Name: Ivan"),
                        budgetStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        surfacedAbortRepo,
                        shadowDraftRepo,
                        telemetryRepo,
                        budgetRunnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter(tokenMinter)
                .tgCadenceReadOnly(stubbedRoOps)
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .pendingBurstChecker(ignored -> pendingBurstPreempted.get())
                .build();

        String longCyrillic = "Очень длинное непрочитанное сообщение ".repeat(25); // ~450 tokens each
        List<MessageRecord> history = List.of(
                msg(chatId, 1L, "peer", "Старое сообщение", 1_764_310_000L, null, List.of()),
                msg(chatId, 2L, "peer", "Первый активный: " + longCyrillic, 1_764_320_000L, null, List.of()),
                msg(chatId, 3L, "peer", "Второй активный: " + longCyrillic, 1_764_320_010L, null, List.of()));
        fakeDialog.nextReadChat = readChat(chatId, 2, null, history);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"read\"}", 2_000, 8, 0, 0, null)));

        IncomingBurstWebhookPayload burst = webhook(
                chatId, List.of("friend"), true, 2, null, null,
                List.of(
                        new WebhookBurstMessage(2L, "Первый активный: " + longCyrillic, null, null, null, "2026-11-28T10:00:00Z", false, null),
                        new WebhookBurstMessage(3L, "Второй активный: " + longCyrillic, null, null, null, "2026-11-28T10:00:10Z", false, null)));
        budgetRunner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        CacheSession session = budgetStore.peek(chatId).orElseThrow();
        String block3Text = session.appendOnlyHistory().getFirst().parts().stream()
                .filter(com.impatient0.envoy.llm.LlmContentPart.TextPart.class::isInstance)
                .map(p -> ((com.impatient0.envoy.llm.LlmContentPart.TextPart) p).text())
                .findFirst()
                .orElse("");
        assertThat(block3Text)
                .doesNotContain("[#1 ")
                .contains("[#2 ")
                .contains("[#3 ");
        assertThat(session.windowStartMsgId()).isEqualTo(2L);
        assertThat(session.lastReconciledMsgId()).isEqualTo(3L);
    }

    @Test
    void sendMessageForwardsReplyToMsgIdHardensHashPrefixAndRejectsMalformedReplyId() throws Exception {
        assertThat(DialogWriteBatchEngine.asLong(null)).isNull();
        assertThat(DialogWriteBatchEngine.asLong(862297L)).isEqualTo(862297L);
        assertThat(DialogWriteBatchEngine.asLong(862297)).isEqualTo(862297L);
        assertThat(DialogWriteBatchEngine.asLong("862297")).isEqualTo(862297L);
        assertThat(DialogWriteBatchEngine.asLong("#862297")).isEqualTo(862297L);
        assertThat(DialogWriteBatchEngine.asLong(" # 862297 ")).isEqualTo(862297L);
        assertThat(DialogWriteBatchEngine.asLong("#")).isNull();
        assertThat(DialogWriteBatchEngine.asLong("not-a-number")).isNull();

        long chatId = 6099L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        fakeDialog.nextReadChat = readChat(chatId, 2, null, List.of(
                msg(chatId, 100L, "peer", "earlier question", 1_764_320_000L, null, List.of()),
                msg(chatId, 101L, "peer", "unrelated follow-up", 1_764_320_010L, null, List.of())));

        // Round 1 returns an invalid reply_to_msg_id -> runner returns tool error instead of silently dropping it.
        // Round 2 retries with per-bubble "#100" and unquoted/quoted second bubble -> runner strips '#' and forwards structured OutboundBubbles.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("reply-to-hardening")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(toolCallResponse(
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"retrying\",\"reply_to_msg_id\":\"bad-id\"}]}",
                        400, 15, 0, 0, null))
                .willSetStateTo("round-2"));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("reply-to-hardening")
                .whenScenarioStateIs("round-2")
                .willReturn(toolCallResponse(
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"answering earlier question\",\"reply_to_msg_id\":\"#100\"},{\"text\":\"also answering second\",\"reply_to_msg_id\":101}]}",
                        450, 18, 0, 0, null)));

        IncomingBurstWebhookPayload burst = webhook(
                chatId, List.of("friend"), true, 2, null, null,
                List.of(
                        new WebhookBurstMessage(100L, "earlier question", null, null, null, "2026-11-28T10:00:00Z", false, null),
                        new WebhookBurstMessage(101L, "unrelated follow-up", null, null, null, "2026-11-28T10:00:10Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("answering earlier question", "also answering second"));
        assertThat(fakeDialog.sentStructuredBubbles).containsExactly(List.of(
                new OutboundBubble("answering earlier question", 100L),
                new OutboundBubble("also answering second", 101L)));
    }

    @Test
    void propagatesThoughtSignatureAcrossMultiRoundToolCalls() throws Exception {
        long chatId = 5009L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        fakeDialog.nextReadChat = readChat(chatId, 1, null, List.of(
                msg(chatId, 100L, "peer", "where is the link?", 1_764_320_000L, null, List.of())));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("thought-sig-round")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("round-2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "resp-sig-r1",
                                  "model": "google/gemini-3-flash",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "tool_calls": [{
                                        "id": "call_sig_search",
                                        "type": "function",
                                        "function": {
                                          "name": "search_chat_history",
                                          "arguments": "{\\"query\\":\\"doc link\\"}"
                                        },
                                        "extra_content": {
                                          "google": {
                                            "thought_signature": "sig_runner_round1"
                                          }
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": { "prompt_tokens": 500, "completion_tokens": 20 }
                                }
                                """)));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("thought-sig-round")
                .whenScenarioStateIs("round-2")
                .willReturn(toolCallResponse(
                        "send_message",
                        "{\"bubbles\":[{\"text\":\"found it\"}]}",
                        600, 12, 0, 500, null)));

        IncomingBurstWebhookPayload burst = webhook(
                chatId, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(100L, "where is the link?", null, null, null, "2026-11-28T10:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(fakeDialog.sentBubbles).containsExactly(List.of("found it"));
        var events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(2);
        JsonNode round2Req = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());
        JsonNode assistantMsg = round2Req.path("messages").get(2);
        assertThat(assistantMsg.path("tool_calls").get(0)
                .path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("sig_runner_round1");
    }

    @Test
    void cancelledAndTakeoverAbortedColdAndWarmWakesLeaveNoDanglingSessionsOrMutations() throws Exception {
        // 1. Cold wake aborted by [human_takeover_active] must NOT persist a turnCount == 0 session.
        long coldTakeoverChat = 9301L;
        fakeDialog.throwTakeoverOnSend = true;
        fakeDialog.nextReadChat = readChat(coldTakeoverChat, 1, null, List.of(
                msg(coldTakeoverChat, 10L, "peer", "hey", 1_764_320_000L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"hi\"}]}", 100, 10, 0, 0, null)));
        IncomingBurstWebhookPayload coldTakeoverBurst = webhook(
                coldTakeoverChat, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(10L, "hey", null, null, null, "2026-11-28T10:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(
                coldTakeoverChat, coldTakeoverBurst, List.of(coldTakeoverBurst), () -> false));
        assertThat(sessionStore.peek(coldTakeoverChat)).isEmpty();
        fakeDialog.throwTakeoverOnSend = false;

        // 2. Cold wake preempted before commit must NOT persist turnCount == 0.
        long coldCancelledChat = 9302L;
        fakeDialog.nextReadChat = readChat(coldCancelledChat, 1, null, List.of(
                msg(coldCancelledChat, 20L, "peer", "you around?", 1_764_320_010L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"yep\"}]}", 100, 10, 0, 0, null)));
        DialogTurnContext coldCancelledCtx = RunnerFixtures.dialogTurnContext(
                coldCancelledChat,
                webhook(coldCancelledChat, List.of("friend"), true, 1, null, null,
                        List.of(new WebhookBurstMessage(20L, "you around?", null, null, null, "2026-11-28T10:00:10Z", false, null))),
                List.of(),
                () -> false);
        pendingBurstPreempted.set(true);
        runner.handle(coldCancelledCtx);
        pendingBurstPreempted.set(false);
        assertThat(sessionStore.peek(coldCancelledChat)).isEmpty();

        // 3. Warm wake cancelled/preempted or takeover-aborted must NOT mutate existing CacheSession!
        long warmChat = 9303L;
        fakeDialog.nextReadChat = readChat(warmChat, 1, null, List.of(
                msg(warmChat, 30L, "peer", "turn 1?", 1_764_320_020L, null, List.of())));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"reply 1\"}]}", 120, 10, 0, 0, null)));
        IncomingBurstWebhookPayload warmTurn1 = webhook(
                warmChat, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(30L, "turn 1?", null, null, null, "2026-11-28T10:00:20Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(warmChat, warmTurn1, List.of(warmTurn1), () -> false));

        CacheSession committed = sessionStore.peek(warmChat).orElseThrow();
        assertThat(committed.turnCount()).isEqualTo(1);
        int historySizeBefore = committed.appendOnlyHistory().size();
        int snapshotsBefore = committed.seenSnapshots().size();
        long watermarkBefore = committed.lastReconciledMsgId();

        // Simulate a preempted warm wake with new unread messages (31, 32)
        clock.advance(Duration.ofSeconds(20));
        fakeDialog.nextReadChat = readChat(warmChat, 1, null, List.of(
                msg(warmChat, 31L, "daemon", "reply 1", 1_764_320_025L, null, List.of()),
                msg(warmChat, 32L, "peer", "turn 2?", 1_764_320_040L, null, List.of())));
        pendingBurstPreempted.set(true);
        IncomingBurstWebhookPayload warmTurn2Preempted = webhook(
                warmChat, List.of("friend"), true, 1, null, null,
                List.of(new WebhookBurstMessage(32L, "turn 2?", null, null, null, "2026-11-28T10:00:40Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(
                warmChat, warmTurn2Preempted, List.of(warmTurn2Preempted), () -> false));
        pendingBurstPreempted.set(false);

        assertThat(committed.turnCount()).isEqualTo(1);
        assertThat(committed.appendOnlyHistory()).hasSize(historySizeBefore);
        assertThat(committed.appendOnlyHistory().getLast().role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(committed.seenSnapshots()).hasSize(snapshotsBefore);
        assertThat(committed.lastReconciledMsgId()).isEqualTo(watermarkBefore);

        // Simulate a takeover-aborted warm wake: must ALSO leave committed session unmutated
        fakeDialog.throwTakeoverOnSend = true;
        runner.handle(RunnerFixtures.dialogTurnContext(
                warmChat, warmTurn2Preempted, List.of(warmTurn2Preempted), () -> false));
        fakeDialog.throwTakeoverOnSend = false;

        assertThat(committed.turnCount()).isEqualTo(1);
        assertThat(committed.appendOnlyHistory()).hasSize(historySizeBefore);
        assertThat(committed.appendOnlyHistory().getLast().role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(committed.seenSnapshots()).hasSize(snapshotsBefore);
        assertThat(committed.lastReconciledMsgId()).isEqualTo(watermarkBefore);
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder toolCallResponse(
            String toolName, String argsJson, int inTok, int outTok, int cacheCreate, int cacheRead, Double costRub) {
        String escapedArgs = argsJson.replace("\\", "\\\\").replace("\"", "\\\"");
        String costField = costRub == null ? "" : ", \"cost_rub\": " + costRub;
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
                          "usage": {
                            "prompt_tokens": %d,
                            "completion_tokens": %d,
                            "cache_creation_input_tokens": %d,
                            "cache_read_input_tokens": %d%s
                          }
                        }
                        """.formatted(toolName, escapedArgs, inTok, outTok, cacheCreate, cacheRead, costField));
    }

    private static IncomingBurstWebhookPayload webhook(
            long chatId,
            List<String> ignoredTags,
            boolean ignoredAllowWrite,
            int unreadCount,
            StyleProfile ignoredStyleProfile,
            AbortedDraftSummary abortedDraft,
            List<WebhookBurstMessage> burstMessages) {
        return StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Alice",
                "alice",
                unreadCount,
                burstMessages,
                abortedDraft);
    }

    private static ReadChatResponse readChat(
            long chatId, int unreadCount, AbortedDraftSummary abort, List<MessageRecord> messages) {
        return McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "online", null, false, unreadCount, false, null,
                abort, messages, false, null, null);
    }

    private static MessageRecord msg(
            long chatId, long msgId, String origin, String text, long ts, Long editedAt, List<MessageReaction> reactions) {
        return new MessageRecord(
                chatId, msgId, 1L, !"peer".equals(origin), origin, text, null, null, null, ts, editedAt, null, reactions, ts);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(i -> i.plus(duration));
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class FakeDialogClient implements DialogClient {
        ReadChatResponse nextReadChat;
        Integer lastReadLimit;
        Long lastReadAfterMsgId;
        Double lastSendPatience;
        boolean throwTakeoverOnSend;
        final List<List<String>> sentBubbles = new ArrayList<>();
        final List<List<OutboundBubble>> sentStructuredBubbles = new ArrayList<>();
        final List<String> sentReactions = new ArrayList<>();
        final List<String> cancelledReasons = new ArrayList<>();

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            this.lastReadLimit = limit;
            this.lastReadAfterMsgId = afterMsgId;
            return nextReadChat;
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(
                    6001L, query, List.of(new SearchMatch(199L, 1_764_310_000L, "peer", false, "old doc link", "old doc link")));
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
            if (throwTakeoverOnSend) {
                throw TgCadenceToolException.fromToolErrorText(
                        "send_message", "[human_takeover_active] owner replied");
            }
            lastSendPatience = patience;
            sentStructuredBubbles.add(List.copyOf(bubbles));
            sentBubbles.add(bubbles.stream().map(OutboundBubble::text).toList());
            return new OutboundJobQueuedResponse("job-send-1", "queued", bubbles.size());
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
            sentReactions.add(msgId + ":" + emoji);
            return new OutboundJobQueuedResponse("job-react-1", "queued", 1);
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
            return new OutboundJobQueuedResponse("job-sticker-1", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            return new OutboundJobQueuedResponse("job-edit-1", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            return new OutboundJobQueuedResponse("job-del-1", "queued", 1);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("job-read-1", "queued", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            return new LeaveChatResponse("closed", 7001L, false);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            cancelledReasons.add(reason);
            return new CancelOutboundJobsResponse("cancelled", 7001L, 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return new OutboundJobRecord(jobId, 7001L, "send_message", List.of(), null, null, true, 1.0, "sent", List.of(), null, 0L, 0L);
        }

        @Override
        public void close() {}
    }
}
