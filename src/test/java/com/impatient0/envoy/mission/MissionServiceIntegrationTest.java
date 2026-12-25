package com.impatient0.envoy.mission;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.LlmUrgencyClassifier;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.MissionRepository;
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
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MissionServiceIntegrationTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private MissionRepository missionRepo;
    private DirectiveRepository directiveRepo;
    private ScheduledWakeRepository wakeRepo;
    private DialogActorCoordinator coordinator;
    private ContactSettingsService contactSettingsService;
    private ScheduledWakeService wakeService;
    private MissionService missionService;
    private MutableClock clock;
    private Map<Long, InboxDialogSummary> contactsById;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/webhooks/envoy")).willReturn(aResponse().withStatus(200)));

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("mission-service.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        missionRepo = stateConfig.missionRepository(jdbi);
        directiveRepo = stateConfig.directiveRepository(jdbi);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);

        PolicyLoader policyLoader = new PolicyLoader();
        PolicyCatalog base = policyLoader.load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = new PolicyCatalog(
                base.defaults().withAvailabilityJitter(Duration.ZERO),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
        clock = new MutableClock(Instant.parse("2026-11-28T11:00:00Z")); // 14:00 +03:00 inside availability windows
        CompositePolicyCatalogProvider catalogProvider = new CompositePolicyCatalogProvider(
                PolicyCatalogProvider.staticCatalog(catalog),
                stateConfig.policyOverrideRepository(jdbi),
                stateConfig.styleLibraryRepository(jdbi),
                policyLoader,
                JSON_MAPPER,
                clock);
        PolicyResolver policyResolver = new PolicyResolver(catalogProvider);
        PolicyOverrideService overrideService = new PolicyOverrideService(
                catalogProvider, stateConfig.policyOverrideRepository(jdbi), policyLoader, jdbi, JSON_MAPPER, clock);
        contactSettingsService = StateWebhookFixtures.contactSettingsService(
                stateConfig.chatSettingsRepository(jdbi),
                policyResolver,
                overrideService,
                jdbi,
                JSON_MAPPER,
                clock);

        SchedulerProperties schedProps = new SchedulerProperties();
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps, () -> 0.5);

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmRouter llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(5));
        HttpClient httpClient = HttpClient.newHttpClient();

        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {});
        wakeService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedProps,
                        policyResolver,
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        SchedulerFixtures.focusPacingEngine(catalog),
                        planner,
                        SchedulerFixtures.llmUrgencyClassifier(llmRouter, catalog),
                        new TgCadenceMcpProperties(
                                "http://127.0.0.1:8765", null, null, Duration.ofSeconds(2), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .contactSettingsService(contactSettingsService)
                .build();

        HermesWebhookClient hermesClient = StateWebhookFixtures.hermesWebhookClient(
                new HermesWebhookProperties(
                        wireMock.baseUrl() + "/webhooks/envoy",
                        "hermes-mission-secret",
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(5),
                        1,
                        Duration.ZERO),
                httpClient,
                JSON_MAPPER,
                clock);

        // ADR 0006 §2, §5: Contact tags, mode overrides, external_peer_id, and pause latches live in Envoy ContactSettingsService.
        contactSettingsService.updateSettings(101L, List.of("friend"), null, true, "peer_101", false, "test");
        contactSettingsService.updateSettings(102L, List.of("friend"), null, true, "peer_102", false, "test");
        contactSettingsService.updateSettings(103L, List.of("colleague"), null, true, "peer_103", false, "test");
        contactSettingsService.updateSettings(104L, List.of("friend", "shadow"), null, true, "peer_104", false, "test");
        contactSettingsService.updateSettings(105L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, "peer_105", false, "test");
        contactSettingsService.updateSettings(106L, List.of("friend"), null, true, "peer_106", false, "test");
        contactSettingsService.pauseChat(106L, "manual_pause");
        contactSettingsService.updateSettings(107L, List.of("friend"), PolicyMode.IGNORE, false, "peer_107", false, "test");
        contactSettingsService.updateSettings(108L, List.of(), null, true, "peer_108", false, "test");

        contactsById = new LinkedHashMap<>();
        contactsById.put(101L, dialog(101L, "Alice", null));
        contactsById.put(102L, dialog(102L, "Bob", null));
        contactsById.put(103L, dialog(103L, "Charlie", null));
        contactsById.put(104L, dialog(104L, "ShadowSam", null));
        contactsById.put(105L, dialog(105L, "ObserveDan", null));
        contactsById.put(106L, dialog(106L, "PausedPat", null));
        contactsById.put(107L, dialog(107L, "IgnoredIan", null));
        contactsById.put(108L, dialog(108L, "UntaggedUla", null));

        TgCadenceReadOnlyOperations roOps = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                List<Long> requested = query.chatIds();
                List<InboxDialogSummary> dialogs = requested == null
                        ? List.copyOf(contactsById.values())
                        : requested.stream().map(contactsById::get).filter(d -> d != null).toList();
                return new InboxStatusResponse("offline", false, null, dialogs, null);
            }

            @Override
            public ReadChatResponse readChat(
                    long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }
        };

        missionService = new MissionService(
                missionRepo,
                directiveRepo,
                roOps,
                policyResolver,
                planner,
                wakeService,
                hermesClient,
                contactSettingsService,
                JSON_MAPPER,
                clock);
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
    void checkContactsEligibilityAndEnforceAllOrNothingStartMission() {
        List<MissionService.ContactEligibility> checks = missionService.checkContactsEligibility(
                List.of(101L, 104L, 105L, 106L, 107L, 108L, 999L));
        assertThat(checks).hasSize(7);
        assertThat(checks.get(0).outreachEligible()).isTrue();
        assertThat(checks.get(0).temporaryAutonomyEligible()).isTrue();
        assertThat(checks.get(0).availabilityWindows()).containsExactly("10:00-23:30");
        assertThat(checks.get(0).externalPeerId()).isEqualTo("peer_101");
        assertThat(checks.get(1).ineligibleReason()).isEqualTo("shadow_draft_only");
        assertThat(checks.get(1).shadowDraftEligible()).isTrue();
        assertThat(checks.get(1).temporaryAutonomyEligible()).isTrue();
        assertThat(checks.get(2).ineligibleReason()).isEqualTo("policy_mode_observe_only");
        assertThat(checks.get(2).temporaryAutonomyEligible()).isTrue();
        assertThat(checks.get(2).modeOverride()).isEqualTo("observe_only");
        assertThat(checks.get(3).ineligibleReason()).isEqualTo("autonomy_paused");
        assertThat(checks.get(3).temporaryAutonomyEligible()).isFalse();
        assertThat(checks.get(3).autonomyPausedReason()).isEqualTo("manual_pause");
        assertThat(checks.get(4).ineligibleReason()).isEqualTo("policy_mode_ignore");
        assertThat(checks.get(4).temporaryAutonomyEligible()).isFalse();
        assertThat(checks.get(4).modeOverride()).isEqualTo("ignore");
        assertThat(checks.get(5).ineligibleReason()).isEqualTo("policy_mode_ignore");
        assertThat(checks.get(5).temporaryAutonomyEligible()).isFalse();
        assertThat(checks.get(6).found()).isFalse();
        assertThat(checks.get(6).temporaryAutonomyEligible()).isFalse();
        assertThat(checks.get(6).ineligibleReason()).isEqualTo("not_found");

        // ADR 0006 §5: checkContactsEligibility reconciles tg-cadence last_human_message_at > paused_at.
        contactSettingsService.pauseChat(102L, "old_escalation");
        contactsById.put(102L, dialog(102L, "Bob", clock.instant().plusSeconds(10).getEpochSecond()));
        MissionService.ContactEligibility reconciled =
                missionService.checkContactsEligibility(List.of(102L)).getFirst();
        assertThat(reconciled.outreachEligible()).isTrue();
        assertThat(reconciled.autonomyPaused()).isFalse();
        assertThat(contactSettingsService.getOrDefault(102L).autonomyPaused()).isFalse();

        // Reject all-or-nothing if 104 (shadow) is included under default execution_mode with proactive=true
        assertThatThrownBy(() -> missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(104L, null, null)),
                "Ask about Sunday brunch",
                "Explicit yes/no",
                "collect_all",
                null,
                "normal",
                "default",
                false,
                null,
                null)))
                .isInstanceOf(MissionService.MissionEligibilityException.class);
        assertThat(missionRepo.findAll()).isEmpty();
        assertThat(wakeRepo.countPending()).isZero();

        // Passive mission (proactive=false) permits shadow_draft under default mode without scheduling wakes,
        // while still rejecting observe_only.
        assertThatThrownBy(() -> missionService.startMission(new MissionService.StartMissionRequest(
                List.of(MissionFixtures.missionTarget(105L, null, null)),
                "Watch Dan",
                "Note reply",
                false,
                false,
                "default",
                "collect_all",
                null,
                "normal",
                false,
                null,
                null)))
                .isInstanceOf(MissionService.MissionEligibilityException.class);

        MissionService.MissionDetails passive = missionService.startMission(new MissionService.StartMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(104L, "Passive draft for Sam", null)),
                "Wait for Sunday reply",
                "Explicit yes/no",
                false,
                false,
                "default",
                "collect_all",
                null,
                "normal",
                false,
                null,
                null));
        assertThat(passive.directives()).hasSize(2);
        assertThat(passive.directives()).allSatisfy(d -> assertThat(d.temporaryAutonomy()).isFalse());
        assertThat(wakeRepo.countPending()).isZero();

        // Succeeds when execution_mode=allow_shadow_drafts for 104
        MissionService.MissionDetails details = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(104L, "Draft message for Sam", null)),
                "Ask about Sunday brunch",
                "Explicit yes/no",
                "collect_all",
                null,
                "urgent",
                "allow_shadow_drafts",
                false,
                null,
                null));
        assertThat(details.directives()).hasSize(2);
        assertThat(details.directives().get(1).instruction()).isEqualTo("Draft message for Sam");
        assertThat(wakeRepo.countPending()).isEqualTo(2);
    }

    @Test
    void quorumConfirmedCancelsUnsentWakesAndFlipsAlreadyDispatchedTargetsToWrapUpOnly() throws Exception {
        MissionService.MissionDetails details = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(102L, null, null),
                        MissionFixtures.missionTarget(103L, null, null)),
                "Find 1 person to cover Friday shift",
                "Peer confirms they can cover Friday shift",
                "first_confirmed",
                null,
                "normal",
                "default",
                false,
                null,
                null));

        assertThat(details.completionMode()).isEqualTo("quorum_confirmed");
        assertThat(details.quorumCount()).isEqualTo(1);

        // Simulate target 101 and target 102 wakes already claimed/dispatched, while target 103 is still pending (unsent).
        List<ScheduledWake> wake101 = wakeRepo.findPendingByChatId(101L);
        List<ScheduledWake> wake102 = wakeRepo.findPendingByChatId(102L);
        wakeRepo.claimPending(wake101.getFirst().id(), clock.instant());
        wakeRepo.claimPending(wake102.getFirst().id(), clock.instant());

        String dir101 = details.directives().get(0).directiveId();
        String dir102 = details.directives().get(1).directiveId();
        String dir103 = details.directives().get(2).directiveId();

        // Target 101 confirms!
        var outcome = missionService.recordOutcome(dir101, "confirmed", "Alice can cover Friday", 501L, "I'll cover it");
        assertThat(outcome.missionCompleted()).isTrue();
        assertThat(outcome.missionStatus()).isEqualTo("completed");

        // Target 103's unsent pending wake was cancelled and directive marked cancelled.
        assertThat(wakeRepo.findPendingByChatId(103L)).isEmpty();
        Directive resolved103 = directiveRepo.findById(dir103).orElseThrow();
        assertThat(resolved103.status()).isEqualTo("cancelled");

        // Target 102 was already messaged (wake already dispatched), so its directive stays active with wrap_up_only=true!
        Directive wrap102 = directiveRepo.findById(dir102).orElseThrow();
        assertThat(wrap102.status()).isEqualTo("active");
        assertThat(wrap102.wrapUpOnly()).isTrue();
        assertThat(wrap102.instruction()).contains("already sorted");

        // Verify MissionCompletedEvent emitted to Hermes.
        assertThat(wireMock.getAllServeEvents()).hasSize(1);
        JsonNode event = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(event.get("event").asString()).isEqualTo("mission_completed");
        assertThat(event.get("outcome").asString()).isEqualTo("completed");
        assertThat(event.get("summary").asString()).contains("1 confirmed").contains("1 cancelled");
    }

    @Test
    void requireAllConfirmedFailsImmediatelyOnFirstDecline() {
        MissionService.MissionDetails details = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(102L, null, null)),
                "Book doubles tennis",
                "Both confirm Tuesday 18:00",
                "require_all_confirmed",
                null,
                "immediate",
                "default",
                false,
                null,
                null));

        String dir101 = details.directives().get(0).directiveId();
        String dir102 = details.directives().get(1).directiveId();

        var res = missionService.recordOutcome(dir101, "declined", "Alice is out of town", 601L, "sorry out of town");
        assertThat(res.missionCompleted()).isTrue();
        assertThat(res.missionStatus()).isEqualTo("failed");
        assertThat(wakeRepo.findPendingByChatId(102L)).isEmpty();
        assertThat(directiveRepo.findById(dir102).orElseThrow().status()).isEqualTo("cancelled");
        assertThat(wireMock.getAllServeEvents()).hasSize(1);
        assertThat(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .contains("\"outcome\":\"failed\"");
    }

    @Test
    void continueMissionCancelMissionPerChatAndDeadlineSweep() throws Exception {
        Instant deadline = clock.instant().plusSeconds(600);
        MissionService.MissionDetails m1 = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(102L, null, null)),
                "Propose Thursday 19:00",
                "Yes or alternative time",
                "collect_all",
                null,
                "normal",
                "default",
                false,
                null,
                deadline));

        String d101 = m1.directives().get(0).directiveId();
        missionService.recordOutcome(d101, "confirmed", "Alice ok with Thu 19:00", 701L, "Thu 7 works");

        // Round 2 follow-up via continue_mission on chat 102
        MissionService.MissionDetails continued = missionService.continueMission(
                m1.missionId(),
                List.of(MissionFixtures.continuationUpdate(102L, "Ask if Bob prefers 20:00", "Bob confirms 20:00")),
                deadline.plusSeconds(600),
                "urgent",
                "default");
        assertThat(continued.status()).isEqualTo("active");
        assertThat(continued.directives()).hasSize(3); // 101 confirmed + 102 old cancelled + 102 round-2 active
        assertThat(wakeRepo.findPendingByChatId(102L)).hasSize(1);

        // Advance clock past deadline and sweep
        clock.advance(Duration.ofSeconds(1300));
        int swept = missionService.sweepExpiredMissions();
        assertThat(swept).isEqualTo(1);
        MissionService.MissionDetails afterSweep = missionService.getMissions(m1.missionId(), null).getFirst();
        assertThat(afterSweep.status()).isEqualTo("deadline_exceeded");
        assertThat(afterSweep.reportSummary()).isEqualTo("1 confirmed, 1 no_response, 1 cancelled");

        // Test whole-mission cancel_mission + idempotency + get_missions validation
        MissionService.MissionDetails m2 = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(103L, null, null)),
                "Ask Charlie for slides",
                "Charlie sends slides",
                "collect_all",
                null,
                "normal",
                "default",
                false,
                null,
                null));
        int webhooksBeforeCancel = wireMock.getAllServeEvents().size();
        MissionService.MissionDetails cancelled = missionService.cancelMission(m2.missionId(), null, "Found slides myself");
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(wakeRepo.findPendingByChatId(103L)).isEmpty();
        assertThat(wireMock.getAllServeEvents()).hasSize(webhooksBeforeCancel + 1);
        // Repeating cancel on already-cancelled mission emits no duplicate webhook
        assertThat(missionService.cancelMission(m2.missionId(), null, "Duplicate cancel").status())
                .isEqualTo("cancelled");
        assertThat(wireMock.getAllServeEvents()).hasSize(webhooksBeforeCancel + 1);

        assertThat(missionService.getMissions(null, "cancelled")).extracting(MissionService.MissionDetails::missionId)
                .containsExactly(m2.missionId());
        assertThatThrownBy(() -> missionService.getMissions(m2.missionId(), "cancelled"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutually exclusive");
        assertThatThrownBy(() -> missionService.getMissions("mission-does-not-exist", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Mission not found: mission-does-not-exist");

        // Test per-chat cancel_mission on multi-target and single-target missions
        MissionService.MissionDetails m3 = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(102L, null, null)),
                "Check availability",
                "Yes or no",
                "collect_all",
                null,
                "normal",
                "default",
                false,
                null,
                null));
        MissionService.MissionDetails afterFirstDrop =
                missionService.cancelMission(m3.missionId(), 101L, "Drop Alice");
        assertThat(afterFirstDrop.status()).isEqualTo("active");
        assertThat(wakeRepo.findPendingByChatId(101L)).isEmpty();
        assertThat(wakeRepo.findPendingByChatId(102L)).hasSize(1);
        MissionService.MissionDetails afterSecondDrop =
                missionService.cancelMission(m3.missionId(), 102L, "Drop Bob");
        assertThat(afterSecondDrop.status()).isEqualTo("cancelled");
        assertThat(wakeRepo.findPendingByChatId(102L)).isEmpty();

        // Legacy standalone row (mission_id IS NULL) still sweeps and emits directive_resolved
        Instant now = clock.instant();
        directiveRepo.insert(new Directive(
                "dir-legacy-exp", null, 101L, "Alice", "Legacy reminder", "Done", false,
                "active", null, null, null, false, false, now.minusSeconds(5), now.minusSeconds(60),
                now.minusSeconds(60), null));
        int webhooksBeforeLegacy = wireMock.getAllServeEvents().size();
        missionService.sweepExpiredMissions();
        assertThat(directiveRepo.findById("dir-legacy-exp").orElseThrow().status()).isEqualTo("no_response");
        assertThat(wireMock.getAllServeEvents()).hasSize(webhooksBeforeLegacy + 1);
        assertThat(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .contains("\"event\":\"directive_resolved\"");
    }

    @Test
    void enforcesTemporaryAutonomyDeadlinesEligibilityWrapUpSweepAndObserveOnlyBurstCancellation()
            throws Exception {
        Instant now = clock.instant();
        Instant futureDeadline = now.plusSeconds(1200);

        // 1. Missing or non-future deadline rejected when any target has effective execution_mode=temporary_autonomy
        assertThatThrownBy(() -> missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(105L, null, null)),
                "Reach out to Dan",
                "Dan confirms",
                "collect_all",
                null,
                "normal",
                "temporary_autonomy",
                false,
                null,
                null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline_at is required");

        assertThatThrownBy(() -> missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(105L, null, null)),
                "Reach out to Dan",
                "Dan confirms",
                "collect_all",
                null,
                "normal",
                "temporary_autonomy",
                false,
                null,
                now)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strictly in the future");

        // 2. Per-target override to "default" avoids requiring deadline_at when no target uses temporary_autonomy
        MissionService.MissionDetails overriddenDefault = missionService.startMission(
                MissionFixtures.startMissionRequest(
                        List.of(new MissionService.MissionTarget(101L, null, null, null, "default")),
                        "Ping Alice",
                        "Alice replies",
                        "collect_all",
                        null,
                        "normal",
                        "temporary_autonomy",
                        false,
                        null,
                        null));
        assertThat(overriddenDefault.directives().getFirst().temporaryAutonomy()).isFalse();

        // 3. Custom catalog checks no_runnable_model and no_send_tool errors explicitly
        PolicyLoader loader = new PolicyLoader();
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        var customProfiles = new LinkedHashMap<>(base.primaryProfiles());
        PolicyCatalog.PrimaryProfile friend = customProfiles.get("friend");
        customProfiles.put("nomodel", new PolicyCatalog.PrimaryProfile(
                "nomodel", friend.priority(), PolicyMode.OBSERVE_ONLY, friend.honchoSync(),
                friend.allowedHonchoScopes(), friend.toolpack(), "none", friend.reasoningEffort(),
                friend.cacheTtl(), friend.sessionIdleTtl(), friend.coldStartVoiceNotes(), friend.instructions(),
                friend.pickupCurve(), friend.mediaRules(), friend.explicitAvailabilityWindows(),
                friend.explicitAllowEmergencyQuietHoursBypass(), friend.styleSampleTurns(),
                friend.sttModel(), friend.sttExtractTone(), friend.visionSummaryModel(),
                friend.initialHistoryBudgetTokens(), friend.dynamicContextBudgetTokens(),
                friend.typingPatience(), friend.description(), friend.focus(), friend.takeoverCooldown(),
                friend.styleProfile(), friend.explicitStyleProfile()));
        customProfiles.put("nosend", new PolicyCatalog.PrimaryProfile(
                "nosend", friend.priority(), PolicyMode.OBSERVE_ONLY, friend.honchoSync(),
                friend.allowedHonchoScopes(), "none", friend.model(), friend.reasoningEffort(),
                friend.cacheTtl(), friend.sessionIdleTtl(), friend.coldStartVoiceNotes(), friend.instructions(),
                friend.pickupCurve(), friend.mediaRules(), friend.explicitAvailabilityWindows(),
                friend.explicitAllowEmergencyQuietHoursBypass(), friend.styleSampleTurns(),
                friend.sttModel(), friend.sttExtractTone(), friend.visionSummaryModel(),
                friend.initialHistoryBudgetTokens(), friend.dynamicContextBudgetTokens(),
                friend.typingPatience(), friend.description(), friend.focus(), friend.takeoverCooldown(),
                friend.styleProfile(), friend.explicitStyleProfile()));
        PolicyCatalog customCatalog = new PolicyCatalog(
                base.defaults().withAvailabilityJitter(Duration.ZERO),
                base.toolpacks(), customProfiles, base.modifiers(), base.chatOverrides());
        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        PolicyResolver customResolver = PolicyResolver.forStaticCatalog(customCatalog);
        ContactSettingsService customSettings = StateWebhookFixtures.contactSettingsService(
                jdbi, customCatalog, JSON_MAPPER, clock);
        customSettings.updateSettings(105L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, "p105", false, "test");
        customSettings.updateSettings(110L, List.of("nomodel"), null, true, "p110", false, "test");
        customSettings.updateSettings(111L, List.of("nosend"), null, true, "p111", false, "test");
        contactsById.put(110L, dialog(110L, "NoModel", null));
        contactsById.put(111L, dialog(111L, "NoSend", null));
        MissionService customMissionService = new MissionService(
                missionRepo,
                directiveRepo,
                new TgCadenceReadOnlyOperations() {
                    @Override
                    public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                        return new InboxStatusResponse("offline", false, null, List.of(
                                dialog(105L, "ObserveDan", null),
                                dialog(110L, "NoModel", null),
                                dialog(111L, "NoSend", null)), null);
                    }

                    @Override
                    public ReadChatResponse readChat(
                            long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                        throw new UnsupportedOperationException();
                    }
                },
                customResolver,
                SchedulerFixtures.macroAvailabilityPlanner(customCatalog, new RunnerProperties(), () -> 0.5),
                wakeService,
                StateWebhookFixtures.hermesWebhookClient(
                        new HermesWebhookProperties(
                                wireMock.baseUrl() + "/webhooks/envoy",
                                "hermes-mission-secret",
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(5),
                                1,
                                Duration.ZERO),
                        HttpClient.newHttpClient(),
                        JSON_MAPPER,
                        clock),
                customSettings,
                JSON_MAPPER,
                clock);
        assertThatThrownBy(() -> customMissionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(110L, null, null),
                        MissionFixtures.missionTarget(111L, null, null)),
                "Try blocked contacts",
                "Replies",
                "collect_all",
                null,
                "normal",
                "temporary_autonomy",
                false,
                null,
                futureDeadline)))
                .isInstanceOfSatisfying(MissionService.MissionEligibilityException.class, ex -> {
                    assertThat(ex.ineligibleTargets())
                            .extracting(MissionService.ContactEligibility::chatId,
                                    MissionService.ContactEligibility::ineligibleReason)
                            .containsExactly(
                                    org.assertj.core.groups.Tuple.tuple(110L, "no_runnable_model"),
                                    org.assertj.core.groups.Tuple.tuple(111L, "no_send_tool"));
                });

        // 4. Quorum completion keeps wrap_up_only temp autonomy active until sweepExpiredMissions expires it,
        // and cancels pending incoming_burst wakes on observe_only once the last active temp autonomy ends.
        contactSettingsService.updateSettings(109L, List.of("friend"), PolicyMode.OBSERVE_ONLY, false, "peer_109", false, "test");
        contactsById.put(109L, dialog(109L, "ObserveOlivia", null));

        MissionService.MissionDetails quorumTemp = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(
                        MissionFixtures.missionTarget(101L, null, null),
                        MissionFixtures.missionTarget(105L, null, null),
                        MissionFixtures.missionTarget(109L, null, null)),
                "Urgent coverage",
                "Confirm shift",
                "first_confirmed",
                null,
                "normal",
                "temporary_autonomy",
                true,
                null,
                futureDeadline));
        assertThat(quorumTemp.directives()).allSatisfy(d -> assertThat(d.temporaryAutonomy()).isTrue());
        // Base policy_mode was never mutated
        assertThat(contactSettingsService.resolvePolicy(105L).mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);
        assertThat(contactSettingsService.resolvePolicy(109L).mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);

        // Seed pending incoming_burst wakes on both observe_only chats (105 and 109)
        long burst105 = wakeRepo.insert(StateWebhookFixtures.scheduledWake(
                null, 105L, ScheduledWakeService.REASON_INCOMING_BURST, now.plusSeconds(30),
                "pending", "normal", null, null, "{}", now, now));
        long burst109 = wakeRepo.insert(StateWebhookFixtures.scheduledWake(
                null, 109L, ScheduledWakeService.REASON_INCOMING_BURST, now.plusSeconds(30),
                "pending", "normal", null, null, "{}", now, now));

        // Claim 101 and 105 (already messaged); leave 109 pending (unsent)
        wakeRepo.claimPending(wakeRepo.findPendingByChatIdAndReason(101L,
                MissionService.missionWakeReason(quorumTemp.missionId())).getFirst().id(), now);
        wakeRepo.claimPending(wakeRepo.findPendingByChatIdAndReason(105L,
                MissionService.missionWakeReason(quorumTemp.missionId())).getFirst().id(), now);

        String dir101 = quorumTemp.directives().get(0).directiveId();
        String dir105 = quorumTemp.directives().get(1).directiveId();
        String dir109 = quorumTemp.directives().get(2).directiveId();

        // 101 confirms -> mission completes; 109 (unsent) cancelled + burst109 cancelled; 105 wraps up keeping temp autonomy + burst105 intact!
        missionService.recordOutcome(dir101, "confirmed", "Alice confirmed", 801L, "I got it");
        assertThat(directiveRepo.findById(dir109).orElseThrow().status()).isEqualTo("cancelled");
        assertThat(wakeRepo.findById(burst109).orElseThrow().status()).isEqualTo("cancelled");
        Directive wrap105 = directiveRepo.findById(dir105).orElseThrow();
        assertThat(wrap105.status()).isEqualTo("active");
        assertThat(wrap105.wrapUpOnly()).isTrue();
        assertThat(wrap105.temporaryAutonomy()).isTrue();
        assertThat(wakeRepo.findById(burst105).orElseThrow().status()).isEqualTo("pending");

        // 5. continue_mission never silently inherits temporary_autonomy and checks future effective deadline
        assertThatThrownBy(() -> missionService.continueMission(
                quorumTemp.missionId(),
                List.of(new MissionService.ContinuationUpdate(105L, "Follow up", "Done", false, null)),
                null,
                null,
                "default"))
                .isInstanceOf(MissionService.MissionEligibilityException.class);

        // Expire clock past futureDeadline -> sweepExpiredMissions expires wrap_up_only dir105 on already-completed mission
        // and cancels burst105!
        clock.advance(Duration.ofSeconds(1300));
        missionService.sweepExpiredMissions();
        assertThat(directiveRepo.findById(dir105).orElseThrow().status()).isEqualTo("no_response");
        assertThat(wakeRepo.findById(burst105).orElseThrow().status()).isEqualTo("cancelled");

        // Re-granting temporary_autonomy on expired mission without supplying a new future deadline fails
        assertThatThrownBy(() -> missionService.continueMission(
                quorumTemp.missionId(),
                List.of(new MissionService.ContinuationUpdate(105L, "Follow up", "Done", false, null)),
                null,
                null,
                "temporary_autonomy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deadline_at");

        // Re-granting with a new future deadline succeeds
        Instant newDeadline = clock.instant().plusSeconds(900);
        MissionService.MissionDetails reopened = missionService.continueMission(
                quorumTemp.missionId(),
                List.of(new MissionService.ContinuationUpdate(105L, "Second round", "Done", false, null)),
                newDeadline,
                null,
                "temporary_autonomy");
        assertThat(reopened.directives().getLast().temporaryAutonomy()).isTrue();
        assertThat(reopened.directives().getLast().deadlineAt()).isEqualTo(newDeadline);

        // Cancelling a second overlapping temp-autonomy mission preserves incoming_burst until the last one ends
        long burst105Overlap = wakeRepo.insert(StateWebhookFixtures.scheduledWake(
                null, 105L, ScheduledWakeService.REASON_INCOMING_BURST, clock.instant().plusSeconds(30),
                "pending", "normal", null, null, "{}", clock.instant(), clock.instant()));
        MissionService.MissionDetails secondTemp = missionService.startMission(MissionFixtures.startMissionRequest(
                List.of(MissionFixtures.missionTarget(105L, null, null)),
                "Overlap mission",
                "Done",
                "collect_all",
                null,
                "normal",
                "temporary_autonomy",
                false,
                null,
                newDeadline));
        missionService.cancelMission(secondTemp.missionId(), null, "Cancel overlap");
        assertThat(wakeRepo.findById(burst105Overlap).orElseThrow().status()).isEqualTo("pending");
        missionService.cancelMission(reopened.missionId(), 105L, "Cancel final");
        assertThat(wakeRepo.findById(burst105Overlap).orElseThrow().status()).isEqualTo("cancelled");
    }

    @Test
    void enforcesNonBlankDefinitionOfDonePropagatesOneShotAndInheritsDodOnContinueMission() {
        // 1. Blank / null definition_of_done rejected on start_mission
        assertThatThrownBy(() -> missionService.startMission(new MissionService.StartMissionRequest(
                List.of(MissionFixtures.missionTarget(101L, null, null)),
                "Ask Alice",
                "   ",
                false,
                true,
                "default",
                "collect_all",
                null,
                "normal",
                false,
                null,
                null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("definition_of_done");

        // 2. Mission-level one_shot=true propagates and allows per-target override (false)
        MissionService.MissionDetails dispatched = missionService.startMission(
                new MissionService.StartMissionRequest(
                        List.of(
                                new MissionService.MissionTarget(101L, null, null, null, null),
                                new MissionService.MissionTarget(102L, null, "Bob replies ok", false, null)),
                        "Broadcast dinner time moved to 20:00",
                        "Send dinner update",
                        true,
                        true,
                        "default",
                        "collect_all",
                        null,
                        "normal",
                        false,
                        null,
                        null));
        assertThat(dispatched.directives().get(0).oneShot()).isTrue();
        assertThat(dispatched.directives().get(1).oneShot()).isFalse();
        assertThat(dispatched.directives().get(1).definitionOfDone()).isEqualTo("Bob replies ok");

        // 3. continue_mission inherits parent definition_of_done when omitted and supports one_shot
        MissionService.MissionDetails continued = missionService.continueMission(
                dispatched.missionId(),
                List.of(new MissionService.ContinuationUpdate(102L, "Send final reminder", null, true, null)),
                null,
                null,
                "default");
        Directive continuedDir = directiveRepo.findActiveByChatId(102L).getFirst();
        assertThat(continuedDir.definitionOfDone()).isEqualTo("Send dinner update");
        assertThat(continuedDir.oneShot()).isTrue();

        // 4. continue_mission fails closed if both parent mission and update have blank definition_of_done
        Instant now = clock.instant();
        missionRepo.insert(new Mission(
                "m-blank-dod", "Legacy objective", "   ", "collect_all", null, "normal",
                false, null, "active", null, null, now, now, null));
        assertThatThrownBy(() -> missionService.continueMission(
                "m-blank-dod",
                List.of(new MissionService.ContinuationUpdate(101L, "Follow up", "  ", false, null)),
                null,
                null,
                "default"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("definition_of_done");
    }

    private static InboxDialogSummary dialog(long chatId, String name, Long lastHumanMessageAt) {
        return McpFixtures.inboxDialogSummary(
                chatId, name, "user" + chatId, "offline", null, false, 0,
                false, false, lastHumanMessageAt, null, null, null, null);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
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
