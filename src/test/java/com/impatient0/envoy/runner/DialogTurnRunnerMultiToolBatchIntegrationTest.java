package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmToolCall;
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
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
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
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongPredicate;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies ADR 0016 §2–§4 Ordered Multi-Tool Write Batching in {@link DialogTurnRunner}:
 * ordered execution, cumulative pacing + single {@link TurnPacingClassifier} call, {@code 5.0s} bridge
 * holds vs final-write survival holds, hybrid prefix pre-validation ({@code P == 0}, {@code 1 <= P < M}),
 * strict-prefix deduplication across retry rounds, zero-net-new clean exit, exclusive {@code escalate_to_owner}
 * mixing rejection vs retry-round escalation, {@code MAX_WRITES_PER_TURN = 10}, committed burst non-preemption,
 * full-batch outbound drain across all write job types, and Flyway V11 telemetry + {@link EnvoyMetrics}.
 */
class DialogTurnRunnerMultiToolBatchIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private Jdbi jdbi;
    private StateConfiguration stateConfig;
    private PolicyCatalog catalog;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private StickerVisualCacheRepository visualRepo;
    private ChatPragmaticsProfileRepository pragmaticsRepo;
    private DirectiveRepository directiveRepo;
    private TurnTelemetryRepository telemetryRepo;
    private CacheSessionStore sessionStore;
    private LastPromptSnapshotStore snapshotStore;
    private SimpleMeterRegistry meterRegistry;
    private EnvoyMetrics envoyMetrics;
    private FocusPacingEngine focusEngine;
    private Clock clock;

    @BeforeEach
    void setUp() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("multi-tool-batch.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        stateConfig = new StateConfiguration();
        jdbi = stateConfig.jdbi(dataSource);
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        catalog = PolicyFixtures.withDefaults(
                base,
                base.defaults().withStyleCurator(PolicyFixtures.styleCuratorBuilder()
                        .model("curator-model")
                        .build()));
        policyResolver = PolicyResolver.forStaticCatalog(catalog);
        clock = Clock.fixed(NOW, ZoneOffset.UTC);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, catalog, JSON_MAPPER, clock);
        visualRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        pragmaticsRepo = stateConfig.chatPragmaticsProfileRepository(jdbi);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);
        sessionStore = new CacheSessionStore();
        snapshotStore = RunnerFixtures.lastPromptSnapshotStore();
        meterRegistry = new SimpleMeterRegistry();
        envoyMetrics = new EnvoyMetrics(meterRegistry);
        focusEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> Math.exp(-1.0));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void executesOrderedBatchWithSingleClassifierCallBridgeHoldsAndWriteBatchTelemetry() throws Exception {
        long chatId = 9501L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        seedStickerCatalog(chatId, "stk_smile", "Smiling cat waving");
        directiveRepo.insert(new Directive(
                "dir-9501", null, chatId, "Alice", "Ask about dinner", "Alice answers", false,
                "active", null, null, null, false, false, null, NOW.minusSeconds(300), NOW.minusSeconds(300), null));

        RecordingDialogClient client = new RecordingDialogClient(chatId);
        client.nextMessages = List.of(peerMsg(chatId, 100L, "sounds good for 7pm!", NOW.minusSeconds(5).getEpochSecond()));
        client.nextDaemonInChat = true;

        List<List<String>> classifierInputs = new ArrayList<>();
        TurnPacingClassifier classifier = new TurnPacingClassifier(
                null, PolicyCatalogProvider.staticCatalog(catalog), JSON_MAPPER, envoyMetrics) {
            @Override
            public PacingDecision classify(long id, List<TurnContextLine> recentTurns, List<String> outgoingBubbles) {
                classifierInputs.add(List.copyOf(outgoingBubbles));
                PacingDecision decision = new PacingDecision(Level.HIGH, Level.LOW, true);
                envoyMetrics.recordPacingClassification(decision);
                return decision;
            }
        };

        AtomicBoolean pendingBurstMidBatch = new AtomicBoolean(false);
        LlmRouter router = stubRouter(req -> {
            return new LlmResponse(
                    "resp-1",
                    req.model(),
                    null,
                    null, List.of(),
                    List.of(
                            LlmFixtures.toolCall("tc-dir", "record_directive_outcome", Map.of(
                                    "directive_id", "dir-9501",
                                    "status", "confirmed",
                                    "summary", "Confirmed 7pm",
                                    "evidence_msg_id", 100L)),
                            LlmFixtures.toolCall("tc-react", "send_reaction", Map.of(
                                    "msg_id", 100L, "emoji", "🔥", "mark_read", true)),
                            LlmFixtures.toolCall("tc-msg", "send_message", Map.of(
                                    "bubbles", List.of(Map.of("text", "awesome!"), Map.of("text", "see you at 7")),
                                    "mark_read", true)),
                            LlmFixtures.toolCall("tc-stk", "send_sticker", Map.of(
                                    "sticker_id", "stk_smile", "mark_read", true)),
                            LlmFixtures.toolCall("tc-noop", "noop", Map.of("reason", "trailing"))),
                    "tool_use",
                    new LlmUsage(120, 40, 0, 60, null, 0.0021, 5),
                    25L);
        });

        // pendingBurstChecker stays false on pre-commit checks for index 0? Wait: simulate burst arriving
        // strictly AFTER commit lock is acquired via client.onSendReactionHook.
        pendingBurstMidBatch.set(false);
        client.onWriteHook = () -> pendingBurstMidBatch.set(true);

        DialogTurnRunner runner = createRunner(client, router, classifier, id -> pendingBurstMidBatch.get(), (req, c) -> {});
        IncomingBurstWebhookPayload burst = webhook(chatId, 100L, "sounds good for 7pm!");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        // 1. Ordered execution: send_reaction -> send_message -> send_sticker (trailing noop ignored).
        assertThat(client.callOrder).containsExactly("send_reaction", "send_message", "send_sticker");
        assertThat(client.leaveChatCalls).isZero();

        // 2. Single TurnPacingClassifier invocation with text bubbles + reaction/sticker markers.
        assertThat(classifierInputs).hasSize(1);
        assertThat(classifierInputs.getFirst()).containsExactly(
                "[reaction: 🔥]",
                "awesome!",
                "see you at 7",
                "[sticker: Smiling cat waving]");

        // 3. mark_read=true on index 0 only; mark_read=false on writes 1..2; reading_pause_sec applied on index 0 only (0.0 on writes 1..2); typing_credit_sec=null since send_message is index 1.
        assertThat(client.sendReactionCalls.getFirst().markRead()).isTrue();
        assertThat(client.sendReactionCalls.getFirst().readingPauseSec()).isCloseTo(1.0, within(1e-6));
        assertThat(client.sendReactionCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(client.sendMessageCalls.getFirst().markRead()).isFalse();
        assertThat(client.sendMessageCalls.getFirst().typingCreditSec()).isNull();
        assertThat(client.sendMessageCalls.getFirst().readingPauseSec()).isCloseTo(0.0, within(1e-9));
        assertThat(client.sendMessageCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));
        assertThat(client.sendStickerCalls.getFirst().markRead()).isFalse();
        assertThat(client.sendStickerCalls.getFirst().readingPauseSec()).isCloseTo(0.0, within(1e-9));
        assertThat(client.sendStickerCalls.getFirst().mediaIngestionSpeed()).isCloseTo(1.25, within(1e-9));

        // 4. Bridge hold (5.0s, null offline) on writes 0..1; survival hold & offline delay on final write 2.
        assertThat(client.sendReactionCalls.getFirst().holdInChatSec()).isEqualTo(5.0);
        assertThat(client.sendReactionCalls.getFirst().offlineDelaySec()).isNull();
        assertThat(client.sendMessageCalls.getFirst().holdInChatSec()).isEqualTo(5.0);
        assertThat(client.sendMessageCalls.getFirst().offlineDelaySec()).isNull();
        assertThat(client.sendStickerCalls.getFirst().holdInChatSec()).isPositive().isNotEqualTo(5.0);
        assertThat(client.sendStickerCalls.getFirst().offlineDelaySec()).isNotNull().isPositive();

        // 5. Uniform classifier-resolved patience (LOW -> 0.25) injected across all writes.
        assertThat(client.sendReactionCalls.getFirst().patience()).isCloseTo(0.25, within(1e-9));
        assertThat(client.sendMessageCalls.getFirst().patience()).isCloseTo(0.25, within(1e-9));
        assertThat(client.sendStickerCalls.getFirst().patience()).isCloseTo(0.25, within(1e-9));

        // 6. Cumulative focus boost: reconciled in-chat floor (0.75) + reaction (0.15) + send_message(HIGH=0.60) + sticker(0.225).
        double fAfterReconcile = 0.75; // daemonInChat reconcile floor
        PolicyCatalog.Defaults.Focus focusCfg = catalog.defaults().focus();
        double expectedFocus = 1.0 - (1.0 - fAfterReconcile)
                * (1.0 - 0.60)
                * (1.0 - FocusPacingEngine.stickerBoost(focusCfg))
                * (1.0 - focusCfg.ackBoost());
        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(chatId), chatId, NOW))
                .isCloseTo(expectedFocus, within(1e-6));

        // 7. Telemetry V11 + low-cardinality EnvoyMetrics + LastPromptSnapshotStore.
        TurnTelemetry row = telemetryRepo.findRecentByChatId(chatId, 5).getFirst();
        assertThat(row.terminalAction()).isEqualTo("write_batch");
        assertThat(row.executedActionsJson())
                .isEqualTo("[\"send_reaction\",\"send_message\",\"send_sticker\"]");
        assertThat(row.pacingDwell()).isEqualTo("high");
        assertThat(row.pacingPatience()).isCloseTo(0.25, within(1e-6));

        Counter batchMetric = meterRegistry.find(EnvoyMetrics.METRIC_TURNS_COMPLETED)
                .tag("terminal_action", "write_batch")
                .counter();
        assertThat(batchMetric).isNotNull();
        assertThat(batchMetric.count()).isEqualTo(1.0);

        LastPromptSnapshotStore.LastPromptSnapshot snap = snapshotStore.findByChatId(chatId).orElseThrow();
        assertThat(snap.terminalAction()).isEqualTo("write_batch");
        assertThat(snap.executedActions()).containsExactly("send_reaction", "send_message", "send_sticker");
        assertThat(snap.block3().messages())
                .extracting(LastPromptSnapshotStore.SanitizedMessage::role)
                .noneMatch(r -> r.equals("assistant") || r.equals("tool_result"));
        var trace = snapshotStore.findTurnTraceByChatId(chatId).orElseThrow();
        assertThat(trace.postRoundMessages()).hasSize(2);
        assertThat(trace.postRoundMessages().get(0).role()).isEqualTo("assistant");
        assertThat(trace.postRoundMessages().get(1).role()).isEqualTo("tool_result");

        // 8. Directive resolved and CacheSession persisted 1 assistant + 1 tool_result with 1:1 parity.
        assertThat(directiveRepo.findById("dir-9501").orElseThrow().status()).isEqualTo("confirmed");
        CacheSession session = sessionStore.peek(chatId).orElseThrow();
        LlmMessage lastAssistant = session.appendOnlyHistory().get(session.appendOnlyHistory().size() - 2);
        LlmMessage lastResult = session.appendOnlyHistory().getLast();
        assertThat(lastAssistant.role()).isEqualTo(LlmMessage.Role.ASSISTANT);
        assertThat(lastResult.role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        assertThat(lastResult.parts()).hasSize(5);
    }

    @Test
    void hybridPrefixRetryDeduplicatesAlreadyQueuedPrefixAndHandlesZeroNetNewCleanly() throws Exception {
        long chatId = 9502L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        seedStickerCatalog(chatId, "stk_ok", "Thumbs up");

        RecordingDialogClient client = new RecordingDialogClient(chatId);
        client.nextMessages = List.of(peerMsg(chatId, 200L, "yo", NOW.minusSeconds(5).getEpochSecond()));
        client.nextDaemonInChat = true;

        List<LlmRequest> seenRequests = new ArrayList<>();
        AtomicInteger roundCounter = new AtomicInteger();
        LlmRouter router = stubRouter(req -> {
            seenRequests.add(req);
            int r = roundCounter.incrementAndGet();
            if (r == 1) {
                // Round 0: P == 0 (invalid sticker first) -> commits nothing, retries.
                return toolResp(req, List.of(
                        LlmFixtures.toolCall("c1", "send_sticker", Map.of("sticker_id", "stk_hallucinated")),
                        LlmFixtures.toolCall("c2", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi"))))));
            }
            if (r == 2) {
                // Round 1: 1 <= P < M (valid send_message + invalid sticker + skipped reaction)
                return toolResp(req, List.of(
                        LlmFixtures.toolCall("c3", "send_message", Map.of("bubbles", List.of(Map.of("text", "hey!")))),
                        LlmFixtures.toolCall("c4", "send_sticker", Map.of("sticker_id", "stk_bad")),
                        LlmFixtures.toolCall("c5", "send_reaction", Map.of("msg_id", 200L, "emoji", "👍"))));
            }
            // Round 2: model repeats already-queued send_message (with explicit mark_read=true) + fixes tail!
            return toolResp(req, List.of(
                    LlmFixtures.toolCall("c6", "send_message", Map.of(
                            "bubbles", List.of(Map.of("text", "hey!")), "mark_read", true)),
                    LlmFixtures.toolCall("c7", "send_sticker", Map.of("sticker_id", "stk_ok")),
                    LlmFixtures.toolCall("c8", "send_reaction", Map.of("msg_id", 200L, "emoji", "👍"))));
        });

        DialogTurnRunner runner = createRunner(
                client, router, TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()), id -> false, (req, c) -> {});
        IncomingBurstWebhookPayload burst = webhook(chatId, 200L, "yo");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        // Round 0 sent nothing; Round 1 sent send_message ONCE (with 5.0s bridge hold + typing credit);
        // Round 2 deduplicated send_message and executed ONLY send_sticker + send_reaction.
        assertThat(client.callOrder).containsExactly("send_message", "send_sticker", "send_reaction");
        assertThat(client.sendMessageCalls).hasSize(1);
        assertThat(client.sendMessageCalls.getFirst().holdInChatSec()).isEqualTo(5.0);
        assertThat(client.sendMessageCalls.getFirst().offlineDelaySec()).isNull();
        assertThat(client.sendStickerCalls.getFirst().holdInChatSec()).isEqualTo(5.0);
        assertThat(client.sendReactionCalls.getFirst().holdInChatSec()).isPositive().isNotEqualTo(5.0);
        assertThat(client.sendReactionCalls.getFirst().offlineDelaySec()).isNotNull().isPositive();

        // Inspect Round 2's tool_result feedback seen from Round 1:
        List<LlmMessage> r2Msgs = seenRequests.get(2).messages();
        LlmMessage r1ToolResults = r2Msgs.get(r2Msgs.size() - 2);
        assertThat(r1ToolResults.role()).isEqualTo(LlmMessage.Role.TOOL_RESULT);
        List<LlmContentPart.ToolResultPart> r1Parts = r1ToolResults.parts().stream()
                .map(p -> (LlmContentPart.ToolResultPart) p)
                .toList();
        assertThat(r1Parts).hasSize(3);
        assertThat(r1Parts.get(0).isError()).isFalse();
        assertThat(r1Parts.get(0).content()).contains("\"job_id\":\"job-msg-1\"");
        assertThat(r1Parts.get(1).isError()).isTrue();
        assertThat(r1Parts.get(1).content()).contains("\"earlier_calls_already_queued\":true");
        assertThat(r1Parts.get(2).isError()).isTrue();
        assertThat(r1Parts.get(2).content()).contains("\"skipped\":true");

        // Verify persisted CacheSession has synthetic deduplicated result for c6!
        CacheSession session = sessionStore.peek(chatId).orElseThrow();
        LlmMessage r2ToolResults = session.appendOnlyHistory().getLast();
        LlmContentPart.ToolResultPart dupPart = (LlmContentPart.ToolResultPart) r2ToolResults.parts().getFirst();
        assertThat(dupPart.isError()).isFalse();
        JsonNode dupJson = JSON_MAPPER.readTree(dupPart.content());
        assertThat(dupJson.get("status").asString()).isEqualTo("already_queued");
        assertThat(dupJson.get("deduplicated").asBoolean()).isTrue();
        assertThat(dupJson.get("job_id").asString()).isEqualTo("job-msg-1");

        // Zero-net-new retry round with noop after committed partial prefix ends cleanly without leave_chat.
        long chatId2 = 9503L;
        contactSettingsService.updateSettings(chatId2, List.of("friend"), null, true, null, true, "test");
        seedStickerCatalog(chatId2, "stk_ok", "Thumbs up");
        RecordingDialogClient client2 = new RecordingDialogClient(chatId2);
        client2.nextMessages = List.of(peerMsg(chatId2, 300L, "yo", NOW.minusSeconds(5).getEpochSecond()));
        client2.nextUnreadCount = 1;
        AtomicInteger r2Counter = new AtomicInteger();
        LlmRouter router2 = stubRouter(req -> {
            if (r2Counter.incrementAndGet() == 1) {
                return toolResp(req, List.of(
                        LlmFixtures.toolCall("d1", "send_message", Map.of("bubbles", List.of(Map.of("text", "one sec")))),
                        LlmFixtures.toolCall("d2", "send_sticker", Map.of("sticker_id", "stk_missing"))));
            }
            return toolResp(req, List.of(
                    LlmFixtures.toolCall("d3", "send_message", Map.of("bubbles", List.of(Map.of("text", "one sec")))),
                    LlmFixtures.toolCall("d4", "noop", Map.of("reason", "first message is enough"))));
        });
        DialogTurnRunner runner2 = createRunner(
                client2, router2, TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()), id -> false, (req, c) -> {});
        IncomingBurstWebhookPayload burst2 = webhook(chatId2, 300L, "yo");
        runner2.handle(RunnerFixtures.dialogTurnContext(chatId2, burst2, List.of(burst2), () -> false));

        assertThat(client2.sendMessageCalls).hasSize(1);
        assertThat(client2.leaveChatCalls).isZero();
        TurnTelemetry row2 = telemetryRepo.findRecentByChatId(chatId2, 5).getFirst();
        assertThat(row2.terminalAction()).isEqualTo("send_message");
        assertThat(row2.executedActionsJson()).isEqualTo("[\"send_message\"]");
    }

    @Test
    void rejectsExclusiveMixingBeforeCommitAllowsRetryEscalationAndEnforcesCapOfTen() throws Exception {
        long chatId = 9504L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        RecordingDialogClient client = new RecordingDialogClient(chatId);
        client.nextMessages = List.of(peerMsg(chatId, 400L, "hey", NOW.minusSeconds(5).getEpochSecond()));

        List<EscalationRequest> escalations = new ArrayList<>();
        AtomicInteger roundCounter = new AtomicInteger();
        LlmRouter router = stubRouter(req -> {
            int r = roundCounter.incrementAndGet();
            if (r == 1) {
                // Mixing write with escalate_to_owner in the same round MUST reject before committing any write.
                return toolResp(req, List.of(
                        LlmFixtures.toolCall("e1", "send_message", Map.of("bubbles", List.of(Map.of("text", "wait")))),
                        LlmFixtures.toolCall("e2", "escalate_to_owner", Map.of("reason", "owner_lookup_required", "summary", "Need owner"))));
            }
            if (r == 2) {
                // Partial valid prefix followed by invalid sticker -> commits 1 write, enters retry round.
                return toolResp(req, List.of(
                        LlmFixtures.toolCall("e3", "send_message", Map.of("bubbles", List.of(Map.of("text", "checking")))),
                        LlmFixtures.toolCall("e4", "send_sticker", Map.of("sticker_id", "ungrounded"))));
            }
            // Retry round invokes escalate_to_owner cleanly after earlier write committed.
            return toolResp(req, List.of(
                    LlmFixtures.toolCall("e5", "escalate_to_owner", Map.of(
                            "reason", "owner_lookup_required",
                            "summary", "Envoy checked and needs the owner"))));
        });

        DialogTurnRunner runner = createRunner(
                client,
                router,
                TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()),
                id -> false,
                (req, c) -> escalations.add(req));
        IncomingBurstWebhookPayload burst = webhook(chatId, 400L, "hey");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(client.sendMessageCalls).hasSize(1);
        assertThat(client.sendMessageCalls.getFirst().bubbles().getFirst().text()).isEqualTo("checking");
        assertThat(escalations).hasSize(1);
        TurnTelemetry row = telemetryRepo.findRecentByChatId(chatId, 5).getFirst();
        assertThat(row.terminalAction()).isEqualTo("escalate_to_owner");
        assertThat(row.executedActionsJson()).isEqualTo("[\"send_message\",\"escalate_to_owner\"]");

        // Cap of 10 writes per turn: emit 12 writes -> executes 10, rejects 11th, skips 12th; retry noop completes.
        long capChat = 9505L;
        contactSettingsService.updateSettings(capChat, List.of("friend"), null, true, null, true, "test");
        RecordingDialogClient capClient = new RecordingDialogClient(capChat);
        capClient.nextMessages = List.of(peerMsg(capChat, 500L, "spam test", NOW.minusSeconds(5).getEpochSecond()));
        AtomicInteger capRound = new AtomicInteger();
        LlmRouter capRouter = stubRouter(req -> {
            if (capRound.incrementAndGet() == 1) {
                List<LlmToolCall> twelveCalls = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    twelveCalls.add(LlmFixtures.toolCall(
                            "w-" + i, "send_message", Map.of("bubbles", List.of(Map.of("text", "b" + i)))));
                }
                return toolResp(req, twelveCalls);
            }
            return toolResp(req, List.of(LlmFixtures.toolCall("w-noop", "noop", Map.of("reason", "cap reached"))));
        });
        DialogTurnRunner capRunner = createRunner(
                capClient, capRouter, TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()), id -> false, (req, c) -> {});
        IncomingBurstWebhookPayload capBurst = webhook(capChat, 500L, "spam test");
        capRunner.handle(RunnerFixtures.dialogTurnContext(capChat, capBurst, List.of(capBurst), () -> false));

        assertThat(capClient.sendMessageCalls).hasSize(10);
        TurnTelemetry capRow = telemetryRepo.findRecentByChatId(capChat, 5).getFirst();
        assertThat(capRow.terminalAction()).isEqualTo("write_batch");
        assertThat(JSON_MAPPER.readTree(capRow.executedActionsJson())).hasSize(10);
    }

    @Test
    void drainsMultiJobActiveWriteBatchAndHaltsMidBatchOnTakeover() throws Exception {
        long chatId = 9506L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        seedStickerCatalog(chatId, "stk_ok", "Thumbs up");

        RecordingDialogClient client = new RecordingDialogClient(chatId);
        // Simulate active batch in tg-cadence: read_chat #1 reports send_sticker queued;
        // after getJobStatus -> sent, read_chat #2 reports send_reaction queued;
        // after getJobStatus -> sent, read_chat #3 reports no active_outbound_job.
        OutboundJobRecord activeSticker = new OutboundJobRecord(
                "job-s1", chatId, "send_sticker", List.of(), Map.of("sticker_id", "stk_ok"),
                null, true, 0.65, "queued", List.of(), null, NOW.getEpochSecond(), NOW.getEpochSecond());
        OutboundJobRecord activeReaction = new OutboundJobRecord(
                "job-r1", chatId, "send_reaction", List.of(), Map.of("msg_id", 600L, "emoji", "🔥"),
                null, false, 0.65, "in_progress", List.of(), null, NOW.getEpochSecond(), NOW.getEpochSecond());
        client.readChatSequence.add(McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "online", null, true, 1, false, null,
                activeSticker, null, List.of(peerMsg(chatId, 600L, "ping", NOW.getEpochSecond())),
                false, null, null, false, null));
        client.readChatSequence.add(McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "online", null, true, 1, false, null,
                activeReaction, null, List.of(peerMsg(chatId, 600L, "ping", NOW.getEpochSecond())),
                false, null, null, false, null));
        client.readChatSequence.add(McpFixtures.readChatResponse(
                chatId, "Alice", "alice", "online", null, true, 1, false, null,
                null, null, List.of(peerMsg(chatId, 600L, "ping", NOW.getEpochSecond())),
                false, null, null, false, null));
        client.jobStatusById.put("job-s1", new OutboundJobRecord(
                "job-s1", chatId, "send_sticker", List.of(), Map.of(), null, true, 0.65,
                "sent", List.of(), null, NOW.getEpochSecond(), NOW.getEpochSecond()));
        client.jobStatusById.put("job-r1", new OutboundJobRecord(
                "job-r1", chatId, "send_reaction", List.of(), Map.of(), null, false, 0.65,
                "sent", List.of(), null, NOW.getEpochSecond(), NOW.getEpochSecond()));

        LlmRouter router = stubRouter(req -> {
            // Emit 2 writes where the 2nd write throws [human_takeover_active] mid-batch.
            return toolResp(req, List.of(
                    LlmFixtures.toolCall("t1", "send_reaction", Map.of("msg_id", 600L, "emoji", "👍")),
                    LlmFixtures.toolCall("t2", "send_sticker", Map.of("sticker_id", "stk_ok")),
                    LlmFixtures.toolCall("t3", "send_message", Map.of("bubbles", List.of(Map.of("text", "never sent"))))));
        });
        client.nextSendStickerException = new TgCadenceToolException(
                "send_sticker",
                WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                "human_takeover_active",
                "Owner active",
                "[human_takeover_active] Owner active");

        DialogTurnRunner runner = createRunner(
                client, router, TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()), id -> false, (req, c) -> {});
        IncomingBurstWebhookPayload burst = webhook(chatId, 600L, "ping");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(client.polledJobIds).containsExactly("job-s1", "job-r1");
        assertThat(client.readChatCount).isEqualTo(3);
        assertThat(client.callOrder).containsExactly("send_reaction");
        assertThat(client.sendMessageCalls).isEmpty();
        assertThat(focusEngine.currentFocus(contactSettingsService.resolvePolicy(chatId), chatId, NOW)).isZero();

        TurnTelemetry row = telemetryRepo.findRecentByChatId(chatId, 5).getFirst();
        assertThat(row.terminalAction()).isEqualTo("aborted_human_takeover");
        assertThat(row.executedActionsJson()).isEqualTo("[\"send_reaction\",\"aborted_human_takeover\"]");

        // Cold-wake mid-turn abort skips sessionStore.put, preserves pre-final-round block3, and
        // captures assistant tool_use plus strictly completed (non-null) tool_result slots off REST DTO.
        assertThat(sessionStore.peek(chatId)).isEmpty();
        var abortTrace = snapshotStore.findTurnTraceByChatId(chatId).orElseThrow();
        assertThat(abortTrace.snapshot().block3().messages())
                .extracting(LastPromptSnapshotStore.SanitizedMessage::role)
                .containsExactly("user");
        assertThat(abortTrace.postRoundMessages()).hasSize(2);
        assertThat(abortTrace.postRoundMessages().get(0).role()).isEqualTo("assistant");
        assertThat(abortTrace.postRoundMessages().get(0).parts())
                .extracting(LastPromptSnapshotStore.SanitizedPart::toolName)
                .containsExactly("send_reaction", "send_sticker", "send_message");
        assertThat(abortTrace.postRoundMessages().get(1).role()).isEqualTo("tool_result");
        assertThat(abortTrace.postRoundMessages().get(1).parts())
                .extracting(LastPromptSnapshotStore.SanitizedPart::toolName)
                .containsExactly("send_reaction");
    }

    @Test
    void injectsTypingCreditOnlyWhenSendMessageIsFirstWriteOfTurn() throws Exception {
        long chatId = 9507L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        seedStickerCatalog(chatId, "stk_ok", "Thumbs up");

        // Advance clock by 5s during LLM call so early-read typing credit > 0.
        AtomicReference<Instant> currentNow = new AtomicReference<>(NOW);
        Clock advancingClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return currentNow.get(); }
        };
        this.clock = advancingClock;

        RecordingDialogClient client = new RecordingDialogClient(chatId);
        client.nextMessages = List.of(peerMsg(chatId, 700L, "yo", NOW.minusSeconds(5).getEpochSecond()));
        client.nextDaemonInChat = true;

        LlmRouter router = stubRouter(req -> {
            currentNow.set(NOW.plusSeconds(5));
            return toolResp(req, List.of(
                    LlmFixtures.toolCall("m1", "send_message", Map.of("bubbles", List.of(Map.of("text", "on it!")))),
                    LlmFixtures.toolCall("s1", "send_sticker", Map.of("sticker_id", "stk_ok")),
                    LlmFixtures.toolCall("m2", "send_message", Map.of("bubbles", List.of(Map.of("text", "done"))))));
        });

        DialogTurnRunner runner = createRunner(
                client, router, TurnPacingClassifier.deterministicOnly(policyResolver.catalogProvider()), id -> false, (req, c) -> {});
        IncomingBurstWebhookPayload burst = webhook(chatId, 700L, "yo");
        runner.handle(RunnerFixtures.dialogTurnContext(chatId, burst, List.of(burst), () -> false));

        assertThat(client.callOrder).containsExactly("send_message", "send_sticker", "send_message");
        assertThat(client.sendMessageCalls).hasSize(2);
        // Write index 0 (send_message) gets typingCreditSec > 0 and null/requested markRead;
        // Write index 2 (second send_message) gets typingCreditSec == null and markRead == false.
        assertThat(client.sendMessageCalls.get(0).typingCreditSec()).isNotNull().isPositive();
        assertThat(client.sendMessageCalls.get(1).typingCreditSec()).isNull();
        assertThat(client.sendMessageCalls.get(1).markRead()).isFalse();
        assertThat(client.sendStickerCalls.getFirst().markRead()).isFalse();
    }

    private void seedStickerCatalog(long chatId, String stickerId, String visualSummary) {
        String stickersJson = JSON_MAPPER.writeValueAsString(List.of(
                new CuratedStickerEntry(stickerId, "pack_a", "😊", false, 5, "Friendly", "warm", false)));
        visualRepo.upsert(new StickerVisualEntry(
                stickerId, "pack_a", "😊", false, visualSummary, "vision-model", NOW, NOW));
        pragmaticsRepo.saveReady(chatId, stickersJson, "[]", null, 5, 100L, "curator-model", NOW, NOW);
    }

    private DialogTurnRunner createRunner(
            RecordingDialogClient dialogClient,
            LlmRouter llmRouter,
            TurnPacingClassifier classifier,
            LongPredicate pendingBurstChecker,
            EscalationHandler escalationHandler) {
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        runnerProps.setOutboundSendWaitPollInterval(Duration.ofMillis(1));
        runnerProps.setOutboundSendWaitTimeout(Duration.ofSeconds(2));
        StickerEmojiPragmaticsService pragmaticsService = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                mock(TgCadenceReadOnlyOperations.class),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter, policyResolver.catalogProvider(), sessionStore, JSON_MAPPER, clock);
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
                        escalationHandler,
                        (draft, policy, displayName) -> {},
                        directiveRepo,
                        stateConfig.surfacedAbortRepository(jdbi),
                        stateConfig.shadowDraftRepository(jdbi),
                        telemetryRepo,
                        runnerProps,
                        JSON_MAPPER,
                        clock)
                .tokenMinter((id, mode, ttl) -> new MintedDialogTokenResponse(
                        id, mode, NOW.plusSeconds(ttl).getEpochSecond(), "http://localhost/mcp/dialog", "tok"))
                .defaultDialogMcpBaseUrl("http://localhost")
                .mediaArtifactRepository(stateConfig.mediaArtifactRepository(jdbi))
                .focusPacingEngine(focusEngine)
                .turnPacingClassifier(classifier)
                .contactSettingsService(contactSettingsService)
                .metrics(envoyMetrics)
                .promptSnapshotStore(snapshotStore)
                .pendingBurstChecker(pendingBurstChecker)
                .pragmaticsService(pragmaticsService)
                .build();
    }

    private static LlmRouter stubRouter(Function<LlmRequest, LlmResponse> fn) {
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl("http://127.0.0.1:1/v1");
        cfg.setApiKey("k");
        return LlmFixtures.stubRouter("openrouter", cfg, true, fn::apply);
    }

    private static LlmResponse toolResp(LlmRequest req, List<LlmToolCall> calls) {
        return new LlmResponse(
                "resp",
                req.model(),
                null,
                null, List.of(),
                calls,
                "tool_calls",
                new LlmUsage(100, 20, 0, 0, null, 0.001, 0),
                10L);
    }

    private static IncomingBurstWebhookPayload webhook(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Alice",
                "alice",
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-12-11T12:00:00Z", false, null)),
                null,
                false,
                null);
    }

    private static MessageRecord peerMsg(long chatId, long msgId, String text, long tsSec) {
        return new MessageRecord(
                chatId, msgId, chatId, false, "peer", text, null, null, null, tsSec, null, null, List.of(), tsSec);
    }

    private record RecordedSendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {}

    private record RecordedSendReaction(
            long msgId,
            String emoji,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {}

    private record RecordedSendSticker(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {}

    private static final class RecordingDialogClient implements DialogClient {
        private final long chatId;
        List<MessageRecord> nextMessages = List.of();
        int nextUnreadCount = 1;
        boolean nextDaemonInChat = false;
        final Deque<ReadChatResponse> readChatSequence = new ArrayDeque<>();
        final Map<String, OutboundJobRecord> jobStatusById = new java.util.HashMap<>();
        final List<String> polledJobIds = new ArrayList<>();
        int readChatCount = 0;
        final List<String> callOrder = new ArrayList<>();
        final List<RecordedSendMessage> sendMessageCalls = new ArrayList<>();
        final List<RecordedSendReaction> sendReactionCalls = new ArrayList<>();
        final List<RecordedSendSticker> sendStickerCalls = new ArrayList<>();
        int leaveChatCalls = 0;
        Runnable onWriteHook;
        RuntimeException nextSendStickerException;

        RecordingDialogClient(long chatId) {
            this.chatId = chatId;
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            readChatCount++;
            if (!readChatSequence.isEmpty()) {
                return readChatSequence.removeFirst();
            }
            List<MessageRecord> filtered = afterMsgId == null
                    ? nextMessages
                    : nextMessages.stream().filter(m -> m.msgId() > afterMsgId).toList();
            return McpFixtures.readChatResponse(
                    chatId, "Alice", "alice", nextDaemonInChat ? "online" : "offline",
                    null, false, filtered.isEmpty() ? 0 : nextUnreadCount,
                    false, null, null, null, filtered, false, null, null, nextDaemonInChat, null);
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
            if (onWriteHook != null) {
                onWriteHook.run();
            }
            callOrder.add("send_message");
            sendMessageCalls.add(new RecordedSendMessage(
                    bubbles,
                    markRead,
                    patience,
                    holdInChatSec,
                    offlineDelaySec,
                    typingCreditSec,
                    readingPauseSec,
                    mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-msg-" + sendMessageCalls.size(), 1);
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
            if (onWriteHook != null) {
                onWriteHook.run();
            }
            callOrder.add("send_reaction");
            sendReactionCalls.add(new RecordedSendReaction(
                    msgId,
                    emoji,
                    markRead,
                    patience,
                    holdInChatSec,
                    offlineDelaySec,
                    readingPauseSec,
                    mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-react-" + sendReactionCalls.size(), 1);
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
            if (onWriteHook != null) {
                onWriteHook.run();
            }
            callOrder.add("send_sticker");
            sendStickerCalls.add(new RecordedSendSticker(
                    stickerId,
                    replyToMsgId,
                    markRead,
                    patience,
                    holdInChatSec,
                    offlineDelaySec,
                    readingPauseSec,
                    mediaIngestionSpeed));
            return new OutboundJobQueuedResponse("queued", "job-stk-" + sendStickerCalls.size(), 1);
        }

        @Override
        public OutboundJobQueuedResponse editMessage(long msgId, String text) {
            callOrder.add("edit_message");
            return new OutboundJobQueuedResponse("queued", "job-edit-1", 1);
        }

        @Override
        public OutboundJobQueuedResponse deleteMessage(long msgId) {
            callOrder.add("delete_message");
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
                // Early-read pre-LLM path passes startTyping=true; keep distinct from LLM-emitted mark_as_read writes.
                return new OutboundJobQueuedResponse("queued", "job-early-read", 1);
            }
            callOrder.add("mark_as_read");
            return new OutboundJobQueuedResponse("queued", "job-read-1", 1);
        }

        @Override
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            leaveChatCalls++;
            return new LeaveChatResponse("closed", chatId, false);
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            polledJobIds.add(jobId);
            return jobStatusById.get(jobId);
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            return new CancelOutboundJobsResponse("cancelled", chatId, 0, false);
        }

        @Override
        public void close() {}
    }
}
