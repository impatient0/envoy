package com.impatient0.envoy.mission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DirectiveOutcomeRecorder;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class DraftResolutionAndStatusTest {

    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private ShadowDraftRepository draftRepo;
    private DirectiveRepository directiveRepo;
    private ScheduledWakeRepository wakeRepo;
    private MissionRepository missionRepo;
    private TurnTelemetryRepository telemetryRepo;
    private CacheSessionStore sessionStore;
    private DialogActorCoordinator coordinator;
    private List<List<String>> sentMessages;
    private List<String> openedTokens;
    private List<DirectiveOutcomeRecorder.Result> recordedOutcomes;
    private RuntimeException nextSendFailure;
    private DraftResolutionService draftService;
    private EnvoyStatusService statusService;

    @BeforeEach
    void setUp() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("draft-status.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        draftRepo = stateConfig.shadowDraftRepository(jdbi);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);
        missionRepo = stateConfig.missionRepository(jdbi);
        telemetryRepo = stateConfig.turnTelemetryRepository(jdbi);

        sessionStore = new CacheSessionStore();
        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
        sentMessages = new ArrayList<>();
        openedTokens = new ArrayList<>();
        recordedOutcomes = new ArrayList<>();
        nextSendFailure = null;

        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        DirectiveOutcomeRecorder recorder = (directiveId, status, summary, evidenceMsgId, evidenceQuote) -> {
            directiveRepo.resolveWithEvidence(directiveId, status, summary, evidenceMsgId, evidenceQuote, NOW, NOW);
            String missionId = directiveRepo.findById(directiveId).map(Directive::missionId).orElse(null);
            DirectiveOutcomeRecorder.Result res = new DirectiveOutcomeRecorder.Result(
                    directiveId, missionId, status, null, false);
            recordedOutcomes.add(res);
            return res;
        };
        draftService = new DraftResolutionService(
                draftRepo,
                (chatId, mode, ttl) -> {
                    assertThat(mode).isEqualTo("rw");
                    return new MintedDialogTokenResponse(
                            chatId, mode, NOW.plusSeconds(ttl).getEpochSecond(),
                            "http://tg-cadence:8765/mcp/dialog", "minted-" + chatId);
                },
                (url, token) -> {
                    openedTokens.add(token);
                    return new FakeDialogClient(sentMessages, () -> nextSendFailure);
                },
                "http://tg-cadence:8765",
                900,
                directiveRepo,
                recorder,
                new LiveMonitorEventBus(),
                JSON_MAPPER,
                fixedClock);

        statusService = new EnvoyStatusService(
                sessionStore, coordinator, wakeRepo, draftRepo, missionRepo, telemetryRepo, fixedClock);
    }

    @AfterEach
    void tearDown() {
        if (coordinator != null) {
            coordinator.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void approvesDraftWithStoredOrEditedBubblesAndDiscardsAnother() {
        draftRepo.insert(new ShadowDraft(
                "draft-stored", 111L, "[\"hey\",\"sounds good\"]", "note", "pending", 10L, NOW, null));
        draftRepo.insert(new ShadowDraft(
                "draft-edited", 222L, "[\"original\"]", "note", "pending", 11L, NOW, null));
        draftRepo.insert(new ShadowDraft(
                "draft-discard", 333L, "[\"drop me\"]", "note", "pending", 12L, NOW, null));

        DraftResolutionService.ApproveDraftResult res1 = draftService.approveDraft("draft-stored", null);
        assertThat(res1.status()).isEqualTo("approved");
        assertThat(res1.bubbles()).containsExactly("hey", "sounds good");
        assertThat(res1.jobId()).isEqualTo("job-sent-1");
        assertThat(openedTokens).containsExactly("minted-111");
        assertThat(sentMessages).containsExactly(List.of("hey", "sounds good"));
        assertThat(draftRepo.findById("draft-stored").orElseThrow().status()).isEqualTo("approved");

        assertThatThrownBy(() -> draftService.approveDraft("draft-stored", null))
                .isInstanceOf(IllegalStateException.class)
                .isInstanceOf(DraftResolutionService.DraftAlreadyResolvedException.class);

        DraftResolutionService.ApproveDraftResult res2 =
                draftService.approveDraft("draft-edited", List.of("updated bubble!"));
        assertThat(res2.bubbles()).containsExactly("updated bubble!");
        assertThat(sentMessages).hasSize(2);

        DraftResolutionService.DiscardDraftResult discarded = draftService.discardDraft("draft-discard");
        assertThat(discarded.status()).isEqualTo("discarded");
        assertThat(draftRepo.findById("draft-discard").orElseThrow().status()).isEqualTo("discarded");

        assertThatThrownBy(() -> draftService.discardDraft("draft-discard"))
                .isInstanceOf(IllegalStateException.class)
                .isInstanceOf(DraftResolutionService.DraftAlreadyResolvedException.class);
        assertThatThrownBy(() -> draftService.approveDraft("missing-draft", null))
                .isInstanceOf(IllegalArgumentException.class)
                .isInstanceOf(DraftResolutionService.DraftNotFoundException.class);
        assertThatThrownBy(() -> draftService.discardDraft("missing-draft"))
                .isInstanceOf(IllegalArgumentException.class)
                .isInstanceOf(DraftResolutionService.DraftNotFoundException.class);
    }

    @Test
    void reportsEnvoyStatusWith24hTelemetryAggregatesAndCounts() {
        sessionStore.put(RunnerFixtures.cacheSession(
                101L, "tg-chat-101-a", "tg-chat-101",
                new CacheSession.SessionFingerprint("friend", "autonomous", "m", "personal", "5m", "curator", List.of(), List.of()),
                null, "b1", "b2", 1L, 1L, null, Map.of(), List.of(), NOW));
        wakeRepo.insert(StateWebhookFixtures.scheduledWake(
                null, 101L, "mission:m1", NOW.plusSeconds(60), "pending", "normal", null, null, "{}", NOW, NOW));
        draftRepo.insert(new ShadowDraft("d1", 101L, "[\"hi\"]", null, "pending", 1L, NOW, null));
        missionRepo.insert(StateWebhookFixtures.mission("m1", "Check Friday", null, "active", null, null, NOW, NOW, null));

        // 25h old telemetry should be excluded from 24h window.
        telemetryRepo.insert(StateWebhookFixtures.turnTelemetry(
                null, 101L, "k0", "friend", "m", "5m", "noop",
                9999, 999, 0, 0, 99.0, 100L, NOW.minus(Duration.ofHours(25)),
                9.99, 500, 1, 0.1, null, null, null, null));
        // Two turns inside 24h window: total input = (200+800) + 200 + 800 -> wait: 200+200+800 = 1200, cacheRead=600 -> hit ratio = 0.5
        telemetryRepo.insert(StateWebhookFixtures.turnTelemetry(
                null, 101L, "k1", "friend", "m", "5m", "send_message",
                200, 40, 200, 0, 0.30, 300L, NOW.minus(Duration.ofHours(2)),
                0.0125, 18, 2, 0.72, 12.0, "high", 0.3, Boolean.TRUE));
        telemetryRepo.insert(StateWebhookFixtures.turnTelemetry(
                null, 101L, "k1", "friend", "m", "5m", "send_message",
                200, 50, 0, 600, 0.20, 250L, NOW.minus(Duration.ofMinutes(15)),
                null, 7, 1, 0.85, 15.0, "normal", 0.5, Boolean.FALSE));

        EnvoyStatusService.EnvoyStatusSnapshot status = statusService.getEnvoyStatus();
        assertThat(status.activeCacheSessions()).isEqualTo(1);
        assertThat(status.pendingWakes()).isEqualTo(1);
        assertThat(status.pendingShadowDrafts()).isEqualTo(1);
        assertThat(status.activeMissions()).isEqualTo(1);
        assertThat(status.telemetry24h().turnCount()).isEqualTo(2);
        assertThat(status.telemetry24h().inputTokens()).isEqualTo(400);
        assertThat(status.telemetry24h().outputTokens()).isEqualTo(90);
        assertThat(status.telemetry24h().reasoningTokens()).isEqualTo(25);
        assertThat(status.telemetry24h().cacheCreationInputTokens()).isEqualTo(200);
        assertThat(status.telemetry24h().cacheReadInputTokens()).isEqualTo(600);
        assertThat(status.telemetry24h().cacheHitRatio()).isEqualTo(0.5);
        assertThat(status.telemetry24h().costRub()).isCloseTo(0.50, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(status.telemetry24h().costUsd()).isCloseTo(0.0125, org.assertj.core.data.Offset.offset(1e-6));

        var json = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(status));
        assertThat(json.path("telemetry_24h").path("reasoning_tokens").asLong()).isEqualTo(25L);
        assertThat(json.path("telemetry_24h").path("cost_usd").asDouble())
                .isCloseTo(0.0125, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    void reportsZeroUsdAndReasoningTokensWhenNoTurnsExist() throws Exception {
        EnvoyStatusService.EnvoyStatusSnapshot status = statusService.getEnvoyStatus();
        assertThat(status.telemetry24h().turnCount()).isZero();
        assertThat(status.telemetry24h().reasoningTokens()).isZero();
        assertThat(status.telemetry24h().costUsd()).isZero();

        var json = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(status));
        assertThat(json.path("telemetry_24h").has("reasoning_tokens")).isTrue();
        assertThat(json.path("telemetry_24h").has("cost_usd")).isTrue();
        assertThat(json.path("telemetry_24h").path("cost_usd").asDouble()).isZero();
    }

    @Test
    void approveDraftResolvesActiveOneShotDirectivesOnlyAfterSendSucceeds() {
        directiveRepo.insert(new Directive(
                "dir-one-shot", null, 444L, "Dan", "Send link", "Link sent", true,
                "active", null, null, null, false, null, NOW, NOW, null));
        directiveRepo.insert(new Directive(
                "dir-reply-needed", null, 444L, "Dan", "Ask time", "Dan confirms time", false,
                "active", null, null, null, false, null, NOW, NOW, null));
        draftRepo.insert(new ShadowDraft(
                "draft-fail", 444L, "[\"here is the link\"]", "note", "pending", 20L, NOW, null));

        // 1. Failure during sendMessage must NOT resolve one_shot directives
        nextSendFailure = new IllegalStateException("human_takeover_active");
        assertThatThrownBy(() -> draftService.approveDraft("draft-fail", null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(directiveRepo.findById("dir-one-shot").orElseThrow().status()).isEqualTo("active");
        assertThat(recordedOutcomes).isEmpty();

        // 2. discardDraft must NOT resolve one_shot directives
        draftRepo.insert(new ShadowDraft(
                "draft-drop", 444L, "[\"drop\"]", "note", "pending", 21L, NOW, null));
        draftService.discardDraft("draft-drop");
        assertThat(directiveRepo.findById("dir-one-shot").orElseThrow().status()).isEqualTo("active");

        // 3. Successful approveDraft resolves one_shot=true directive while keeping one_shot=false active
        nextSendFailure = null;
        DraftResolutionService.ApproveDraftResult res = draftService.approveDraft("draft-fail", null);
        assertThat(res.status()).isEqualTo("approved");
        Directive resolved = directiveRepo.findById("dir-one-shot").orElseThrow();
        assertThat(resolved.status()).isEqualTo("confirmed");
        assertThat(resolved.outcomeSummary()).isEqualTo("One-shot message queued (job_id=" + res.jobId() + ")");
        assertThat(directiveRepo.findById("dir-reply-needed").orElseThrow().status()).isEqualTo("active");
        assertThat(recordedOutcomes).hasSize(1);
    }

    private static final class FakeDialogClient implements DialogClient {
        private final List<List<String>> sink;
        private final java.util.function.Supplier<RuntimeException> failureSupplier;

        FakeDialogClient(List<List<String>> sink, java.util.function.Supplier<RuntimeException> failureSupplier) {
            this.sink = sink;
            this.failureSupplier = failureSupplier;
        }

        @Override
        public ReadChatResponse readChat() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ReadChatResponse readChat(Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            throw new UnsupportedOperationException();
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
            RuntimeException failure = failureSupplier.get();
            if (failure != null) {
                throw failure;
            }
            sink.add(bubbles.stream().map(OutboundBubble::text).toList());
            return new OutboundJobQueuedResponse("queued", "job-sent-" + sink.size(), 1);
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
        public LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboundJobRecord getJobStatus(String jobId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}
    }
}
