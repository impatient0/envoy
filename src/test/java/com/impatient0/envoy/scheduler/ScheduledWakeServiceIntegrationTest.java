package com.impatient0.envoy.scheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.HumanTakeoverWebhookPayload;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.PeerMessageWebhookPayload;
import com.impatient0.envoy.webhook.TgCadenceWebhookController;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.impatient0.envoy.webhook.WebhookProperties;
import com.impatient0.envoy.webhook.WebhookSignatureVerifier;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class ScheduledWakeServiceIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final String WEBHOOK_SECRET = "sched-test-secret";

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private ScheduledWakeRepository wakeRepo;
    private CacheSessionStore sessionStore;
    private MutableClock clock;
    private BlockingQueue<DialogTurnContext> dispatchedTurns;
    private DialogActorCoordinator coordinator;
    private SchedulerProperties schedulerProps;
    private AtomicReference<PolicyCatalog> catalogRef;
    private PolicyCatalogProvider catalogProvider;
    private PolicyResolver policyResolver;
    private LlmRouter llmRouter;
    private LlmUrgencyClassifier urgencyClassifier;
    private FocusPacingEngine focusPacingEngine;
    private ContactSettingsService contactSettingsService;
    private ScheduledWakeService wakeService;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("scheduler-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);

        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog initial = PolicyFixtures.withDefaults(
                base,
                PolicyFixtures.defaultsBuilder(base.defaults())
                        .availabilityJitter(Duration.ZERO)
                        .urgentMinDelay(Duration.ofSeconds(10))
                        .urgentMaxDelay(Duration.ofSeconds(10))
                        .build());
        catalogRef = new AtomicReference<>(initial);
        catalogProvider = new PolicyCatalogProvider() {
            @Override
            public PolicyCatalog current() {
                return catalogRef.get();
            }

            @Override
            public ReloadResult reload() {
                return ReloadResult.success(false, catalogRef.get(), clock.instant());
            }
        };
        policyResolver = new PolicyResolver(catalogProvider);
        sessionStore = new CacheSessionStore();
        clock = new MutableClock(Instant.parse("2026-11-28T00:30:00Z")); // 03:30 +03:00 (quiet hours!)

        dispatchedTurns = new LinkedBlockingQueue<>();
        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
            dispatchedTurns.add(ctx);
        });

        schedulerProps = new SchedulerProperties();
        schedulerProps.setTokenTtlSec(900);

        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);
        llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(20));
        urgencyClassifier = SchedulerFixtures.llmUrgencyClassifier(llmRouter, catalogProvider);
        focusPacingEngine = new FocusPacingEngine(catalogProvider, () -> 1.0);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, base, JSON_MAPPER, clock);

        wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        sessionStore,
                        wakeRepo,
                        coordinator,
                        focusPacingEngine,
                        new MacroAvailabilityPlanner(catalogProvider, runnerProps, () -> 1.0),
                        urgencyClassifier,
                        new TgCadenceMcpProperties(
                                "http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .build();
    }

    @AfterEach
    void tearDown() {
        if (wakeService != null) {
            wakeService.close();
        }
        if (coordinator != null) {
            coordinator.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void persistsColdStartBurstCoalescesFollowUpAndBypassesOnActiveConversation() throws Exception {
        long chatId = 1001L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");

        // 1. Cold-start friend burst at 03:30 +03:00 -> clamped to 10:00 +03:00 (07:00Z)
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 1L, "hey"))).isTrue();
        assertThat(dispatchedTurns).isEmpty();

        List<ScheduledWake> pending = wakeRepo.findPendingByChatId(chatId);
        assertThat(pending).hasSize(1);
        ScheduledWake first = pending.getFirst();
        assertThat(first.reason()).isEqualTo(ScheduledWakeService.REASON_INCOMING_BURST);
        assertThat(first.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));
        assertThat(first.urgency()).isEqualTo("normal");

        // 2. Follow-up burst during delay coalesces into existing row and merges burst messages.
        clock.advance(Duration.ofSeconds(20));
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 2L, "you up?"))).isTrue();
        List<ScheduledWake> afterCoalesce = wakeRepo.findPendingByChatId(chatId);
        assertThat(afterCoalesce).hasSize(1);
        assertThat(afterCoalesce.getFirst().id()).isEqualTo(first.id());
        assertThat(afterCoalesce.getFirst().payloadJson())
                .contains("\"msg_id\":1")
                .contains("\"msg_id\":2");

        // 3. Active in-chat viewport (daemon_in_chat == true) cancels pending incoming_burst wake and dispatches immediately.
        assertThat(wakeService.submitIncomingBurst(burstInChat(chatId, 3L, "ping"))).isTrue();
        assertThat(wakeRepo.findPendingByChatId(chatId)).isEmpty();
        assertThat(wakeRepo.findById(first.id()).orElseThrow().status()).isEqualTo("cancelled");
        DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(turn).isNotNull();
        assertThat(turn.chatId()).isEqualTo(chatId);

        // 4. Untagged (IGNORE) never schedules a wake.
        assertThat(wakeService.submitIncomingBurst(burst(2002L, 10L, "spam"))).isTrue();
        assertThat(wakeRepo.findPendingByChatId(2002L)).isEmpty();

        // 5. Polling a due delayed burst dispatches DelayedBurstTrigger with merged burst messages.
        long pollChatId = 1002L;
        contactSettingsService.updateSettings(pollChatId, List.of("friend"), null, true, null, true, "test");
        assertThat(wakeService.submitIncomingBurst(burst(pollChatId, 20L, "morning"))).isTrue();
        clock.advance(Duration.ofHours(7));
        assertThat(wakeService.pollDueWakes()).isEqualTo(1);
        DialogTurnContext polled = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(polled).isNotNull();
        assertThat(polled.trigger()).isInstanceOf(DialogTurnTrigger.DelayedBurstTrigger.class);
        assertThat(((DialogTurnTrigger.DelayedBurstTrigger) polled.trigger()).burstMessages())
                .extracting(WebhookBurstMessage::msgId)
                .containsExactly(20L);
    }

    @Test
    void webhookReturns202ImmediatelyWhileAsyncUrgencyClassifierAcceleratesEmergencyWake() throws Exception {
        PolicyCatalog prev = catalogRef.get();
        PolicyCatalog.Defaults d = prev.defaults();
        PolicyCatalog.Defaults.SemanticClassifier sc = d.semanticClassifier();
        catalogRef.set(new PolicyCatalog(
                d.withSemanticClassifier(new PolicyCatalog.Defaults.SemanticClassifier(
                        "google/gemini-3-flash",
                        Duration.ofSeconds(10),
                        32,
                        true,
                        sc.pacingEnabled(),
                        sc.pacingTimeout(),
                        sc.dwellBoosts(),
                        sc.patienceValues())),
                prev.toolpacks(),
                prev.primaryProfiles(),
                prev.modifiers(),
                prev.chatOverrides()));

        // Gate classification on a latch released strictly after the webhook returns 202
        // to deterministically prove non-blocking webhook handling without wall-clock thresholds.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "resp-1",
                                  "model": "test-model",
                                  "choices": [{ "message": { "role": "assistant", "content": "EMERGENCY" }, "finish_reason": "stop" }],
                                  "usage": { "prompt_tokens": 20, "completion_tokens": 1 }
                                }
                                """)));

        CountDownLatch releaseClassifier = new CountDownLatch(1);
        CountDownLatch classificationCompleted = new CountDownLatch(1);
        LiveMonitorEventBus eventBus = new LiveMonitorEventBus();
        LlmUrgencyClassifier gatedClassifier = new LlmUrgencyClassifier(
                llmRouter, catalogProvider, com.impatient0.envoy.observability.EnvoyMetrics.noop()) {
            @Override
            public WakeUrgency classify(long chatId, List<WebhookBurstMessage> burstMessages) {
                try {
                    assertThat(releaseClassifier.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting to release classifier", ex);
                }
                return super.classify(chatId, burstMessages);
            }
        };

        RunnerProperties localRunnerProps = new RunnerProperties();
        localRunnerProps.setTimezone("+03:00");
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                StateWebhookFixtures.webhookProperties(WEBHOOK_SECRET, Duration.ofSeconds(300)), clock);
        contactSettingsService.updateSettings(3003L, List.of("friend"), null, true, null, true, "test");
        try (ScheduledWakeService localWakeService = new ScheduledWakeService(
                     schedulerProps,
                     policyResolver,
                     sessionStore,
                     wakeRepo,
                     coordinator,
                     focusPacingEngine,
                     new MacroAvailabilityPlanner(catalogProvider, localRunnerProps, () -> 1.0),
                     gatedClassifier,
                     new TgCadenceMcpProperties("http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                     JSON_MAPPER,
                     clock,
                     ScheduledWakeService.defaultWakeupScheduler(),
                     contactSettingsService,
                     new com.impatient0.envoy.mission.EffectiveModeResolver(
                             org.mockito.Mockito.mock(com.impatient0.envoy.state.DirectiveRepository.class),
                             clock,
                             Duration.ofMinutes(30)),
                     com.impatient0.envoy.observability.EnvoyMetrics.noop(),
                     eventBus,
                     StateWebhookFixtures.composingHoldRegistry(
                             com.impatient0.envoy.state.ComposingHoldRegistry.DEFAULT_TTL, clock, eventBus),
                     new TakeoverBlackoutRegistry(clock, eventBus),
                     StateWebhookFixtures.connectorActivityCache(clock)) {
                 @Override
                 void classifyAndAccelerate(
                         long wakeId, long chatId, ResolvedPolicy policy, List<WebhookBurstMessage> messages) {
                     try {
                         super.classifyAndAccelerate(wakeId, chatId, policy, messages);
                     } finally {
                         classificationCompleted.countDown();
                     }
                 }
             };
             IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                             localWakeService,
                             () -> StateWebhookFixtures.burstSettleConfig(
                                     Duration.ZERO,
                                     Duration.ZERO,
                                     Duration.ofMillis(20),
                                     Duration.ofMillis(50)),
                             clock)
                     .contactSettingsService(contactSettingsService)
                     .build()) {
            TgCadenceWebhookController controller = new TgCadenceWebhookController(verifier, JSON_MAPPER, settler);
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

            String rawJson = JSON_MAPPER.writeValueAsString(
                    peerMessage(3003L, 50L, "locked out in the cold!"));
            byte[] body = rawJson.getBytes(StandardCharsets.UTF_8);
            String ts = String.valueOf(clock.instant().getEpochSecond());
            String sig = WebhookSignatureVerifier.computeV2SignatureHex(WEBHOOK_SECRET, ts, body);

            // Webhook returns 202 while classifier is still blocked behind releaseClassifier.
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/webhooks/tg-cadence")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                            .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, sig)
                            .content(body))
                    .andExpect(status().isAccepted());
            assertThat(classificationCompleted.getCount()).isEqualTo(1L);

            // Release gated classifier and deterministically await urgency upgrade + quiet-hours bypass
            // (friend has allow_emergency_quiet_hours_bypass: true -> now + emergency_max_delay 5s).
            releaseClassifier.countDown();
            assertThat(classificationCompleted.await(15, TimeUnit.SECONDS)).isTrue();

            List<ScheduledWake> pending = wakeRepo.findPendingByChatId(3003L);
            assertThat(pending).hasSize(1);
            ScheduledWake accelerated = pending.getFirst();
            assertThat(accelerated.urgency()).isEqualTo("emergency");
            assertThat(accelerated.wakeAt()).isEqualTo(clock.instant().plusSeconds(5));

            // Advance clock past wake_at, poll due wakes, and deterministically await completion callback.
            CountDownLatch wakeCompleted = new CountDownLatch(1);
            long acceleratedId = accelerated.id();
            eventBus.addListener(new LiveMonitorEventBus.Listener() {
                @Override
                public void onSnapshotChanged(long changedChatId) {
                    if (changedChatId == 3003L
                            && wakeRepo.findById(acceleratedId)
                                    .map(w -> "completed".equals(w.status()))
                                    .orElse(false)) {
                        wakeCompleted.countDown();
                    }
                }
            });

            clock.advance(Duration.ofSeconds(15));
            assertThat(localWakeService.pollDueWakes()).isEqualTo(1);
            DialogTurnContext turn = dispatchedTurns.poll(10, TimeUnit.SECONDS);
            assertThat(turn).isNotNull();
            assertThat(turn.trigger()).isInstanceOf(DialogTurnTrigger.DelayedBurstTrigger.class);
            assertThat(wakeCompleted.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(wakeRepo.findById(acceleratedId).orElseThrow().status()).isEqualTo("completed");
        }
    }

    @Test
    void preventsDoubleDispatchAcrossConcurrentPollTicksAndSupportsProactiveWakeLifecycle() throws Exception {
        contactSettingsService.updateSettings(4004L, List.of("friend", "vip"), null, true, null, true, "test");
        contactSettingsService.updateSettings(4005L, List.of("friend", "vip"), null, true, null, true, "test");
        long wakeId = wakeService.scheduleProactiveWake(
                4004L,
                "mission_outreach",
                clock.instant().plusSeconds(10),
                clock.instant().plusSeconds(10),
                "normal",
                "proactive-tok",
                clock.instant().plusSeconds(600),
                "{\"mission_id\":\"m-1\"}");
        long cancelledId = wakeService.scheduleProactiveWake(
                4005L,
                "mission_outreach",
                clock.instant().plusSeconds(60),
                clock.instant().plusSeconds(60),
                "normal",
                null,
                null,
                null);
        assertThat(wakeService.cancelPendingProactiveWakes(4005L)).isEqualTo(1);
        assertThat(wakeRepo.findById(cancelledId).orElseThrow().status()).isEqualTo("cancelled");

        clock.advance(Duration.ofSeconds(15));

        // Race two virtual threads calling pollDueWakes() simultaneously: total dispatched must be exactly 1!
        CountDownLatch gate = new CountDownLatch(1);
        AtomicReference<Integer> countA = new AtomicReference<>(0);
        AtomicReference<Integer> countB = new AtomicReference<>(0);
        Thread tA = Thread.ofVirtual().start(() -> {
            awaitLatch(gate);
            countA.set(wakeService.pollDueWakes());
        });
        Thread tB = Thread.ofVirtual().start(() -> {
            awaitLatch(gate);
            countB.set(wakeService.pollDueWakes());
        });
        gate.countDown();
        tA.join(3_000);
        tB.join(3_000);

        assertThat(countA.get() + countB.get()).isEqualTo(1);
        DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(turn).isNotNull();
        assertThat(turn.trigger()).isInstanceOf(DialogTurnTrigger.ProactiveWakeTrigger.class);
        var proactive = (DialogTurnTrigger.ProactiveWakeTrigger) turn.trigger();
        assertThat(proactive.wakeId()).isEqualTo(wakeId);
        assertThat(proactive.reason()).isEqualTo("mission_outreach");
    }

    @Test
    void dispatchesImmediatelyWhenSchedulerIsDisabled() throws Exception {
        schedulerProps.setEnabled(false);
        assertThat(wakeService.submitIncomingBurst(burst(5005L, 1L, "instant"))).isTrue();
        assertThat(wakeRepo.findPendingByChatId(5005L)).isEmpty();
        DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(turn).isNotNull();
        assertThat(turn.chatId()).isEqualTo(5005L);
    }

    @Test
    void cancelsPendingIncomingBurstWakesResetsFocusAndAutoUnpausesOnlyOnOutgoingMessageTakeover() {
        contactSettingsService.updateSettings(6006L, List.of("friend"), null, true, null, true, "test");
        assertThat(wakeService.submitIncomingBurst(burst(6006L, 1L, "ping"))).isTrue();
        long proactiveId = wakeService.scheduleProactiveWake(
                6006L,
                "mission_outreach",
                clock.instant().plusSeconds(30),
                clock.instant().plusSeconds(30),
                "normal",
                "tok-pro",
                clock.instant().plusSeconds(600),
                "{}");
        assertThat(wakeRepo.findPendingByChatIdAndReason(6006L, ScheduledWakeService.REASON_INCOMING_BURST))
                .hasSize(1);

        wakeService.onHumanTakeover(StateWebhookFixtures.humanTakeover(
                "human_takeover", 6006L, "outgoing_message", clock.instant().getEpochSecond()));

        assertThat(wakeRepo.findPendingByChatIdAndReason(6006L, ScheduledWakeService.REASON_INCOMING_BURST))
                .isEmpty();
        assertThat(wakeRepo.findById(proactiveId).orElseThrow().status()).isEqualTo("pending");
        assertThat(focusPacingEngine.currentFocus(
                        contactSettingsService.resolvePolicy(6006L), 6006L, clock.instant()))
                .isZero();

        // ADR 0006 §5: read_receipt must NEVER clear the pause latch, whereas outgoing_message does.
        long pausedChat = 6007L;
        contactSettingsService.updateSettings(pausedChat, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.pauseChat(pausedChat, "silent_escalation");
        wakeService.onHumanTakeover(StateWebhookFixtures.humanTakeover(
                "human_takeover", pausedChat, "read_receipt", clock.instant().getEpochSecond()));
        assertThat(contactSettingsService.getOrDefault(pausedChat).autonomyPaused()).isTrue();

        wakeService.onHumanTakeover(StateWebhookFixtures.humanTakeover(
                "human_takeover", pausedChat, "outgoing_message", clock.instant().getEpochSecond()));
        assertThat(contactSettingsService.getOrDefault(pausedChat).autonomyPaused()).isFalse();
    }

    @Test
    void deserializesLegacyScheduledWakePayloadContainingTags() throws Exception {
        long chatId = 7007L;
        contactSettingsService.updateSettings(chatId, List.of("friend", "vip"), null, true, null, true, "test");
        String legacyPayloadJson = """
                {
                  "dialog_mcp_url": "http://tg-cadence:8765/mcp/dialog",
                  "burst_messages": [
                    {
                      "msg_id": 77,
                      "text": "legacy queued message",
                      "timestamp": "2026-11-28T00:30:00Z",
                      "edited": false
                    }
                  ],
                  "aborted_draft": {
                    "job_id": "job-legacy-1",
                    "status": "aborted",
                    "sent_bubbles": ["hey"],
                    "unsent_bubbles": ["wait"]
                  },
                  "tags": ["friend", "vip"]
                }
                """;
        Instant now = clock.instant();
        long wakeId = wakeRepo.insert(StateWebhookFixtures.scheduledWake(
                null,
                chatId,
                ScheduledWakeService.REASON_INCOMING_BURST,
                now.minusSeconds(5),
                "pending",
                "normal",
                "legacy-tok",
                now.plusSeconds(300),
                legacyPayloadJson,
                now.minusSeconds(60),
                now.minusSeconds(60)));

        assertThat(wakeService.pollDueWakes()).isEqualTo(1);
        DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(turn).isNotNull();
        assertThat(turn.trigger()).isInstanceOf(DialogTurnTrigger.DelayedBurstTrigger.class);
        var delayed = (DialogTurnTrigger.DelayedBurstTrigger) turn.trigger();
        assertThat(delayed.wakeId()).isEqualTo(wakeId);
        assertThat(delayed.chatId()).isEqualTo(chatId);
        assertThat(delayed.dialogMcpUrl()).isEqualTo("http://tg-cadence:8765/mcp/dialog");
        assertThat(delayed.burstMessages()).extracting(WebhookBurstMessage::msgId).containsExactly(77L);
        assertThat(delayed.burstMessages()).extracting(WebhookBurstMessage::text).containsExactly("legacy queued message");
        assertThat(delayed.abortedDraft()).isNotNull();
        assertThat(delayed.abortedDraft().jobId()).isEqualTo("job-legacy-1");
        assertThat(delayed.abortedDraft().unsentBubbles()).containsExactly("wait");
    }

    @Test
    void humanTakeoverCancelsPreCommitTurnActivatesBlackoutAndClampsPostTakeoverBursts() throws Exception {
        // Move clock to daytime 12:00 +03:00 (09:00Z) inside friend availability windows.
        clock.advance(Duration.ofHours(8).plusMinutes(30));
        Instant t0 = clock.instant();

        TakeoverBlackoutRegistry blackoutRegistry = StateWebhookFixtures.takeoverBlackoutRegistry(clock);
        ConnectorActivityCache connectorCache = StateWebhookFixtures.connectorActivityCache(clock);

        CountDownLatch inFlightStarted = new CountDownLatch(1);
        CountDownLatch inFlightCancelled = new CountDownLatch(1);
        AtomicReference<DialogTurnContext.CancelReason> observedCancelReason = new AtomicReference<>();
        BlockingQueue<DialogTurnContext> localTurns = new LinkedBlockingQueue<>();

        try (DialogActorCoordinator localCoordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            if (ctx.trigger() instanceof DialogTurnTrigger.ProactiveWakeTrigger p
                    && "pre_takeover_turn".equals(p.reason())) {
                inFlightStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ex) {
                    observedCancelReason.set(ctx.cancelReason());
                    inFlightCancelled.countDown();
                    throw ex;
                }
                return;
            }
            localTurns.add(ctx);
            ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        });
             ScheduledWakeService blackoutWakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                             schedulerProps,
                             policyResolver,
                             sessionStore,
                             wakeRepo,
                             localCoordinator,
                             focusPacingEngine,
                             new MacroAvailabilityPlanner(
                                     catalogProvider,
                                     new RunnerProperties() {{ setTimezone("+03:00"); }},
                                     () -> 1.0),
                             urgencyClassifier,
                             new TgCadenceMcpProperties(
                                     "http://tg-cadence:8765",
                                     null,
                                     null,
                                     Duration.ofSeconds(5),
                                     Duration.ofSeconds(5)),
                             JSON_MAPPER,
                             clock)
                     .contactSettingsService(contactSettingsService)
                     .takeoverBlackoutRegistry(blackoutRegistry)
                     .connectorActivityCache(connectorCache)
                     .build()) {

            long chatId = 8001L;
            // friend + instant_pickup: takeover_cooldown.draft=3m, outgoing_message=0s;
            // also test a true 0s..0s zero-delay chat override to verify immediateZeroDelay bypass is blocked during blackout.
            contactSettingsService.updateSettings(chatId, List.of("friend", "instant_pickup"), null, true, null, true, "test");
            PolicyCatalog prevCatalog = catalogRef.get();
            var instantZeroOverride = PolicyFixtures.policyPatchBuilder()
                    .pickupCurve(new com.impatient0.envoy.policy.PickupCurve.Patch(
                            Duration.ZERO,
                            Duration.ZERO,
                            1.0,
                            List.of(com.impatient0.envoy.policy.AvailabilityWindow.ALWAYS_AVAILABLE),
                            true))
                    .build();
            Map<Long, PolicyCatalog.PolicyPatch> overrides = new java.util.LinkedHashMap<>(prevCatalog.chatOverrides());
            overrides.put(chatId, instantZeroOverride);
            catalogRef.set(new PolicyCatalog(
                    prevCatalog.defaults(),
                    prevCatalog.toolpacks(),
                    prevCatalog.primaryProfiles(),
                    prevCatalog.modifiers(),
                    overrides));

            // Start an in-flight pre-commit turn and seed a pending incoming_burst wake.
            localCoordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, chatId, "pre_takeover_turn", null, "http://tg-cadence:8765/mcp/dialog", null, null));
            assertThat(inFlightStarted.await(3, TimeUnit.SECONDS)).isTrue();
            wakeRepo.insert(new ScheduledWake(
                    null, chatId, ScheduledWakeService.REASON_INCOMING_BURST, t0.plusSeconds(10), t0.plusSeconds(10),
                    "pending", "normal", null, null, "{}", t0, t0));
            focusPacingEngine.recordPeerMessages(
                    contactSettingsService.resolvePolicy(chatId), chatId, 1, false, null, t0);

            // 1. Draft takeover cancels in-flight pre-commit turn with HUMAN_TAKEOVER, cancels pending burst wake,
            // zeroes focus, and activates 3m behavioral blackout.
            blackoutWakeService.onHumanTakeover(new HumanTakeoverWebhookPayload(
                    "human_takeover", chatId, "draft", t0.getEpochSecond(), t0.plusSeconds(5).getEpochSecond()));

            assertThat(inFlightCancelled.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(observedCancelReason.get()).isEqualTo(DialogTurnContext.CancelReason.HUMAN_TAKEOVER);
            assertThat(wakeRepo.findPendingByChatIdAndReason(chatId, ScheduledWakeService.REASON_INCOMING_BURST))
                    .isEmpty();
            assertThat(focusPacingEngine.currentFocus(contactSettingsService.resolvePolicy(chatId), chatId, t0))
                    .isZero();
            assertThat(blackoutRegistry.activeUntil(chatId)).contains(t0.plus(Duration.ofMinutes(3)));

            // 2. Post-takeover burst on 0s..0s zero-delay chat must NOT take immediateZeroDelay bypass during blackout;
            // raw_wake_at stays unclamped (t0) while wake_at is clamped to t0 + 3m.
            assertThat(blackoutWakeService.submitIncomingBurst(burst(chatId, 100L, "hello?"))).isTrue();
            assertThat(localTurns).isEmpty();
            ScheduledWake clampedWake = wakeRepo.findPendingByChatId(chatId).getFirst();
            assertThat(clampedWake.rawWakeAt()).isEqualTo(t0);
            assertThat(clampedWake.wakeAt()).isEqualTo(t0.plus(Duration.ofMinutes(3)));

            // Still blocked at +2m
            clock.advance(Duration.ofMinutes(2));
            assertThat(blackoutWakeService.pollDueWakes()).isZero();

            // Dispatches at +3m
            clock.advance(Duration.ofMinutes(1));
            assertThat(blackoutWakeService.pollDueWakes()).isEqualTo(1);
            assertThat(localTurns.poll(3, TimeUnit.SECONDS)).isNotNull();

            // 3. Clearing blackout via reclampPendingWakes pulls a clamped wake back to raw_wake_at immediately.
            long chat2 = 8002L;
            contactSettingsService.updateSettings(chat2, List.of("friend"), null, true, null, true, "test");
            var shortPickupOverride = PolicyFixtures.policyPatchBuilder()
                    .pickupCurve(new com.impatient0.envoy.policy.PickupCurve.Patch(
                            Duration.ofSeconds(30),
                            Duration.ofMinutes(5),
                            null,
                            null,
                            null))
                    .build();
            overrides.put(chat2, shortPickupOverride);
            catalogRef.set(new PolicyCatalog(
                    prevCatalog.defaults(),
                    prevCatalog.toolpacks(),
                    prevCatalog.primaryProfiles(),
                    prevCatalog.modifiers(),
                    overrides));
            Instant tNow = clock.instant();
            blackoutWakeService.onHumanTakeover(new HumanTakeoverWebhookPayload(
                    "human_takeover", chat2, "outgoing_message", tNow.getEpochSecond(), tNow.plusSeconds(5).getEpochSecond()));
            assertThat(blackoutRegistry.activeUntil(chat2)).contains(tNow.plus(Duration.ofMinutes(15)));
            assertThat(blackoutWakeService.submitIncomingBurst(burst(chat2, 200L, "yo"))).isTrue();
            ScheduledWake wake2 = wakeRepo.findPendingByChatId(chat2).getFirst();
            assertThat(wake2.rawWakeAt()).isBefore(tNow.plus(Duration.ofMinutes(15)));
            assertThat(wake2.wakeAt()).isEqualTo(tNow.plus(Duration.ofMinutes(15)));

            blackoutRegistry.clear(chat2);
            assertThat(blackoutWakeService.reclampPendingWakes(chat2)).isEqualTo(1);
            ScheduledWake reclamped2 = wakeRepo.findById(wake2.id()).orElseThrow();
            assertThat(reclamped2.wakeAt()).isEqualTo(wake2.rawWakeAt());
        }
    }

    @Test
    void emergencyBypassesBehavioralBlackoutAfterMechanicalFuseFloorWhileUrgentStaysClamped() throws Exception {
        // Daytime 12:00 +03:00 (09:00Z), friend has allow_emergency_quiet_hours_bypass: true.
        clock.advance(Duration.ofHours(8).plusMinutes(30));
        Instant t0 = clock.instant();

        PolicyCatalog prev = catalogRef.get();
        catalogRef.set(PolicyFixtures.withDefaults(
                prev,
                PolicyFixtures.defaultsBuilder(prev.defaults())
                        .availabilityJitter(Duration.ZERO)
                        .urgentMinDelay(Duration.ofSeconds(10))
                        .urgentMaxDelay(Duration.ofSeconds(10))
                        .emergencyMinDelay(Duration.ofSeconds(1))
                        .emergencyMaxDelay(Duration.ofSeconds(1))
                        .build()));

        TakeoverBlackoutRegistry blackoutRegistry = StateWebhookFixtures.takeoverBlackoutRegistry(clock);
        ConnectorActivityCache connectorCache = StateWebhookFixtures.connectorActivityCache(clock);
        AtomicReference<WakeUrgency> nextUrgency = new AtomicReference<>(WakeUrgency.URGENT);
        LlmUrgencyClassifier stubClassifier = new LlmUrgencyClassifier(
                LlmFixtures.router(new LlmProperties(), Duration.ofSeconds(2)),
                catalogProvider,
                com.impatient0.envoy.observability.EnvoyMetrics.noop()) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public WakeUrgency classify(long chatId, List<WebhookBurstMessage> burstMessages) {
                return nextUrgency.get();
            }
        };

        try (ScheduledWakeService svc = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        sessionStore,
                        wakeRepo,
                        coordinator,
                        focusPacingEngine,
                        new MacroAvailabilityPlanner(
                                catalogProvider,
                                new RunnerProperties() {{ setTimezone("+03:00"); }},
                                () -> 1.0),
                        stubClassifier,
                        new TgCadenceMcpProperties(
                                "http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .takeoverBlackoutRegistry(blackoutRegistry)
                .connectorActivityCache(connectorCache)
                .build()) {

            long chatId = 8003L;
            contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");

            HumanTakeoverWebhookPayload takeover = new HumanTakeoverWebhookPayload(
                    "human_takeover",
                    chatId,
                    "outgoing_message",
                    t0.getEpochSecond(),
                    t0.plusSeconds(5).getEpochSecond());
            connectorCache.recordHumanTakeover(takeover);
            svc.onHumanTakeover(takeover);

            Instant blackoutUntil = t0.plus(Duration.ofMinutes(15));
            Instant fuseUntil = t0.plusSeconds(5);
            assertThat(blackoutRegistry.activeUntil(chatId)).contains(blackoutUntil);
            assertThat(connectorCache.activeMechanicalTakeoverUntil(chatId, t0)).contains(fuseUntil);

            long wakeId = wakeRepo.insert(new ScheduledWake(
                    null, chatId, ScheduledWakeService.REASON_INCOMING_BURST, blackoutUntil, t0.plusSeconds(120),
                    "pending", "normal", null, null,
                    "{\"dialog_mcp_url\":\"http://tg-cadence:8765/mcp/dialog\",\"burst_messages\":[{\"msg_id\":1,\"text\":\"hi\",\"timestamp\":\"2026-11-28T09:00:00Z\",\"edited\":false}]}",
                    t0, t0));

            // 1. URGENT must stay clamped behind behavioral blackoutUntil (15m).
            nextUrgency.set(WakeUrgency.URGENT);
            svc.classifyAndAccelerate(wakeId, chatId, contactSettingsService.resolvePolicy(chatId), List.of());
            ScheduledWake afterUrgent = wakeRepo.findById(wakeId).orElseThrow();
            assertThat(afterUrgent.urgency()).isEqualTo("urgent");
            assertThat(afterUrgent.rawWakeAt()).isEqualTo(t0.plusSeconds(10));
            assertThat(afterUrgent.wakeAt()).isEqualTo(blackoutUntil);

            // 2. EMERGENCY bypasses the 15m blackout, but is floored at tg-cadence's 5s mechanical fuse.
            nextUrgency.set(WakeUrgency.EMERGENCY);
            svc.classifyAndAccelerate(wakeId, chatId, contactSettingsService.resolvePolicy(chatId), List.of());
            ScheduledWake afterEmergency = wakeRepo.findById(wakeId).orElseThrow();
            assertThat(afterEmergency.urgency()).isEqualTo("emergency");
            assertThat(afterEmergency.rawWakeAt()).isEqualTo(t0.plusSeconds(1));
            assertThat(afterEmergency.wakeAt()).isEqualTo(fuseUntil);

            // 3. Even if a due EMERGENCY wake is polled before fuseUntil, pollDueWakes defers it to fuseUntil.
            wakeRepo.updatePendingWakeAt(wakeId, t0.plusSeconds(2), t0);
            clock.advance(Duration.ofSeconds(2)); // t0 + 2s (< fuseUntil t0 + 5s)
            assertThat(svc.pollDueWakes()).isZero();
            assertThat(wakeRepo.findById(wakeId).orElseThrow().wakeAt()).isEqualTo(fuseUntil);

            // 4. Once fuseUntil expires (t0 + 5s), pollDueWakes dispatches immediately despite 15m behavioral blackout.
            clock.advance(Duration.ofSeconds(3)); // t0 + 5s
            assertThat(svc.pollDueWakes()).isEqualTo(1);
            DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
            assertThat(turn).isNotNull();
            assertThat(turn.chatId()).isEqualTo(chatId);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static PeerMessageWebhookPayload peerMessage(long chatId, long msgId, String text) {
        return new PeerMessageWebhookPayload(
                "peer_message",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                false,
                null,
                new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-11-28T00:30:00Z", false, null),
                null);
    }

    private static IncomingBurstWebhookPayload burst(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "peer_message",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-11-28T00:30:00Z", false, null)),
                null);
    }

    private static IncomingBurstWebhookPayload burstInChat(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "peer_message",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-11-28T00:30:00Z", false, null)),
                null,
                true,
                null);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(i -> i.plus(d));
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
}
