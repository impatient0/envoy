package com.impatient0.envoy.scheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.StateConfiguration;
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
        PolicyCatalog.Defaults d = base.defaults();
        PolicyCatalog initial = new PolicyCatalog(
                new PolicyCatalog.Defaults(
                        d.availabilityWindows(),
                        d.allowEmergencyQuietHoursBypass(),
                        Duration.ZERO,
                        d.burstSettle(),
                        d.focus(),
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(10),
                        d.emergencyMinDelay(),
                        d.emergencyMaxDelay(),
                        d.semanticClassifier(),
                        d.recentInChatWindow(),
                        d.styleSampleTurns(),
                        d.sttModel(),
                        d.sttExtractTone(),
                        d.visionSummaryModel(),
                        d.initialHistoryBudgetTokens(),
                        d.dynamicContextBudgetTokens()),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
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
        coordinator = new DialogActorCoordinator(ctx -> {
            dispatchedTurns.add(ctx);
            ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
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
        HttpClient httpClient = HttpClient.newHttpClient();
        LlmRouter llmRouter = new LlmRouter(
                llmProps,
                new OpenAiCompletionsLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)),
                new AnthropicMessagesLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)));
        urgencyClassifier = new LlmUrgencyClassifier(llmRouter, catalogProvider);
        focusPacingEngine = new FocusPacingEngine(catalogProvider, () -> 1.0);
        contactSettingsService = new ContactSettingsService(
                stateConfig.chatSettingsRepository(jdbi), policyResolver, JSON_MAPPER, clock);

        wakeService = new ScheduledWakeService(
                schedulerProps,
                policyResolver,
                sessionStore,
                wakeRepo,
                coordinator,
                focusPacingEngine,
                new MacroAvailabilityPlanner(catalogProvider, runnerProps, () -> 1.0),
                urgencyClassifier,
                new TgCadenceMcpProperties("http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                JSON_MAPPER,
                clock,
                contactSettingsService);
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
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true);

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
        contactSettingsService.updateSettings(pollChatId, List.of("friend"), null, true, null, true);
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
                        Duration.ofSeconds(3),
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

        // Delay WireMock LLM classifier by 400ms to prove webhook never blocks on classification.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withFixedDelay(400)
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

        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                new WebhookProperties(WEBHOOK_SECRET, Duration.ofSeconds(300)), clock);
        contactSettingsService.updateSettings(3003L, List.of("friend"), null, true, null, true);
        try (IncomingBurstSettler settler = new IncomingBurstSettler(
                wakeService,
                () -> new WebhookProperties.BurstSettleConfig(
                        Duration.ofMillis(10),
                        Duration.ofMillis(10),
                        Duration.ofMillis(20),
                        Duration.ofMillis(50)),
                clock,
                contactSettingsService)) {
            TgCadenceWebhookController controller = new TgCadenceWebhookController(verifier, JSON_MAPPER, settler);
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

            String rawJson = JSON_MAPPER.writeValueAsString(
                    peerMessage(3003L, 50L, "locked out in the cold!"));
            byte[] body = rawJson.getBytes(StandardCharsets.UTF_8);
            String ts = String.valueOf(clock.instant().getEpochSecond());
            String sig = WebhookSignatureVerifier.computeV2SignatureHex(WEBHOOK_SECRET, ts, body);

            long startMs = System.currentTimeMillis();
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/webhooks/tg-cadence")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, ts)
                            .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, sig)
                            .content(body))
                    .andExpect(status().isAccepted());
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertThat(elapsedMs).isLessThan(300L);

            // Wait up to 3s for the settler + background virtual thread to upgrade urgency and pull wake_at out of quiet hours
            // (friend has allow_emergency_quiet_hours_bypass: true -> now + emergency_max_delay 5s).
            Instant deadline = Instant.now().plusSeconds(3);
            ScheduledWake accelerated = null;
            while (Instant.now().isBefore(deadline)) {
                List<ScheduledWake> list = wakeRepo.findPendingByChatId(3003L);
                if (!list.isEmpty() && "emergency".equals(list.getFirst().urgency())) {
                    accelerated = list.getFirst();
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(accelerated).isNotNull();
            assertThat(accelerated.urgency()).isEqualTo("emergency");
            assertThat(accelerated.wakeAt()).isEqualTo(clock.instant().plusSeconds(5));

            // Advance clock past wake_at, poll due wakes, and verify execution + completed status.
            clock.advance(Duration.ofSeconds(15));
            assertThat(wakeService.pollDueWakes()).isEqualTo(1);
            DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
            assertThat(turn).isNotNull();
            assertThat(turn.trigger()).isInstanceOf(DialogTurnTrigger.DelayedBurstTrigger.class);

            Instant statusDeadline = Instant.now().plusSeconds(3);
            while (Instant.now().isBefore(statusDeadline)
                    && !"completed".equals(wakeRepo.findById(accelerated.id()).orElseThrow().status())) {
                Thread.sleep(10);
            }
            assertThat(wakeRepo.findById(accelerated.id()).orElseThrow().status()).isEqualTo("completed");
        }
    }

    @Test
    void preventsDoubleDispatchAcrossConcurrentPollTicksAndSupportsProactiveWakeLifecycle() throws Exception {
        contactSettingsService.updateSettings(4004L, List.of("friend", "vip"), null, true, null, true);
        contactSettingsService.updateSettings(4005L, List.of("friend", "vip"), null, true, null, true);
        long wakeId = wakeService.scheduleProactiveWake(
                4004L,
                "mission_outreach",
                clock.instant().plusSeconds(10),
                "normal",
                "proactive-tok",
                clock.instant().plusSeconds(600),
                "{\"mission_id\":\"m-1\"}");
        long cancelledId = wakeService.scheduleProactiveWake(
                4005L,
                "mission_outreach",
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
        contactSettingsService.updateSettings(6006L, List.of("friend"), null, true, null, true);
        assertThat(wakeService.submitIncomingBurst(burst(6006L, 1L, "ping"))).isTrue();
        long proactiveId = wakeService.scheduleProactiveWake(
                6006L,
                "mission_outreach",
                clock.instant().plusSeconds(30),
                "normal",
                "tok-pro",
                clock.instant().plusSeconds(600),
                "{}");
        assertThat(wakeRepo.findPendingByChatIdAndReason(6006L, ScheduledWakeService.REASON_INCOMING_BURST))
                .hasSize(1);

        wakeService.onHumanTakeover(new HumanTakeoverWebhookPayload(
                "human_takeover", 6006L, "outgoing_message", clock.instant().getEpochSecond()));

        assertThat(wakeRepo.findPendingByChatIdAndReason(6006L, ScheduledWakeService.REASON_INCOMING_BURST))
                .isEmpty();
        assertThat(wakeRepo.findById(proactiveId).orElseThrow().status()).isEqualTo("pending");
        assertThat(focusPacingEngine.currentFocus(6006L, clock.instant())).isZero();

        // ADR 0006 §5: read_receipt must NEVER clear the pause latch, whereas outgoing_message does.
        long pausedChat = 6007L;
        contactSettingsService.updateSettings(pausedChat, List.of("friend"), null, true, null, true);
        contactSettingsService.pauseChat(pausedChat, "silent_escalation");
        wakeService.onHumanTakeover(new HumanTakeoverWebhookPayload(
                "human_takeover", pausedChat, "read_receipt", clock.instant().getEpochSecond()));
        assertThat(contactSettingsService.getOrDefault(pausedChat).autonomyPaused()).isTrue();

        wakeService.onHumanTakeover(new HumanTakeoverWebhookPayload(
                "human_takeover", pausedChat, "outgoing_message", clock.instant().getEpochSecond()));
        assertThat(contactSettingsService.getOrDefault(pausedChat).autonomyPaused()).isFalse();
    }

    @Test
    void deserializesLegacyScheduledWakePayloadContainingTagsAndStyleProfile() throws Exception {
        long chatId = 7007L;
        contactSettingsService.updateSettings(chatId, List.of("friend", "vip"), null, true, null, true);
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
                  "style_profile": {
                    "sample_size_turns": 4,
                    "descriptors": ["casual"],
                    "top_emojis": ["🙂"],
                    "top_reactions": ["👍"],
                    "sample_turns": []
                  },
                  "tags": ["friend", "vip"]
                }
                """;
        Instant now = clock.instant();
        long wakeId = wakeRepo.insert(new ScheduledWake(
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
        return new IncomingBurstWebhookPayload(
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
        return new IncomingBurstWebhookPayload(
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
