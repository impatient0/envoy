package com.impatient0.envoy.observability;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.MediaFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.LlmUrgencyClassifier;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.scheduler.WakeUrgency;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class EnvoyMetricsAndTelemetryTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Set<String> FORBIDDEN_HIGH_CARDINALITY_TAGS =
            Set.of("chat_id", "display_name", "username", "session_key");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private Clock clock;
    private PolicyCatalog catalog;
    private TurnTelemetryRepository telemetryRepo;
    private ScheduledWakeRepository wakeRepo;
    private ContactSettingsService contactSettingsService;
    private SimpleMeterRegistry meterRegistry;
    private EnvoyMetrics envoyMetrics;
    private LlmRouter llmRouter;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("metrics-telemetry.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);

        clock = Clock.fixed(Instant.parse("2026-12-02T14:00:00Z"), ZoneOffset.UTC);
        catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        contactSettingsService.updateSettings(7701L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(7702L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(7703L, List.of("friend"), null, true, null, true, "test");

        meterRegistry = new SimpleMeterRegistry();
        envoyMetrics = new EnvoyMetrics(meterRegistry);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);

        llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void dialogTurnRunnerPersistsV5TelemetryAndRecordsLowCardinalityMetersAcrossTurnTypes() throws Exception {
        FocusPacingEngine focusEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> Math.exp(-1.0));
        TurnPacingClassifier pacingClassifier = new TurnPacingClassifier(
                null, PolicyCatalogProvider.staticCatalog(catalog), JSON_MAPPER, envoyMetrics) {
            @Override
            public PacingDecision classify(
                    long chatId, List<TurnContextLine> recentTurns, List<String> outgoingBubbles) {
                PacingDecision decision = new PacingDecision(Level.HIGH, Level.LOW, true);
                envoyMetrics.recordPacingClassification(decision);
                return decision;
            }
        };

        StubDialogClient dialogClient = new StubDialogClient();
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(catalog),
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> dialogClient,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, name) -> {},
                        new StateConfiguration().directiveRepository(new StateConfiguration().jdbi(dataSource)),
                        new StateConfiguration().surfacedAbortRepository(new StateConfiguration().jdbi(dataSource)),
                        new StateConfiguration().shadowDraftRepository(new StateConfiguration().jdbi(dataSource)),
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                        chatId,
                        mode,
                        clock.instant().plusSeconds(ttlSec).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + chatId))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(pacingClassifier)
                .contactSettingsService(contactSettingsService)
                .inboundMediaPipeline(MediaFixtures.stubInboundMediaPipeline(clock))
                .metrics(envoyMetrics)
                .build();

        // 1. Multi-round send_message turn (read_chat -> send_message = 2 rounds) with OpenRouter cost + reasoning tokens.
        AtomicInteger callSeq = new AtomicInteger();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("\"read_chat\""))
                .inScenario("two-round")
                .whenScenarioStateIs("Started")
                .willSetStateTo("Round2")
                .willReturn(openRouterToolResponse("read_chat", "{\"limit\":10}", 120, 15, 40, 8, 0.0015)));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("two-round")
                .whenScenarioStateIs("Round2")
                .willReturn(openRouterToolResponse("send_message", "{\"bubbles\":[{\"text\":\"on it!\"}]}", 150, 22, 80, 11, 0.0027)));

        long ts = clock.instant().getEpochSecond();
        dialogClient.nextReadChat = McpFixtures.readChatResponse(
                7701L, "Alex", "alex", "online", null, false, 1, false, null,
                null, null,
                List.of(new MessageRecord(7701L, 10L, 7701L, false, "peer", "hey?", null, null, null, ts, null, null, List.of(), ts)),
                false, null, null, false, null);
        IncomingBurstWebhookPayload sendBurst = StateWebhookFixtures.incomingBurst(
                "peer_message", 7701L, "Alex", "alex", 1,
                List.of(new WebhookBurstMessage(10L, "hey?", null, null, null, "2026-12-02T14:00:00Z", false, null)),
                null, false, null);

        runner.handle(RunnerFixtures.dialogTurnContext(7701L, sendBurst, List.of(sendBurst), () -> false));

        List<TurnTelemetry> sendRows = telemetryRepo.findRecentByChatId(7701L, 5);
        assertThat(sendRows).hasSize(1);
        TurnTelemetry sendRow = sendRows.getFirst();
        assertThat(sendRow.terminalAction()).isEqualTo("send_message");
        assertThat(sendRow.executedActionsJson()).isEqualTo("[\"send_message\"]");
        assertThat(sendRow.toolRounds()).isEqualTo(2);
        assertThat(sendRow.reasoningTokens()).isEqualTo(19);
        assertThat(sendRow.costUsd()).isCloseTo(0.0042, offset(1e-6));
        assertThat(sendRow.focusAfter()).isNotNull().isPositive();
        assertThat(sendRow.holdInChatSec()).isNotNull().isPositive();
        assertThat(sendRow.pacingDwell()).isEqualTo("high");
        assertThat(sendRow.pacingPatience()).isEqualTo(0.25);
        assertThat(sendRow.pacingLlmClassified()).isEqualTo(Boolean.TRUE);

        // 2. send_reaction turn: holdInChatSec & pacingPatience set, pacingDwell & pacingLlmClassified null.
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(openRouterToolResponse("send_reaction", "{\"msg_id\":11,\"emoji\":\"👍\"}", 90, 10, 50, 0, 0.0005)));
        dialogClient.nextReadChat = McpFixtures.readChatResponse(
                7702L, "Sam", "sam", "online", null, false, 1, false, null,
                null, null,
                List.of(new MessageRecord(7702L, 11L, 7702L, false, "peer", "cool", null, null, null, ts, null, null, List.of(), ts)),
                false, null, null, false, null);
        IncomingBurstWebhookPayload reactBurst = StateWebhookFixtures.incomingBurst(
                "peer_message", 7702L, "Sam", "sam", 1,
                List.of(new WebhookBurstMessage(11L, "cool", null, null, null, "2026-12-02T14:00:00Z", false, null)),
                null, false, null);
        runner.handle(RunnerFixtures.dialogTurnContext(7702L, reactBurst, List.of(reactBurst), () -> false));

        TurnTelemetry reactRow = telemetryRepo.findRecentByChatId(7702L, 5).getFirst();
        assertThat(reactRow.terminalAction()).isEqualTo("send_reaction");
        assertThat(reactRow.executedActionsJson()).isEqualTo("[\"send_reaction\"]");
        assertThat(reactRow.toolRounds()).isEqualTo(1);
        assertThat(reactRow.holdInChatSec()).isNotNull().isPositive();
        assertThat(reactRow.pacingDwell()).isNull();
        assertThat(reactRow.pacingPatience()).isNotNull().isCloseTo(0.65, offset(1e-6));
        assertThat(reactRow.pacingLlmClassified()).isNull();

        // 3. Pre-LLM escalation short-circuit (oversized video): all V5 focus/pacing/cost fields stay null/0.
        MediaMetadata bigVideo = McpFixtures.mediaMetadata(120.0, "big.mp4", "video/mp4", null, 99_000_000L);
        dialogClient.nextReadChat = McpFixtures.readChatResponse(
                7703L, "Pat", "pat", "online", null, false, 1, false, null,
                null, null,
                List.of(new MessageRecord(7703L, 12L, 7703L, false, "peer", "", "video", bigVideo, null, ts, null, null, List.of(), ts)),
                false, null, null, false, null);
        IncomingBurstWebhookPayload mediaBurst = StateWebhookFixtures.incomingBurst(
                "peer_message", 7703L, "Pat", "pat", 1,
                List.of(new WebhookBurstMessage(12L, "", "video", bigVideo, null, "2026-12-02T14:00:00Z", false, null)),
                null, false, null);
        runner.handle(RunnerFixtures.dialogTurnContext(7703L, mediaBurst, List.of(mediaBurst), () -> false));

        TurnTelemetry escRow = telemetryRepo.findRecentByChatId(7703L, 5).getFirst();
        assertThat(escRow.terminalAction()).isEqualTo("escalate_to_owner");
        assertThat(escRow.executedActionsJson()).isEqualTo("[\"escalate_to_owner\"]");
        assertThat(escRow.costUsd()).isNull();
        assertThat(escRow.reasoningTokens()).isZero();
        assertThat(escRow.toolRounds()).isZero();
        assertThat(escRow.focusAfter()).isNull();
        assertThat(escRow.holdInChatSec()).isNull();
        assertThat(escRow.pacingDwell()).isNull();
        assertThat(escRow.pacingPatience()).isNull();
        assertThat(escRow.pacingLlmClassified()).isNull();

        // Verify Micrometer counters/timers and zero high-cardinality/PII tags.
        Counter completedSend = meterRegistry.find(EnvoyMetrics.METRIC_TURNS_COMPLETED)
                .tag("terminal_action", "send_message")
                .counter();
        assertThat(completedSend).isNotNull();
        assertThat(completedSend.count()).isEqualTo(1.0);

        Counter completedEsc = meterRegistry.find(EnvoyMetrics.METRIC_TURNS_COMPLETED)
                .tag("terminal_action", "escalate_to_owner")
                .counter();
        assertThat(completedEsc).isNotNull();
        assertThat(completedEsc.count()).isEqualTo(1.0);

        Timer latencyTimer = meterRegistry.find(EnvoyMetrics.METRIC_LLM_TURN_LATENCY)
                .tag("terminal_action", "send_message")
                .timer();
        assertThat(latencyTimer).isNotNull();
        assertThat(latencyTimer.count()).isEqualTo(1L);
        assertThat(latencyTimer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(0.0);

        Counter reasoningCounter = meterRegistry.find(EnvoyMetrics.METRIC_LLM_TOKENS_REASONING)
                .tag("terminal_action", "send_message")
                .counter();
        assertThat(reasoningCounter).isNotNull();
        assertThat(reasoningCounter.count()).isEqualTo(19.0);

        Counter costUsdCounter = meterRegistry.find(EnvoyMetrics.METRIC_LLM_COST_USD)
                .tag("terminal_action", "send_message")
                .counter();
        assertThat(costUsdCounter).isNotNull();
        assertThat(costUsdCounter.count()).isCloseTo(0.0042, offset(1e-6));

        assertNoForbiddenTags(meterRegistry);
    }

    @Test
    void classifiersAndWakeLifecycleRecordExpectedLowCardinalityMeters() {
        PolicyCatalog.Defaults d = catalog.defaults();
        PolicyCatalog.Defaults.SemanticClassifier sc = d.semanticClassifier();
        PolicyCatalog enabledCatalog = new PolicyCatalog(
                d.withSemanticClassifier(new PolicyCatalog.Defaults.SemanticClassifier(
                        "moonshotai/kimi-k3.1-pro",
                        Duration.ofSeconds(2),
                        sc.maxTokens(),
                        true,
                        true,
                        Duration.ofMillis(250),
                        sc.dwellBoosts(),
                        sc.patienceValues())),
                catalog.toolpacks(),
                catalog.primaryProfiles(),
                catalog.modifiers(),
                catalog.chatOverrides());
        PolicyCatalogProvider catalogProvider = PolicyCatalogProvider.staticCatalog(enabledCatalog);

        TurnPacingClassifier pacingClassifier = new TurnPacingClassifier(
                llmRouter, catalogProvider, JSON_MAPPER, envoyMetrics);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"id":"p1","model":"m","choices":[{"message":{"role":"assistant","content":"{\\"dwell\\":\\"high\\",\\"patience\\":\\"low\\"}"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}
                                """)));
        TurnPacingClassifier.PacingDecision pacing = pacingClassifier.classify(
                7701L, List.of(), List.of("see you at 6?"));
        assertThat(pacing.llmClassified()).isTrue();

        // Also verify timeout fallback records llm_classified=false counter
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withFixedDelay(600)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{}")));
        TurnPacingClassifier.PacingDecision fallbackPacing = pacingClassifier.classify(
                7701L, List.of(), List.of("ok"));
        assertThat(fallbackPacing.llmClassified()).isFalse();
        assertThat(fallbackPacing.dwell()).isEqualTo(TurnPacingClassifier.Level.LOW);

        LlmUrgencyClassifier urgencyClassifier = new LlmUrgencyClassifier(llmRouter, catalogProvider, envoyMetrics);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"id":"u1","model":"m","choices":[{"message":{"role":"assistant","content":"URGENT"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":1}}
                                """)));
        WakeUrgency urgency = urgencyClassifier.classify(
                7701L,
                List.of(new WebhookBurstMessage(1L, "waiting outside!", null, null, null, "2026-12-02T14:00:00Z", false, null)));
        assertThat(urgency).isEqualTo(WakeUrgency.URGENT);

        SchedulerProperties schedProps = new SchedulerProperties();
        schedProps.setEnabled(true);
        DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
        ScheduledWakeService.WakeupScheduler manualWakeup = new ScheduledWakeService.WakeupScheduler() {
            @Override
            public void kickNow(Runnable task) {}

            @Override
            public void scheduleOnce(Instant wakeAt, Duration delay, Runnable task) {}
        };
        try (ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedProps,
                        PolicyResolver.forStaticCatalog(enabledCatalog),
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        SchedulerFixtures.focusPacingEngine(enabledCatalog),
                        SchedulerFixtures.macroAvailabilityPlanner(catalogProvider, new RunnerProperties()),
                        urgencyClassifier,
                        new TgCadenceMcpProperties(
                                "http://127.0.0.1:8765", "ctrl", "ro", Duration.ofSeconds(1), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .wakeupScheduler(manualWakeup)
                .contactSettingsService(contactSettingsService)
                .metrics(envoyMetrics)
                .build()) {
            wakeService.scheduleProactiveWake(7701L, "mission:m1", clock.instant().minusSeconds(5), clock.instant().minusSeconds(5), "normal", null, null, "{}");
            assertThat(wakeService.pollDueWakes()).isEqualTo(1);
            wakeService.scheduleProactiveWake(7701L, "mission:m2", clock.instant().plusSeconds(300), clock.instant().plusSeconds(300), "normal", null, null, "{}");
            assertThat(wakeService.cancelPendingProactiveWakes(7701L)).isEqualTo(1);
        } finally {
            coordinator.close();
        }

        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_CLASSIFIER_PACING)
                .tag("dwell", "high")
                .tag("patience", "low")
                .tag("llm_classified", "true")
                .counter()
                .count()).isEqualTo(1.0);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_CLASSIFIER_PACING)
                .tag("dwell", "low")
                .tag("patience", "normal")
                .tag("llm_classified", "false")
                .counter()
                .count()).isEqualTo(1.0);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_CLASSIFIER_URGENCY)
                .tag("urgency", "urgent")
                .counter()
                .count()).isEqualTo(1.0);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_WAKES_LIFECYCLE)
                .tag("event", "scheduled")
                .counter()
                .count()).isEqualTo(2.0);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_WAKES_LIFECYCLE)
                .tag("event", "dispatched")
                .counter()
                .count()).isEqualTo(1.0);
        assertThat(meterRegistry.find(EnvoyMetrics.METRIC_WAKES_LIFECYCLE)
                .tag("event", "cancelled")
                .counter()
                .count()).isEqualTo(1.0);

        assertNoForbiddenTags(meterRegistry);
    }

    private static void assertNoForbiddenTags(SimpleMeterRegistry registry) {
        for (Meter meter : registry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertThat(FORBIDDEN_HIGH_CARDINALITY_TAGS)
                        .as("Meter %s must not contain forbidden high-cardinality/PII tag %s", meter.getId().getName(), tag.getKey())
                        .doesNotContain(tag.getKey());
            }
        }
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder openRouterToolResponse(
            String toolName,
            String argsJson,
            int promptTokens,
            int completionTokens,
            int cachedTokens,
            int reasoningTokens,
            double costUsd) {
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
                          "usage": {
                            "prompt_tokens": %d,
                            "completion_tokens": %d,
                            "prompt_tokens_details": { "cached_tokens": %d },
                            "completion_tokens_details": { "reasoning_tokens": %d },
                            "cost": %s
                          }
                        }
                        """.formatted(toolName, escapedArgs, promptTokens, completionTokens, cachedTokens, reasoningTokens, costUsd));
    }

    private static final class StubDialogClient implements DialogClient {
        ReadChatResponse nextReadChat;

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
            return new OutboundJobQueuedResponse("queued", "job-read", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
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
