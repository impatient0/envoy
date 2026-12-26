package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmResponse;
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
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.MediaFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.StateConfiguration;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies ADR 0005 runner behaviors: 3-mode {@code early_read_before_llm} (plus {@code leave_chat} on
 * {@code noop} and silent abort on {@code [human_takeover_active]}), post-{@code send_message}
 * {@link TurnPacingClassifier} + survival-sampled {@code hold_in_chat_sec}/{@code offline_delay_sec},
 * and cold-start {@code /mcp/ro} {@code get_style_profile(chat_id, max_samples)}.
 */
class DialogTurnRunnerFocusPacingTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private Clock clock;
    private PolicyCatalog catalog;
    private FocusPacingEngine focusEngine;
    private RecordingDialogClient fakeDialog;
    private RecordingReadOnlyClient fakeRo;
    private AtomicInteger pacingClassifyCalls;
    private ContactSettingsService contactSettingsService;
    private DialogTurnRunner runner;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("focus-runner-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        clock = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);
        catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        contactSettingsService.updateSettings(9001L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9002L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9003L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9004L, List.of("client"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9009L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9010L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9011L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(9012L, List.of("friend"), null, true, null, true, "test");
        focusEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> Math.exp(-1.0));
        fakeDialog = new RecordingDialogClient();
        fakeRo = new RecordingReadOnlyClient();
        pacingClassifyCalls = new AtomicInteger();

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);

        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(5));

        TurnPacingClassifier recordingClassifier = new TurnPacingClassifier(
                null,
                com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog),
                JSON_MAPPER,
                com.impatient0.envoy.observability.EnvoyMetrics.noop()) {
            @Override
            public PacingDecision classify(
                    long chatId, List<TurnContextLine> recentTurns, List<String> outgoingBubbles) {
                pacingClassifyCalls.incrementAndGet();
                return super.classify(chatId, recentTurns, outgoingBubbles);
            }
        };

        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                        chatId,
                        mode,
                        clock.instant().plusSeconds(ttlSec).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + chatId + "-" + mode))
                .tgCadenceReadOnly(fakeRo)
                .inboundMediaPipeline(MediaFixtures.stubInboundMediaPipeline(clock))
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(recordingClassifier)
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
    void coldWakeKeepsUnreadPreLlmAndInChatMarksReadAndTrimsHoldOnNoop() throws Exception {
        long chatCold = 9001L;
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"no reply needed\"}")));

        fakeDialog.nextReadChat = readChat(chatCold, List.of("friend"), 1, false,
                List.of(peerMsg(chatCold, 10L, "haha nice")));
        IncomingBurstWebhookPayload coldBurst = webhook(chatCold, List.of("friend"), 1, false,
                List.of(new WebhookBurstMessage(10L, "haha nice", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatCold, coldBurst, List.of(coldBurst), () -> false));

        // 1. Cold wake (daemon_in_chat=false): zero pre-LLM mark_as_read and zero leave_chat on noop (ADR 0020 §2)
        assertThat(fakeDialog.markAsReadCalls).isEmpty();
        assertThat(fakeDialog.leaveChatCalls).isEmpty();
        assertThat(pacingClassifyCalls.get()).isZero();
        assertThat(fakeRo.lastStyleChatId).isEqualTo(chatCold);
        assertThat(fakeRo.lastStyleMaxSamples).isEqualTo(8);

        // 2. Warm in-chat turn (daemon_in_chat=true): pre-LLM mark_as_read runs with start_typing=true and
        //    media_ingestion_speed=1.25; noop trims headroom hold via runner-internal leave_chat(0.0, offlineDelaySec)
        long chatInChat = 9016L;
        contactSettingsService.updateSettings(chatInChat, List.of("friend"), null, true, null, true, "test");
        fakeDialog.nextReadChat = readChat(chatInChat, List.of("friend"), 1, true,
                List.of(peerMsg(chatInChat, 11L, "haha nice")));
        IncomingBurstWebhookPayload inChatBurst = webhook(chatInChat, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(11L, "haha nice", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatInChat, inChatBurst, List.of(inChatBurst), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(1);
        assertThat(fakeDialog.markAsReadCalls.getFirst().upToMsgId()).isEqualTo(11L);
        assertThat(fakeDialog.markAsReadCalls.getFirst().holdInChatSec()).isEqualTo(45.0);
        assertThat(fakeDialog.markAsReadCalls.getFirst().offlineDelaySec()).isPositive();
        assertThat(fakeDialog.markAsReadCalls.getFirst().startTyping()).isTrue();
        assertThat(fakeDialog.markAsReadCalls.getFirst().typingDelaySec()).isCloseTo(1.0, within(1e-6));
        assertThat(fakeDialog.markAsReadCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(fakeDialog.leaveChatCalls).hasSize(1);
        assertThat(fakeDialog.leaveChatCalls.getFirst().afterSec()).isEqualTo(0.0);
        assertThat(fakeDialog.leaveChatCalls.getFirst().offlineDelaySec()).isPositive();
    }

    @Test
    void inChatEarlyReadStartsPreSendTypingWithCharScaledBeatAndCreditsElapsedLlmLatency() throws Exception {
        long chatShortDelay = 9009L;
        long chatLongDelay = 9010L;
        long chatClampedBeat = 9011L;

        // 1. Short LLM delay (800ms) < char-scaled beat (~1.514s for 11 chars) -> typingCreditSec == null
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"on my way!\"}]}")));

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        AtomicReference<Instant> virtualNow = new AtomicReference<>(Instant.parse("2026-12-01T12:00:00Z"));
        AtomicReference<Duration> simulatedLlmLatency = new AtomicReference<>(Duration.ofMillis(800));
        Clock liveClock = new Clock() {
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
                return virtualNow.get();
            }
        };
        LlmRouter timingRouter = LlmFixtures.interceptingRouter(
                buildWireMockLlmProps(),
                Duration.ofSeconds(5),
                (request, delegate) -> {
                    LlmResponse resp = delegate.complete(request);
                    virtualNow.updateAndGet(t -> t.plus(simulatedLlmLatency.get()));
                    return resp;
                });
        DialogTurnRunner liveClockRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> fakeDialog,
                        timingRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        new RunnerProperties(),
                        JSON_MAPPER,
                        liveClock)
                .tokenMinter((cid, mode, ttlSec) -> new MintedDialogTokenResponse(
                        cid,
                        mode,
                        liveClock.instant().plusSeconds(ttlSec).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + cid + "-" + mode))
                .tgCadenceReadOnly(fakeRo)
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(
                        com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog)))
                .contactSettingsService(contactSettingsService)
                .build();

        double jitterMult = 0.85 + 0.30 * Math.exp(-1.0);
        // 11 chars / 25 cps = 0.44s -> clamped to min_ingestion_delay (1.0s); 800ms LLM < 1.0s -> remaining reading_pause_sec = 0.2s, typingCreditSec = null
        double expectedShortIngestion = 1.0;
        fakeDialog.nextReadChat = readChat(chatShortDelay, List.of("friend"), 1, true,
                List.of(peerMsg(chatShortDelay, 77L, "you coming?")));
        IncomingBurstWebhookPayload burstShort = webhook(chatShortDelay, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(77L, "you coming?", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatShortDelay, burstShort, List.of(burstShort), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(1);
        assertThat(fakeDialog.markAsReadCalls.getFirst().startTyping()).isTrue();
        assertThat(fakeDialog.markAsReadCalls.getFirst().typingDelaySec()).isCloseTo(expectedShortIngestion, within(1e-6));
        assertThat(fakeDialog.markAsReadCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(fakeDialog.sendCalls).hasSize(1);
        assertThat(fakeDialog.sendCalls.getFirst().typingCreditSec()).isNull();
        assertThat(fakeDialog.sendCalls.getFirst().readingPauseSec()).isCloseTo(0.2, within(1e-6));
        assertThat(fakeDialog.sendCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));

        // 2. Longer LLM delay (1900ms > 1.0s) -> typingCreditSec == 0.9s, readingPauseSec == 0.0s
        simulatedLlmLatency.set(Duration.ofMillis(1900));
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"on my way!\"}]}")));

        fakeDialog.nextReadChat = readChat(chatLongDelay, List.of("friend"), 1, true,
                List.of(peerMsg(chatLongDelay, 78L, "you coming?")));
        IncomingBurstWebhookPayload burstLong = webhook(chatLongDelay, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(78L, "you coming?", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatLongDelay, burstLong, List.of(burstLong), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(2);
        assertThat(fakeDialog.markAsReadCalls.get(1).typingDelaySec()).isCloseTo(expectedShortIngestion, within(1e-6));
        assertThat(fakeDialog.sendCalls).hasSize(2);
        assertThat(fakeDialog.sendCalls.get(1).typingCreditSec())
                .isNotNull()
                .isCloseTo(0.9, within(1e-6));
        assertThat(fakeDialog.sendCalls.get(1).readingPauseSec()).isCloseTo(0.0, within(1e-6));

        // 3. Longer unread peer message (200 chars -> 8.0s * jitterMult) scales typingDelaySec proportionally (not capped at 4.5s)
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"done\"}")));
        String longText = "a".repeat(200);
        double expectedLongIngestion = (200.0 / 25.0) * jitterMult;
        fakeDialog.nextReadChat = readChat(chatClampedBeat, List.of("friend"), 1, true,
                List.of(peerMsg(chatClampedBeat, 79L, longText)));
        IncomingBurstWebhookPayload burstClamped = webhook(chatClampedBeat, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(79L, longText, null, null, null, "2026-12-01T12:00:00Z", false, null)));

        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatClampedBeat, burstClamped, List.of(burstClamped), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(3);
        assertThat(fakeDialog.markAsReadCalls.get(2).typingDelaySec()).isCloseTo(expectedLongIngestion, within(1e-6));

        // 4. Active non-send outbound job skips early_read_before_llm and surfaces active_outbound_job in Block 4
        long chatActiveJob = 9012L;
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"done\"}")));
        fakeDialog.nextReadChat = McpFixtures.readChatResponse(
                chatActiveJob,
                "Peer",
                "peer",
                "online",
                null,
                false,
                1,
                false,
                null,
                new OutboundJobRecord(
                        "job-inflight-1",
                        chatActiveJob,
                        "mark_as_read",
                        null,
                        null,
                        80L,
                        true,
                        null,
                        "in_progress",
                        List.of(),
                        null,
                        0L,
                        0L),
                null,
                List.of(peerMsg(chatActiveJob, 80L, "ping")),
                false,
                null,
                null,
                true,
                null);
        IncomingBurstWebhookPayload burstActiveJob = webhook(chatActiveJob, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(80L, "ping", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatActiveJob, burstActiveJob, List.of(burstActiveJob), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(3);
        wireMock.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("active_outbound_job:"))
                .withRequestBody(containing("job-inflight-1"))
                .withRequestBody(containing("in_progress")));

        // 5. Positive settleElapsedSec on in-chat burst deducts from ingestionSec down to 0.0 (ADR 0020 §2).
        long chatCredited = 9014L;
        long chatFloored = 9015L;
        contactSettingsService.updateSettings(chatCredited, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(chatFloored, List.of("friend"), null, true, null, true, "test");
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"got it\"}]}")));

        String seventyChars = "x".repeat(70); // 70 / 25 = 2.8s * jitterMult = ~2.689s
        double expectedSeventyIngestion = (70.0 / 25.0) * jitterMult;
        double expectedSeventyDelay = expectedSeventyIngestion - 1.5;
        fakeDialog.nextReadChat = readChat(chatCredited, List.of("friend"), 1, true,
                List.of(peerMsg(chatCredited, 80L, seventyChars)));
        IncomingBurstWebhookPayload burstCredited = new IncomingBurstWebhookPayload(
                "peer_message", chatCredited, "Peer", "peer", 1,
                List.of(new WebhookBurstMessage(80L, seventyChars, null, null, null, "2026-12-01T12:00:00Z", false, null)),
                null, true, null, 1.5);
        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatCredited, burstCredited, List.of(burstCredited), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(4);
        assertThat(fakeDialog.markAsReadCalls.get(3).typingDelaySec()).isCloseTo(expectedSeventyDelay, within(1e-6));
        assertThat(fakeDialog.sendCalls).hasSize(3);
        assertThat(fakeDialog.sendCalls.get(2).typingCreditSec()).isCloseTo(1.9 - expectedSeventyDelay, within(1e-6));
        assertThat(fakeDialog.sendCalls.get(2).readingPauseSec()).isCloseTo(0.0, within(1e-6));

        // Large settleElapsedSec (4.5s > 1.0s) clamps typingDelaySec to 0.0 (no artificial 0.5s floor).
        fakeDialog.nextReadChat = readChat(chatFloored, List.of("friend"), 1, true,
                List.of(peerMsg(chatFloored, 81L, "you coming?")));
        IncomingBurstWebhookPayload burstFloored = new IncomingBurstWebhookPayload(
                "peer_message", chatFloored, "Peer", "peer", 1,
                List.of(new WebhookBurstMessage(81L, "you coming?", null, null, null, "2026-12-01T12:00:00Z", false, null)),
                null, true, null, 4.5);
        liveClockRunner.handle(RunnerFixtures.dialogTurnContext(chatFloored, burstFloored, List.of(burstFloored), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(5);
        assertThat(fakeDialog.markAsReadCalls.get(4).typingDelaySec()).isCloseTo(0.0, within(1e-6));
    }

    private LlmProperties buildWireMockLlmProps() {
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);
        return llmProps;
    }

    @Test
    void earlyReadSkipsDangerousMediaAndAbortsSilentlyOnTakeoverBeforeLlm() throws Exception {
        // 1. Dangerous .exe media on friend -> pre-LLM short-circuit, ZERO mark_as_read, ZERO LLM calls
        long chatDanger = 9002L;
        MessageRecord exe = new MessageRecord(
                chatDanger, 20L, chatDanger, false, "peer", "run this", "document",
                McpFixtures.mediaMetadata(null, "bad.exe", "application/x-msdownload", null, 1024L),
                null, clock.instant().getEpochSecond(), null, null, List.of(), clock.instant().getEpochSecond());
        fakeDialog.nextReadChat = readChat(chatDanger, List.of("friend"), 1, false, List.of(exe));
        IncomingBurstWebhookPayload exeBurst = webhook(chatDanger, List.of("friend"), 1, false,
                List.of(new WebhookBurstMessage(20L, "run this", "document", exe.mediaMeta(), null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatDanger, exeBurst, List.of(exeBurst), () -> false));

        assertThat(fakeDialog.markAsReadCalls).isEmpty();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // 2. [human_takeover_active] on in-chat pre-LLM mark_as_read -> silent abort BEFORE LLM, zero focus
        long chatTakeover = 9003L;
        focusEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(chatTakeover), chatTakeover, 2, true, null, clock.instant());
        assertThat(focusEngine.currentFocus(
                        contactSettingsService.resolvePolicy(chatTakeover), chatTakeover, clock.instant()))
                .isPositive();

        fakeDialog.throwTakeoverOnMarkAsRead = true;
        fakeDialog.nextReadChat = readChat(chatTakeover, List.of("friend"), 1, true,
                List.of(peerMsg(chatTakeover, 21L, "hey")));
        IncomingBurstWebhookPayload takeoverBurst = webhook(chatTakeover, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(21L, "hey", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatTakeover, takeoverBurst, List.of(takeoverBurst), () -> false));

        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
        assertThat(focusEngine.currentFocus(
                        contactSettingsService.resolvePolicy(chatTakeover), chatTakeover, clock.instant()))
                .isZero();
    }

    @Test
    void expandsInChatHeadroomForLongMediaAndPassesFullReadingPauseOnColdWake() throws Exception {
        long chatVoiceInChat = 9017L;
        long chatColdText = 9018L;
        contactSettingsService.updateSettings(chatVoiceInChat, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(chatColdText, List.of("friend"), null, true, null, true, "test");
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"heard you!\"}],\"mark_read\":true}")));

        // 90s voice note (exceeds friend's? No, friend voice max_duration_sec=180s) -> 90/1.25 * jitterMult = ~69.146s
        // In-chat headroom expands dynamically to ingestionSec + 30s (~99.146s > 45s baseline)
        double jitterMult = 0.85 + 0.30 * Math.exp(-1.0);
        double expectedVoiceIngestion = (90.0 / 1.25) * jitterMult;
        MessageRecord voiceMsg = new MessageRecord(
                chatVoiceInChat, 50L, chatVoiceInChat, false, "peer", null, "voice",
                McpFixtures.mediaMetadata(90.0, "vn.ogg", "audio/ogg", null, 50_000L),
                null, clock.instant().getEpochSecond(), null, null, List.of(), clock.instant().getEpochSecond());
        fakeDialog.nextReadChat = readChat(chatVoiceInChat, List.of("friend"), 1, true, List.of(voiceMsg));
        IncomingBurstWebhookPayload voiceBurst = webhook(chatVoiceInChat, List.of("friend"), 1, true,
                List.of(new WebhookBurstMessage(50L, null, "voice", voiceMsg.mediaMeta(), null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatVoiceInChat, voiceBurst, List.of(voiceBurst), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(1);
        assertThat(fakeDialog.markAsReadCalls.getFirst().holdInChatSec())
                .isCloseTo(expectedVoiceIngestion + 30.0, within(1e-6));
        assertThat(fakeDialog.markAsReadCalls.getFirst().typingDelaySec())
                .isCloseTo(expectedVoiceIngestion, within(1e-6));
        assertThat(fakeDialog.sendCalls).hasSize(1);
        assertThat(fakeDialog.sendCalls.getFirst().readingPauseSec())
                .isCloseTo(expectedVoiceIngestion, within(1e-6));
        assertThat(fakeDialog.sendCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));

        // Cold wake with 100 chars -> no pre-LLM mark_as_read; full ingestionSec (~3.841s) passed as reading_pause_sec
        String hundredChars = "b".repeat(100);
        double expectedColdIngestion = (100.0 / 25.0) * jitterMult;
        fakeDialog.nextReadChat = readChat(chatColdText, List.of("friend"), 1, false,
                List.of(peerMsg(chatColdText, 51L, hundredChars)));
        IncomingBurstWebhookPayload coldBurst = webhook(chatColdText, List.of("friend"), 1, false,
                List.of(new WebhookBurstMessage(51L, hundredChars, null, null, null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatColdText, coldBurst, List.of(coldBurst), () -> false));

        assertThat(fakeDialog.markAsReadCalls).hasSize(1);
        assertThat(fakeDialog.sendCalls).hasSize(2);
        assertThat(fakeDialog.sendCalls.get(1).readingPauseSec()).isCloseTo(expectedColdIngestion, within(1e-6));
        assertThat(fakeDialog.sendCalls.get(1).mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(fakeDialog.sendCalls.get(1).typingCreditSec()).isNull();
    }

    @Test
    void clientInChatOnlyGatingAndPostSendMessageSurvivalHoldInjection() throws Exception {
        long chatClient = 9004L;
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"sure, what time?\"}],\"mark_read\":true}")));

        // Cold-start client (daemon_in_chat=false): in_chat_only MUST NOT call pre-LLM mark_as_read
        fakeDialog.nextReadChat = readChat(chatClient, List.of("client"), 1, false,
                List.of(peerMsg(chatClient, 30L, "can we meet tomorrow?")));
        IncomingBurstWebhookPayload coldBurst = webhook(chatClient, List.of("client"), 1, false,
                List.of(new WebhookBurstMessage(30L, "can we meet tomorrow?", null, null, null, "2026-12-01T12:00:00Z", false, null)));

        runner.handle(RunnerFixtures.dialogTurnContext(chatClient, coldBurst, List.of(coldBurst), () -> false));

        assertThat(fakeDialog.markAsReadCalls).isEmpty();
        assertThat(fakeDialog.leaveChatCalls).isEmpty();
        assertThat(pacingClassifyCalls.get()).isEqualTo(1);
        assertThat(fakeDialog.sendCalls).hasSize(1);
        SendCall call = fakeDialog.sendCalls.getFirst();
        assertThat(call.bubbles()).containsExactly(OutboundBubble.plain("sure, what time?"));
        // Deterministic baseline: '?' -> dwell=HIGH (+0.60 boost), patience=NORMAL (preserves policy 0.65)
        assertThat(call.patience()).isEqualTo(0.65);
        assertThat(call.holdInChatSec()).isNotNull().isGreaterThan(8.0);
        assertThat(call.offlineDelaySec()).isNotNull().isPositive();
    }

    private MessageRecord peerMsg(long chatId, long msgId, String text) {
        long ts = clock.instant().getEpochSecond();
        return new MessageRecord(
                chatId, msgId, chatId, false, "peer", text, null, null, null, ts, null, null, List.of(), ts);
    }

    private static ReadChatResponse readChat(
            long chatId, List<String> ignoredTags, int unread, boolean daemonInChat, List<MessageRecord> messages) {
        return McpFixtures.readChatResponse(
                chatId, "Peer", "peer", "online", null, false, unread, false, null,
                null, null, messages, false, null, null, daemonInChat, null);
    }

    private static IncomingBurstWebhookPayload webhook(
            long chatId, List<String> ignoredTags, int unread, boolean daemonInChat, List<WebhookBurstMessage> messages) {
        return StateWebhookFixtures.incomingBurst(
                "peer_message", chatId, "Peer", "peer", unread, messages, null, daemonInChat, null);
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
                              "content": null,
                              "tool_calls": [{
                                "id": "call_1",
                                "type": "function",
                                "function": { "name": "%s", "arguments": "%s" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 100, "completion_tokens": 20 }
                        }
                        """.formatted(toolName, escapedArgs));
    }

    private record MarkAsReadCall(
            long upToMsgId,
            Double holdInChatSec,
            Double offlineDelaySec,
            Boolean startTyping,
            Double typingDelaySec,
            Double mediaIngestionSpeed) {}
    private record LeaveChatCall(Double afterSec, Double offlineDelaySec) {}
    private record SendCall(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {}

    private static final class RecordingReadOnlyClient implements TgCadenceReadOnlyOperations {
        Long lastStyleChatId;
        Integer lastStyleMaxSamples;

        @Override
        public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
            return new InboxStatusResponse("offline", false, null, List.of(), null);
        }

        @Override
        public ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<StyleProfile> getStyleProfile(
                long chatId,
                Integer lookbackDays,
                Integer maxSamples,
                Integer maxPromptGapSec,
                Integer maxExchangeTurns) {
            this.lastStyleChatId = chatId;
            this.lastStyleMaxSamples = maxSamples;
            return Optional.of(new StyleProfile(
                    10,
                    2L,
                    List.of("casual"),
                    List.of(),
                    new StyleMetrics(1.0, 2, 1.0, 0.0, 0.0, 0.0, 0.0),
                    List.of(new StyleCandidateSnippet(
                            "s1",
                            "reply",
                            List.of(
                                    McpFixtures.styleCandidateMessage(1L, "peer", 1_764_310_000L, "hey", null, null, null, List.of()),
                                    McpFixtures.styleCandidateMessage(2L, "owner", 1_764_310_010L, "yo", null, null, null, List.of()))))));
        }
    }

    private static final class RecordingDialogClient implements DialogClient {
        ReadChatResponse nextReadChat;
        boolean throwTakeoverOnMarkAsRead;
        final List<MarkAsReadCall> markAsReadCalls = new ArrayList<>();
        final List<LeaveChatCall> leaveChatCalls = new ArrayList<>();
        final List<SendCall> sendCalls = new ArrayList<>();

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            return nextReadChat;
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            return new SearchChatHistoryResponse(nextReadChat.chatId(), query, List.of());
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
            sendCalls.add(new SendCall(
                    bubbles,
                    markRead,
                    patience,
                    holdInChatSec,
                    offlineDelaySec,
                    typingCreditSec,
                    readingPauseSec,
                    mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-send", 1);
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
            return new OutboundJobQueuedResponse("queued", "job-sticker", 1);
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
            if (throwTakeoverOnMarkAsRead) {
                throw new TgCadenceToolException(
                        "mark_as_read",
                        WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                        "human_takeover_active",
                        "Human active",
                        "[human_takeover_active] Human active");
            }
            markAsReadCalls.add(
                    new MarkAsReadCall(
                            upToMsgId,
                            holdInChatSec,
                            offlineDelaySec,
                            startTyping,
                            typingDelaySec,
                            mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-read", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            leaveChatCalls.add(new LeaveChatCall(afterSec, offlineDelaySec));
            return new LeaveChatResponse("scheduled", nextReadChat.chatId(), true);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", nextReadChat.chatId(), 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return new OutboundJobRecord(jobId, nextReadChat.chatId(), "send_message", List.of(), null, null, true, 0.7, "sent", List.of(1L), null, 0L, 0L);
        }

        @Override
        public void close() {}
    }
}
