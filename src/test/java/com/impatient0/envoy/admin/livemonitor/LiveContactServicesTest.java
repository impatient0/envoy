package com.impatient0.envoy.admin.livemonitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.admin.AdminConflictException;
import com.impatient0.envoy.admin.livemonitor.dto.ActiveChatSummary;
import com.impatient0.envoy.admin.livemonitor.dto.CancelTurnResult;
import com.impatient0.envoy.admin.livemonitor.dto.ClearTakeoverBlackoutResult;
import com.impatient0.envoy.admin.livemonitor.dto.ComposeHoldResult;
import com.impatient0.envoy.admin.livemonitor.dto.ConnectorLiveState;
import com.impatient0.envoy.admin.livemonitor.dto.ContactLiveSnapshot;
import com.impatient0.envoy.admin.livemonitor.dto.ContactMessagesPage;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeResult;
import com.impatient0.envoy.admin.livemonitor.dto.ForceWakeSource;
import com.impatient0.envoy.admin.livemonitor.dto.GlobalLiveSummary;
import com.impatient0.envoy.admin.livemonitor.dto.LiveContactState;
import com.impatient0.envoy.admin.livemonitor.dto.PendingWakeSummary;
import com.impatient0.envoy.admin.livemonitor.dto.SendHumanMessageResult;
import com.impatient0.envoy.admin.livemonitor.dto.SessionEvictResult;
import com.impatient0.envoy.admin.livemonitor.dto.WakeClampReason;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SendHumanMessageResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.mcp.WritePolicyReason;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.LlmUrgencyClassifier;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraft;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.testsupport.LiveContactFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.DaemonActivityWebhookPayload;
import com.impatient0.envoy.webhook.HumanTakeoverWebhookPayload;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import com.impatient0.envoy.webhook.PeerMessageWebhookPayload;
import com.impatient0.envoy.webhook.PeerTypingWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.impatient0.envoy.webhook.WebhookProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class LiveContactServicesTest {

    private static final Instant T0 = Instant.parse("2026-12-01T12:00:00Z");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private MutableClock clock;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private ScheduledWakeRepository wakeRepository;
    private ShadowDraftRepository shadowDraftRepository;
    private DirectiveRepository directiveRepository;
    private TurnTelemetryRepository telemetryRepository;
    private MediaArtifactRepository mediaArtifactRepository;
    private CacheSessionStore sessionStore;
    private LastPromptSnapshotStore promptSnapshotStore;
    private ChatActivityTracker activityTracker;
    private FocusPacingEngine focusPacingEngine;
    private RunnerProperties runnerProperties;
    private TgCadenceMcpProperties mcpProperties;
    private final List<AutoCloseable> autoCloseables = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("live-monitor.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        ChatSettingsRepository chatSettingsRepo = stateConfig.chatSettingsRepository(jdbi);
        wakeRepository = stateConfig.scheduledWakeRepository(jdbi);
        shadowDraftRepository = stateConfig.shadowDraftRepository(jdbi);
        directiveRepository = stateConfig.directiveRepository(jdbi);
        telemetryRepository = stateConfig.turnTelemetryRepository(jdbi);
        mediaArtifactRepository = stateConfig.mediaArtifactRepository(jdbi);

        clock = new MutableClock(T0);
        PolicyLoader policyLoader = new PolicyLoader();
        PolicyCatalog catalog = policyLoader.load(Path.of("config/policies.yaml"));
        CompositePolicyCatalogProvider compositeCatalog = new CompositePolicyCatalogProvider(
                com.impatient0.envoy.policy.PolicyCatalogProvider.staticCatalog(catalog),
                stateConfig.policyOverrideRepository(jdbi),
                stateConfig.styleLibraryRepository(jdbi),
                policyLoader,
                JSON_MAPPER,
                clock);
        PolicyOverrideService overrideService = new PolicyOverrideService(
                compositeCatalog,
                stateConfig.policyOverrideRepository(jdbi),
                policyLoader,
                jdbi,
                JSON_MAPPER,
                clock);
        policyResolver = new PolicyResolver(compositeCatalog);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(
                chatSettingsRepo, policyResolver, overrideService, jdbi, JSON_MAPPER, clock);
        sessionStore = new CacheSessionStore();
        promptSnapshotStore = RunnerFixtures.lastPromptSnapshotStore();
        activityTracker = RunnerFixtures.chatActivityTracker(clock);
        focusPacingEngine = SchedulerFixtures.focusPacingEngine(catalog, () -> 0.5);
        runnerProperties = new RunnerProperties();
        mcpProperties = new TgCadenceMcpProperties(
                "http://127.0.0.1:8765", "ro", "ctrl", Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : autoCloseables) {
            c.close();
        }
        autoCloseables.clear();
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void globalLiveSummaryMakesZeroConnectorCallsAndAggregatesLocalState() throws Exception {
        contactSettingsService.updateSettings(101L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(102L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(103L, List.of("friend"), null, false, null, false, "test");

        // Warm session on 101 + active phase + active directive
        sessionStore.put(warmSession(101L, T0));
        activityTracker.startCallingLlm(101L, 1);
        directiveRepository.insert(new Directive(
                "dir-1", null, 101L, "Alice", "check schedule", "confirmed", true, "active",
                null, null, null, false, false, T0.plusSeconds(3600), T0, T0, null));

        // Clamped pending wake on 102
        wakeRepository.insert(new ScheduledWake(
                null, 102L, "incoming_burst", T0.plusSeconds(3600), T0.plusSeconds(60),
                "pending", "normal", null, null, "{}", T0, T0));

        // Pending shadow draft on 103
        shadowDraftRepository.insert(new ShadowDraft(
                "draft-103", 103L, "[\"hello there\"]", "review tone", "pending", 99L, T0, null));

        TgCadenceReadOnlyOperations forbiddenRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new AssertionError("getGlobalLiveSummary must never call /mcp/ro get_inbox_status");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new AssertionError("getGlobalLiveSummary must never call /mcp/ro read_chat");
            }
        };

        CountDownLatch actor101Started = new CountDownLatch(1);
        CountDownLatch releaseActor101 = new CountDownLatch(1);
        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            actor101Started.countDown();
            releaseActor101.await(3, TimeUnit.SECONDS);
        })) {
            coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, 101L, "mission", null, "http://127.0.0.1:8765/mcp/dialog", null, null));
            assertThat(actor101Started.await(2, TimeUnit.SECONDS)).isTrue();

            try (IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                            new NoopDispatcher(),
                            () -> StateWebhookFixtures.burstSettleConfig(
                                    Duration.ofSeconds(10),
                                    Duration.ofSeconds(10),
                                    Duration.ofSeconds(4),
                                    Duration.ofSeconds(20)),
                            clock)
                    .contactSettingsService(contactSettingsService)
                    .build()) {
                settler.submitPeerMessage(peerMessage(102L, 50L, "yo"));

                LiveContactQueryService service = newQueryService(coordinator, settler, forbiddenRo);
                GlobalLiveSummary summary = service.getGlobalLiveSummary();

                assertThat(summary.timestamp()).isEqualTo(T0);
                assertThat(summary.pendingWakes()).hasSize(1);
                assertThat(summary.pendingWakes().getFirst().quietHoursClamped()).isTrue();
                assertThat(summary.pendingDrafts()).hasSize(1);
                assertThat(summary.pendingDrafts().getFirst().bubbles()).containsExactly("hello there");
                assertThat(summary.activeChats())
                        .extracting(ActiveChatSummary::chatId)
                        .containsExactly(101L, 102L, 103L);

                ActiveChatSummary c101 = summary.activeChats().get(0);
                assertThat(c101.state()).isEqualTo(LiveContactState.ACTIVE_TURN);
                assertThat(c101.activeTurn()).isTrue();
                assertThat(c101.activePhase().phase()).isEqualTo(ChatActivityTracker.TurnPhaseKind.CALLING_LLM);
                assertThat(c101.activeDirectiveCount()).isEqualTo(1);
                assertThat(c101.warmSession()).isTrue();

                ActiveChatSummary c102 = summary.activeChats().get(1);
                assertThat(c102.state()).isEqualTo(LiveContactState.SETTLING_BURST);
                assertThat(c102.pendingBurst().messageCount()).isEqualTo(1);
                assertThat(c102.nextWakeQuietHoursClamped()).isTrue();

                ActiveChatSummary c103 = summary.activeChats().get(2);
                assertThat(c103.state()).isEqualTo(LiveContactState.PENDING_DRAFT);
                assertThat(c103.pendingDraftCount()).isEqualTo(1);
            } finally {
                releaseActor101.countDown();
            }
        }
    }

    @Test
    void contactLiveAssemblesFullSnapshotAndDegradesGracefullyWhenConnectorUnreachable() throws Exception {
        contactSettingsService.updateSettings(201L, List.of("friend"), null, false, "peer_201", false, "test");
        sessionStore.put(warmSession(201L, T0));
        focusPacingEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(201L), 201L, 1, false, null, T0.minusSeconds(150));
        activityTracker.recordNoop(201L, "nothing_to_add", T0.minusSeconds(20));
        activityTracker.recordInterruption(
                201L, "peer_preempted", "Preempted by newer peer message", T0.minusSeconds(10));
        for (int i = 0; i < 11; i++) {
            telemetryRepository.insert(StateWebhookFixtures.turnTelemetry(
                    null, 201L, "s-201", "friend", "openai:gpt-4o", "1h", "send_message",
                    100, 20, 0, 50, 0.1, 300L, T0.minusSeconds(120 - i),
                    0.001, 0, 1, 0.25, 12.0, "medium", 0.5, true));
        }
        telemetryRepository.insert(new TurnTelemetry(
                null, 201L, "s-201", "friend", "openai:gpt-4o", "1h", "write_batch",
                100, 20, 0, 50, 0.1, 300L, T0.minusSeconds(108),
                0.001, 0, 1, 0.25, 12.0, "medium", 0.5, true,
                "[\"send_reaction\",\"send_message\",\"send_sticker\"]"));

        OutboundJobRecord activeJob = new OutboundJobRecord(
                "job-201", 201L, "send_message", List.of(OutboundBubble.plain("hi")), null, null, true, 0.5,
                "sending", List.of(), null, T0.getEpochSecond(), T0.getEpochSecond());

        TgCadenceReadOnlyOperations reachableRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                assertThat(limit).isEqualTo(1);
                return McpFixtures.readChatResponse(
                        chatId, "Alice", "alice", "online", null, false, 2, false, null,
                        activeJob, null, List.of(), false, null, null, true, T0.getEpochSecond());
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {})) {
            LiveContactQueryService service = newQueryService(coordinator, null, reachableRo);
            ContactLiveSnapshot live = service.getContactLive(201L);

            assertThat(live.chatId()).isEqualTo(201L);
            assertThat(live.connector().reachable()).isTrue();
            assertThat(live.connector().daemonInChat()).isTrue();
            assertThat(live.connector().activeOutboundJob()).isEqualTo(activeJob);
            assertThat(live.state()).isEqualTo(LiveContactState.SENDING_OUTBOUND);
            assertThat(live.recentDecisions()).hasSize(10);
            assertThat(live.recentDecisions().getFirst().terminalAction()).isEqualTo("write_batch");
            assertThat(live.recentDecisions().getFirst().executedActions())
                    .containsExactly("send_reaction", "send_message", "send_sticker");
            assertThat(live.recentDecisions().get(1).terminalAction()).isEqualTo("send_message");
            assertThat(live.recentDecisions().get(1).executedActions()).containsExactly("send_message");
            assertThat(live.warmSession()).isNotNull();
            assertThat(live.warmSession().sessionKey()).isEqualTo("s-201");
            assertThat(live.lastNoopReason()).isEqualTo("nothing_to_add");
            assertThat(live.lastInterruption()).isEqualTo("Preempted by newer peer message");
            assertThat(live.lastInterruptionAt()).isEqualTo(T0.minusSeconds(10));
            assertThat(live.recentEvents()).containsExactly(
                    new ChatActivityTracker.TurnEvent(
                            ChatActivityTracker.TurnEventKind.INTERRUPTION,
                            "peer_preempted",
                            "Preempted by newer peer message",
                            T0.minusSeconds(10)));
            // Read-only viewport floor applied without mutating internal focus state:
            assertThat(live.focus().focus()).isCloseTo(0.75, within(1e-9));
            assertThat(focusPacingEngine.currentFocus(contactSettingsService.resolvePolicy(201L), 201L, T0))
                    .isCloseTo(0.05, within(1e-9));

            // Now connector fails with TgCadenceToolException -> must degrade gracefully with 200-equivalent snapshot.
            TgCadenceReadOnlyOperations failingRo = new TgCadenceReadOnlyOperations() {
                @Override
                public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public ReadChatResponse readChat(
                        long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                    throw new TgCadenceToolException(
                            "read_chat", WritePolicyReason.UNKNOWN, null, "connector timeout", "connector timeout");
                }
            };
            LiveContactQueryService degraded = newQueryService(coordinator, null, failingRo);
            ContactLiveSnapshot offlineLive = degraded.getContactLive(201L);
            assertThat(offlineLive.connector().reachable()).isFalse();
            assertThat(offlineLive.connector().error()).contains("connector timeout");
            assertThat(offlineLive.warmSession()).isNotNull();
            assertThat(offlineLive.focus().focus()).isCloseTo(0.05, within(1e-9));
        }
    }

    @Test
    void getContactMessagesEnrichesMediaArtifactsAndValidatesBounds() throws Exception {
        mediaArtifactRepository.upsert(new MediaArtifact(
                301L, 11L, "voice", "audio/ogg", 2048L, 4.5, "hey, running late", "hurried",
                null, null, "stt", T0, T0));

        AbortedDraftSummary abort = new AbortedDraftSummary(
                "job-abort", "aborted_new_message", List.of("first"), List.of("second"));
        List<Integer> seenLimits = new ArrayList<>();
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                seenLimits.add(limit);
                return McpFixtures.readChatResponse(
                        chatId,
                        "Bob",
                        "bob",
                        "offline",
                        null,
                        false,
                        1,
                        false,
                        null,
                        null,
                        abort,
                        List.of(
                                new MessageRecord(
                                        chatId, 11L, 301L, false, "peer", null, "voice",
                                        McpFixtures.mediaMetadata(4.5, null, "audio/ogg", null, 2048L),
                                        null, T0.getEpochSecond(), null, null, List.of(), T0.getEpochSecond()),
                                new MessageRecord(
                                        chatId, 12L, 1L, true, "daemon", "no worries", null, null,
                                        11L, T0.plusSeconds(10).getEpochSecond(), null, null,
                                        List.of(new MessageReaction("👍", 1, false)), T0.plusSeconds(10).getEpochSecond())),
                        true,
                        11L,
                        12L,
                        false,
                        null);
            }
        };

        LiveContactMessagesService service = newMessagesService(ro);
        ContactMessagesPage page = service.getContactMessages(301L, null, null, null);

        assertThat(seenLimits).containsExactly(30);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextBeforeMsgId()).isEqualTo(11L);
        assertThat(page.nextAfterMsgId()).isEqualTo(12L);
        assertThat(page.lastAbortedDraft()).isEqualTo(abort);
        assertThat(page.messages()).hasSize(2);
        assertThat(page.messages().get(0).origin()).isEqualTo("peer");
        assertThat(page.messages().get(0).mediaEnrichment()).isNotNull();
        assertThat(page.messages().get(0).mediaEnrichment().transcript()).isEqualTo("hey, running late");
        assertThat(page.messages().get(0).mediaEnrichment().toneNote()).isEqualTo("hurried");
        assertThat(page.messages().get(1).origin()).isEqualTo("daemon");
        assertThat(page.messages().get(1).mediaEnrichment()).isNull();

        assertThatThrownBy(() -> service.getContactMessages(0L, 10, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getContactMessages(301L, 101, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getContactMessages(301L, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void forceWakeEnforcesAllPreconditionsAndDispatchesAcrossAllThreePathsBypassingQuietHours()
            throws Exception {
        contactSettingsService.updateSettings(401L, List.of("friend"), PolicyMode.IGNORE, false, null, false, "test");
        contactSettingsService.updateSettings(402L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        contactSettingsService.updateSettings(403L, List.of("friend"), PolicyMode.AUTONOMOUS, false, null, false, "test");
        contactSettingsService.pauseChat(403L, "manual_hold");
        contactSettingsService.updateSettings(404L, List.of("friend"), PolicyMode.AUTONOMOUS, false, null, false, "test");
        contactSettingsService.updateSettings(405L, List.of("friend"), PolicyMode.AUTONOMOUS, false, null, false, "test");
        contactSettingsService.updateSettings(406L, List.of("friend"), PolicyMode.AUTONOMOUS, false, null, false, "test");

        AtomicBoolean humanActive405 = new AtomicBoolean(true);
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return McpFixtures.readChatResponse(
                        chatId, "Peer", "peer", "offline", null, false, 1,
                        chatId == 405L && humanActive405.get(), null,
                        null, null, List.of(), false, null, null, false, null);
            }
        };

        List<DialogTurnTrigger> dispatchedTriggers = new CopyOnWriteArrayList<>();
        CountDownLatch runningStarted404 = new CountDownLatch(1);
        CountDownLatch release404 = new CountDownLatch(1);
        CountDownLatch wakeDispatched = new CountDownLatch(1);
        CountDownLatch proactiveDispatched = new CountDownLatch(1);
        CountDownLatch burstFlushedDispatched = new CountDownLatch(1);

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            dispatchedTriggers.add(ctx.trigger());
            if (ctx.chatId() == 404L) {
                runningStarted404.countDown();
                release404.await(3, TimeUnit.SECONDS);
            } else if (ctx.chatId() == 405L) {
                wakeDispatched.countDown();
            } else if (ctx.chatId() == 406L) {
                if (ctx.trigger() instanceof DialogTurnTrigger.DelayedBurstTrigger) {
                    burstFlushedDispatched.countDown();
                } else {
                    proactiveDispatched.countDown();
                }
            }
        })) {
            coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, 404L, "running", null, "http://127.0.0.1:8765/mcp/dialog", null, null));
            assertThat(runningStarted404.await(2, TimeUnit.SECONDS)).isTrue();

            MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(
                    policyResolver.catalogProvider(), runnerProperties);
            ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                            new SchedulerProperties(),
                            policyResolver,
                            sessionStore,
                            wakeRepository,
                            coordinator,
                            focusPacingEngine,
                            planner,
                            SchedulerFixtures.llmUrgencyClassifier(
                                    LlmFixtures.router(
                                            new com.impatient0.envoy.llm.LlmProperties(), Duration.ofSeconds(1)),
                                    policyResolver.catalogProvider()),
                            mcpProperties,
                            JSON_MAPPER,
                            clock)
                    .contactSettingsService(contactSettingsService)
                    .build();

            try (wakeService;
                 IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                 wakeService,
                                 () -> StateWebhookFixtures.burstSettleConfig(
                                         Duration.ofSeconds(30), Duration.ofSeconds(30),
                                         Duration.ofSeconds(4), Duration.ofSeconds(60)),
                                 clock)
                         .contactSettingsService(contactSettingsService)
                         .build()) {

                LiveContactControlService service = newControlService(coordinator, settler, wakeService, ro, null);

                // Hint length validation
                assertThatThrownBy(() -> service.forceWake(406L, "x".repeat(501)))
                        .isInstanceOf(IllegalArgumentException.class);

                // Precondition 409 codes
                assertConflictCode(() -> service.forceWake(401L, null), "contact_ignored");
                assertConflictCode(() -> service.forceWake(402L, null), "contact_observe_only");
                assertConflictCode(() -> service.forceWake(403L, null), "contact_paused");
                assertConflictCode(() -> service.forceWake(404L, null), "turn_already_running");
                assertConflictCode(() -> service.forceWake(405L, null), "human_active_recently");

                // Path 2: Pending wake far in the future (quiet-hours clamped) -> Force Wake dispatches immediately!
                humanActive405.set(false);
                long futureWakeId = wakeRepository.insert(new ScheduledWake(
                        null, 405L, "mission_outreach", T0.plusSeconds(7200), T0.plusSeconds(30),
                        "pending", "normal", null, null, "{\"mission_id\":\"m1\"}", T0, T0));
                ForceWakeResult wakeRes = service.forceWake(405L, "  ask about tomorrow  ");
                assertThat(wakeRes.dispatched()).isTrue();
                assertThat(wakeRes.source()).isEqualTo(ForceWakeSource.PENDING_WAKE);
                assertThat(wakeRes.wakeId()).isEqualTo(futureWakeId);
                assertThat(wakeRes.steeringHintApplied()).isTrue();
                assertThat(wakeDispatched.await(2, TimeUnit.SECONDS)).isTrue();

                DialogTurnTrigger.ProactiveWakeTrigger wakeTrigger = dispatchedTriggers.stream()
                        .filter(t -> t.chatId() == 405L)
                        .map(DialogTurnTrigger.ProactiveWakeTrigger.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertThat(wakeTrigger.payloadJson())
                        .contains("mission_id")
                        .contains("operator_steering_hint")
                        .contains("ask about tomorrow");

                // Path 1: Unsettled burst in IncomingBurstSettler with steering hint -> flushed immediately!
                settler.submitPeerMessage(peerMessage(406L, 77L, "hey are you around?"));
                assertThat(settler.peekPendingBurst(406L)).isPresent();
                ForceWakeResult burstRes = service.forceWake(406L, "confirm 7pm");
                assertThat(burstRes.dispatched()).isTrue();
                assertThat(burstRes.source()).isEqualTo(ForceWakeSource.FLUSHED_BURST);
                assertThat(burstRes.steeringHintApplied()).isTrue();
                assertThat(settler.peekPendingBurst(406L)).isEmpty();
                assertThat(burstFlushedDispatched.await(2, TimeUnit.SECONDS)).isTrue();

                DialogTurnTrigger.DelayedBurstTrigger burstTrigger = dispatchedTriggers.stream()
                        .filter(t -> t instanceof DialogTurnTrigger.DelayedBurstTrigger && t.chatId() == 406L)
                        .map(DialogTurnTrigger.DelayedBurstTrigger.class::cast)
                        .findFirst()
                        .orElseThrow();
                assertThat(burstTrigger.proactivePayloadJson()).contains("confirm 7pm");

                // Wait briefly for 406 actor thread to retire cleanly before Path 3
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (coordinator.isRunning(406L) && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }

                // Path 3: Idle chat -> fresh proactive turn submitted immediately
                ForceWakeResult idleRes = service.forceWake(406L, "check in politely");
                assertThat(idleRes.dispatched()).isTrue();
                assertThat(idleRes.source()).isEqualTo(ForceWakeSource.PROACTIVE_TURN);
                assertThat(idleRes.steeringHintApplied()).isTrue();
                assertThat(proactiveDispatched.await(2, TimeUnit.SECONDS)).isTrue();
            } finally {
                release404.countDown();
            }
        }
    }

    @Test
    void cancelTurnAndEvictSessionWorkGranularlyWithoutPausingContact() throws Exception {
        contactSettingsService.updateSettings(501L, List.of("friend"), null, false, null, false, "test");
        sessionStore.put(warmSession(501L, T0));
        wakeRepository.insert(new ScheduledWake(
                null, 501L, "incoming_burst", T0.plusSeconds(60), T0.plusSeconds(60),
                "pending", "normal", null, null, "{}", T0, T0));

        CountDownLatch turnStarted = new CountDownLatch(1);
        CountDownLatch turnInterrupted = new CountDownLatch(1);
        List<String> cancelCalls = new ArrayList<>();
        TgCadenceControlClient controlClient = new TgCadenceControlClient(
                JSON_MAPPER, () -> { throw new UnsupportedOperationException(); }) {
            @Override
            public CancelOutboundJobsResponse cancelOutboundJobs(long chatId, String reason) {
                cancelCalls.add(chatId + ":" + reason);
                if (cancelCalls.size() == 1) {
                    return new CancelOutboundJobsResponse("cancelled", chatId, 1, true);
                }
                throw new TgCadenceToolException(
                        "cancel_outbound_jobs", WritePolicyReason.HUMAN_TAKEOVER_ACTIVE,
                        "human_takeover_active", "already taken over", "already taken over");
            }

            @Override
            public MintedDialogTokenResponse mintDialogToken(long chatId, String mode, Integer ttlSec) {
                throw new UnsupportedOperationException();
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            turnStarted.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException ex) {
                turnInterrupted.countDown();
                throw ex;
            }
        })) {
            coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, 501L, "mission", null, "http://127.0.0.1:8765/mcp/dialog", null, null));
            assertThat(turnStarted.await(2, TimeUnit.SECONDS)).isTrue();

            try (IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                            new NoopDispatcher(),
                            () -> StateWebhookFixtures.burstSettleConfig(
                                    Duration.ofSeconds(10), Duration.ofSeconds(10),
                                    Duration.ofSeconds(4), Duration.ofSeconds(20)),
                            clock)
                    .contactSettingsService(contactSettingsService)
                    .build()) {
                settler.submitPeerMessage(peerMessage(501L, 1L, "wait"));

                LiveContactControlService service = newControlService(coordinator, settler, null, null, controlClient);

                CancelTurnResult res = service.cancelTurn(501L, true);
                assertThat(res.cancelledBurst()).isTrue();
                assertThat(res.cancelledWakes()).isEqualTo(1);
                assertThat(res.cancelledInFlightTurn()).isTrue();
                assertThat(res.cancelledOutboundJob()).isTrue();
                assertThat(res.outboundCancelError()).isNull();
                assertThat(turnInterrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(cancelCalls).containsExactly("501:admin_cancel");
                // Must NEVER latch autonomy_paused = true!
                assertThat(contactSettingsService.getOrDefault(501L).autonomyPaused()).isFalse();

                // Second call hits silent abort on cancel_outbound_jobs and handles cleanly.
                CancelTurnResult second = service.cancelTurn(501L, true);
                assertThat(second.cancelledOutboundJob()).isFalse();
                assertThat(second.outboundCancelError()).isNull();

                // Session eviction
                SessionEvictResult evict1 = service.evictSession(501L);
                assertThat(evict1.evicted()).isTrue();
                SessionEvictResult evict2 = service.evictSession(501L);
                assertThat(evict2.evicted()).isFalse();
            }
        }
    }

    @Test
    void enrichesLiveSnapshotAndGlobalSummaryFromConnectorActivityCacheAndPreIngressPeerTyping()
            throws Exception {
        contactSettingsService.updateSettings(701L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.pauseChat(701L, "manual_pause");
        contactSettingsService.updateSettings(702L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");

        ConnectorActivityCache cache = StateWebhookFixtures.connectorActivityCache(clock);
        OutboundJobRecord activeJob = new OutboundJobRecord(
                "job-701", 701L, "send_message", List.of(OutboundBubble.plain("hey")), null, null, true, 0.7,
                "in_progress", List.of(), null, T0.getEpochSecond(), T0.getEpochSecond());
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 701L, true, true, "typing", 24.0, T0.getEpochSecond(),
                activeJob, 88L, T0.getEpochSecond()));

        TgCadenceReadOnlyOperations forbiddenRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new AssertionError("getGlobalLiveSummary must never call /mcp/ro get_inbox_status");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new AssertionError("cached/global views must not call /mcp/ro read_chat");
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                new NoopDispatcher(),
                                () -> WebhookProperties.BurstSettleConfig.defaults(),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .build()) {
            // Pre-ingress peer_typing on paused (701) and observe_only (702) contacts
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 701L, true, 6.0));
            settler.submitPeerTyping(new PeerTypingWebhookPayload("peer_typing", 702L, true, 5.0));

            LiveContactQueryService cachedService = queryServiceBuilder(coordinator)
                    .burstSettler(settler)
                    .tgCadenceReadOnly(forbiddenRo)
                    .connectorActivityCache(cache)
                    .build();

            // GlobalLiveSummary reflects ConnectorActivityCache with zero connector RPCs
            GlobalLiveSummary summary = cachedService.getGlobalLiveSummary();
            assertThat(summary.activeChats()).hasSize(1);
            ActiveChatSummary chatSummary = summary.activeChats().getFirst();
            assertThat(chatSummary.chatId()).isEqualTo(701L);
            assertThat(chatSummary.daemonInChat()).isTrue();
            assertThat(chatSummary.daemonTyping()).isTrue();
            assertThat(chatSummary.motorPhase()).isEqualTo("typing");
            assertThat(chatSummary.sendingOutbound()).isTrue();
            assertThat(chatSummary.viewportHoldRemainingSec()).isEqualTo(24.0);

            // Cached snapshot merges ConnectorActivityCache + pre-ingress peer_typing on paused & observe_only chats
            ContactLiveSnapshot pausedSnapshot = cachedService.getContactLiveSnapshotCached(701L);
            assertThat(pausedSnapshot.peerTyping()).isTrue();
            assertThat(pausedSnapshot.peerTypingExpiresAt()).isEqualTo(T0.plusSeconds(6));
            assertThat(pausedSnapshot.connector().reachable()).isTrue();
            assertThat(pausedSnapshot.connector().daemonTyping()).isTrue();
            assertThat(pausedSnapshot.connector().motorPhase()).isEqualTo("typing");
            assertThat(pausedSnapshot.connector().viewportHoldRemainingSec()).isEqualTo(24.0);

            ContactLiveSnapshot observeSnapshot = cachedService.getContactLiveSnapshotCached(702L);
            assertThat(observeSnapshot.state()).isEqualTo(LiveContactState.OBSERVE_ONLY);
            assertThat(observeSnapshot.peerTyping()).isTrue();
            assertThat(observeSnapshot.peerTypingExpiresAt()).isEqualTo(T0.plusSeconds(5));

            // Authoritative /mcp/ro read_chat reconciles stale daemon_typing=true back to false
            TgCadenceReadOnlyOperations reconcilingRo = new TgCadenceReadOnlyOperations() {
                @Override
                public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public ReadChatResponse readChat(
                        long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                    return McpFixtures.readChatResponse(
                            chatId, "Alice", "alice", "online", null, false, 0, false, null,
                            null, null, List.of(), false, null, null, true, T0.getEpochSecond(),
                            false, "viewport_hold", 19.0);
                }
            };
            LiveContactQueryService liveService = queryServiceBuilder(coordinator)
                    .burstSettler(settler)
                    .tgCadenceReadOnly(reconcilingRo)
                    .connectorActivityCache(cache)
                    .build();
            ContactLiveSnapshot reconciled = liveService.getContactLive(701L);
            assertThat(reconciled.connector().daemonTyping()).isFalse();
            assertThat(reconciled.connector().motorPhase()).isEqualTo("viewport_hold");
            assertThat(reconciled.connector().viewportHoldRemainingSec()).isEqualTo(19.0);
            assertThat(cache.findByChatId(701L)).get().satisfies(c -> assertThat(c.daemonTyping()).isFalse());
        }
    }

    @Test
    void globalLiveSummaryAppliesCachedViewportFloorAndFallsBackWithoutCache() throws Exception {
        contactSettingsService.updateSettings(710L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(711L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(712L, List.of("friend"), null, false, null, false, "test");

        ConnectorActivityCache cache = StateWebhookFixtures.connectorActivityCache(clock);
        // 710: daemon currently in chat -> un-decayed in_chat_reconcile_focus floor (0.75)
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 710L, true, false, "viewport_hold", 18.0, T0.getEpochSecond(),
                null, 90L, T0.getEpochSecond()));
        // 711: daemon left chat 1 half-life (150s) ago -> decayed floor (0.75 * 0.5 = 0.375)
        sessionStore.put(warmSession(711L, T0));
        cache.recordDaemonActivity(new DaemonActivityWebhookPayload(
                "daemon_activity", 711L, false, false, "idle", null,
                T0.minusSeconds(150).getEpochSecond(), null, 91L, T0.getEpochSecond()));
        // 712: no ConnectorActivityCache entry (cachedConnector == null) -> falls back to internal focus (0.10)
        sessionStore.put(warmSession(712L, T0));
        focusPacingEngine.recordPeerMessages(
                contactSettingsService.resolvePolicy(712L), 712L, 1, false, null, T0);

        TgCadenceReadOnlyOperations forbiddenRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new AssertionError("getGlobalLiveSummary must never call /mcp/ro get_inbox_status");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new AssertionError("cached/global views must not call /mcp/ro read_chat");
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {})) {
            LiveContactQueryService service = queryServiceBuilder(coordinator)
                    .tgCadenceReadOnly(forbiddenRo)
                    .connectorActivityCache(cache)
                    .build();

            GlobalLiveSummary summary = service.getGlobalLiveSummary();
            assertThat(summary.activeChats())
                    .extracting(ActiveChatSummary::chatId)
                    .containsExactly(710L, 711L, 712L);

            ActiveChatSummary c710 = summary.activeChats().get(0);
            ActiveChatSummary c711 = summary.activeChats().get(1);
            ActiveChatSummary c712 = summary.activeChats().get(2);

            ContactLiveSnapshot snap710 = service.getContactLiveSnapshotCached(710L);
            ContactLiveSnapshot snap711 = service.getContactLiveSnapshotCached(711L);
            ContactLiveSnapshot snap712 = service.getContactLiveSnapshotCached(712L);

            assertThat(c710.focus()).isCloseTo(0.75, within(1e-9));
            assertThat(c710.focus()).isCloseTo(snap710.focus().focus(), within(1e-9));
            assertThat(focusPacingEngine.currentFocus(contactSettingsService.resolvePolicy(710L), 710L, T0))
                    .isCloseTo(0.0, within(1e-9));

            assertThat(c711.focus()).isCloseTo(0.375, within(1e-9));
            assertThat(c711.focus()).isCloseTo(snap711.focus().focus(), within(1e-9));
            assertThat(focusPacingEngine.currentFocus(contactSettingsService.resolvePolicy(711L), 711L, T0))
                    .isCloseTo(0.0, within(1e-9));

            assertThat(c712.focus()).isCloseTo(0.10, within(1e-9));
            assertThat(c712.focus()).isCloseTo(snap712.focus().focus(), within(1e-9));
        }
    }

    @Test
    void composeHoldCancelsPreCommitTurnDefersBurstAndWakeAndBlocksForceWake() throws Exception {
        contactSettingsService.updateSettings(801L, List.of("friend"), null, false, null, false, "test");
        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        List<Long> snapshotEvents = new CopyOnWriteArrayList<>();
        bus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotEvents.add(chatId);
            }
        });

        CountDownLatch turnStarted = new CountDownLatch(1);
        AtomicReference<com.impatient0.envoy.runner.DialogTurnContext.CancelReason> observedCancelReason =
                new AtomicReference<>();
        List<DialogTurnTrigger> dispatchedTriggers = new CopyOnWriteArrayList<>();

        try (ComposingHoldRegistry holdRegistry = StateWebhookFixtures.composingHoldRegistry(Duration.ofSeconds(30), clock, bus);
                DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
                    dispatchedTriggers.add(ctx.trigger());
                    turnStarted.countDown();
                    try {
                        Thread.sleep(5_000);
                    } catch (InterruptedException ex) {
                        observedCancelReason.set(ctx.cancelReason());
                        throw ex;
                    }
                });
                ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                                new SchedulerProperties(),
                                policyResolver,
                                sessionStore,
                                wakeRepository,
                                coordinator,
                                focusPacingEngine,
                                SchedulerFixtures.macroAvailabilityPlanner(
                                        policyResolver.catalogProvider(), runnerProperties),
                                SchedulerFixtures.llmUrgencyClassifier(
                                        LlmFixtures.router(
                                                new com.impatient0.envoy.llm.LlmProperties(), Duration.ofSeconds(1)),
                                        policyResolver.catalogProvider()),
                                mcpProperties,
                                JSON_MAPPER,
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .liveMonitorEventBus(bus)
                        .composingHoldRegistry(holdRegistry)
                        .build();
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                wakeService,
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofMillis(40),
                                        Duration.ofMillis(40),
                                        Duration.ofMillis(100),
                                        Duration.ofSeconds(2)),
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .liveMonitorEventBus(bus)
                        .composingHoldRegistry(holdRegistry)
                        .build()) {
            LiveContactQueryService queryService = queryServiceBuilder(coordinator)
                    .burstSettler(settler)
                    .composingHoldRegistry(holdRegistry)
                    .build();
            LiveContactControlService controlService = controlServiceBuilder(coordinator)
                    .burstSettler(settler)
                    .wakeService(wakeService)
                    .liveMonitorEventBus(bus)
                    .composingHoldRegistry(holdRegistry)
                    .build();

            // Start an active pre-commit turn.
            assertThat(wakeService.dispatchImmediateProactiveTurn(801L, "test_turn", null)).isTrue();
            assertThat(turnStarted.await(3, TimeUnit.SECONDS)).isTrue();

            // Acquire composing hold -> cancels pre-commit turn with OPERATOR_CANCELLED, does not pause chat.
            ComposeHoldResult held = controlService.setComposeHold(801L, true);
            assertThat(held.active()).isTrue();
            assertThat(held.ttlSec()).isEqualTo(30L);
            assertThat(held.cancelledInFlightTurn()).isTrue();
            assertThat(contactSettingsService.getOrDefault(801L).autonomyPaused()).isFalse();

            // Wait briefly for interrupted actor to exit.
            long deadline = System.currentTimeMillis() + 3000;
            while (coordinator.isRunning(801L) && System.currentTimeMillis() < deadline) {
                Thread.sleep(15);
            }
            assertThat(observedCancelReason.get())
                    .isEqualTo(com.impatient0.envoy.runner.DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

            // Snapshot & global summary reflect composing_hold_active.
            ContactLiveSnapshot snap = queryService.getContactLive(801L);
            assertThat(snap.composingHoldActive()).isTrue();
            assertThat(snap.composingHoldExpiresAt()).isEqualTo(T0.plusSeconds(30));
            assertThat(snap.state()).isEqualTo(LiveContactState.COMPOSING_HOLD);
            assertThat(queryService.getGlobalLiveSummary().activeChats())
                    .anySatisfy(c -> {
                        assertThat(c.chatId()).isEqualTo(801L);
                        assertThat(c.composingHoldActive()).isTrue();
                    });

            // Force Wake rejects with 409 composing_hold_active while held.
            assertConflictCode(
                    () -> controlService.forceWake(801L, null),
                    LiveContactControlService.CODE_COMPOSING_HOLD_ACTIVE);

            // Due wake and incoming burst stay deferred while hold is active.
            wakeService.scheduleProactiveWake(801L, "mission_check", T0.minusSeconds(1), T0.minusSeconds(1), "normal", null, null, null);
            assertThat(wakeService.pollDueWakes()).isZero();
            settler.submitPeerMessage(peerMessage(801L, 50L, "still there?"));
            Thread.sleep(120);
            assertThat(settler.hasPendingBurst(801L)).isTrue();

            // Releasing the hold unblocks due wakes immediately.
            ComposeHoldResult released = controlService.setComposeHold(801L, false);
            assertThat(released.active()).isFalse();
            assertThat(wakeService.pollDueWakes()).isGreaterThanOrEqualTo(0);
            assertThat(snapshotEvents).contains(801L);
        }
    }

    @Test
    void sendHumanMessageCancelsStalePreSendStatePreservesNewerBurstAutoUnpausesAndEmitsSseHints() throws Exception {
        contactSettingsService.updateSettings(802L, List.of("friend"), null, false, null, false, "test");
        // Pause at T0 + 750ms to verify sub-second epoch precision auto-unpause when connector returns whole epoch sec.
        clock.current = T0.plusMillis(750);
        contactSettingsService.pauseChat(802L, "Escalated to owner");
        assertThat(contactSettingsService.getOrDefault(802L).autonomyPaused()).isTrue();
        clock.current = T0.plusMillis(900);

        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        List<Long> hintedMsgIds = new CopyOnWriteArrayList<>();
        List<Long> snapshotChats = new CopyOnWriteArrayList<>();
        bus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotChats.add(chatId);
            }

            @Override
            public void onMessagesHint(long chatId, long latestMsgId) {
                hintedMsgIds.add(latestMsgId);
            }
        });

        AtomicReference<Boolean> recordedSuppressCooldown = new AtomicReference<>();
        AtomicReference<Long> recordedReplyTo = new AtomicReference<>();
        TgCadenceControlClient stubControl = new TgCadenceControlClient(
                JSON_MAPPER, () -> { throw new UnsupportedOperationException(); }) {
            @Override
            public SendHumanMessageResponse sendHumanMessage(
                    long chatId,
                    String text,
                    Long replyToMsgId,
                    Boolean markRead,
                    Boolean suppressTakeoverCooldown) {
                recordedSuppressCooldown.set(suppressTakeoverCooldown);
                recordedReplyTo.set(replyToMsgId);
                return new SendHumanMessageResponse("sent", chatId, 500L, T0.getEpochSecond(), "human", 1);
            }
        };

        try (ComposingHoldRegistry holdRegistry = StateWebhookFixtures.composingHoldRegistry(Duration.ofSeconds(30), clock, bus);
                DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
                ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                                new SchedulerProperties(),
                                policyResolver,
                                sessionStore,
                                wakeRepository,
                                coordinator,
                                focusPacingEngine,
                                SchedulerFixtures.macroAvailabilityPlanner(
                                        policyResolver.catalogProvider(), runnerProperties),
                                SchedulerFixtures.llmUrgencyClassifier(
                                        LlmFixtures.router(
                                                new com.impatient0.envoy.llm.LlmProperties(), Duration.ofSeconds(1)),
                                        policyResolver.catalogProvider()),
                                mcpProperties,
                                JSON_MAPPER,
                                clock)
                        .contactSettingsService(contactSettingsService)
                        .liveMonitorEventBus(bus)
                        .composingHoldRegistry(holdRegistry)
                        .build();
                IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                                new NoopDispatcher(),
                                () -> StateWebhookFixtures.burstSettleConfig(
                                        Duration.ofSeconds(10),
                                        Duration.ofSeconds(10),
                                        Duration.ofSeconds(10),
                                        Duration.ofSeconds(30)),
                                clock)
                        .liveMonitorEventBus(bus)
                        .composingHoldRegistry(holdRegistry)
                        .build()) {
            LiveContactControlService service = controlServiceBuilder(coordinator)
                    .burstSettler(settler)
                    .wakeService(wakeService)
                    .controlClient(stubControl)
                    .liveMonitorEventBus(bus)
                    .composingHoldRegistry(holdRegistry)
                    .build();

            // Seed a stale pre-send burst (msg 499 <= 500), a newer concurrent peer message (msg 501 > 500),
            // a stale incoming_burst wake (msg 498 <= 500), and an unrelated proactive mission wake.
            settler.submitPeerMessage(peerMessage(802L, 499L, "stale before send"));
            settler.submitPeerMessage(peerMessage(802L, 501L, "newer concurrent peer msg"));
            wakeRepository.insert(new ScheduledWake(
                    null,
                    802L,
                    ScheduledWakeService.REASON_INCOMING_BURST,
                    T0.plusSeconds(60),
                    T0.plusSeconds(60),
                    "pending",
                    "normal",
                    null,
                    null,
                    "{\"dialog_mcp_url\":\"http://127.0.0.1:8765/mcp/dialog\",\"burst_messages\":[{\"msg_id\":498,\"text\":\"old\"}]}",
                    T0,
                    T0));
            wakeService.scheduleProactiveWake(
                    802L, "mission_followup", T0.plusSeconds(300), T0.plusSeconds(300), "normal", null, null, "{\"note\":\"keep\"}");

            service.setComposeHold(802L, true);
            assertThat(holdRegistry.isHeld(802L)).isTrue();

            SendHumanMessageResult result =
                    service.sendHumanMessage(802L, "On it personally!", 499L, true);

            assertThat(recordedSuppressCooldown.get()).isTrue();
            assertThat(recordedReplyTo.get()).isEqualTo(499L);
            assertThat(result.msgId()).isEqualTo(500L);
            assertThat(result.origin()).isEqualTo("human");
            assertThat(result.cancelledJobs()).isEqualTo(1);
            assertThat(result.cancelledBurst()).isTrue();
            assertThat(result.cancelledWakes()).isEqualTo(1);
            assertThat(result.autoUnpaused()).isTrue();

            // Chat is auto-unpaused, hold is released, newer msg 501 survived in burst, proactive wake survived.
            assertThat(contactSettingsService.getOrDefault(802L).autonomyPaused()).isFalse();
            assertThat(holdRegistry.isHeld(802L)).isFalse();
            assertThat(settler.peekPendingBurst(802L))
                    .isPresent()
                    .get()
                    .satisfies(b -> assertThat(b.messageCount()).isEqualTo(1));
            assertThat(wakeRepository.findPendingByChatId(802L))
                    .extracting(ScheduledWake::reason)
                    .containsExactly("mission_followup");
            assertThat(hintedMsgIds).contains(500L);
            assertThat(snapshotChats).contains(802L);
        }
    }

    @Test
    void globalLiveSummaryAndContactLiveExposeBlackoutsAndClampReasonsWithZeroRpc() throws Exception {
        // 901: active blackout only (no turn, no wake, no burst) -> included in GlobalLiveSummary with zero RPCs.
        // 902: pending wake clamped by takeover_blackout only (daytime 12:00Z = 15:00 +03:00).
        // 903: pending wake clamped by quiet_hours only (03:30 +03:00 -> 10:00 +03:00).
        // 904: pending wake clamped by both (03:30 +03:00 with blackout until 03:45 +03:00 -> 10:00 +03:00).
        contactSettingsService.updateSettings(901L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(902L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(903L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(904L, List.of("friend"), null, false, null, false, "test");

        TakeoverBlackoutRegistry blackoutRegistry = StateWebhookFixtures.takeoverBlackoutRegistry(clock);
        blackoutRegistry.record(901L, Duration.ofMinutes(3), "draft");
        blackoutRegistry.record(902L, Duration.ofMinutes(15), "outgoing_message");

        Instant nightRaw = Instant.parse("2026-12-01T00:30:00Z"); // 03:30 +03:00 (quiet hours)
        Instant morningOpen = Instant.parse("2026-12-01T07:00:00Z"); // 10:00 +03:00
        blackoutRegistry.record(904L, Duration.ofMinutes(15), "outgoing_message"); // T0 + 15m (or check night)

        wakeRepository.insert(new ScheduledWake(
                null, 902L, "incoming_burst", T0.plus(Duration.ofMinutes(15)), T0.plusSeconds(30),
                "pending", "normal", null, null, "{}", T0, T0));
        wakeRepository.insert(new ScheduledWake(
                null, 903L, "incoming_burst", morningOpen, nightRaw,
                "pending", "normal", null, null, "{}", T0, T0));
        wakeRepository.insert(new ScheduledWake(
                null, 904L, "incoming_burst", morningOpen, nightRaw,
                "pending", "normal", null, null, "{}", T0, T0));

        TgCadenceReadOnlyOperations forbiddenRo = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new AssertionError("getGlobalLiveSummary must never call connector");
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new AssertionError("getGlobalLiveSummary must never call connector");
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {})) {
            MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(
                    policyResolver.catalogProvider(), runnerProperties);
            LiveContactQueryService service = queryServiceBuilder(coordinator)
                    .tgCadenceReadOnly(forbiddenRo)
                    .takeoverBlackoutRegistry(blackoutRegistry)
                    .availabilityPlanner(planner)
                    .build();

            GlobalLiveSummary summary = service.getGlobalLiveSummary();
            assertThat(summary.activeChats())
                    .extracting(ActiveChatSummary::chatId)
                    .containsExactly(901L, 902L, 903L, 904L);

            ActiveChatSummary c901 = summary.activeChats().get(0);
            assertThat(c901.takeoverBlackoutUntil()).isEqualTo(T0.plus(Duration.ofMinutes(3)));
            assertThat(c901.takeoverBlackoutReason()).isEqualTo("draft");

            PendingWakeSummary w902 = summary.pendingWakes().stream()
                    .filter(w -> w.chatId() == 902L)
                    .findFirst()
                    .orElseThrow();
            assertThat(w902.clampReason()).isEqualTo(WakeClampReason.TAKEOVER_BLACKOUT);
            assertThat(w902.quietHoursClamped()).isFalse();

            PendingWakeSummary w903 = summary.pendingWakes().stream()
                    .filter(w -> w.chatId() == 903L)
                    .findFirst()
                    .orElseThrow();
            assertThat(w903.clampReason()).isEqualTo(WakeClampReason.QUIET_HOURS);
            assertThat(w903.quietHoursClamped()).isTrue();

            PendingWakeSummary w904 = summary.pendingWakes().stream()
                    .filter(w -> w.chatId() == 904L)
                    .findFirst()
                    .orElseThrow();
            assertThat(w904.clampReason()).isEqualTo(WakeClampReason.BOTH);
            assertThat(w904.quietHoursClamped()).isTrue();

            ContactLiveSnapshot snap901 = service.getContactLiveSnapshotCached(901L);
            assertThat(snap901.takeoverBlackoutUntil()).isEqualTo(T0.plus(Duration.ofMinutes(3)));
            assertThat(snap901.takeoverBlackoutReason()).isEqualTo("draft");
        }
    }

    @Test
    void forceWakeAutoClearsBlackoutAndClearTakeoverBlackoutReclampsAndNotifiesSse() throws Exception {
        contactSettingsService.updateSettings(910L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(911L, List.of("friend"), null, false, null, false, "test");

        LiveMonitorEventBus eventBus = new LiveMonitorEventBus();
        List<Long> sseSnapshots = new CopyOnWriteArrayList<>();
        eventBus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                sseSnapshots.add(chatId);
            }

            @Override
            public void onMessagesHint(long chatId, long latestMsgId) {}
        });

        TakeoverBlackoutRegistry blackoutRegistry = new TakeoverBlackoutRegistry(clock, eventBus);
        blackoutRegistry.record(910L, Duration.ofMinutes(15), "outgoing_message");
        blackoutRegistry.record(911L, Duration.ofMinutes(15), "outgoing_message");

        // Connector mechanical fuse is OFF on 910 (so Force Wake clears Envoy's 15m blackout and dispatches),
        // and HOT on 911 (so Force Wake returns 409 human_active_recently).
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return McpFixtures.readChatResponse(
                        chatId, "Peer", "peer", "offline", null, false, 1,
                        chatId == 911L, null,
                        null, null, List.of(), false, null, null, false, null);
            }
        };

        CountDownLatch dispatched910 = new CountDownLatch(1);
        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            if (ctx.chatId() == 910L) {
                dispatched910.countDown();
            }
            ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        })) {
            MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(
                    policyResolver.catalogProvider(), runnerProperties);
            try (ScheduledWakeService wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                            new SchedulerProperties(),
                            policyResolver,
                            sessionStore,
                            wakeRepository,
                            coordinator,
                            focusPacingEngine,
                            planner,
                            SchedulerFixtures.llmUrgencyClassifier(
                                    LlmFixtures.router(
                                            new com.impatient0.envoy.llm.LlmProperties(), Duration.ofSeconds(1)),
                                    policyResolver.catalogProvider()),
                            mcpProperties,
                            JSON_MAPPER,
                            clock)
                    .contactSettingsService(contactSettingsService)
                    .liveMonitorEventBus(eventBus)
                    .takeoverBlackoutRegistry(blackoutRegistry)
                    .build()) {

                LiveContactControlService service = controlServiceBuilder(coordinator)
                        .wakeService(wakeService)
                        .tgCadenceReadOnly(ro)
                        .liveMonitorEventBus(eventBus)
                        .takeoverBlackoutRegistry(blackoutRegistry)
                        .build();

                // 911: mechanical fuse hot -> 409 human_active_recently, blackout preserved.
                assertConflictCode(() -> service.forceWake(911L, null), "human_active_recently");
                assertThat(blackoutRegistry.isBlackedOut(911L)).isTrue();

                // 910: mechanical fuse cold -> Force Wake auto-clears behavioral blackout & dispatches.
                ForceWakeResult wakeResult = service.forceWake(910L, null);
                assertThat(wakeResult.dispatched()).isTrue();
                assertThat(blackoutRegistry.isBlackedOut(910L)).isFalse();
                assertThat(dispatched910.await(3, TimeUnit.SECONDS)).isTrue();

                // 911: clearTakeoverBlackout clears registry, reclamps pending wakes, and emits SSE update.
                Instant rawTarget = T0.plusSeconds(45);
                long wake911 = wakeRepository.insert(new ScheduledWake(
                        null, 911L, "incoming_burst", T0.plus(Duration.ofMinutes(15)), rawTarget,
                        "pending", "normal", null, null, "{}", T0, T0));
                sseSnapshots.clear();

                ClearTakeoverBlackoutResult clearRes = service.clearTakeoverBlackout(911L);
                assertThat(clearRes.chatId()).isEqualTo(911L);
                assertThat(clearRes.cleared()).isTrue();
                assertThat(clearRes.reclampedWakes()).isEqualTo(1);
                assertThat(blackoutRegistry.isBlackedOut(911L)).isFalse();
                assertThat(wakeRepository.findById(wake911).orElseThrow().wakeAt()).isEqualTo(rawTarget);
                assertThat(sseSnapshots).contains(911L);
            }
        }
    }

    @Test
    void connectorLiveStateSerializesHumanTakeoverUntilFromReadChatAndCacheAndOmitsNull() throws Exception {
        contactSettingsService.updateSettings(920L, List.of("friend"), null, false, null, false, "test");
        contactSettingsService.updateSettings(921L, List.of("friend"), null, false, null, false, "test");

        long fuseUntil = T0.plusSeconds(5).getEpochSecond();
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return new ReadChatResponse(
                        chatId, "Peer", "peer", "online", null, false, 1,
                        chatId == 920L, T0.getEpochSecond(), null, null, List.of(), false, null, null,
                        false, null, false, "idle", null,
                        chatId == 920L ? fuseUntil : null);
            }
        };

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {})) {
            // 1) Live read_chat reconciliation path (via production ConnectorActivityCache)
            LiveContactQueryService readChatService = newQueryService(coordinator, null, ro);
            ContactLiveSnapshot readChatSnap = readChatService.getContactLive(920L);
            assertThat(readChatSnap.connector().reachable()).isTrue();
            assertThat(readChatSnap.connector().humanActiveInChatRecently()).isTrue();
            assertThat(readChatSnap.connector().humanTakeoverUntil()).isEqualTo(fuseUntil);

            var readChatJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(readChatSnap));
            assertThat(readChatJson.path("connector").path("human_takeover_until").asLong())
                    .isEqualTo(fuseUntil);

            // Null human_takeover_until omitted from JSON (@JsonInclude(NON_NULL))
            ContactLiveSnapshot nullTakeoverSnap = readChatService.getContactLive(921L);
            assertThat(nullTakeoverSnap.connector().humanTakeoverUntil()).isNull();
            var nullTakeoverJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(nullTakeoverSnap));
            assertThat(nullTakeoverJson.path("connector").has("human_takeover_until")).isFalse();

            // Unreachable connector also omits human_takeover_until
            ConnectorLiveState unreachable = ConnectorLiveState.unreachable("offline");
            assertThat(unreachable.humanTakeoverUntil()).isNull();
            var unreachableJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(unreachable));
            assertThat(unreachableJson.has("human_takeover_until")).isFalse();

            // 2) ConnectorActivityCache path (getContactLiveSnapshotCached + direct CachedConnectorState decay)
            ConnectorActivityCache activityCache = StateWebhookFixtures.connectorActivityCache(clock);
            activityCache.recordHumanTakeover(new HumanTakeoverWebhookPayload(
                    "human_takeover", 920L, "draft", T0.getEpochSecond(), fuseUntil));
            LiveContactQueryService cachedService = queryServiceBuilder(coordinator)
                    .tgCadenceReadOnly(ro)
                    .connectorActivityCache(activityCache)
                    .build();

            ContactLiveSnapshot activeCachedSnap = cachedService.getContactLiveSnapshotCached(920L);
            assertThat(activeCachedSnap.connector().humanActiveInChatRecently()).isTrue();
            assertThat(activeCachedSnap.connector().humanTakeoverUntil()).isEqualTo(fuseUntil);
            var activeCachedJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(activeCachedSnap));
            assertThat(activeCachedJson.path("connector").path("human_takeover_until").asLong())
                    .isEqualTo(fuseUntil);

            // Even with an undecayed CachedConnectorState snapshot, passing a later `now` decays
            // human_active_in_chat_recently to false via effectiveHumanActiveInChatRecently(now).
            ConnectorActivityCache.CachedConnectorState rawCachedBeforeExpiry =
                    activityCache.findByChatId(920L).orElseThrow();
            ConnectorLiveState decayedConnector = ConnectorLiveState.reachable(
                    rawCachedBeforeExpiry, Instant.ofEpochSecond(fuseUntil));
            assertThat(decayedConnector.humanActiveInChatRecently()).isFalse();
            assertThat(decayedConnector.humanTakeoverUntil()).isEqualTo(fuseUntil);
        }
    }

    @Test
    void contactMessagesPageSerializesHumanTakeoverUntilAndOmitsNull() throws Exception {
        long fuseUntil = T0.plusSeconds(5).getEpochSecond();
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                return new ReadChatResponse(
                        chatId, "Peer", "peer", "online", null, false, 1,
                        chatId == 922L, T0.getEpochSecond(), null, null, List.of(), false, null, null,
                        false, null, false, "idle", null,
                        chatId == 922L ? fuseUntil : null);
            }
        };

        LiveContactMessagesService service = newMessagesService(ro);

        ContactMessagesPage activePage = service.getContactMessages(922L, null, null, null);
        assertThat(activePage.humanActiveInChatRecently()).isTrue();
        assertThat(activePage.humanTakeoverUntil()).isEqualTo(fuseUntil);
        var activeJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(activePage));
        assertThat(activeJson.path("human_takeover_until").asLong()).isEqualTo(fuseUntil);

        ContactMessagesPage nullPage = service.getContactMessages(923L, null, null, null);
        assertThat(nullPage.humanActiveInChatRecently()).isFalse();
        assertThat(nullPage.humanTakeoverUntil()).isNull();
        var nullJson = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(nullPage));
        assertThat(nullJson.has("human_takeover_until")).isFalse();
    }

    @Test
    void temporaryAutonomyElevatesLiveDtosDeriveStateAndForceWakeWithoutMutatingBasePolicyMode()
            throws Exception {
        long chatId = 9901L;
        contactSettingsService.updateSettings(
                chatId, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, null, false, "test");
        com.impatient0.envoy.mission.EffectiveModeResolver resolver =
                new com.impatient0.envoy.mission.EffectiveModeResolver(
                        directiveRepository, clock, Duration.ofMinutes(30));

        // Insert active unexpired temporary_autonomy directive
        directiveRepository.insert(new Directive(
                "dir-ta-1", null, chatId, "Kathy", "Confirm ETA", "ETA confirmed", false,
                "active", null, null, null, false, true, T0.plusSeconds(600), T0, T0, null));
        // Add a pending wake so the chat appears in GlobalLiveSummary as well
        wakeRepository.insert(new ScheduledWake(
                null, chatId, "mission_outreach", T0.plusSeconds(120), T0.plusSeconds(120),
                "pending", "normal", null, null, "{}", T0, T0));

        CountDownLatch wakeSubmitted = new CountDownLatch(1);
        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> wakeSubmitted.countDown());
             IncomingBurstSettler settler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                             new NoopDispatcher(),
                             () -> StateWebhookFixtures.burstSettleConfig(
                                     Duration.ofSeconds(10), Duration.ofSeconds(10),
                                     Duration.ofSeconds(4), Duration.ofSeconds(20)),
                             clock)
                     .contactSettingsService(contactSettingsService)
                     .effectiveModeResolver(resolver)
                     .build()) {
            TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
                @Override
                public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                    throw new AssertionError("GlobalLiveSummary must not call get_inbox_status");
                }

                @Override
                public ReadChatResponse readChat(
                        long c, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                    return McpFixtures.readChatResponse(c)
                            .displayName("Kathy")
                            .username("kathy")
                            .onlineStatus("online")
                            .unreadCount(0)
                            .build();
                }
            };

            LiveContactQueryService queryService = queryServiceBuilder(coordinator)
                    .effectiveModeResolver(resolver)
                    .burstSettler(settler)
                    .tgCadenceReadOnly(ro)
                    .build();

            ContactLiveSnapshot snapshot = queryService.getContactLive(chatId);
            assertThat(snapshot.policyMode()).isEqualTo("observe_only");
            assertThat(snapshot.effectiveMode()).isEqualTo("autonomous");
            assertThat(snapshot.temporaryAutonomyActive()).isTrue();
            assertThat(snapshot.state()).isEqualTo(LiveContactState.WAITING_WAKE);
            assertThat(snapshot.activeDirectives()).hasSize(1);
            assertThat(snapshot.activeDirectives().getFirst().temporaryAutonomy()).isTrue();

            GlobalLiveSummary summary = queryService.getGlobalLiveSummary();
            ActiveChatSummary row = summary.activeChats().stream()
                    .filter(c -> c.chatId() == chatId)
                    .findFirst()
                    .orElseThrow();
            assertThat(row.policyMode()).isEqualTo("observe_only");
            assertThat(row.effectiveMode()).isEqualTo("autonomous");
            assertThat(row.temporaryAutonomyActive()).isTrue();
            assertThat(row.state()).isEqualTo(LiveContactState.WAITING_WAKE);

            LiveContactControlService controlService = controlServiceBuilder(coordinator)
                    .effectiveModeResolver(resolver)
                    .burstSettler(settler)
                    .tgCadenceReadOnly(ro)
                    .build();

            // Paused supersedes temporary_autonomy -> contact_paused
            contactSettingsService.pauseChat(chatId, "owner_check");
            assertConflictCode(() -> controlService.forceWake(chatId, null), "contact_paused");

            ContactLiveSnapshot pausedSnapshot = queryService.getContactLive(chatId);
            assertThat(pausedSnapshot.policyMode()).isEqualTo("observe_only");
            assertThat(pausedSnapshot.effectiveMode()).isEqualTo("observe_only");
            assertThat(pausedSnapshot.temporaryAutonomyActive()).isFalse();
            assertThat(pausedSnapshot.state()).isEqualTo(LiveContactState.OBSERVE_ONLY);

            // Unpause -> Force Wake allowed under temporary_autonomy
            contactSettingsService.resumeChat(chatId);
            ForceWakeResult wakeRes = controlService.forceWake(chatId, "check ETA");
            assertThat(wakeRes.dispatched()).isTrue();
            assertThat(wakeSubmitted.await(2, TimeUnit.SECONDS)).isTrue();

            // Resolve into TAIL_WATCH -> Force Wake rejected with contact_observe_only
            directiveRepository.resolve("dir-ta-1", "confirmed", "ETA confirmed", T0, T0);
            assertThat(resolver.executionPosture(chatId, PolicyMode.OBSERVE_ONLY, false))
                    .isEqualTo(com.impatient0.envoy.mission.EffectiveModeResolver.ExecutionPosture.TAIL_WATCH);
            assertConflictCode(() -> controlService.forceWake(chatId, null), "contact_observe_only");
            ContactLiveSnapshot tailSnapshot = queryService.getContactLive(chatId);
            assertThat(tailSnapshot.policyMode()).isEqualTo("observe_only");
            assertThat(tailSnapshot.effectiveMode()).isEqualTo("observe_only");
            assertThat(tailSnapshot.temporaryAutonomyActive()).isFalse();
            assertThat(tailSnapshot.state()).isEqualTo(LiveContactState.OBSERVE_ONLY);
        }
    }

    private LiveContactFixtures.LiveContactQueryServiceBuilder queryServiceBuilder(
            DialogActorCoordinator coordinator) {
        IncomingBurstSettler defaultSettler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                        new NoopDispatcher(), WebhookProperties.BurstSettleConfig::defaults, clock)
                .contactSettingsService(contactSettingsService)
                .build();
        autoCloseables.add(defaultSettler);
        MacroAvailabilityPlanner defaultPlanner = SchedulerFixtures.macroAvailabilityPlanner(
                policyResolver.catalogProvider(), runnerProperties);
        return LiveContactFixtures.queryServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .coordinator(coordinator)
                .activityTracker(activityTracker)
                .burstSettler(defaultSettler)
                .sessionStore(sessionStore)
                .promptSnapshotStore(promptSnapshotStore)
                .focusPacingEngine(focusPacingEngine)
                .wakeRepository(wakeRepository)
                .shadowDraftRepository(shadowDraftRepository)
                .directiveRepository(directiveRepository)
                .turnTelemetryRepository(telemetryRepository)
                .availabilityPlanner(defaultPlanner)
                .runnerProperties(runnerProperties)
                .jsonMapper(JSON_MAPPER)
                .clock(clock);
    }

    private LiveContactFixtures.LiveContactControlServiceBuilder controlServiceBuilder(
            DialogActorCoordinator coordinator) {
        IncomingBurstSettler defaultSettler = StateWebhookFixtures.incomingBurstSettlerBuilder(
                        new NoopDispatcher(), WebhookProperties.BurstSettleConfig::defaults, clock)
                .contactSettingsService(contactSettingsService)
                .build();
        autoCloseables.add(defaultSettler);
        MacroAvailabilityPlanner defaultPlanner = SchedulerFixtures.macroAvailabilityPlanner(
                policyResolver.catalogProvider(), runnerProperties);
        ScheduledWakeService defaultWakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        new SchedulerProperties(),
                        policyResolver,
                        sessionStore,
                        wakeRepository,
                        coordinator,
                        focusPacingEngine,
                        defaultPlanner,
                        SchedulerFixtures.llmUrgencyClassifier(
                                LlmFixtures.router(
                                        new com.impatient0.envoy.llm.LlmProperties(), Duration.ofSeconds(1)),
                                policyResolver.catalogProvider()),
                        mcpProperties,
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .build();
        autoCloseables.add(defaultWakeService);
        return LiveContactFixtures.controlServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .policyResolver(policyResolver)
                .coordinator(coordinator)
                .burstSettler(defaultSettler)
                .sessionStore(sessionStore)
                .wakeService(defaultWakeService)
                .jsonMapper(JSON_MAPPER)
                .clock(clock);
    }

    private LiveContactQueryService newQueryService(
            DialogActorCoordinator coordinator,
            IncomingBurstSettler settler,
            TgCadenceReadOnlyOperations ro) {
        LiveContactFixtures.LiveContactQueryServiceBuilder builder = queryServiceBuilder(coordinator);
        if (settler != null) {
            builder.burstSettler(settler);
        }
        if (ro != null) {
            builder.tgCadenceReadOnly(ro);
        }
        return builder.build();
    }

    private LiveContactMessagesService newMessagesService(TgCadenceReadOnlyOperations ro) {
        LiveContactFixtures.LiveContactMessagesServiceBuilder builder = LiveContactFixtures.messagesServiceBuilder()
                .contactSettingsService(contactSettingsService)
                .mediaArtifactRepository(mediaArtifactRepository)
                .clock(clock);
        if (ro != null) {
            builder.tgCadenceReadOnly(ro);
        }
        return builder.build();
    }

    private LiveContactControlService newControlService(
            DialogActorCoordinator coordinator,
            IncomingBurstSettler settler,
            ScheduledWakeService wakeService,
            TgCadenceReadOnlyOperations ro,
            TgCadenceControlClient controlClient) {
        LiveContactFixtures.LiveContactControlServiceBuilder builder = controlServiceBuilder(coordinator);
        if (settler != null) {
            builder.burstSettler(settler);
        }
        if (wakeService != null) {
            builder.wakeService(wakeService);
        }
        if (ro != null) {
            builder.tgCadenceReadOnly(ro);
        }
        if (controlClient != null) {
            builder.controlClient(controlClient);
        }
        return builder.build();
    }

    private CacheSession warmSession(long chatId, Instant createdAt) {
        var resolved = contactSettingsService.resolvePolicy(chatId);
        return RunnerFixtures.cacheSession(
                chatId,
                "s-" + chatId,
                "sticky-" + chatId,
                CacheSession.SessionFingerprint.of(resolved, List.of()),
                null,
                "block1",
                "block2",
                1L,
                10L,
                createdAt.getEpochSecond(),
                Map.of(),
                List.of(LlmMessage.userText("hi")),
                createdAt);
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
                        msgId, text, null, null, null, "2026-12-01T12:00:00Z", false, null),
                null);
    }

    private static void assertConflictCode(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable callable, String expectedCode) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(
                        AdminConflictException.class,
                        ex -> assertThat(ex.code()).isEqualTo(expectedCode));
    }

    private static final class NoopDispatcher
            implements com.impatient0.envoy.webhook.IncomingBurstDispatcher {
        @Override
        public boolean submitIncomingBurst(com.impatient0.envoy.webhook.IncomingBurstWebhookPayload payload) {
            return true;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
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
            return current;
        }
    }
}
