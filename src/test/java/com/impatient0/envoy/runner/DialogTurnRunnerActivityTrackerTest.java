package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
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
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.state.StateConfiguration;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class DialogTurnRunnerActivityTrackerTest {

    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private StateConfiguration stateConfig;
    private Jdbi jdbi;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private CacheSessionStore sessionStore;
    private ChatActivityTracker activityTracker;
    private LastPromptSnapshotStore promptSnapshotStore;
    private Clock clock;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("runner-activity.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        stateConfig = new StateConfiguration();
        jdbi = stateConfig.jdbi(dataSource);
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);
        clock = Clock.fixed(T0, ZoneOffset.UTC);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        contactSettingsService.updateSettings(701L, List.of("friend"), null, false, null, false);
        sessionStore = new CacheSessionStore();
        activityTracker = RunnerFixtures.chatActivityTracker(clock);
        promptSnapshotStore = RunnerFixtures.lastPromptSnapshotStore();
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void updatesTurnPhasesRecordsNoopAndErrorsAndPreservesBlocks1To3WithBlock4SteeringHint()
            throws Exception {
        List<ChatActivityTracker.TurnPhaseKind> observedPhases = new ArrayList<>();
        AtomicReference<Integer> observedLlmRound = new AtomicReference<>();
        AtomicReference<String> observedToolName = new AtomicReference<>();
        AtomicReference<LlmRequest> capturedRequest = new AtomicReference<>();
        AtomicBoolean throwInLlm = new AtomicBoolean(false);

        LlmRouter stubRouter = LlmFixtures.stubRouter(request -> {
            capturedRequest.set(request);
            ChatActivityTracker.ActiveTurnPhase phase = activityTracker.activePhase(701L).orElseThrow();
            observedPhases.add(phase.phase());
            observedLlmRound.set(phase.round());
            if (throwInLlm.get()) {
                throw new IllegalStateException("upstream 500");
            }
            return new LlmResponse(
                    "resp-1",
                    request.model(),
                    null,
                    null, List.of(),
                    List.of(LlmFixtures.toolCall("tc-1", "noop", Map.of("reason", "peer_sleeping"))),
                    "tool_use",
                    new LlmUsage(100, 10, 0, 0, null, null, 0),
                    25L);
        });

        DialogClient stubDialogClient = new DialogClient() {
            @Override
            public ReadChatResponse readChat() {
                return readChat(null, null, null, null);
            }

            @Override
            public ReadChatResponse readChat(
                    Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                activityTracker.activePhase(701L).ifPresent(p -> observedPhases.add(p.phase()));
                return McpFixtures.readChatResponse(
                        701L,
                        "Alice",
                        "alice",
                        "offline",
                        null,
                        false,
                        0,
                        false,
                        null,
                        null,
                        List.of(new MessageRecord(
                                701L, 10L, 701L, false, "peer", "night", null, null,
                                null, T0.minusSeconds(60).getEpochSecond(), null, null, List.of(), T0.getEpochSecond())),
                        false,
                        null,
                        null);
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
                    Double typingCreditSec,
                    Double readingPauseSec,
                    Double mediaIngestionSpeed) {
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
            }

            @Override
            public LeaveChatResponse leaveChat(Double holdInChatSec, Double offlineDelaySec) {
                return new LeaveChatResponse("ok", 701L, false);
            }

            @Override
            public com.impatient0.envoy.mcp.CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
                return new com.impatient0.envoy.mcp.CancelOutboundJobsResponse("ok", 701L, 0, false);
            }

            @Override
            public com.impatient0.envoy.mcp.OutboundJobRecord getJobStatus(String jobId) {
                return null;
            }

            @Override
            public void close() {}
        };

        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(policyResolver.catalogProvider().current()),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> stubDialogClient,
                        stubRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("rules", "owner"),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, pol, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter((chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                        chatId,
                        mode,
                        T0.plusSeconds(300).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok"))
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()))
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .activityTracker(activityTracker)
                .build();

        // Turn 1: DelayedBurstTrigger with Block 4 steering hint -> resolves to noop
        DialogTurnTrigger trigger1 = new DialogTurnTrigger.DelayedBurstTrigger(
                1L,
                701L,
                "http://127.0.0.1:8765/mcp/dialog",
                "tok-1",
                T0.plusSeconds(300),
                List.of(),
                null,
                "{\"operator_steering_hint\":\"keep it short\"}",
                status -> {});
        runner.handle(RunnerFixtures.dialogTurnContext(trigger1, List.of(), () -> false));

        assertThat(observedPhases).containsExactly(
                ChatActivityTracker.TurnPhaseKind.READING_CHAT,
                ChatActivityTracker.TurnPhaseKind.CALLING_LLM);
        assertThat(observedLlmRound.get()).isEqualTo(1);
        assertThat(activityTracker.activePhase(701L)).isEmpty();
        ChatActivityTracker.ChatActivity afterTurn1 = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterTurn1.lastNoopReason()).isEqualTo("peer_sleeping");
        assertThat(afterTurn1.lastNoopAt()).isEqualTo(T0);
        assertThat(afterTurn1.lastError()).isNull();

        // Verify Block 4 carries operator_steering while Block 1-2 stay clean
        LlmRequest req1 = capturedRequest.get();
        String block4 = req1.messages().getLast().parts().getFirst().toString();
        assertThat(block4).contains("operator_steering").contains("keep it short");
        String block1 = req1.systemBlocks().get(0).text();
        String block2 = req1.systemBlocks().get(1).text();

        // Turn 2: ProactiveWakeTrigger with unhandled LLM exception -> records error & clears phase in finally
        throwInLlm.set(true);
        DialogTurnTrigger trigger2 = RunnerFixtures.proactiveWakeTrigger(
                0L,
                701L,
                "admin_force_wake",
                "{\"operator_steering_hint\":\"different hint\"}",
                "http://127.0.0.1:8765/mcp/dialog",
                "tok-1",
                T0.plusSeconds(300));
        assertThatThrownBy(() -> runner.handle(RunnerFixtures.dialogTurnContext(trigger2, List.of(), () -> false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("upstream 500");

        // Block 1-2 prefixes remained identical across different steering hints!
        LlmRequest req2 = capturedRequest.get();
        assertThat(req2.systemBlocks().get(0).text()).isEqualTo(block1);
        assertThat(req2.systemBlocks().get(1).text()).isEqualTo(block2);
        assertThat(activityTracker.activePhase(701L)).isEmpty();
        ChatActivityTracker.ChatActivity afterTurn2 = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterTurn2.lastError()).contains("IllegalStateException: upstream 500");
        assertThat(afterTurn2.lastErrorAt()).isEqualTo(T0);
        assertThat(afterTurn2.lastNoopReason()).isEqualTo("peer_sleeping");
        assertThat(afterTurn2.recentEvents()).hasSize(1);
        assertThat(afterTurn2.recentEvents().getFirst().kind())
                .isEqualTo(ChatActivityTracker.TurnEventKind.ERROR);

        // Turn 3: Typed PEER_PREEMPTED cancellation routes to recordInterruption without touching turn_telemetry or lastError.
        int telemetryBefore = stateConfig.turnTelemetryRepository(jdbi).findRecentByChatId(701L, 20).size();
        DialogTurnTrigger trigger3 = RunnerFixtures.proactiveWakeTrigger(
                0L, 701L, "admin_force_wake", null, "http://127.0.0.1:8765/mcp/dialog", "tok-1", T0.plusSeconds(300));
        runner.handle(RunnerFixtures.dialogTurnContext(
                trigger3,
                List.of(),
                () -> true,
                null,
                null,
                () -> DialogTurnContext.CancelReason.PEER_PREEMPTED));

        ChatActivityTracker.ChatActivity afterTurn3 = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterTurn3.lastInterruption()).isEqualTo("Preempted by newer peer message");
        assertThat(afterTurn3.lastInterruptionAt()).isEqualTo(T0);
        assertThat(afterTurn3.lastError()).contains("IllegalStateException: upstream 500");
        assertThat(afterTurn3.recentEvents()).hasSize(2);
        assertThat(afterTurn3.recentEvents().get(0).kind())
                .isEqualTo(ChatActivityTracker.TurnEventKind.INTERRUPTION);
        assertThat(afterTurn3.recentEvents().get(0).code()).isEqualTo("peer_preempted");
        assertThat(stateConfig.turnTelemetryRepository(jdbi).findRecentByChatId(701L, 20))
                .hasSize(telemetryBefore);

        // Turn 4: Subsequent clean completion clears both unresolved banners while preserving recent_events.
        throwInLlm.set(false);
        runner.handle(RunnerFixtures.dialogTurnContext(trigger1, List.of(), () -> false));
        ChatActivityTracker.ChatActivity afterTurn4 = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterTurn4.lastError()).isNull();
        assertThat(afterTurn4.lastErrorAt()).isNull();
        assertThat(afterTurn4.lastInterruption()).isNull();
        assertThat(afterTurn4.lastInterruptionAt()).isNull();
        assertThat(afterTurn4.lastNoopReason()).isEqualTo("peer_sleeping");
        assertThat(afterTurn4.recentEvents()).hasSize(2);
    }

    @Test
    void routesOperatorCancelledShutdownAndHumanTakeoverToInterruptionsInsteadOfErrors() throws Exception {
        AtomicBoolean operatorCancelled = new AtomicBoolean(false);
        LlmRouter stubRouter = LlmFixtures.stubRouter(request -> {
            operatorCancelled.set(true);
            throw new InterruptedException("sleep interrupted");
        });

        DialogClient stubDialogClient = new DialogClient() {
            @Override
            public ReadChatResponse readChat() {
                return readChat(null, null, null, null);
            }

            @Override
            public ReadChatResponse readChat(
                    Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return McpFixtures.readChatResponse(
                        701L,
                        "Alice",
                        "alice",
                        "offline",
                        null,
                        false,
                        0,
                        false,
                        null,
                        null,
                        List.of(new MessageRecord(
                                701L, 10L, 701L, false, "peer", "hi", null, null,
                                null, T0.minusSeconds(60).getEpochSecond(), null, null, List.of(), T0.getEpochSecond())),
                        false,
                        null,
                        null);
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
                    Double typingCreditSec,
                    Double readingPauseSec,
                    Double mediaIngestionSpeed) {
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
            }

            @Override
            public LeaveChatResponse leaveChat(Double holdInChatSec, Double offlineDelaySec) {
                return new LeaveChatResponse("ok", 701L, false);
            }

            @Override
            public com.impatient0.envoy.mcp.CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
                return new com.impatient0.envoy.mcp.CancelOutboundJobsResponse("ok", 701L, 0, false);
            }

            @Override
            public com.impatient0.envoy.mcp.OutboundJobRecord getJobStatus(String jobId) {
                return null;
            }

            @Override
            public void close() {}
        };

        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(policyResolver.catalogProvider().current()),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> stubDialogClient,
                        stubRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("rules", "owner"),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, pol, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter((chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                        chatId,
                        mode,
                        T0.plusSeconds(300).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok"))
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()))
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .activityTracker(activityTracker)
                .build();

        DialogTurnTrigger trigger = RunnerFixtures.proactiveWakeTrigger(
                0L, 701L, "admin_force_wake", null, "http://127.0.0.1:8765/mcp/dialog", "tok-1", T0.plusSeconds(300));

        assertThatThrownBy(() -> runner.handle(RunnerFixtures.dialogTurnContext(
                trigger,
                List.of(),
                operatorCancelled::get,
                null,
                null,
                () -> operatorCancelled.get() ? DialogTurnContext.CancelReason.OPERATOR_CANCELLED : null)))
                .isInstanceOf(InterruptedException.class);

        // Pre-start HUMAN_TAKEOVER cancellation also routes to interruption, never error (ADR 0011 §3).
        runner.handle(RunnerFixtures.dialogTurnContext(
                trigger,
                List.of(),
                () -> true,
                null,
                null,
                () -> DialogTurnContext.CancelReason.HUMAN_TAKEOVER));

        // Pre-start SHUTDOWN cancellation also routes to interruption, never error.
        runner.handle(RunnerFixtures.dialogTurnContext(
                trigger,
                List.of(),
                () -> true,
                null,
                null,
                () -> DialogTurnContext.CancelReason.SHUTDOWN));

        ChatActivityTracker.ChatActivity activity = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(activity.lastError()).isNull();
        assertThat(activity.lastInterruption()).isEqualTo("Interrupted by coordinator shutdown");
        assertThat(activity.recentEvents())
                .extracting(ChatActivityTracker.TurnEvent::code)
                .containsExactly("shutdown", "human_takeover", "operator_cancelled");
        assertThat(stateConfig.turnTelemetryRepository(jdbi).findRecentByChatId(701L, 10)).isEmpty();
    }

    @Test
    void routesHumanTakeoverAbortToInterruptionAndClearsBannerOnSubsequentCleanSend() throws Exception {
        AtomicBoolean triggerTakeover = new AtomicBoolean(true);
        LlmRouter stubRouter = LlmFixtures.stubRouter(request -> new LlmResponse(
                "resp-1",
                request.model(),
                null,
                null, List.of(),
                List.of(LlmFixtures.toolCall("tc-1", "send_message", Map.of("bubbles", List.of(Map.of("text", "hey"))))),
                "tool_use",
                new LlmUsage(100, 10, 0, 0, null, null, 0),
                10L));

        DialogClient stubDialogClient = new DialogClient() {
            @Override
            public ReadChatResponse readChat() {
                return readChat(null, null, null, null);
            }

            @Override
            public ReadChatResponse readChat(
                    Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return McpFixtures.readChatResponse(
                        701L, "Alice", "alice", "offline", null, false, 1, false, null, null,
                        List.of(new MessageRecord(
                                701L, 11L, 701L, false, "peer", "hello", null, null,
                                null, T0.minusSeconds(30).getEpochSecond(), null, null, List.of(), T0.getEpochSecond())),
                        false, null, null);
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
                    Double typingCreditSec,
                    Double readingPauseSec,
                    Double mediaIngestionSpeed) {
                if (triggerTakeover.get()) {
                    throw new com.impatient0.envoy.mcp.TgCadenceToolException(
                            "send_message",
                            com.impatient0.envoy.mcp.WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                            "human_takeover_active",
                            "owner active",
                            "owner active");
                }
                return new OutboundJobQueuedResponse("queued", "job-1", 1);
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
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
                throw new UnsupportedOperationException();
            }

            @Override
            public LeaveChatResponse leaveChat(Double holdInChatSec, Double offlineDelaySec) {
                return new LeaveChatResponse("ok", 701L, false);
            }

            @Override
            public com.impatient0.envoy.mcp.CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
                return new com.impatient0.envoy.mcp.CancelOutboundJobsResponse("ok", 701L, 0, false);
            }

            @Override
            public com.impatient0.envoy.mcp.OutboundJobRecord getJobStatus(String jobId) {
                return null;
            }

            @Override
            public void close() {}
        };

        DialogTurnRunner runner = RunnerFixtures.dialogTurnRunnerBuilder(
                        policyResolver,
                        ToolpackShaper.forStaticCatalog(policyResolver.catalogProvider().current()),
                        DialogToolCatalog.loadDefault(),
                        (url, token) -> stubDialogClient,
                        stubRouter,
                        new PromptAssembler(),
                        PromptResourceLoader.forStatic("rules", "owner"),
                        sessionStore,
                        ContactMemoryProvider.noop(),
                        (req, client) -> {},
                        (draft, pol, name) -> {},
                        stateConfig.directiveRepository(jdbi),
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        stateConfig.turnTelemetryRepository(jdbi),
                        new RunnerProperties(),
                        JSON_MAPPER,
                        clock)
                .tokenMinter((chatId, mode, ttlSec) -> new MintedDialogTokenResponse(
                        chatId,
                        mode,
                        T0.plusSeconds(300).getEpochSecond(),
                        "http://127.0.0.1:8765/mcp/dialog",
                        "tok"))
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(SchedulerFixtures.focusPacingEngine(policyResolver.catalogProvider()))
                .turnPacingClassifier(TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()))
                .contactSettingsService(contactSettingsService)
                .promptSnapshotStore(promptSnapshotStore)
                .activityTracker(activityTracker)
                .build();

        DialogTurnTrigger trigger = RunnerFixtures.proactiveWakeTrigger(
                0L, 701L, "admin_force_wake", null, "http://127.0.0.1:8765/mcp/dialog", "tok-1", T0.plusSeconds(300));
        runner.handle(RunnerFixtures.dialogTurnContext(trigger, List.of(), () -> false));

        ChatActivityTracker.ChatActivity afterTakeover = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterTakeover.lastError()).isNull();
        assertThat(afterTakeover.lastInterruption()).contains("human takeover");
        assertThat(afterTakeover.recentEvents())
                .extracting(ChatActivityTracker.TurnEvent::code)
                .containsExactly("human_takeover");

        // Subsequent clean send clears the interruption banner while keeping recent_events intact.
        triggerTakeover.set(false);
        runner.handle(RunnerFixtures.dialogTurnContext(trigger, List.of(), () -> false));

        ChatActivityTracker.ChatActivity afterSend = activityTracker.findByChatId(701L).orElseThrow();
        assertThat(afterSend.lastError()).isNull();
        assertThat(afterSend.lastInterruption()).isNull();
        assertThat(afterSend.lastInterruptionAt()).isNull();
        assertThat(afterSend.recentEvents()).hasSize(1);
    }
}
