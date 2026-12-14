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
import com.impatient0.envoy.mcp.AbortedDraftSummary;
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
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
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
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies Slice C outbound {@code send_message} turn serialization, {@code active_outbound_job}
 * guard in {@code tryEarlyReadBeforeLlm}, and already-read in-chat pre-send typing + positive hold
 * preservation on {@code noop} (ADR 0004 §4, ADR 0005 §2–§3).
 */
class DialogTurnRunnerOutboundSerializationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private StateConfiguration stateConfig;
    private Jdbi jdbi;
    private PolicyCatalog catalog;
    private ContactSettingsService contactSettingsService;
    private FocusPacingEngine focusEngine;
    private CacheSessionStore sessionStore;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("outbound-serial-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        stateConfig = new StateConfiguration();
        jdbi = stateConfig.jdbi(dataSource);
        catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        Clock fixedClock = Clock.fixed(T0, ZoneOffset.UTC);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, fixedClock);
        focusEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> Math.exp(-1.0));
        sessionStore = new CacheSessionStore();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void waitsForInProgressSendMessageUntilSentAndRereadsChatOnceBeforeLlm() throws Exception {
        long chatId = 9201L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"got it\"}]}")));

        ScriptedDialogClient dialog = new ScriptedDialogClient(chatId);
        OutboundJobRecord activeJob = sendJob("job-send-1", chatId, "in_progress", List.of("one sec"));
        dialog.readResponses.add(readChat(chatId, 1, true, activeJob, null, List.of(
                peerMsg(chatId, 10L, "first"),
                peerMsg(chatId, 11L, "and second?"))));
        dialog.readResponses.add(readChat(chatId, 1, true, null, null, List.of(
                peerMsg(chatId, 10L, "first"),
                daemonMsg(chatId, 11L, "one sec"),
                peerMsg(chatId, 12L, "and second?"))));
        dialog.jobStatusQueue.add(jobStatus("job-send-1", chatId, "queued", List.of()));
        dialog.jobStatusQueue.add(jobStatus("job-send-1", chatId, "in_progress", List.of()));
        dialog.jobStatusQueue.add(jobStatus("job-send-1", chatId, "sent", List.of(11L)));

        RunnerProperties props = fastPollingProperties();
        DialogTurnRunner runner = createRunner(dialog, props, Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);

        IncomingBurstWebhookPayload burst = webhook(chatId, 1, true,
                List.of(new WebhookBurstMessage(12L, "and second?", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(dialog.readChatCallCount).isEqualTo(2);
        assertThat(dialog.polledJobIds).containsExactly("job-send-1", "job-send-1", "job-send-1");
        assertThat(dialog.markAsReadCalls).hasSize(1);
        assertThat(dialog.markAsReadCalls.getFirst().upToMsgId()).isEqualTo(12L);
        assertThat(dialog.sendCalls).hasSize(1);
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("one sec"))
                .withRequestBody(containing("and second?")));

        // Also verify handleScheduledWake (DelayedBurstTrigger) serializes queued send_message and re-reads once.
        long wakeChatId = 9202L;
        contactSettingsService.updateSettings(wakeChatId, List.of("friend"), null, false, null, false);
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"already covered\"}")));

        ScriptedDialogClient wakeDialog = new ScriptedDialogClient(wakeChatId);
        OutboundJobRecord wakeJob = sendJob("job-wake-1", wakeChatId, "queued", List.of("on it"));
        wakeDialog.readResponses.add(readChat(wakeChatId, 1, false, wakeJob, null, List.of(
                peerMsg(wakeChatId, 20L, "ping"))));
        wakeDialog.readResponses.add(readChat(wakeChatId, 1, false, null, null, List.of(
                peerMsg(wakeChatId, 20L, "ping"),
                daemonMsg(wakeChatId, 21L, "on it"),
                peerMsg(wakeChatId, 22L, "ty"))));
        wakeDialog.jobStatusQueue.add(jobStatus("job-wake-1", wakeChatId, "sent", List.of(21L)));

        DialogTurnRunner wakeRunner = createRunner(wakeDialog, props, Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        DialogTurnTrigger.DelayedBurstTrigger wakeTrigger = RunnerFixtures.delayedBurstTrigger(
                1L,
                wakeChatId,
                "http://127.0.0.1:8765/mcp/dialog",
                "tok-wake",
                T0.plusSeconds(300),
                List.of(new WebhookBurstMessage(22L, "ty", null, null, null, "2026-12-01T12:00:00Z", false, null)),
                null);
        DialogTurnContext wakeCtx = RunnerFixtures.dialogTurnContext(wakeTrigger, List.of(), () -> false);
        wakeRunner.handle(wakeCtx);

        assertThat(wakeDialog.readChatCallCount).isEqualTo(2);
        assertThat(wakeDialog.polledJobIds).containsExactly("job-wake-1");
        assertThat(wakeCtx.wakeOutcome()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("on it"))
                .withRequestBody(containing("ty")));
    }

    @Test
    void waitsUntilAbortedNewMessageAndSurfacesAbortedDraftOnReread() throws Exception {
        long chatId = 9203L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"revised reply\"}]}")));

        ScriptedDialogClient dialog = new ScriptedDialogClient(chatId);
        OutboundJobRecord activeJob = sendJob("job-abort-1", chatId, "in_progress", List.of("nevermind that"));
        AbortedDraftSummary abortedDraft = new AbortedDraftSummary(
                "job-abort-1",
                "aborted_new_message",
                List.of(),
                List.of("nevermind that"));
        dialog.readResponses.add(readChat(chatId, 1, false, activeJob, null, List.of(
                peerMsg(chatId, 30L, "wait"))));
        dialog.readResponses.add(readChat(chatId, 1, false, null, abortedDraft, List.of(
                peerMsg(chatId, 30L, "wait"),
                peerMsg(chatId, 31L, "actually change plans"))));
        dialog.jobStatusQueue.add(jobStatus("job-abort-1", chatId, "aborted_new_message", List.of()));

        DialogTurnRunner runner = createRunner(
                dialog, fastPollingProperties(), Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);

        IncomingBurstWebhookPayload burst = webhook(chatId, 1, false,
                List.of(new WebhookBurstMessage(31L, "actually change plans", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(dialog.readChatCallCount).isEqualTo(2);
        assertThat(dialog.polledJobIds).containsExactly("job-abort-1");
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("aborted_draft_recovery:"))
                .withRequestBody(containing("job-abort-1"))
                .withRequestBody(containing("nevermind that")));
    }

    @Test
    void silentlyAbortsAndResetsFocusOnHumanTakeoverDuringOutboundWait() throws Exception {
        // 1. Terminal status "aborted_human_takeover"
        long chatStatusAbort = 9204L;
        contactSettingsService.updateSettings(chatStatusAbort, List.of("friend"), null, false, null, false);
        focusEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(chatStatusAbort), chatStatusAbort, 2, false, null, T0);
        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(chatStatusAbort), chatStatusAbort, T0))
                .isPositive();

        ScriptedDialogClient statusDialog = new ScriptedDialogClient(chatStatusAbort);
        statusDialog.readResponses.add(readChat(
                chatStatusAbort, 1, false,
                sendJob("job-takeover-1", chatStatusAbort, "in_progress", List.of("hey")),
                null,
                List.of(peerMsg(chatStatusAbort, 40L, "yo"))));
        statusDialog.jobStatusQueue.add(jobStatus("job-takeover-1", chatStatusAbort, "aborted_human_takeover", List.of()));

        DialogTurnRunner runner = createRunner(
                statusDialog, fastPollingProperties(), Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload burst1 = webhook(chatStatusAbort, 1, false,
                List.of(new WebhookBurstMessage(40L, "yo", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatStatusAbort, burst1, List.of(burst1), () -> false));

        assertThat(statusDialog.readChatCallCount).isEqualTo(1);
        assertThat(statusDialog.markAsReadCalls).isEmpty();
        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(chatStatusAbort), chatStatusAbort, T0))
                .isZero();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // 2. Silent-abort TgCadenceToolException ([human_takeover_active]) from getJobStatus
        long chatExceptionAbort = 9205L;
        contactSettingsService.updateSettings(chatExceptionAbort, List.of("friend"), null, false, null, false);
        focusEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(chatExceptionAbort), chatExceptionAbort, 2, false, null, T0);
        assertThat(focusEngine.currentFocus(
                        contactSettingsService.resolvePolicy(chatExceptionAbort), chatExceptionAbort, T0))
                .isPositive();

        ScriptedDialogClient exceptionDialog = new ScriptedDialogClient(chatExceptionAbort);
        exceptionDialog.readResponses.add(readChat(
                chatExceptionAbort, 1, false,
                sendJob("job-takeover-2", chatExceptionAbort, "queued", List.of("hey")),
                null,
                List.of(peerMsg(chatExceptionAbort, 41L, "yo"))));
        exceptionDialog.throwTakeoverOnGetJobStatus = true;

        DialogTurnRunner exceptionRunner = createRunner(
                exceptionDialog, fastPollingProperties(), Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload burst2 = webhook(chatExceptionAbort, 1, false,
                List.of(new WebhookBurstMessage(41L, "yo", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        exceptionRunner.handle(RunnerFixtures.dialogTurnContext(chatExceptionAbort, burst2, List.of(burst2), () -> false));

        assertThat(exceptionDialog.readChatCallCount).isEqualTo(1);
        assertThat(exceptionDialog.markAsReadCalls).isEmpty();
        assertThat(focusEngine.currentFocus(
                        contactSettingsService.resolvePolicy(chatExceptionAbort), chatExceptionAbort, T0))
                .isZero();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void abortsWaitImmediatelyOnContextCancelledOrPendingBurst() throws Exception {
        // 1. context.isCancelled() flips true during polling
        long chatCancel = 9206L;
        contactSettingsService.updateSettings(chatCancel, List.of("friend"), null, false, null, false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ScriptedDialogClient cancelDialog = new ScriptedDialogClient(chatCancel);
        cancelDialog.readResponses.add(readChat(
                chatCancel, 1, false,
                sendJob("job-cancel-1", chatCancel, "in_progress", List.of("wait")),
                null,
                List.of(peerMsg(chatCancel, 50L, "hi"))));
        cancelDialog.onGetJobStatus = jobId -> {
            cancelled.set(true);
            return jobStatus(jobId, chatCancel, "in_progress", List.of());
        };

        RunnerProperties props = fastPollingProperties();
        props.setOutboundSendWaitTimeout(Duration.ofSeconds(10));
        DialogTurnRunner cancelRunner = createRunner(
                cancelDialog, props, Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload burstCancel = webhook(chatCancel, 1, false,
                List.of(new WebhookBurstMessage(50L, "hi", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        cancelRunner.handle(RunnerFixtures.dialogTurnContext(chatCancel, burstCancel, List.of(burstCancel), cancelled::get));

        assertThat(cancelDialog.polledJobIds).containsExactly("job-cancel-1");
        assertThat(cancelDialog.readChatCallCount).isEqualTo(1);
        assertThat(cancelDialog.markAsReadCalls).isEmpty();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // 2. pendingBurstChecker.test(chatId) flips true during polling
        long chatBurst = 9207L;
        contactSettingsService.updateSettings(chatBurst, List.of("friend"), null, false, null, false);
        AtomicBoolean pendingBurst = new AtomicBoolean(false);
        ScriptedDialogClient burstDialog = new ScriptedDialogClient(chatBurst);
        burstDialog.readResponses.add(readChat(
                chatBurst, 1, false,
                sendJob("job-burst-1", chatBurst, "in_progress", List.of("wait")),
                null,
                List.of(peerMsg(chatBurst, 51L, "hi"))));
        burstDialog.onGetJobStatus = jobId -> {
            pendingBurst.set(true);
            return jobStatus(jobId, chatBurst, "in_progress", List.of());
        };

        DialogTurnRunner burstRunner = createRunner(
                burstDialog, props, Clock.fixed(T0, ZoneOffset.UTC), null, id -> pendingBurst.get());
        IncomingBurstWebhookPayload burst2 = webhook(chatBurst, 1, false,
                List.of(new WebhookBurstMessage(51L, "hi", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        burstRunner.handle(RunnerFixtures.dialogTurnContext(chatBurst, burst2, List.of(burst2), () -> false));

        assertThat(burstDialog.polledJobIds).containsExactly("job-burst-1");
        assertThat(burstDialog.readChatCallCount).isEqualTo(1);
        assertThat(burstDialog.markAsReadCalls).isEmpty();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void skipsEarlyReadBeforeLlmWhenActiveOutboundJobIsNonNullAfterWaitTimeout() throws Exception {
        long chatId = 9208L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"still delivering\"}")));

        OutboundJobRecord stuckJob = sendJob("job-stuck-1", chatId, "in_progress", List.of("typing forever"));
        ScriptedDialogClient dialog = new ScriptedDialogClient(chatId);
        dialog.readResponses.add(readChat(chatId, 1, true, stuckJob, null, List.of(peerMsg(chatId, 60L, "hello?"))));
        dialog.readResponses.add(readChat(chatId, 1, true, stuckJob, null, List.of(peerMsg(chatId, 60L, "hello?"))));
        dialog.onGetJobStatus = jobId -> stuckJob;

        RunnerProperties props = new RunnerProperties();
        props.setTimezone("+03:00");
        props.setOutboundSendWaitPollInterval(Duration.ofMillis(2));
        props.setOutboundSendWaitTimeout(Duration.ofMillis(12));

        DialogTurnRunner runner = createRunner(dialog, props, Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload burst = webhook(chatId, 1, true,
                List.of(new WebhookBurstMessage(60L, "hello?", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(dialog.polledJobIds).isNotEmpty();
        assertThat(dialog.readChatCallCount).isEqualTo(2);
        assertThat(dialog.markAsReadCalls).isEmpty();
        assertThat(dialog.leaveChatCalls).isEmpty();
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("active_outbound_job:"))
                .withRequestBody(containing("job-stuck-1")));
    }

    @Test
    void alreadyReadInChatBurstTriggersPreSendTypingWithShortBeatAndCreditsLlmLatency() throws Exception {
        long chatId = 9209L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, false, null, false);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("send_message", "{\"bubbles\":[{\"text\":\"on my way\"}]}")));

        AtomicReference<Instant> virtualNow = new AtomicReference<>(T0);
        Clock liveClock = new MutableClock(virtualNow);
        LlmRouter timingRouter = timingLlmRouter(virtualNow, Duration.ofMillis(1600));

        // 1. Default policies.yaml min_ingestion_delay=1s -> 25 chars / 25 cps * jitter clamps to 1.0s;
        //    1600ms LLM latency yields typingCreditSec = 1.6 - 1.0 = 0.6s and readingPauseSec = 0.0s.
        ScriptedDialogClient dialog = new ScriptedDialogClient(chatId);
        dialog.readResponses.add(readChat(chatId, 0, true, null, null, List.of(
                peerMsg(chatId, 70L, "you still coming tonight?"))));

        DialogTurnRunner runner = createRunner(
                dialog, fastPollingProperties(), liveClock, timingRouter, id -> false);
        IncomingBurstWebhookPayload burst = webhook(chatId, 0, true,
                List.of(new WebhookBurstMessage(70L, "you still coming tonight?", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(dialog.markAsReadCalls).hasSize(1);
        MarkAsReadCall readCall = dialog.markAsReadCalls.getFirst();
        assertThat(readCall.upToMsgId()).isEqualTo(70L);
        assertThat(readCall.startTyping()).isTrue();
        assertThat(readCall.typingDelaySec()).isCloseTo(1.0, within(1e-6));
        assertThat(readCall.mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(dialog.sendCalls).hasSize(1);
        assertThat(dialog.sendCalls.getFirst().typingCreditSec())
                .isNotNull()
                .isCloseTo(0.6, within(1e-6));
        assertThat(dialog.sendCalls.getFirst().readingPauseSec()).isCloseTo(0.0, within(1e-6));

        // 2. Also verify lowered min_ingestion_delay (0.2s) passes exact typingDelaySec (no 0.5s floor) after outbound wait.
        long chatLowBeat = 9210L;
        contactSettingsService.updateSettings(chatLowBeat, List.of("friend"), null, false, null, false);
        String shortBeatYaml = java.nio.file.Files.readString(Path.of("config/policies.yaml"))
                .replace("min_ingestion_delay: 1s", "min_ingestion_delay: 200ms");
        PolicyCatalog shortBeatCatalog = new PolicyLoader().loadYaml(shortBeatYaml);
        FocusPacingEngine shortBeatFocus = SchedulerFixtures.focusPacingEngine(shortBeatCatalog, () -> Math.exp(-1.0));
        ScriptedDialogClient lowBeatDialog = new ScriptedDialogClient(chatLowBeat);
        lowBeatDialog.readResponses.add(readChat(
                chatLowBeat, 1, true,
                sendJob("job-prev-1", chatLowBeat, "in_progress", List.of("hey")),
                null,
                List.of(peerMsg(chatLowBeat, 71L, "ok"))));
        lowBeatDialog.readResponses.add(readChat(
                chatLowBeat, 0, true,
                null,
                null,
                List.of(daemonMsg(chatLowBeat, 72L, "hey"), peerMsg(chatLowBeat, 73L, "k"))));
        lowBeatDialog.jobStatusQueue.add(jobStatus("job-prev-1", chatLowBeat, "sent", List.of(72L)));

        DialogTurnRunner lowBeatRunner = RunnerFixtures.dialogTurnRunnerBuilder(
                        PolicyResolver.forStaticCatalog(shortBeatCatalog),
                        ToolpackShaper.forStaticCatalog(shortBeatCatalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> lowBeatDialog,
                        timingRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        new CacheSessionStore(),
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, policy, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        fastPollingProperties(),
                        JSON_MAPPER,
                        liveClock)
                .tokenMinter((cid, mode, ttl) -> new MintedDialogTokenResponse(
                        cid,
                        mode,
                        liveClock.instant().plusSeconds(ttl).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok"))
                .tgCadenceReadOnly(new NoopReadOnlyClient())
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(shortBeatFocus)
                .turnPacingClassifier(
                        TurnPacingClassifier.deterministicOnly(PolicyCatalogProvider.staticCatalog(shortBeatCatalog)))
                .contactSettingsService(contactSettingsService)
                .build();

        virtualNow.set(T0);
        // Stale webhook had unread=1, refreshed read_chat after wait has unread=0 & daemon_in_chat=true.
        IncomingBurstWebhookPayload burstLow = webhook(chatLowBeat, 1, true,
                List.of(new WebhookBurstMessage(73L, "k", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        lowBeatRunner.handle(RunnerFixtures.dialogTurnContext(chatLowBeat, burstLow, List.of(burstLow), () -> false));

        assertThat(lowBeatDialog.markAsReadCalls).hasSize(1);
        assertThat(lowBeatDialog.markAsReadCalls.getFirst().startTyping()).isTrue();
        assertThat(lowBeatDialog.markAsReadCalls.getFirst().typingDelaySec()).isCloseTo(0.2, within(1e-6));
        assertThat(lowBeatDialog.sendCalls).hasSize(1);
        assertThat(lowBeatDialog.sendCalls.getFirst().typingCreditSec())
                .isNotNull()
                .isCloseTo(1.4, within(1e-6));
        assertThat(lowBeatDialog.sendCalls.getFirst().readingPauseSec()).isCloseTo(0.0, within(1e-6));
    }

    @Test
    void alreadyReadInChatNoopPreservesPositiveHoldInChatInsteadOfZero() throws Exception {
        long chatAlreadyReadNoop = 9211L;
        contactSettingsService.updateSettings(chatAlreadyReadNoop, List.of("friend"), null, false, null, false);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(toolCallResponse("noop", "{\"reason\":\"no reply needed\"}")));

        ScriptedDialogClient dialog = new ScriptedDialogClient(chatAlreadyReadNoop);
        dialog.readResponses.add(readChat(chatAlreadyReadNoop, 0, true, null, null, List.of(
                peerMsg(chatAlreadyReadNoop, 80L, "haha ok"))));

        DialogTurnRunner runner = createRunner(
                dialog, fastPollingProperties(), Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload burst = webhook(chatAlreadyReadNoop, 0, true,
                List.of(new WebhookBurstMessage(80L, "haha ok", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        runner.handle(RunnerFixtures.dialogTurnContext(chatAlreadyReadNoop, burst, List.of(burst), () -> false));

        assertThat(dialog.markAsReadCalls).hasSize(1);
        assertThat(dialog.markAsReadCalls.getFirst().startTyping()).isTrue();
        assertThat(dialog.markAsReadCalls.getFirst().typingDelaySec()).isCloseTo(1.0, within(1e-6));
        assertThat(dialog.leaveChatCalls).hasSize(1);
        assertThat(dialog.leaveChatCalls.getFirst().afterSec()).isPositive();
        assertThat(dialog.leaveChatCalls.getFirst().offlineDelaySec()).isPositive();

        // Contrast: unread early_read_before_llm -> noop still calls leave_chat(0.0, offlineSec).
        long chatUnreadNoop = 9212L;
        contactSettingsService.updateSettings(chatUnreadNoop, List.of("friend"), null, false, null, false);
        ScriptedDialogClient unreadDialog = new ScriptedDialogClient(chatUnreadNoop);
        unreadDialog.readResponses.add(readChat(chatUnreadNoop, 1, true, null, null, List.of(
                peerMsg(chatUnreadNoop, 81L, "haha ok"))));

        DialogTurnRunner unreadRunner = createRunner(
                unreadDialog, fastPollingProperties(), Clock.fixed(T0, ZoneOffset.UTC), null, id -> false);
        IncomingBurstWebhookPayload unreadBurst = webhook(chatUnreadNoop, 1, true,
                List.of(new WebhookBurstMessage(81L, "haha ok", null, null, null, "2026-12-01T12:00:00Z", false, null)));
        unreadRunner.handle(RunnerFixtures.dialogTurnContext(chatUnreadNoop, unreadBurst, List.of(unreadBurst), () -> false));

        assertThat(unreadDialog.leaveChatCalls).hasSize(1);
        assertThat(unreadDialog.leaveChatCalls.getFirst().afterSec()).isEqualTo(0.0);
    }

    private RunnerProperties fastPollingProperties() {
        RunnerProperties props = new RunnerProperties();
        props.setTimezone("+03:00");
        props.setOutboundSendWaitPollInterval(Duration.ZERO);
        props.setOutboundSendWaitTimeout(Duration.ofSeconds(5));
        return props;
    }

    private DialogTurnRunner createRunner(
            ScriptedDialogClient dialog,
            RunnerProperties props,
            Clock clock,
            LlmRouter customLlmRouter,
            LongPredicate pendingBurstChecker) {
        PolicyResolver policyResolver = PolicyResolver.forStaticCatalog(catalog);
        LlmRouter llmRouter = customLlmRouter != null ? customLlmRouter : buildWireMockLlmRouter();
        return RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(catalog),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> dialog,
                        llmRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("Runtime rules.", ""),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> client.cancelOutboundJobs(req.reason()),
                        (draft, policy, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        props,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((cid, mode, ttl) -> new MintedDialogTokenResponse(
                        cid,
                        mode,
                        clock.instant().plusSeconds(ttl).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok-" + cid + "-" + mode))
                .tgCadenceReadOnly(new NoopReadOnlyClient())
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(
                        TurnPacingClassifier.deterministicOnly(PolicyCatalogProvider.staticCatalog(catalog)))
                .contactSettingsService(contactSettingsService)
                .pendingBurstChecker(pendingBurstChecker)
                .build();
    }

    private LlmRouter buildWireMockLlmRouter() {
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);
        return LlmFixtures.router(llmProps, Duration.ofSeconds(5));
    }

    private LlmRouter timingLlmRouter(AtomicReference<Instant> virtualNow, Duration latency) {
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);
        return LlmFixtures.interceptingRouter(llmProps, Duration.ofSeconds(5), (request, delegate) -> {
            LlmResponse resp = delegate.complete(request);
            virtualNow.updateAndGet(t -> t.plus(latency));
            return resp;
        });
    }

    private static OutboundJobRecord sendJob(String jobId, long chatId, String status, List<String> bubbles) {
        return new OutboundJobRecord(
                jobId, chatId, "send_message", bubbles.stream().map(OutboundBubble::plain).toList(),
                null, null, true, 0.7, status, List.of(), null, 0L, 0L);
    }

    private static OutboundJobRecord jobStatus(String jobId, long chatId, String status, List<Long> sentMsgIds) {
        return new OutboundJobRecord(
                jobId, chatId, "send_message", List.of(), null, null, true, 0.7, status, sentMsgIds, null, 0L, 0L);
    }

    private static MessageRecord peerMsg(long chatId, long msgId, String text) {
        long ts = T0.getEpochSecond();
        return new MessageRecord(
                chatId, msgId, chatId, false, "peer", text, null, null, null, ts, null, null, List.of(), ts);
    }

    private static MessageRecord daemonMsg(long chatId, long msgId, String text) {
        long ts = T0.getEpochSecond();
        return new MessageRecord(
                chatId, msgId, 1L, true, "daemon", text, null, null, null, ts, null, null, List.of(), ts);
    }

    private static ReadChatResponse readChat(
            long chatId,
            int unreadCount,
            boolean daemonInChat,
            OutboundJobRecord activeJob,
            AbortedDraftSummary abortedDraft,
            List<MessageRecord> messages) {
        return McpFixtures.readChatResponse(
                chatId, "Peer", "peer", "online", null, false, unreadCount, false, null,
                activeJob, abortedDraft, messages, false, null, null, daemonInChat, null);
    }

    private static IncomingBurstWebhookPayload webhook(
            long chatId, int unreadCount, boolean daemonInChat, List<WebhookBurstMessage> messages) {
        return StateWebhookFixtures.incomingBurst(
                "peer_message", chatId, "Peer", "peer", unreadCount, messages, null, daemonInChat, null);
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

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> ref;

        MutableClock(AtomicReference<Instant> ref) {
            this.ref = ref;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return ref.get();
        }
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
            List<String> bubbles,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {}

    private static final class NoopReadOnlyClient implements TgCadenceReadOnlyOperations {
        @Override
        public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
            return new InboxStatusResponse("offline", false, null, List.of(), null);
        }

        @Override
        public ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<StyleProfile> getStyleProfile(long chatId, Integer maxSamples) {
            return Optional.empty();
        }
    }

    private static final class ScriptedDialogClient implements DialogClient {
        private final long chatId;
        final Queue<ReadChatResponse> readResponses = new ArrayDeque<>();
        final Queue<OutboundJobRecord> jobStatusQueue = new ArrayDeque<>();
        final List<String> polledJobIds = new ArrayList<>();
        final List<MarkAsReadCall> markAsReadCalls = new ArrayList<>();
        final List<LeaveChatCall> leaveChatCalls = new ArrayList<>();
        final List<SendCall> sendCalls = new ArrayList<>();
        int readChatCallCount;
        ReadChatResponse lastRead;
        boolean throwTakeoverOnGetJobStatus;
        java.util.function.Function<String, OutboundJobRecord> onGetJobStatus;

        ScriptedDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat() {
            return readChat(null, null, null, null);
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            readChatCallCount++;
            ReadChatResponse next = readResponses.poll();
            if (next != null) {
                lastRead = next;
            }
            return lastRead;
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
            sendCalls.add(new SendCall(
                    bubbles.stream().map(OutboundBubble::text).toList(),
                    typingCreditSec,
                    readingPauseSec,
                    mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-send-new", 1);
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
            return new LeaveChatResponse("scheduled", chatId, true);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", chatId, 0, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            polledJobIds.add(jobId);
            if (throwTakeoverOnGetJobStatus) {
                throw new TgCadenceToolException(
                        "get_job_status",
                        WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                        "human_takeover_active",
                        "Human active",
                        "[human_takeover_active] Human active");
            }
            if (onGetJobStatus != null) {
                return onGetJobStatus.apply(jobId);
            }
            OutboundJobRecord next = jobStatusQueue.poll();
            if (next != null) {
                return next;
            }
            return jobStatus(jobId, chatId, "sent", List.of(1L));
        }

        @Override
        public void close() {}
    }
}
