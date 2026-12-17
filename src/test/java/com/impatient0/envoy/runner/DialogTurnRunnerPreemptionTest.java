package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.WebSearchClient;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.PeerMessageWebhookPayload;
import com.impatient0.envoy.webhook.PeerTypingWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.WebhookProperties;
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
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class DialogTurnRunnerPreemptionTest {

    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private StateConfiguration stateConfig;
    private Jdbi jdbi;
    private PolicyCatalog catalog;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private CacheSessionStore sessionStore;
    private Clock clock;

    @BeforeEach
    void setUp() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("preemption-runner.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        stateConfig = new StateConfiguration();
        jdbi = stateConfig.jdbi(dataSource);
        catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);
        clock = Clock.fixed(T0, ZoneOffset.UTC);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        sessionStore = new CacheSessionStore();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void rawPeerMessageCancelsPreCommitLlmTurnPreservesViewportAndSettlesUnifiedTurn() throws Exception {
        long chatId = 8101L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        RecordingDialogClient dialogClient = new RecordingDialogClient(chatId);
        dialogClient.messages.add(peerMsg(chatId, 101L, "hey", T0.minusSeconds(10)));

        CountDownLatch turn1InLlm = new CountDownLatch(1);
        CountDownLatch turn1Interrupted = new CountDownLatch(1);
        CountDownLatch turn2Completed = new CountDownLatch(1);
        List<LlmRequest> llmRequests = new CopyOnWriteArrayList<>();
        AtomicInteger llmCallCounter = new AtomicInteger();

        LlmRouter llmRouter = stubLlmRouter(request -> {
            llmRequests.add(request);
            int call = llmCallCounter.incrementAndGet();
            if (call == 1) {
                turn1InLlm.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ex) {
                    turn1Interrupted.countDown();
                    throw ex;
                }
                throw new AssertionError("Expected Turn 1 to be interrupted by raw peer_message");
            }
            return new LlmResponse(
                    "resp-2",
                    request.model(),
                    null,
                    null, List.of(),
                    List.of(LlmFixtures.toolCall("tc-send", "send_message", Map.of("bubbles", List.of(Map.of("text", "got both!"))))),
                    "tool_use",
                    new LlmUsage(100, 15, 0, 0, null, null, 0),
                    20L);
        });

        AtomicReference<IncomingBurstSettler> settlerRef = new AtomicReference<>();
        DialogTurnRunner runner = createRunner(
                dialogClient,
                llmRouter,
                (req, client) -> {},
                id -> settlerRef.get() != null && settlerRef.get().hasPendingBurst(id));

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                    runner.handle(ctx);
                    if (llmCallCounter.get() >= 2) {
                        turn2Completed.countDown();
                    }
                });
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                coordinator::submit,
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofMillis(120), Duration.ofMillis(120), Duration.ofMillis(200), Duration.ofSeconds(5)),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .peerMessagePreemptor(coordinator::cancelIfPreemptible)
                        .build()) {
            settlerRef.set(settler);

            // Turn 1 starts from settled first message ("hey").
            coordinator.submit(StateWebhookFixtures.incomingBurst(
                    "peer_message",
                    chatId,
                    "Alice",
                    "alice",
                    1,
                    List.of(new WebhookBurstMessage(
                            101L, "hey", null, null, null, "2026-12-01T11:59:50Z", false, null)),
                    null,
                    true,
                    T0.minusSeconds(5).getEpochSecond()));

            assertThat(turn1InLlm.await(3, TimeUnit.SECONDS)).isTrue();
            // early_read_before_llm fired before LLM inference.
            assertThat(dialogClient.markAsReadCalls).hasSize(1);

            // Add msg 102 to tg-cadence mirror and deliver raw peer_message via IncomingBurstSettler.
            dialogClient.messages.add(peerMsg(chatId, 102L, "actually wait", T0.minusSeconds(2)));
            dialogClient.unreadCount.set(1);
            assertThat(settler.submitPeerMessage(new PeerMessageWebhookPayload(
                    "peer_message",
                    chatId,
                    "Alice",
                    "alice",
                    1,
                    true,
                    T0.minusSeconds(2).getEpochSecond(),
                    new WebhookBurstMessage(
                            102L, "actually wait", null, null, null, "2026-12-01T11:59:58Z", false, null),
                    null))).isTrue();

            assertThat(turn1Interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(settler.hasPendingBurst(chatId)).isTrue();

            // Wait for settler timer (~120ms) to dispatch msg 102 and run Turn 2.
            assertThat(turn2Completed.await(3, TimeUnit.SECONDS)).isTrue();

            // Viewport preserved on preemption (leave_chat never called); Turn 1 never sent a message.
            assertThat(dialogClient.leaveChatCalls.get()).isZero();
            assertThat(dialogClient.sentMessages).containsExactly(List.of("got both!"));

            // CacheSession reconciled msg 101, skipped Turn 1 deltas, reconciled msg 102, and appended Turn 2 delta.
            CacheSession session = sessionStore.peek(chatId).orElseThrow();
            assertThat(session.lastReconciledMsgId()).isEqualTo(102L);
            assertThat(session.turnCount()).isEqualTo(1);
            String req2Prompt = llmRequests.get(1).messages().stream()
                    .map(m -> m.parts().toString())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(req2Prompt).contains("hey").contains("actually wait");
        }
    }

    @Test
    void peerTypingDoesNotCancelInFlightTurn() throws Exception {
        long chatId = 8102L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        RecordingDialogClient dialogClient = new RecordingDialogClient(chatId);
        dialogClient.messages.add(peerMsg(chatId, 201L, "ping", T0.minusSeconds(5)));

        CountDownLatch inLlm = new CountDownLatch(1);
        CountDownLatch allowLlmReturn = new CountDownLatch(1);
        CountDownLatch turnDone = new CountDownLatch(1);
        AtomicReference<Boolean> sawInterrupt = new AtomicReference<>(false);

        LlmRouter llmRouter = stubLlmRouter(request -> {
            inLlm.countDown();
            try {
                allowLlmReturn.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                sawInterrupt.set(true);
                throw ex;
            }
            return new LlmResponse(
                    "resp-typing",
                    request.model(),
                    null,
                    null, List.of(),
                    List.of(LlmFixtures.toolCall("tc-send", "send_message", Map.of("bubbles", List.of(Map.of("text", "still here"))))),
                    "tool_use",
                    new LlmUsage(50, 10, 0, 0, null, null, 0),
                    10L);
        });

        AtomicReference<IncomingBurstSettler> settlerRef = new AtomicReference<>();
        DialogTurnRunner runner = createRunner(
                dialogClient,
                llmRouter,
                (req, client) -> {},
                id -> settlerRef.get() != null && settlerRef.get().hasPendingBurst(id));

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                    runner.handle(ctx);
                    turnDone.countDown();
                });
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                coordinator::submit,
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofSeconds(5)),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .peerMessagePreemptor(coordinator::cancelIfPreemptible)
                        .build()) {
            settlerRef.set(settler);

            coordinator.submit(StateWebhookFixtures.incomingBurst(
                    "peer_message",
                    chatId,
                    "Bob",
                    "bob",
                    1,
                    List.of(new WebhookBurstMessage(
                            201L, "ping", null, null, null, "2026-12-01T11:59:55Z", false, null)),
                    null));

            assertThat(inLlm.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(settler.submitPeerTyping(new PeerTypingWebhookPayload(
                    "peer_typing", chatId, true, 6.0))).isTrue();
            Thread.sleep(30);
            assertThat(coordinator.isRunning(chatId)).isTrue();
            allowLlmReturn.countDown();

            assertThat(turnDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(sawInterrupt.get()).isFalse();
            assertThat(dialogClient.sentMessages).containsExactly(List.of("still here"));
        }
    }

    @Test
    void committedTerminalWritesAndSoftStallDrainAreNotCancelledByRawPeerMessage() throws Exception {
        // Part A: committed send_message in flight is not interrupted by raw peer_message.
        long sendChatId = 8103L;
        contactSettingsService.updateSettings(sendChatId, List.of("friend"), null, false, null, false);

        CountDownLatch inSendMessage = new CountDownLatch(1);
        CountDownLatch allowSendFinish = new CountDownLatch(1);
        CountDownLatch secondTurnDone = new CountDownLatch(1);
        AtomicReference<Boolean> sendInterrupted = new AtomicReference<>(false);
        AtomicInteger sendChatLlmCalls = new AtomicInteger();

        RecordingDialogClient sendClient = new RecordingDialogClient(sendChatId) {
            @Override
            public OutboundJobQueuedResponse sendMessage(
                    List<OutboundBubble> bubbles,
                    Boolean markRead,
                    Double patience,
                    Double holdInChatSec,
                    Double offlineDelaySec,
                    Double typingDelaySec,
                    Double readingPauseSec,
                    Double mediaIngestionSpeed) {
                if (bubbles.equals(List.of(OutboundBubble.plain("first reply")))) {
                    inSendMessage.countDown();
                    try {
                        allowSendFinish.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        sendInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                }
                return super.sendMessage(
                        bubbles,
                        markRead,
                        patience,
                        holdInChatSec,
                        offlineDelaySec,
                        typingDelaySec,
                        readingPauseSec,
                        mediaIngestionSpeed);
            }
        };
        sendClient.messages.add(peerMsg(sendChatId, 301L, "msg 1", T0.minusSeconds(10)));

        LlmRouter sendRouter = stubLlmRouter(request -> {
            int n = sendChatLlmCalls.incrementAndGet();
            String reply = n == 1 ? "first reply" : "second reply";
            return new LlmResponse(
                    "resp-" + n,
                    request.model(),
                    null,
                    null, List.of(),
                    List.of(LlmFixtures.toolCall("tc-" + n, "send_message", Map.of("bubbles", List.of(Map.of("text", reply))))),
                    "tool_use",
                    new LlmUsage(50, 10, 0, 0, null, null, 0),
                    10L);
        });

        AtomicReference<IncomingBurstSettler> sendSettlerRef = new AtomicReference<>();
        DialogTurnRunner sendRunner = createRunner(
                sendClient,
                sendRouter,
                (req, client) -> {},
                id -> sendSettlerRef.get() != null && sendSettlerRef.get().hasPendingBurst(id));

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                    sendRunner.handle(ctx);
                    if (sendChatLlmCalls.get() >= 2) {
                        secondTurnDone.countDown();
                    }
                });
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                coordinator::submit,
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofMillis(60), Duration.ofMillis(60), Duration.ofMillis(100), Duration.ofSeconds(5)),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .peerMessagePreemptor(coordinator::cancelIfPreemptible)
                        .build()) {
            sendSettlerRef.set(settler);

            coordinator.submit(StateWebhookFixtures.incomingBurst(
                    "peer_message",
                    sendChatId,
                    "Dana",
                    "dana",
                    1,
                    List.of(new WebhookBurstMessage(
                            301L, "msg 1", null, null, null, "2026-12-01T11:59:50Z", false, null)),
                    null));

            assertThat(inSendMessage.await(3, TimeUnit.SECONDS)).isTrue();
            sendClient.messages.add(peerMsg(sendChatId, 302L, "msg 2", T0.minusSeconds(1)));
            // Even if settle timer fires while send_message is still in flight, committed turn is NOT interrupted.
            settler.submitPeerMessage(new PeerMessageWebhookPayload(
                    "peer_message",
                    sendChatId,
                    "Dana",
                    "dana",
                    1,
                    false,
                    null,
                    new WebhookBurstMessage(
                            302L, "msg 2", null, null, null, "2026-12-01T11:59:59Z", false, null),
                    null));
            Thread.sleep(150);
            allowSendFinish.countDown();

            assertThat(secondTurnDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(sendInterrupted.get()).isFalse();
            assertThat(sendClient.sentMessages).containsExactly(List.of("first reply"), List.of("second reply"));
        }

        // Part B: Soft-Stall escalation drain (StealthEscalationHandler) is not interrupted by raw peer_message.
        long stallChatId = 8104L;
        contactSettingsService.updateSettings(stallChatId, List.of("friend"), null, false, null, false);

        List<HermesWebhookEvent> emittedEvents = new CopyOnWriteArrayList<>();
        HermesWebhookClient recordingHermes = new HermesWebhookClient(
                new HermesWebhookProperties(null, null, null, null, 1, null),
                HttpClient.newHttpClient(),
                JSON_MAPPER,
                clock,
                Thread::sleep) {
            @Override
            public boolean emit(HermesWebhookEvent event) {
                emittedEvents.add(event);
                return true;
            }
        };
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        runnerProps.setSoftStallPollInterval(Duration.ofMillis(10));
        runnerProps.setSoftStallDrainTimeout(Duration.ofSeconds(2));

        CountDownLatch inSoftStallPoll = new CountDownLatch(1);
        CountDownLatch allowSoftStallSent = new CountDownLatch(1);
        CountDownLatch stallTurnDone = new CountDownLatch(1);
        AtomicReference<Boolean> stallInterrupted = new AtomicReference<>(false);

        RecordingDialogClient stallClient = new RecordingDialogClient(stallChatId) {
            @Override
            public OutboundJobRecord getJobStatus(String jobId) {
                inSoftStallPoll.countDown();
                try {
                    allowSoftStallSent.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    stallInterrupted.set(true);
                    Thread.currentThread().interrupt();
                }
                return new OutboundJobRecord(
                        jobId, stallChatId, "send_message", List.of(OutboundBubble.plain("sec")), null, null, false, 1.0,
                        "sent", List.of(900L), null, T0.getEpochSecond(), T0.getEpochSecond());
            }
        };
        stallClient.unreadCount.set(0);
        stallClient.messages.add(peerMsg(stallChatId, 401L, "check my calendar", T0.minusSeconds(10)));

        LlmRouter stallRouter = stubLlmRouter(request -> new LlmResponse(
                "resp-stall",
                request.model(),
                null,
                null, List.of(),
                List.of(LlmFixtures.toolCall(
                        "tc-esc",
                        "escalate_to_owner",
                        Map.of(
                                "reason", "owner_lookup_required",
                                "summary", "Needs owner calendar",
                                "soft_stall_bubbles", List.of("sec")))),
                "tool_use",
                new LlmUsage(50, 10, 0, 0, null, null, 0),
                10L));

        AtomicReference<IncomingBurstSettler> stallSettlerRef = new AtomicReference<>();
        StealthEscalationHandler escalationHandler = RunnerFixtures.stealthEscalationHandler(
                recordingHermes,
                runnerProps,
                contactSettingsService,
                id -> {
                    if (stallSettlerRef.get() != null) {
                        stallSettlerRef.get().cancelPendingBurst(id);
                    }
                },
                clock);

        DialogTurnRunner stallRunner = createRunner(
                stallClient,
                stallRouter,
                escalationHandler,
                id -> stallSettlerRef.get() != null && stallSettlerRef.get().hasPendingBurst(id));

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                    stallRunner.handle(ctx);
                    stallTurnDone.countDown();
                });
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                coordinator::submit,
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofMillis(200), Duration.ofMillis(200), Duration.ofMillis(200), Duration.ofSeconds(5)),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .peerMessagePreemptor(coordinator::cancelIfPreemptible)
                        .build()) {
            stallSettlerRef.set(settler);

            coordinator.submit(StateWebhookFixtures.incomingBurst(
                    "peer_message",
                    stallChatId,
                    "Eve",
                    "eve",
                    0,
                    List.of(new WebhookBurstMessage(
                            401L, "check my calendar", null, null, null, "2026-12-01T11:59:50Z", false, null)),
                    null));

            assertThat(inSoftStallPoll.await(3, TimeUnit.SECONDS)).isTrue();
            settler.submitPeerMessage(new PeerMessageWebhookPayload(
                    "peer_message",
                    stallChatId,
                    "Eve",
                    "eve",
                    1,
                    false,
                    null,
                    new WebhookBurstMessage(
                            402L, "hello?", null, null, null, "2026-12-01T11:59:59Z", false, null),
                    null));
            Thread.sleep(30);
            allowSoftStallSent.countDown();

            assertThat(stallTurnDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(stallInterrupted.get()).isFalse();
            assertThat(stallClient.cancelOutboundCalls).containsExactly("owner_lookup_required");
            assertThat(emittedEvents).hasSize(1);
            HermesWebhookEvent.EscalationEvent ev = (HermesWebhookEvent.EscalationEvent) emittedEvents.getFirst();
            assertThat(ev.mode()).isEqualTo("soft_stall");
            assertThat(ev.softStallStatus()).isEqualTo("sent");
            assertThat(ev.autonomyPaused()).isTrue();
        }
    }

    @Test
    void preCommitFreshnessGuardAbortsBeforeSendMessageAndSendReactionWithoutCorruptingSessionOrLeavingChat()
            throws Exception {
        for (String toolName : List.of("send_message", "send_reaction")) {
            long chatId = "send_message".equals(toolName) ? 8105L : 8106L;
            contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

            RecordingDialogClient dialogClient = new RecordingDialogClient(chatId);
            dialogClient.messages.add(peerMsg(chatId, 501L, "hey there", T0.minusSeconds(10)));

            AtomicInteger roundCounter = new AtomicInteger();
            Map<Long, Boolean> bufferedBurstByChat = new ConcurrentHashMap<>();

            LlmRouter llmRouter = stubLlmRouter(request -> {
                int round = roundCounter.incrementAndGet();
                if (round == 1) {
                    // Round 1 executes a non-terminal tool so committedDelta would be populated if not aborted.
                    return new LlmResponse(
                            "resp-r1",
                            request.model(),
                            null,
                            null, List.of(),
                            List.of(LlmFixtures.toolCall("tc-read", "read_chat", Map.of("limit", 5))),
                            "tool_use",
                            new LlmUsage(50, 10, 0, 0, null, null, 0),
                            10L);
                }
                // Buffer becomes pending right before send_message / send_reaction is committed.
                bufferedBurstByChat.put(chatId, true);
                Map<String, Object> toolArgs = "send_message".equals(toolName)
                        ? Map.of("text", List.of("stale reply"))
                        : Map.of("msg_id", 501L, "emoji", "👍");
                return new LlmResponse(
                        "resp-r2",
                        request.model(),
                        null,
                        null, List.of(),
                        List.of(LlmFixtures.toolCall("tc-term", toolName, toolArgs)),
                        "tool_use",
                        new LlmUsage(50, 10, 0, 0, null, null, 0),
                        10L);
            });

            DialogTurnRunner runner = createRunner(
                    dialogClient,
                    llmRouter,
                    (req, client) -> {},
                    id -> bufferedBurstByChat.getOrDefault(id, false));

            AtomicReference<DialogTurnTrigger.WakeTerminalStatus> wakeStatus = new AtomicReference<>();
            DialogTurnTrigger.DelayedBurstTrigger delayedTrigger = RunnerFixtures.delayedBurstTrigger(
                    1L,
                    chatId,
                    "http://127.0.0.1:8765/mcp/dialog",
                    "tok-" + chatId,
                    T0.plusSeconds(300),
                    List.of(new WebhookBurstMessage(
                            501L, "hey there", null, null, null, "2026-12-01T11:59:50Z", false, null)),
                    null,
                    wakeStatus::set);
            DialogTurnContext ctx = RunnerFixtures.dialogTurnContext(delayedTrigger, List.of(), () -> false);

            runner.handle(ctx);
            if (ctx.wakeOutcome() != null) {
                wakeStatus.set(ctx.wakeOutcome());
            }

            assertThat(dialogClient.markAsReadCalls).hasSize(1);
            assertThat(dialogClient.sentMessages).isEmpty();
            assertThat(dialogClient.sentReactions).isEmpty();
            assertThat(dialogClient.leaveChatCalls.get()).isZero();
            assertThat(wakeStatus.get()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);

            // CacheSession contains only the reconciled initial user history, with ZERO assistant/tool deltas.
            CacheSession session = sessionStore.peek(chatId).orElseThrow();
            assertThat(session.lastReconciledMsgId()).isEqualTo(501L);
            assertThat(session.turnCount()).isZero();
            assertThat(session.appendOnlyHistory()).hasSize(1);
            assertThat(session.appendOnlyHistory().getFirst().role())
                    .isEqualTo(com.impatient0.envoy.llm.LlmMessage.Role.USER);
        }
    }

    @Test
    void editDeleteMarkReadAndShadowDraftAlsoMarkCommittedBeforeWriteExecution() throws Exception {
        for (String toolName : List.of("edit_message", "delete_message", "mark_as_read", "save_shadow_draft")) {
            long chatId = 8110L + toolName.hashCode() % 100;
            if ("save_shadow_draft".equals(toolName)) {
                contactSettingsService.updateSettings(chatId, List.of("friend", "shadow"), null, false, null, false);
            } else {
                contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);
            }

            CountDownLatch inWrite = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);
            CountDownLatch turnDone = new CountDownLatch(1);
            AtomicReference<Boolean> interruptedDuringWrite = new AtomicReference<>(false);
            AtomicReference<Boolean> draftSaved = new AtomicReference<>(false);

            RecordingDialogClient client = new RecordingDialogClient(chatId) {
                @Override
                public OutboundJobQueuedResponse editMessage(long msgId, String text) {
                    awaitWriteWindow();
                    return new OutboundJobQueuedResponse("queued", "job-edit-1", 1);
                }

                @Override
                public OutboundJobQueuedResponse deleteMessage(long msgId) {
                    awaitWriteWindow();
                    return new OutboundJobQueuedResponse("queued", "job-del-1", 1);
                }

                @Override
                public OutboundJobQueuedResponse markAsRead(
                        long upToMsgId,
                        Double holdInChatSec,
                        Double offlineDelaySec,
                        Boolean startTyping,
                        Double typingDelaySec,
                        Double mediaIngestionSpeed) {
                    if (Boolean.TRUE.equals(startTyping)) {
                        return super.markAsRead(
                                upToMsgId,
                                holdInChatSec,
                                offlineDelaySec,
                                startTyping,
                                typingDelaySec,
                                mediaIngestionSpeed);
                    }
                    awaitWriteWindow();
                    return new OutboundJobQueuedResponse("queued", "job-mr-1", 1);
                }

                private void awaitWriteWindow() {
                    inWrite.countDown();
                    try {
                        allowFinish.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        interruptedDuringWrite.set(true);
                        Thread.currentThread().interrupt();
                    }
                }
            };
            client.unreadCount.set(0);
            client.messages.add(peerMsg(chatId, 601L, "hey", T0.minusSeconds(10)));

            Map<String, Object> args = switch (toolName) {
                case "edit_message" -> Map.of("msg_id", 600L, "text", "fixed typo");
                case "delete_message" -> Map.of("msg_id", 600L);
                case "mark_as_read" -> Map.of("up_to_msg_id", 601L);
                case "save_shadow_draft" -> Map.of("bubbles", List.of("draft reply"), "notes", "boss review");
                default -> throw new IllegalStateException(toolName);
            };

            LlmRouter router = stubLlmRouter(request -> new LlmResponse(
                    "resp-" + toolName,
                    request.model(),
                    null,
                    null, List.of(),
                    List.of(LlmFixtures.toolCall("tc-" + toolName, toolName, args)),
                    "tool_use",
                    new LlmUsage(50, 10, 0, 0, null, null, 0),
                    10L));

            AtomicReference<IncomingBurstSettler> settlerRef = new AtomicReference<>();
            RunnerProperties runnerProps = new RunnerProperties();
            runnerProps.setTimezone("+03:00");
            ShadowDraftNotifier draftNotifier = (draft, policy, name) -> {
                if ("save_shadow_draft".equals(toolName)) {
                    inWrite.countDown();
                    try {
                        allowFinish.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        interruptedDuringWrite.set(true);
                        Thread.currentThread().interrupt();
                    }
                    draftSaved.set(true);
                }
            };
            DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                            policyResolver,
                            ToolpackShaper.forStaticCatalog(catalog),
                            DialogToolCatalog.loadDefault(),
                            (url, token) -> client,
                            router,
                            new PromptAssembler(),
                            PromptResourceLoader.forStatic("Runtime rules.", ""),
                            sessionStore,
                            ContactMemoryProvider.noop(),
                            (req, c) -> {},
                            draftNotifier,
                            stateConfig.directiveRepository(jdbi),
                            stateConfig.surfacedAbortRepository(jdbi),
                            stateConfig.shadowDraftRepository(jdbi),
                            stateConfig.turnTelemetryRepository(jdbi),
                            runnerProps,
                            JSON_MAPPER,
                            clock)
                    .tokenMinter((id, mode, ttlSec) -> new MintedDialogTokenResponse(
                            id,
                            mode,
                            T0.plusSeconds(ttlSec).getEpochSecond(),
                            "http://127.0.0.1:8765/mcp/dialog",
                            "tok-" + id + "-" + mode))
                    .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                    .focusPacingEngine(SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()))
                    .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()))
                    .contactSettingsService(contactSettingsService)
                    .pendingBurstChecker(id -> settlerRef.get() != null && settlerRef.get().hasPendingBurst(id))
                    .build();

            try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                        if (ctx.latestBurst().burstMessages().getFirst().msgId() == 601L) {
                            runner.handle(ctx);
                            turnDone.countDown();
                        }
                    });
                    IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                    coordinator::submit,
                                    () -> StateWebhookFixtures.burstSettleConfig(
                                            Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(5)),
                                    clock)
                            .contactSettingsService(contactSettingsService)
                            .peerMessagePreemptor(coordinator::cancelIfPreemptible)
                            .build()) {
                settlerRef.set(settler);

                coordinator.submit(StateWebhookFixtures.incomingBurst(
                        "peer_message",
                        chatId,
                        "Peer",
                        "peer",
                        0,
                        List.of(new WebhookBurstMessage(
                                601L, "hey", null, null, null, "2026-12-01T11:59:50Z", false, null)),
                        null));

                assertThat(inWrite.await(3, TimeUnit.SECONDS)).isTrue();
                settler.submitPeerMessage(new PeerMessageWebhookPayload(
                        "peer_message",
                        chatId,
                        "Peer",
                        "peer",
                        1,
                        false,
                        null,
                        new WebhookBurstMessage(
                                602L, "new msg", null, null, null, "2026-12-01T11:59:59Z", false, null),
                        null));
                Thread.sleep(20);
                allowFinish.countDown();

                assertThat(turnDone.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(interruptedDuringWrite.get()).isFalse();
                if ("save_shadow_draft".equals(toolName)) {
                    assertThat(draftSaved.get()).isTrue();
                }
            }
        }
    }

    private DialogTurnRunner createRunner(
            DialogClient dialogClient,
            LlmRouter llmRouter,
            EscalationHandler escalationHandler,
            java.util.function.LongPredicate pendingBurstChecker) {
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        return RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> dialogClient,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        escalationHandler,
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
                        T0.plusSeconds(ttlSec).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + chatId + "-" + mode))
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()))
                .contactSettingsService(contactSettingsService)
                .pendingBurstChecker(pendingBurstChecker)
                .build();
    }

    @FunctionalInterface
    private interface InterruptibleLlmFn {
        LlmResponse apply(LlmRequest request) throws InterruptedException;
    }

    private static LlmRouter stubLlmRouter(InterruptibleLlmFn fn) {
        return LlmFixtures.stubRouter(fn::apply);
    }

    private static MessageRecord peerMsg(long chatId, long msgId, String text, Instant at) {
        return new MessageRecord(
                chatId, msgId, chatId, false, "peer", text, null, null, null, at.getEpochSecond(), null, null, List.of(), at.getEpochSecond());
    }

    private static class RecordingDialogClient implements DialogClient {
        final long chatId;
        final List<MessageRecord> messages = new CopyOnWriteArrayList<>();
        final AtomicInteger unreadCount = new AtomicInteger(1);
        final Queue<List<String>> sentMessages = new ConcurrentLinkedQueue<>();
        final Queue<String> sentReactions = new ConcurrentLinkedQueue<>();
        final Queue<Long> markAsReadCalls = new ConcurrentLinkedQueue<>();
        final Queue<String> cancelOutboundCalls = new ConcurrentLinkedQueue<>();
        final AtomicInteger leaveChatCalls = new AtomicInteger();
        final AtomicInteger jobSeq = new AtomicInteger();

        RecordingDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat() {
            return readChat(null, null, null, null);
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            List<MessageRecord> filtered = messages.stream()
                    .filter(m -> afterMsgId == null || m.msgId() > afterMsgId)
                    .toList();
            return McpFixtures.readChatResponse(
                    chatId,
                    "Peer " + chatId,
                    "peer" + chatId,
                    "online",
                    null,
                    false,
                    unreadCount.get(),
                    false,
                    null,
                    null,
                    null,
                    filtered,
                    false,
                    null,
                    null,
                    true,
                    T0.minusSeconds(5).getEpochSecond());
        }

        @Override
        public SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse sendMessage(
                List<OutboundBubble> bubbles,
                Boolean markRead,
                Double patience,
                Double holdInChatSec,
                Double offlineDelaySec,
                Double typingDelaySec,
                Double readingPauseSec,
                Double mediaIngestionSpeed) {
            sentMessages.add(bubbles.stream().map(OutboundBubble::text).toList());
            return new OutboundJobQueuedResponse(
                    "queued", "job-" + jobSeq.incrementAndGet(), 1);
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
            return new OutboundJobQueuedResponse(
                    "queued", "job-react-" + jobSeq.incrementAndGet(), 1);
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
            return new OutboundJobQueuedResponse(
                    "queued", "job-sticker-" + jobSeq.incrementAndGet(), 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobQueuedResponse markAsRead(
                long upToMsgId,
                Double holdInChatSec,
                Double offlineDelaySec,
                Boolean startTyping,
                Double typingDelaySec,
                Double mediaIngestionSpeed) {
            markAsReadCalls.add(upToMsgId);
            unreadCount.set(0);
            return new OutboundJobQueuedResponse(
                    "queued", "job-read-" + jobSeq.incrementAndGet(), 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double holdInChatSec, Double offlineDelaySec) {
            leaveChatCalls.incrementAndGet();
            return new LeaveChatResponse("ok", chatId, false);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            cancelOutboundCalls.add(reason);
            return new CancelOutboundJobsResponse("ok", chatId, 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            return null;
        }

        @Override
        public void close() {}
    }
}
