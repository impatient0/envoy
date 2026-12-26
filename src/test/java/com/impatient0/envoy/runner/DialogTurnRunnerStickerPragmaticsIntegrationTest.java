package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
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
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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

/**
 * End-to-end ADR 0013 §3 integration tests covering cold-wake async pragmatics curation,
 * {@link ToolpackShaper} {@code hasGroundedStickerCatalog} gating, Block 2 pragmatics &amp;
 * Block 3 visual-cache enrichment, paced {@code send_sticker} execution with telemetry/metrics,
 * fail-closed anti-hallucination validation, and {@code [human_takeover_active]} /
 * {@code [sticker_not_found]} error handling.
 */
class DialogTurnRunnerStickerPragmaticsIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-09T14:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private Jdbi jdbi;
    private StateConfiguration stateConfig;
    private StickerVisualCacheRepository visualRepo;
    private ChatPragmaticsProfileRepository pragmaticsRepo;
    private TurnTelemetryRepository telemetryRepo;
    private PolicyCatalog catalog;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private CacheSessionStore sessionStore;
    private ChatActivityTracker activityTracker;
    private LastPromptSnapshotStore snapshotStore;
    private SimpleMeterRegistry meterRegistry;
    private EnvoyMetrics envoyMetrics;
    private FocusPacingEngine focusEngine;
    private LlmRouter llmRouter;
    private Clock clock;
    private volatile CountDownLatch curatorReleaseLatch;
    private final AtomicReference<CompletableFuture<StyleProfileCuratorService.CurationResult>> lastStyleCurationFuture =
            new AtomicReference<>();
    private final AtomicReference<CompletableFuture<StickerEmojiPragmaticsService.PragmaticsCurationResult>>
            lastPragmaticsCurationFuture = new AtomicReference<>();
    private final AtomicBoolean sessionPresentWhenPragmaticsTriggered = new AtomicBoolean(false);

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        curatorReleaseLatch = null;
        lastStyleCurationFuture.set(null);
        lastPragmaticsCurationFuture.set(null);
        sessionPresentWhenPragmaticsTriggered.set(false);
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("sticker-runner-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        stateConfig = new StateConfiguration();
        jdbi = stateConfig.jdbi(dataSource);
        visualRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        pragmaticsRepo = stateConfig.chatPragmaticsProfileRepository(jdbi);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);
        clock = Clock.fixed(NOW, ZoneOffset.UTC);

        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        catalog = PolicyFixtures.withDefaults(
                base,
                base.defaults().withStyleCurator(PolicyFixtures.styleCuratorBuilder()
                        .model("curator-model")
                        .build()));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        sessionStore = new CacheSessionStore();
        activityTracker = RunnerFixtures.chatActivityTracker(clock);
        snapshotStore = RunnerFixtures.lastPromptSnapshotStore();
        meterRegistry = new SimpleMeterRegistry();
        envoyMetrics = new EnvoyMetrics(meterRegistry);
        focusEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> Math.exp(-1.0));

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig orCfg = new LlmProperties.ProviderConfig();
        orCfg.setPreset(LlmPreset.OPENROUTER);
        orCfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        orCfg.setApiKey("test-key");
        orCfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", orCfg);
        llmRouter = LlmFixtures.interceptingRouter(
                llmProps,
                Duration.ofSeconds(20),
                (request, delegate) -> {
                    CountDownLatch gate = curatorReleaseLatch;
                    if (gate != null && "curator-model".equals(request.model())) {
                        assertThat(gate.await(15, TimeUnit.SECONDS)).isTrue();
                    }
                    return delegate.complete(request);
                });
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void coldWakeTriggersAsyncPragmaticsCurationGatesSendStickerAndExecutesWithPacingAndTelemetry()
            throws Exception {
        long chatId = 9101L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");

        // Pre-populate sticker_visual_cache for AgAD_cat_1 so Run 2 can use it and Block 3 enriches peer sticker lines.
        visualRepo.upsert(new StickerVisualEntry(
                "AgAD_cat_1",
                "cat_memes",
                "💀",
                true,
                "Wide-eyed gray cat staring blankly",
                "vision-model",
                NOW,
                NOW));

        StyleProfile rawStyle = new StyleProfile(
                24,
                202L,
                List.of("✨"),
                List.of("👍"),
                new StyleMetrics(1.9, 18, 0.85, 0.05, 0.12, 0.08, 0.15),
                List.of(new StyleCandidateSnippet(
                        "s1",
                        "quote_reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(201L, "peer", 1_764_320_000L, "prod broke?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(202L, "owner", 1_764_320_010L, "love that for us ✨", 201L, null, null, List.of())))));

        StickerEmojiContextResponse stickerContext = McpFixtures.stickerEmojiContext(
                chatId,
                5,
                205L,
                List.of(new StickerContextEntry(
                        "AgAD_cat_1",
                        "cat_memes",
                        "💀",
                        true,
                        5,
                        204L,
                        List.of(new ContextWindow(List.of(
                                McpFixtures.styleCandidateMessage(203L, "peer", 1_764_320_100L, "build failed again", null, null, null, List.of()),
                                new StyleCandidateMessage(204L, "owner", 1_764_320_110L, null, null, "sticker", "💀", "AgAD_cat_1", "cat_memes", true, List.of())))))),
                List.of(new EmojiContextEntry(
                        "✨",
                        7,
                        List.of(new ContextWindow(List.of(
                                McpFixtures.styleCandidateMessage(205L, "owner", 1_764_320_200L, "love that for us ✨", null, null, null, List.of())))))));

        AtomicInteger roPragmaticsCalls = new AtomicInteger();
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
                return Optional.of(rawStyle);
            }

            @Override
            public StickerEmojiContextResponse getStickerEmojiContext(
                    long id,
                    Integer lookbackDays,
                    Integer maxStickers,
                    Integer maxEmojis,
                    Integer maxReactions,
                    Integer samplesPerItem,
                    Integer contextMessagesBefore) {
                roPragmaticsCalls.incrementAndGet();
                return stickerContext;
            }
        };

        // Curator Run 1 (style) & Run 2 (pragmatics) WireMock stubs.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("Envoy Style Curator Output Contract"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-style",
                                  "model": "curator-model",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"Keeps replies dry and lowercase\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[201,202],\\"slot\\":\\"quote_reply\\",\\"why\\":\\"dry tone\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("Envoy Sticker, Emoji & Reaction Pragmatics Curator"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-pragmatics",
                                  "model": "curator-model",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[{\\"sticker_id\\":\\"AgAD_cat_1\\",\\"when_to_use\\":\\"Reacting to cursed prod news\\",\\"tone\\":\\"deadpan\\"}],\\"emojis\\":[{\\"emoji\\":\\"✨\\",\\"meaning_and_register\\":\\"Ironic sarcasm on disasters\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        // Turn 1 returns noop; Turn 2 (after background pragmatics populates) calls send_sticker.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("pragmatics-wake")
                .whenScenarioStateIs(Scenario.STARTED)
                .withRequestBody(containing("Baked rules"))
                .willSetStateTo("turn-2")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"initial\"}", 100, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("pragmatics-wake")
                .whenScenarioStateIs("turn-2")
                .withRequestBody(containing("Baked rules"))
                .willReturn(toolCallResponse(
                        "send_sticker",
                        "{\"sticker_id\":\"AgAD_cat_1\",\"reply_to_msg_id\":301,\"mark_read\":true}",
                        220, 18, 0, 150, 0.002)));

        RecordingDialogClient dialogClient = new RecordingDialogClient(chatId);
        DialogTurnRunner runner = createRunner(roOps, dialogClient);

        // Turn 1: cold wake without pragmatics yet -> send_sticker MUST NOT be advertised in tools.
        curatorReleaseLatch = new CountDownLatch(1);
        dialogClient.nextMessages = List.of(peerTextMsg(chatId, 300L, "yo"));
        IncomingBurstWebhookPayload burst1 = webhook(chatId, 300L, "yo");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst1, List.of(burst1), () -> false));

        // Background pragmatics curation must have been triggered strictly after sessionStore.put(session),
        // and Turn 1 completed without blocking while curator LLM calls remained gated.
        assertThat(sessionPresentWhenPragmaticsTriggered.get()).isTrue();
        assertThat(sessionStore.peek(chatId)).isPresent();
        CompletableFuture<StyleProfileCuratorService.CurationResult> styleFuture = lastStyleCurationFuture.get();
        CompletableFuture<StickerEmojiPragmaticsService.PragmaticsCurationResult> pragmaticsFuture =
                lastPragmaticsCurationFuture.get();
        assertThat(styleFuture).isNotNull();
        assertThat(pragmaticsFuture).isNotNull();

        // Release gated curator LLM calls and deterministically await both Run 1 & Run 2 completion + eviction.
        curatorReleaseLatch.countDown();
        assertThat(styleFuture.get(15, TimeUnit.SECONDS).outcome())
                .isEqualTo(StyleProfileCuratorService.CurationOutcome.READY);
        StickerEmojiPragmaticsService.PragmaticsCurationResult pragmaticsResult =
                pragmaticsFuture.get(15, TimeUnit.SECONDS);
        assertThat(pragmaticsResult.outcome())
                .isEqualTo(StyleProfileCuratorService.CurationOutcome.READY);
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(roPragmaticsCalls.get()).isEqualTo(1);
        assertThat(pragmaticsRepo.findByChatId(chatId))
                .isPresent()
                .get()
                .extracting(ChatPragmaticsProfile::status)
                .isEqualTo("ready");

        // Turn 2: peer sends a sticker matching sticker_visual_cache + text; wakes cold with curated pragmatics.
        dialogClient.nextMessages = List.of(
                peerTextMsg(chatId, 300L, "yo"),
                new MessageRecord(
                        chatId,
                        301L,
                        chatId,
                        false,
                        "peer",
                        null,
                        "sticker",
                        new MediaMetadata(null, null, "application/x-tgsticker", "💀", 900L, "AgAD_cat_1", "cat_memes", true),
                        null,
                        1_764_330_020L,
                        null,
                        null,
                        List.of(),
                        1_764_330_020L),
                peerTextMsg(chatId, 302L, "staging also died"));
        IncomingBurstWebhookPayload burst2 = webhook(chatId, 302L, "staging also died");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst2, List.of(burst2), () -> false));

        List<JsonNode> dialogRequests = wireMock.getAllServeEvents().stream()
                .map(ServeEvent::getRequest)
                .map(req -> JSON_MAPPER.readTree(req.getBodyAsString()))
                .filter(body -> body.toString().contains("Baked rules"))
                .toList();
        assertThat(dialogRequests).hasSize(2);
        // WireMock returns newest-first: index 1 is Turn 1, index 0 is Turn 2.
        JsonNode turn1Req = dialogRequests.get(1);
        JsonNode turn2Req = dialogRequests.get(0);

        // Turn 1 had NO grounded sticker catalog -> send_sticker omitted from Block 1 tools.
        assertThat(toolNames(turn1Req)).doesNotContain("send_sticker");

        // Turn 2 has grounded sticker catalog -> send_sticker included in Block 1 tools, Block 2 grounded, Block 3 enriched.
        assertThat(toolNames(turn2Req)).contains("send_sticker");
        String turn2Block2 = turn2Req.get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(turn2Block2)
                .doesNotContain("Top emojis:")
                .contains("Emoji pragmatics:\n- ✨: Ironic sarcasm on disasters")
                .contains("Sticker library:\n- AgAD_cat_1 (💀, pack: cat_memes): Wide-eyed gray cat staring blankly - use when: Reacting to cursed prod news");
        String turn2Block3 = turn2Req.get("messages").get(1).get("content").get(0).get("text").asString();
        assertThat(turn2Block3)
                .contains("[media: sticker 💀] [visual_summary: Wide-eyed gray cat staring blankly]");

        // Verify send_sticker call received pacing params & arguments.
        assertThat(dialogClient.sendStickerCalls).hasSize(1);
        RecordedSendStickerCall sent = dialogClient.sendStickerCalls.getFirst();
        assertThat(sent.stickerId()).isEqualTo("AgAD_cat_1");
        assertThat(sent.replyToMsgId()).isEqualTo(301L);
        assertThat(sent.markRead()).isTrue();
        assertThat(sent.patience()).isEqualTo(0.65);
        assertThat(sent.holdInChatSec()).isPositive();
        assertThat(sent.offlineDelaySec()).isPositive();

        // Verify telemetry, metrics, snapshot store, and activity tracker.
        List<TurnTelemetry> rows = telemetryRepo.findRecentByChatId(chatId, 5);
        assertThat(rows.getFirst().terminalAction()).isEqualTo("send_sticker");
        assertThat(rows.getFirst().holdInChatSec()).isEqualTo(sent.holdInChatSec());
        assertThat(rows.getFirst().pacingPatience()).isEqualTo(0.65);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_TURNS_COMPLETED).tag("terminal_action", "send_sticker").counter())
                .isNotNull()
                .satisfies(c -> assertThat(c.count()).isEqualTo(1.0));
        assertThat(snapshotStore.findByChatId(chatId))
                .isPresent()
                .get()
                .extracting(LastPromptSnapshotStore.LastPromptSnapshot::terminalAction)
                .isEqualTo("send_sticker");
        assertThat(activityTracker.activePhase(chatId)).isEmpty();
    }

    @Test
    void failClosedRejectsHallucinatedDisabledAndInvalidStickersWithoutCallingDialogMcp() throws Exception {
        long chatId = 9102L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");

        visualRepo.upsert(new StickerVisualEntry(
                "s_enabled", "pack_a", "👍", false, "Thumbs up cat", "vision-model", NOW, NOW));
        pragmaticsRepo.saveReady(
                chatId,
                JSON_MAPPER.writeValueAsString(List.of(
                        new CuratedStickerEntry("s_enabled", "pack_a", "👍", false, 4, "Quick yes", "chill", false),
                        new CuratedStickerEntry("s_disabled", "pack_a", "🙄", false, 3, "Eye roll", "dry", true))),
                JSON_MAPPER.writeValueAsString(List.of(new CuratedEmojiEntry("👍", 5, "Sincere approval", false))), null,
                7,
                100L,
                "curator-model",
                NOW,
                NOW);

        // Round 1: hallucinated sticker_id
        // Round 2: disabled sticker_id
        // Round 3: invalid reply_to_msg_id <= 0
        // Round 4: valid s_enabled with omitted mark_read (defaults to true)
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("fail-closed-sticker")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("round-2")
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"hallucinated_999\"}", 100, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("fail-closed-sticker")
                .whenScenarioStateIs("round-2")
                .willSetStateTo("round-3")
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"s_disabled\"}", 120, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("fail-closed-sticker")
                .whenScenarioStateIs("round-3")
                .willSetStateTo("round-4")
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"s_enabled\",\"reply_to_msg_id\":0}", 140, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("fail-closed-sticker")
                .whenScenarioStateIs("round-4")
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"s_enabled\"}", 160, 10, 0, 0, null)));

        RecordingDialogClient dialogClient = new RecordingDialogClient(chatId);
        dialogClient.nextMessages = List.of(peerTextMsg(chatId, 400L, "ready?"));
        DialogTurnRunner runner = createRunner(noOpReadOnly(), dialogClient);

        IncomingBurstWebhookPayload burst = webhook(chatId, 400L, "ready?");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        // Only Round 4 reached dialogClient.sendSticker; Rounds 1-3 were rejected fail-closed!
        assertThat(dialogClient.sendStickerCalls).hasSize(1);
        RecordedSendStickerCall sent = dialogClient.sendStickerCalls.getFirst();
        assertThat(sent.stickerId()).isEqualTo("s_enabled");
        assertThat(sent.replyToMsgId()).isNull();
        assertThat(sent.markRead()).isTrue();

        List<TurnTelemetry> rows = telemetryRepo.findRecentByChatId(chatId, 5);
        assertThat(rows.getFirst().terminalAction()).isEqualTo("send_sticker");
        assertThat(rows.getFirst().toolRounds()).isEqualTo(4);

        // Verify Rounds 2-4 received tool error responses for Rounds 1-3 and Block 2 omitted disabled sticker.
        List<ServeEvent> events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(4);
        String latestReqBody = events.getFirst().getRequest().getBodyAsString();
        assertThat(latestReqBody)
                .contains("sticker_id is not in this chat's active grounded Sticker library")
                .contains("reply_to_msg_id must be a positive integer message ID");
        String block2 = JSON_MAPPER.readTree(latestReqBody).get("messages").get(0).get("content").get(1).get("text").asString();
        assertThat(block2)
                .contains("s_enabled")
                .doesNotContain("s_disabled");
    }

    @Test
    void handlesHumanTakeoverSilentAbortAndStickerNotFoundCleanlyOnSendSticker() throws Exception {
        long takeoverChat = 9103L;
        long missingStickerChat = 9104L;
        contactSettingsService.updateSettings(takeoverChat, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(missingStickerChat, List.of("friend"), null, true, null, true, "test");

        String stickersJson = JSON_MAPPER.writeValueAsString(List.of(
                new CuratedStickerEntry("s_ok", "pack_a", "👍", false, 4, "Quick yes", "chill", false)));
        pragmaticsRepo.saveReady(takeoverChat, stickersJson, "[]", null, 4, 100L, "curator-model", NOW, NOW);
        pragmaticsRepo.saveReady(missingStickerChat, stickersJson, "[]", null, 4, 100L, "curator-model", NOW, NOW);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"s_ok\"}", 100, 10, 0, 0, null)));

        // 1. [human_takeover_active] -> silent abort, zeroes focus, records interruption (no error).
        RecordingDialogClient takeoverDialog = new RecordingDialogClient(takeoverChat);
        takeoverDialog.nextMessages = List.of(peerTextMsg(takeoverChat, 500L, "ping"));
        takeoverDialog.nextSendStickerException = new TgCadenceToolException(
                "send_sticker",
                WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                "human_takeover_active",
                "Owner is active",
                "[human_takeover_active] Owner is active");

        DialogTurnRunner takeoverRunner = createRunner(noOpReadOnly(), takeoverDialog);
        focusEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(takeoverChat), takeoverChat, 1, false, null, NOW);
        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(takeoverChat), takeoverChat, NOW))
                .isPositive();

        IncomingBurstWebhookPayload burst1 = webhook(takeoverChat, 500L, "ping");
        takeoverRunner.handle(RunnerFixtures.dialogTurnContext(takeoverChat, burst1, List.of(burst1), () -> false));

        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(takeoverChat), takeoverChat, NOW))
                .isZero();
        assertThat(telemetryRepo.findRecentByChatId(takeoverChat, 5).getFirst().terminalAction())
                .isEqualTo("aborted_human_takeover");
        assertThat(activityTracker.findByChatId(takeoverChat))
                .isPresent()
                .satisfies(act -> {
                    assertThat(act.get().lastInterruption()).contains("human takeover");
                    assertThat(act.get().lastError()).isNull();
                });

        // 2. [sticker_not_found] -> clean write-policy refusal without crashing.
        RecordingDialogClient missingDialog = new RecordingDialogClient(missingStickerChat);
        missingDialog.nextMessages = List.of(peerTextMsg(missingStickerChat, 501L, "ping"));
        missingDialog.nextSendStickerException = new TgCadenceToolException(
                "send_sticker",
                WritePolicyReason.STICKER_NOT_FOUND,
                "sticker_not_found",
                "Unknown sticker_id",
                "[sticker_not_found] Unknown sticker_id");

        DialogTurnRunner missingRunner = createRunner(noOpReadOnly(), missingDialog);
        IncomingBurstWebhookPayload burst2 = webhook(missingStickerChat, 501L, "ping");
        missingRunner.handle(RunnerFixtures.dialogTurnContext(missingStickerChat, burst2, List.of(burst2), () -> false));

        assertThat(telemetryRepo.findRecentByChatId(missingStickerChat, 5).getFirst().terminalAction())
                .isEqualTo("aborted_sticker_not_found");
        assertThat(activityTracker.findByChatId(missingStickerChat))
                .isPresent()
                .satisfies(act -> assertThat(act.get().lastError()).contains("aborted_sticker_not_found"));
    }

    @Test
    void scheduledWakeGatesSendStickerAndColleagueToolpackKeepsSendStickerOptIn() throws Exception {
        long scheduledFriendChat = 9105L;
        long colleagueChat = 9106L;
        contactSettingsService.updateSettings(scheduledFriendChat, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(colleagueChat, List.of("colleague"), null, true, null, true, "test");

        String stickersJson = JSON_MAPPER.writeValueAsString(List.of(
                new CuratedStickerEntry("s_scheduled", "pack_a", "🔥", false, 4, "Hype moment", "hype", false)));
        visualRepo.upsert(new StickerVisualEntry(
                "s_scheduled", "pack_a", "🔥", false, "Animated fire thumbs up", "vision-model", NOW, NOW));
        pragmaticsRepo.saveReady(scheduledFriendChat, stickersJson, "[]", null, 4, 100L, "curator-model", NOW, NOW);
        pragmaticsRepo.saveReady(colleagueChat, stickersJson, "[]", null, 4, 100L, "curator-model", NOW, NOW);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("scheduled-and-colleague")
                .whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("colleague")
                .willReturn(toolCallResponse("send_sticker", "{\"sticker_id\":\"s_scheduled\"}", 100, 10, 0, 0, null)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("scheduled-and-colleague")
                .whenScenarioStateIs("colleague")
                .willReturn(toolCallResponse("noop", "{\"reason\":\"colleague\"}", 100, 10, 0, 0, null)));

        RecordingDialogClient friendDialog = new RecordingDialogClient(scheduledFriendChat);
        friendDialog.nextMessages = List.of(
                new MessageRecord(
                        scheduledFriendChat,
                        601L,
                        scheduledFriendChat,
                        false,
                        "peer",
                        null,
                        "sticker",
                        new MediaMetadata(null, null, "image/webp", "🔥", 800L, "s_scheduled", "pack_a", false),
                        null,
                        1_764_330_000L,
                        null,
                        null,
                        List.of(),
                        1_764_330_000L));
        DialogTurnRunner friendRunner = createRunner(noOpReadOnly(), friendDialog);

        List<WebhookBurstMessage> delayedMsgs = List.of(new WebhookBurstMessage(
                601L, null, "sticker", new MediaMetadata(null, null, "image/webp", "🔥", 800L, "s_scheduled", "pack_a", false),
                null,
                "2026-12-09T14:00:00Z", false, null));
        DialogTurnTrigger.DelayedBurstTrigger delayedTrigger = RunnerFixtures.delayedBurstTrigger(
                1L,
                scheduledFriendChat,
                "http://localhost/mcp/dialog",
                "tok",
                NOW.plusSeconds(600),
                delayedMsgs,
                null);
        DialogTurnContext delayedContext = RunnerFixtures.dialogTurnContext(delayedTrigger, List.of(), () -> false);
        friendRunner.handle(delayedContext);

        assertThat(delayedContext.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        assertThat(friendDialog.sendStickerCalls).hasSize(1);
        assertThat(friendDialog.sendStickerCalls.getFirst().stickerId()).isEqualTo("s_scheduled");

        // Colleague toolpack: send_sticker is omitted from Block 1 tools and Sticker library is omitted from Block 2.
        RecordingDialogClient colleagueDialog = new RecordingDialogClient(colleagueChat);
        colleagueDialog.nextMessages = List.of(peerTextMsg(colleagueChat, 701L, "meeting at 3?"));
        DialogTurnRunner colleagueRunner = createRunner(noOpReadOnly(), colleagueDialog);
        IncomingBurstWebhookPayload colleagueBurst = webhook(colleagueChat, 701L, "meeting at 3?");
        colleagueRunner.handle(RunnerFixtures.dialogTurnContext(colleagueChat, colleagueBurst, List.of(colleagueBurst), () -> false));

        List<ServeEvent> events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(2);
        JsonNode colleagueReq = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());
        JsonNode friendReq = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());

        assertThat(toolNames(friendReq)).contains("send_sticker");
        assertThat(friendReq.get("messages").get(1).get("content").get(0).get("text").asString())
                .contains("[visual_summary: Animated fire thumbs up]");
        assertThat(toolNames(colleagueReq)).doesNotContain("send_sticker");
        assertThat(colleagueReq.get("messages").get(0).get("content").get(1).get("text").asString())
                .doesNotContain("Sticker library:")
                .doesNotContain("s_scheduled");
    }

    private DialogTurnRunner createRunner(TgCadenceReadOnlyOperations roOps, RecordingDialogClient dialogClient) {
        PolicyCatalogProvider catalogProvider = PolicyCatalogProvider.staticCatalog(catalog);
        StyleProfileCuratorService styleCuratorService = new StyleProfileCuratorService(
                stateConfig.chatStyleProfileRepository(jdbi),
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
                Optional<CompletableFuture<CurationResult>> triggered =
                        super.maybeTriggerBackgroundCurationOnColdWake(id, policy, initialProfileOrNull);
                triggered.ifPresent(lastStyleCurationFuture::set);
                return triggered;
            }
        };
        StickerEmojiPragmaticsService pragmaticsService = new StickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                roOps,
                (id, mode, ttl) -> new MintedDialogTokenResponse(
                        id, mode, NOW.plusSeconds(ttl).getEpochSecond(), wireMock.baseUrl() + "/mcp/dialog", "tok"),
                new TgCadenceMediaClient(
                        HttpClient.newHttpClient(),
                        JSON_MAPPER,
                        wireMock.baseUrl(),
                        Duration.ofSeconds(5),
                        1_048_576L),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock,
                StickerEmojiPragmaticsService.DEFAULT_REQUEST_TIMEOUT,
                StickerEmojiPragmaticsService.DEFAULT_MAX_OUTPUT_TOKENS,
                StickerEmojiPragmaticsService.DEFAULT_MAX_VISION_SUMMARIES_PER_RUN,
                StickerEmojiPragmaticsService.DEFAULT_VISION_SUMMARY_TIMEOUT,
                StickerEmojiPragmaticsService.DEFAULT_TOKEN_TTL_SEC,
                StickerEmojiPragmaticsService.defaultContractPrompt(),
                StickerEmojiPragmaticsService.defaultVisionSystemPrompt()) {
            @Override
            public Optional<CompletableFuture<PragmaticsCurationResult>> maybeTriggerBackgroundCurationOnColdWake(
                    long id, ResolvedPolicy policy) {
                sessionPresentWhenPragmaticsTriggered.set(sessionStore.peek(id).isPresent());
                Optional<CompletableFuture<PragmaticsCurationResult>> triggered =
                        super.maybeTriggerBackgroundCurationOnColdWake(id, policy);
                triggered.ifPresent(lastPragmaticsCurationFuture::set);
                return triggered;
            }
        };
        return RunnerFixtures.dialogTurnRunnerBuilder(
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
                        telemetryRepo,
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter((id, mode, ttl) -> new MintedDialogTokenResponse(
                        id, mode, NOW.plusSeconds(ttl).getEpochSecond(), "http://localhost/mcp/dialog", "tok"))
                .tgCadenceReadOnly(roOps)
                .defaultDialogMcpBaseUrl("http://localhost")
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(catalogProvider))
                .contactSettingsService(contactSettingsService)
                .metrics(envoyMetrics)
                .promptSnapshotStore(snapshotStore)
                .activityTracker(activityTracker)
                .styleCuratorService(styleCuratorService)
                .pragmaticsService(pragmaticsService)
                .build();
    }

    private static List<String> toolNames(JsonNode requestBody) {
        List<String> names = new ArrayList<>();
        JsonNode toolsNode = requestBody.get("tools");
        if (toolsNode != null && toolsNode.isArray()) {
            for (JsonNode tool : toolsNode) {
                names.add(tool.get("function").get("name").asString());
            }
        }
        return names;
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder toolCallResponse(
            String toolName,
            String argumentsJson,
            int promptTokens,
            int completionTokens,
            int cacheCreationTokens,
            int cacheReadTokens,
            Double costUsd) {
        String escapedArgs = JSON_MAPPER.writeValueAsString(argumentsJson);
        String costPart = costUsd == null ? "" : ", \"cost\": " + costUsd;
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {
                          "id": "resp-1",
                          "model": "moonshotai/kimi-k3.1-pro",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "tc_1",
                                "type": "function",
                                "function": { "name": "%s", "arguments": %s }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": {
                            "prompt_tokens": %d,
                            "completion_tokens": %d,
                            "cache_creation_input_tokens": %d,
                            "prompt_tokens_details": { "cached_tokens": %d }
                            %s
                          }
                        }
                        """.formatted(
                        toolName,
                        escapedArgs,
                        promptTokens,
                        completionTokens,
                        cacheCreationTokens,
                        cacheReadTokens,
                        costPart));
    }

    private static IncomingBurstWebhookPayload webhook(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Alice",
                "alice",
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-12-09T14:00:00Z", false, null)),
                null,
                false,
                null);
    }

    private static MessageRecord peerTextMsg(long chatId, long msgId, String text) {
        return new MessageRecord(
                chatId,
                msgId,
                chatId,
                false,
                "peer",
                text,
                null,
                null,
                null,
                1_764_330_000L + msgId,
                null,
                null,
                List.of(),
                1_764_330_000L + msgId);
    }

    private static TgCadenceReadOnlyOperations noOpReadOnly() {
        return new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(long id, Integer limit, Long before, Long around, Long after) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private record RecordedSendStickerCall(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec) {}

    private static final class RecordingDialogClient implements DialogClient {
        private final long chatId;
        List<MessageRecord> nextMessages = List.of();
        final List<RecordedSendStickerCall> sendStickerCalls = new ArrayList<>();
        RuntimeException nextSendStickerException;

        RecordingDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            List<MessageRecord> filtered = nextMessages;
            if (afterMsgId != null) {
                filtered = nextMessages.stream().filter(m -> m.msgId() > afterMsgId).toList();
            }
            return McpFixtures.readChatResponse(
                    chatId, "Alice", "alice", "offline", null, false,
                    filtered.isEmpty() ? 0 : 1, false, null, null, filtered, false, null, null);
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
            return new OutboundJobQueuedResponse("queued", "job-msg", 1);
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
            return new OutboundJobQueuedResponse("queued", "job-react", 1);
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
            if (nextSendStickerException != null) {
                RuntimeException ex = nextSendStickerException;
                nextSendStickerException = null;
                throw ex;
            }
            sendStickerCalls.add(new RecordedSendStickerCall(
                    stickerId, replyToMsgId, markRead, patience, holdInChatSec, offlineDelaySec));
            return new OutboundJobQueuedResponse("queued", "job-sticker-1", 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            return new OutboundJobQueuedResponse("queued", "job-edit", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            return new OutboundJobQueuedResponse("queued", "job-del", 1);
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            return new OutboundJobQueuedResponse("queued", "job-read", 1);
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
