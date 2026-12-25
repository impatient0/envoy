package com.impatient0.envoy.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.MissionService;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReloadingPolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.ScheduledWake;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.MissionFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookProperties;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.StringNode;

/**
 * Verifies {@code raw_wake_at} persistence, exact pending-wake re-clamping across policy/tag edits,
 * {@code EMERGENCY} bypass toggles, proactive mission wakes, and the dispatch-time availability guard
 * in {@link ScheduledWakeService} (ADR 0007 §3).
 */
class ScheduledWakeServiceReclampTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private Path policyFile;
    private DataSource dataSource;
    private ScheduledWakeRepository wakeRepo;
    private MutableClock clock;
    private ReloadingPolicyCatalogProvider reloadingProvider;
    private CompositePolicyCatalogProvider compositeProvider;
    private PolicyOverrideService overrideService;
    private PolicyResolver policyResolver;
    private ContactSettingsService contactSettingsService;
    private MacroAvailabilityPlanner availabilityPlanner;
    private RecordingWakeupScheduler recordingScheduler;
    private AtomicReference<DialogTurnTrigger.WakeTerminalStatus> nextTurnOutcome;
    private BlockingQueue<DialogTurnContext> dispatchedTurns;
    private DialogActorCoordinator coordinator;
    private AtomicReference<Double> randomValue;
    private AtomicReference<WakeUrgency> stubUrgency;
    private ScheduledWakeService wakeService;

    @BeforeEach
    void setUp() throws Exception {
        policyFile = tempDir.resolve("policies.yaml");
        String baselineYaml = Files.readString(Path.of("config/policies.yaml"), StandardCharsets.UTF_8)
                .replace("availability_jitter: 20m", "availability_jitter: 0s");
        Files.writeString(policyFile, baselineYaml, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(1_000_000L));

        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("reclamp.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "reclamp-test");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);

        clock = new MutableClock(Instant.parse("2026-11-28T00:30:00Z")); // 03:30 +03:00 (quiet hours)
        PolicyLoader loader = new PolicyLoader();
        reloadingProvider = ReloadingPolicyCatalogProvider.fromPath(policyFile, loader, clock);
        compositeProvider = new CompositePolicyCatalogProvider(
                reloadingProvider,
                stateConfig.policyOverrideRepository(jdbi),
                stateConfig.styleLibraryRepository(jdbi),
                loader,
                JSON_MAPPER,
                clock);
        overrideService = new PolicyOverrideService(
                compositeProvider,
                stateConfig.policyOverrideRepository(jdbi),
                loader,
                jdbi,
                JSON_MAPPER,
                clock);
        policyResolver = new PolicyResolver(compositeProvider);

        contactSettingsService = new ContactSettingsService(
                stateConfig.chatSettingsRepository(jdbi),
                policyResolver,
                overrideService,
                jdbi,
                JSON_MAPPER,
                clock,
                chatId -> {
                    if (wakeService != null) {
                        wakeService.reclampPendingWakes(chatId);
                    }
                });

        SchedulerProperties schedulerProps = new SchedulerProperties();
        schedulerProps.setPollInterval(Duration.ofSeconds(5));
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        randomValue = new AtomicReference<>(0.0);
        stubUrgency = new AtomicReference<>(WakeUrgency.NORMAL);
        nextTurnOutcome = new AtomicReference<>(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        recordingScheduler = new RecordingWakeupScheduler();
        dispatchedTurns = new LinkedBlockingQueue<>();
        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            ctx.markWakeOutcome(nextTurnOutcome.get());
            dispatchedTurns.add(ctx);
        });

        availabilityPlanner = new MacroAvailabilityPlanner(
                compositeProvider, runnerProps, () -> randomValue.get());

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(2));
        LlmUrgencyClassifier urgencyClassifier =
                new LlmUrgencyClassifier(llmRouter, compositeProvider, EnvoyMetrics.noop()) {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public WakeUrgency classify(long chatId, List<WebhookBurstMessage> burstMessages) {
                return stubUrgency.get();
            }
        };

        wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        new FocusPacingEngine(compositeProvider, () -> randomValue.get()),
                        availabilityPlanner,
                        urgencyClassifier,
                        new TgCadenceMcpProperties(
                                "http://127.0.0.1:8765", null, null, Duration.ofSeconds(2), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .wakeupScheduler(recordingScheduler)
                .contactSettingsService(contactSettingsService)
                .metrics(EnvoyMetrics.noop())
                .build();
        compositeProvider.addListener(wakeService::onPolicyChanged);
    }

    @AfterEach
    void tearDown() {
        if (wakeService != null) {
            wakeService.close();
        }
        if (coordinator != null) {
            coordinator.close();
        }
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void preservesRawWakeAtAcrossCoalescingWideningTighteningAndRevert() {
        // friend has pickup_curve [30s..20m] and availability 10:00-23:30 (+03:00).
        // With random=1.0, cold-start delay is 20m -> raw_wake_at = 03:50 +03:00 (00:50Z), clamped to 10:00 +03:00 (07:00Z).
        randomValue.set(1.0);
        long chatId = 8101L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");

        Instant t0 = clock.instant(); // 00:30Z = 03:30 +03:00
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 1L, "hey"))).isTrue();
        ScheduledWake initial = wakeRepo.findPendingByChatId(chatId).getFirst();
        assertThat(initial.rawWakeAt())
                .isAfter(t0.plus(Duration.ofMinutes(15)))
                .isBeforeOrEqualTo(t0.plus(Duration.ofMinutes(20)));
        assertThat(initial.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));

        // Follow-up burst at +10s accelerates raw_wake_at proportionally against raw_wake_at (never 07:00Z).
        clock.advance(Duration.ofSeconds(10));
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 2L, "still up?"))).isTrue();
        ScheduledWake coalesced = wakeRepo.findPendingByChatId(chatId).getFirst();
        Instant expectedCoalescedRaw = coalesced.rawWakeAt();
        assertThat(expectedCoalescedRaw).isBefore(initial.rawWakeAt());
        assertThat(coalesced.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));

        // Widen availability to 00:00-23:59 -> wake_at snaps back to exact raw_wake_at (sub-poll not yet due).
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("00:00-23:59")),
                "mcp");
        ScheduledWake widened = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(widened.rawWakeAt()).isEqualTo(expectedCoalescedRaw);
        assertThat(widened.wakeAt()).isEqualTo(expectedCoalescedRaw);

        // Tighten availability to 12:00-20:00 (+03:00 -> 09:00Z) -> pushes wake_at forward while keeping raw_wake_at.
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("12:00-20:00")),
                "mcp");
        ScheduledWake tightened = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(tightened.rawWakeAt()).isEqualTo(expectedCoalescedRaw);
        assertThat(tightened.wakeAt()).isEqualTo(Instant.parse("2026-11-28T09:00:00Z"));

        // Advance past original raw_wake_at (now 01:00Z = 04:00 +03:00), then open window -> clamps to baseInstant = now -> kicks immediately!
        clock.advance(Duration.ofMinutes(30));
        recordingScheduler.clear();
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("00:00-23:59")),
                "mcp");
        ScheduledWake reopened = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(reopened.rawWakeAt()).isEqualTo(expectedCoalescedRaw);
        assertThat(reopened.wakeAt()).isEqualTo(clock.instant());
        assertThat(recordingScheduler.kicks).hasSize(1);
    }

    @Test
    void emergencyAccelerationPreservesRawWakeAtAndUnblocksWhenBypassToggledOn() {
        // friend profile starts with allow_emergency_quiet_hours_bypass: true -> override to false first.
        long chatId = 8102L;
        contactSettingsService.updateSettings(chatId, List.of("friend"), null, true, null, true, "test");
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.allow_emergency_quiet_hours_bypass", BooleanNode.FALSE),
                "mcp");

        randomValue.set(0.5);
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 10L, "locked out"))).isTrue();
        ScheduledWake initial = wakeRepo.findPendingByChatId(chatId).getFirst();
        assertThat(initial.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));

        // Classify EMERGENCY while bypass=false -> raw_wake_at pulls to ~now+2.5s, wake_at stays clamped to 07:00Z.
        stubUrgency.set(WakeUrgency.EMERGENCY);
        ResolvedPolicy currentPolicy = policyResolver.resolve(chatId, List.of("friend"));
        wakeService.classifyAndAccelerate(initial.id(), chatId, currentPolicy, List.of());

        ScheduledWake accelerated = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(accelerated.urgency()).isEqualTo("emergency");
        assertThat(accelerated.rawWakeAt()).isEqualTo(clock.instant().plusMillis(2500));
        assertThat(accelerated.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));

        // Enable bypass -> re-clamp unblocks immediately to raw_wake_at and schedules sub-poll wakeup.
        recordingScheduler.clear();
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.allow_emergency_quiet_hours_bypass", BooleanNode.TRUE),
                "mcp");
        ScheduledWake unblocked = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(unblocked.wakeAt()).isEqualTo(accelerated.rawWakeAt());
        assertThat(recordingScheduler.scheduled).hasSize(1);
    }

    @Test
    void reclampsOnTagChangesProfileChangesReloadAndDispatchTimeMtimeTightening() throws Exception {
        long friendChat = 8103L;
        long clientChat = 8104L;
        contactSettingsService.updateSettings(friendChat, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(clientChat, List.of("client"), null, true, null, true, "test");

        // 1. Both chats in quiet hours at 03:30 +03:00 -> friend clamped to 10:00 +03:00 (07:00Z), client to 09:00 +03:00 (06:00Z).
        assertThat(wakeService.submitIncomingBurst(burst(friendChat, 20L, "hi"))).isTrue();
        assertThat(wakeService.submitIncomingBurst(burst(clientChat, 21L, "hello"))).isTrue();
        ScheduledWake friendWake = wakeRepo.findPendingByChatId(friendChat).getFirst();
        ScheduledWake clientWake = wakeRepo.findPendingByChatId(clientChat).getFirst();
        assertThat(friendWake.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));
        assertThat(clientWake.wakeAt()).isEqualTo(Instant.parse("2026-11-28T06:00:00Z"));

        // 2. Tag change on friendChat adding "vip" (00:00-23:59) re-clamps friendChat to raw_wake_at without touching clientChat.
        contactSettingsService.updateSettings(friendChat, List.of("friend", "vip"), null, true, null, true, "test");
        assertThat(wakeRepo.findById(friendWake.id()).orElseThrow().wakeAt()).isEqualTo(friendWake.rawWakeAt());
        assertThat(wakeRepo.findById(clientWake.id()).orElseThrow().wakeAt())
                .isEqualTo(Instant.parse("2026-11-28T06:00:00Z"));

        // 3. Removing "vip" snaps friendChat back to 07:00Z, and primary_profile edit on client re-clamps clientChat.
        contactSettingsService.updateSettings(friendChat, List.of("friend"), null, true, null, true, "test");
        assertThat(wakeRepo.findById(friendWake.id()).orElseThrow().wakeAt())
                .isEqualTo(Instant.parse("2026-11-28T07:00:00Z"));

        overrideService.patchScope(
                ScopeType.PRIMARY_PROFILE,
                "client",
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("11:00-18:00")),
                "admin");
        assertThat(wakeRepo.findById(clientWake.id()).orElseThrow().wakeAt())
                .isEqualTo(Instant.parse("2026-11-28T08:00:00Z")); // 11:00 +03:00

        // 4. Advance clock to 10:05 +03:00 (07:05Z) where friendChat is due, but edit config/policies.yaml mtime
        // directly on disk tightening friend window to 13:00-23:30 BEFORE pollDueWakes() -> dispatch-time guard re-clamps!
        clock.set(Instant.parse("2026-11-28T07:05:00Z"));
        String updatedYaml = Files.readString(policyFile, StandardCharsets.UTF_8)
                .replace("- \"10:00-23:30\"", "- \"13:00-23:30\"");
        Files.writeString(policyFile, updatedYaml, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(policyFile, FileTime.fromMillis(2_000_000L));

        assertThat(wakeService.pollDueWakes()).isZero();
        assertThat(dispatchedTurns).isEmpty();
        ScheduledWake afterGuard = wakeRepo.findById(friendWake.id()).orElseThrow();
        assertThat(afterGuard.status()).isEqualTo("pending");
        assertThat(afterGuard.rawWakeAt()).isEqualTo(friendWake.rawWakeAt());
        assertThat(afterGuard.wakeAt()).isEqualTo(Instant.parse("2026-11-28T10:00:00Z")); // 13:00 +03:00
    }

    @Test
    void missionServiceProactiveWakeStoresUnclampedRawWakeAtAndReclampsOnAvailabilityEdit() {
        long chatId = 8105L;
        contactSettingsService.updateSettings(chatId, List.of("client"), null, true, "client_ext", false, "test");

        MissionService missionService = createMissionService(chatId, "Client", "client");

        Instant start = clock.instant(); // 03:30 +03:00
        missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(chatId, null, null)),
                "Confirm meeting",
                "Client confirms time",
                "collect_all",
                null,
                "normal",
                "default",
                false,
                null,
                null));

        ScheduledWake proactive = wakeRepo.findPendingByChatId(chatId).getFirst();
        assertThat(proactive.rawWakeAt()).isEqualTo(start.plusSeconds(30));
        assertThat(proactive.wakeAt()).isEqualTo(Instant.parse("2026-11-28T06:00:00Z")); // 09:00 +03:00

        // Open client window via MCP-style override -> proactive wake snaps to raw_wake_at (start + 30s).
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("00:00-23:59")),
                "mcp");
        ScheduledWake reclamped = wakeRepo.findById(proactive.id()).orElseThrow();
        assertThat(reclamped.rawWakeAt()).isEqualTo(start.plusSeconds(30));
        assertThat(reclamped.wakeAt()).isEqualTo(start.plusSeconds(30));
    }

    @Test
    void immediateProactiveWakeBypassesQuietHoursInReclampAndPollWhileNonEmergencyRespectsQuietHours()
            throws Exception {
        // client and colleague both have allow_emergency_quiet_hours_bypass: false.
        long immediateChatId = 8106L;
        long urgentChatId = 8107L;
        contactSettingsService.updateSettings(immediateChatId, List.of("client"), null, true, "client_ext", false, "test");
        contactSettingsService.updateSettings(urgentChatId, List.of("colleague"), null, true, "col_ext", false, "test");

        Instant start = clock.instant(); // 03:30 +03:00 (quiet hours for both client 09:00-18:00 and colleague 08:30-19:30)
        MissionService clientMissionService = createMissionService(immediateChatId, "Client", "client");
        clientMissionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(immediateChatId, null, null)),
                "Urgent owner outreach",
                "Client acknowledges",
                "collect_all",
                null,
                "immediate",
                "default",
                false,
                null,
                null));

        MissionService colleagueMissionService = createMissionService(urgentChatId, "Colleague", "colleague");
        colleagueMissionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(urgentChatId, null, null)),
                "Urgent work check-in",
                "Colleague replies",
                "collect_all",
                null,
                "urgent",
                "default",
                false,
                null,
                null));

        ScheduledWake immediateWake = wakeRepo.findPendingByChatId(immediateChatId).getFirst();
        ScheduledWake urgentWake = wakeRepo.findPendingByChatId(urgentChatId).getFirst();
        assertThat(immediateWake.urgency()).isEqualTo(WakeUrgency.EMERGENCY.dbValue());
        assertThat(immediateWake.rawWakeAt()).isEqualTo(start);
        assertThat(immediateWake.wakeAt()).isEqualTo(start);
        assertThat(urgentWake.urgency()).isEqualTo(WakeUrgency.URGENT.dbValue());
        assertThat(urgentWake.wakeAt()).isEqualTo(Instant.parse("2026-11-28T05:30:00Z")); // 08:30 +03:00

        // Direct reclampPendingWakes and policy-override reclamp keep immediate wake unclamped while re-clamping urgent wake.
        assertThat(wakeService.reclampPendingWakes(immediateChatId)).isZero();
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(immediateChatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("11:00-18:00")),
                "mcp");
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(urgentChatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("11:00-18:00")),
                "mcp");

        ScheduledWake afterReclampImmediate = wakeRepo.findById(immediateWake.id()).orElseThrow();
        assertThat(afterReclampImmediate.wakeAt()).isEqualTo(start);
        ScheduledWake afterReclampUrgent = wakeRepo.findById(urgentWake.id()).orElseThrow();
        assertThat(afterReclampUrgent.wakeAt()).isEqualTo(Instant.parse("2026-11-28T08:00:00Z")); // 11:00 +03:00

        // pollDueWakes() during quiet hours dispatches the immediate proactive wake immediately without clamping.
        assertThat(wakeService.pollDueWakes()).isEqualTo(1);
        DialogTurnContext turn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(turn).isNotNull();
        assertThat(turn.chatId()).isEqualTo(immediateChatId);
        assertThat(turn.trigger()).isInstanceOf(DialogTurnTrigger.ProactiveWakeTrigger.class);
        assertThat(wakeRepo.findById(urgentWake.id()).orElseThrow().status()).isEqualTo("pending");
    }

    @Test
    void incomingBurstEmergencyStillClampsDuringReclampAndPollWhenBypassIsFalse() {
        // colleague has availability 08:30-19:30 and allow_emergency_quiet_hours_bypass: false.
        long chatId = 8108L;
        contactSettingsService.updateSettings(chatId, List.of("colleague"), null, true, null, true, "test");

        randomValue.set(0.5);
        assertThat(wakeService.submitIncomingBurst(burst(chatId, 30L, "server is down"))).isTrue();
        ScheduledWake initial = wakeRepo.findPendingByChatId(chatId).getFirst();
        assertThat(initial.wakeAt()).isEqualTo(Instant.parse("2026-11-28T05:30:00Z")); // 08:30 +03:00

        // Promote incoming_burst to EMERGENCY while bypass=false -> raw_wake_at accelerates, wake_at stays clamped.
        stubUrgency.set(WakeUrgency.EMERGENCY);
        ResolvedPolicy colleaguePolicy = policyResolver.resolve(chatId, List.of("colleague"));
        wakeService.classifyAndAccelerate(initial.id(), chatId, colleaguePolicy, List.of());

        ScheduledWake accelerated = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(accelerated.urgency()).isEqualTo(WakeUrgency.EMERGENCY.dbValue());
        assertThat(accelerated.rawWakeAt()).isEqualTo(clock.instant().plusMillis(2500));
        assertThat(accelerated.wakeAt()).isEqualTo(Instant.parse("2026-11-28T05:30:00Z"));

        // Tightening availability via override triggers reclampPendingWakes -> incoming_burst EMERGENCY clamps to 10:00 +03:00.
        overrideService.patchScope(
                ScopeType.CHAT,
                Long.toString(chatId),
                Map.of("pickup_curve.availability_windows", JSON_MAPPER.createArrayNode().add("10:00-19:30")),
                "mcp");
        ScheduledWake reclamped = wakeRepo.findById(initial.id()).orElseThrow();
        assertThat(reclamped.wakeAt()).isEqualTo(Instant.parse("2026-11-28T07:00:00Z")); // 10:00 +03:00

        // Dispatch-time guard in pollDueWakes() also clamps a due incoming_burst EMERGENCY row during quiet hours.
        long dueChatId = 8109L;
        contactSettingsService.updateSettings(dueChatId, List.of("colleague"), null, true, null, true, "test");
        Instant now = clock.instant();
        long dueWakeId = wakeRepo.insert(new ScheduledWake(
                null,
                dueChatId,
                ScheduledWakeService.REASON_INCOMING_BURST,
                now,
                now,
                "pending",
                WakeUrgency.EMERGENCY.dbValue(),
                null,
                null,
                "{}",
                now,
                now));

        assertThat(wakeService.pollDueWakes()).isZero();
        assertThat(dispatchedTurns).isEmpty();
        ScheduledWake guarded = wakeRepo.findById(dueWakeId).orElseThrow();
        assertThat(guarded.status()).isEqualTo("pending");
        assertThat(guarded.wakeAt()).isEqualTo(Instant.parse("2026-11-28T05:30:00Z")); // 08:30 +03:00
    }

    @Test
    void deferredProactiveWakeReschedulesToPendingRespectingQuietHoursBoundary() throws Exception {
        // 1. Immediate proactive wake during quiet hours (03:30 +03:00, colleague window 08:30-19:30, bypass=false):
        //    on DEFERRED outcome, reschedules to now + 2m unclamped (bypassing quiet hours).
        long immediateChatId = 8110L;
        contactSettingsService.updateSettings(immediateChatId, List.of("colleague"), null, true, null, true, "test");
        Instant t0 = clock.instant();
        long immediateWakeId = wakeService.scheduleProactiveWake(
                immediateChatId,
                "mission:m-defer-imm",
                t0,
                t0,
                WakeUrgency.EMERGENCY.dbValue(),
                null,
                null,
                "{\"mission_id\":\"m-defer-imm\"}");

        nextTurnOutcome.set(DialogTurnTrigger.WakeTerminalStatus.DEFERRED);
        assertThat(wakeService.pollDueWakes()).isEqualTo(1);
        DialogTurnContext immTurn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(immTurn).isNotNull();
        assertThat(immTurn.trigger()).isInstanceOf(DialogTurnTrigger.ProactiveWakeTrigger.class);

        // Wait briefly for DialogActorCoordinator finally block to invoke completionCallback.
        ScheduledWake deferredImm = awaitWakeStatus(immediateWakeId, "pending");
        assertThat(deferredImm.status()).isEqualTo("pending");
        assertThat(deferredImm.rawWakeAt()).isEqualTo(t0.plus(Duration.ofMinutes(2)));
        assertThat(deferredImm.wakeAt()).isEqualTo(t0.plus(Duration.ofMinutes(2)));

        // Cancelling the mission while deferred cleanly cancels the pending wake.
        assertThat(wakeService.cancelPendingByReason(immediateChatId, "mission:m-defer-imm")).isEqualTo(1);
        assertThat(wakeRepo.findById(immediateWakeId).orElseThrow().status()).isEqualTo("cancelled");

        // 2. Normal proactive wake force-dispatched during quiet hours:
        //    on DEFERRED outcome, reschedules to raw_wake_at = now + 2m and clamps wake_at to 08:30 +03:00 (05:30Z).
        long normalChatId = 8111L;
        contactSettingsService.updateSettings(normalChatId, List.of("colleague"), null, true, null, true, "test");
        long normalWakeId = wakeService.scheduleProactiveWake(
                normalChatId,
                "mission:m-defer-norm",
                Instant.parse("2026-11-28T05:30:00Z"),
                t0.plusSeconds(30),
                WakeUrgency.NORMAL.dbValue(),
                null,
                null,
                "{\"mission_id\":\"m-defer-norm\"}");

        assertThat(wakeService.forceDispatchPendingWake(normalChatId, null)).contains(normalWakeId);
        DialogTurnContext normTurn = dispatchedTurns.poll(3, TimeUnit.SECONDS);
        assertThat(normTurn).isNotNull();

        ScheduledWake deferredNorm = awaitWakeStatus(normalWakeId, "pending");
        assertThat(deferredNorm.status()).isEqualTo("pending");
        assertThat(deferredNorm.rawWakeAt()).isEqualTo(t0.plus(Duration.ofMinutes(2)));
        assertThat(deferredNorm.wakeAt()).isEqualTo(Instant.parse("2026-11-28T05:30:00Z")); // 08:30 +03:00
    }

    private ScheduledWake awaitWakeStatus(long wakeId, String expectedStatus) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        ScheduledWake latest = wakeRepo.findById(wakeId).orElseThrow();
        while (!expectedStatus.equals(latest.status()) && System.nanoTime() < deadlineNanos) {
            Thread.sleep(10);
            latest = wakeRepo.findById(wakeId).orElseThrow();
        }
        return latest;
    }

    private MissionService createMissionService(long chatId, String displayName, String username) {
        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        return new MissionService(
                stateConfig.missionRepository(jdbi),
                stateConfig.directiveRepository(jdbi),
                new TgCadenceReadOnlyOperations() {
                    @Override
                    public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                        return new InboxStatusResponse("offline", false, null, List.of(
                                McpFixtures.inboxDialogSummary(
                                        chatId, displayName, username, "offline", null, false, 0,
                                        false, false, null, null, null, null, null)), null);
                    }

                    @Override
                    public ReadChatResponse readChat(
                            long cid, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                        throw new UnsupportedOperationException();
                    }
                },
                policyResolver,
                availabilityPlanner,
                wakeService,
                StateWebhookFixtures.hermesWebhookClient(
                        new HermesWebhookProperties(null, null, null, null, 0, null),
                        HttpClient.newHttpClient(),
                        JSON_MAPPER,
                        clock),
                contactSettingsService,
                JSON_MAPPER,
                clock);
    }

    private static IncomingBurstWebhookPayload burst(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Peer " + chatId,
                "peer" + chatId,
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-11-28T00:30:00Z", false, null)),
                null);
    }

    private static final class RecordingWakeupScheduler implements ScheduledWakeService.WakeupScheduler {
        final List<Runnable> kicks = new ArrayList<>();
        final List<Instant> scheduled = new ArrayList<>();

        @Override
        public void kickNow(Runnable task) {
            kicks.add(task);
        }

        @Override
        public void scheduleOnce(Instant wakeAt, Duration delay, Runnable task) {
            scheduled.add(wakeAt);
        }

        void clear() {
            kicks.clear();
            scheduled.clear();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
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
