package com.impatient0.envoy.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ScheduledWakeServiceFastPathTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private ScheduledWakeRepository wakeRepo;
    private MutableClock clock;
    private BlockingQueue<DialogTurnContext> dispatchedTurns;
    private DialogActorCoordinator coordinator;
    private SchedulerProperties schedulerProps;
    private AtomicReference<PolicyCatalog> catalogRef;
    private PolicyCatalogProvider catalogProvider;
    private PolicyResolver policyResolver;
    private RunnerProperties runnerProps;
    private RecordingWakeupScheduler recordingScheduler;
    private AtomicReference<Double> randomValue;
    private AtomicReference<WakeUrgency> stubUrgency;
    private ContactSettingsService contactSettingsService;
    private ScheduledWakeService wakeService;

    @BeforeEach
    void setUp() {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("fastpath-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        wakeRepo = stateConfig.scheduledWakeRepository(jdbi);

        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        catalogRef = new AtomicReference<>(withDelays(
                base,
                Duration.ZERO,
                Duration.ofSeconds(10),
                Duration.ofSeconds(10),
                Duration.ZERO,
                Duration.ofSeconds(4)));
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
        clock = new MutableClock(Instant.parse("2026-11-28T00:30:00Z")); // 03:30 +03:00

        dispatchedTurns = new LinkedBlockingQueue<>();
        coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            dispatchedTurns.add(ctx);
            ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
        });

        schedulerProps = new SchedulerProperties();
        schedulerProps.setPollInterval(Duration.ofSeconds(5));
        schedulerProps.setTokenTtlSec(900);

        runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        randomValue = new AtomicReference<>(0.0);
        stubUrgency = new AtomicReference<>(WakeUrgency.NORMAL);
        recordingScheduler = new RecordingWakeupScheduler();
        contactSettingsService = StateWebhookFixtures.contactSettingsService(jdbi, base, JSON_MAPPER, clock);
        contactSettingsService.updateSettings(101L, List.of("friend", "instant_pickup"), null, true, null, true, "test");
        contactSettingsService.updateSettings(102L, List.of("friend", "instant_pickup"), null, true, null, true, "test");
        contactSettingsService.updateSettings(104L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(201L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(202L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(203L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(204L, List.of("friend"), null, true, null, true, "test");
        contactSettingsService.updateSettings(401L, List.of("friend", "instant_pickup"), null, true, null, true, "test");
        contactSettingsService.updateSettings(402L, List.of("friend", "instant_pickup"), null, true, null, true, "test");

        wakeService = createService(clock, recordingScheduler);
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
    void submitIncomingBurstKicksImmediatelyOnZeroDelayAndSchedulesSubPollDelay() throws Exception {
        // 1. instant_pickup with random=0.0 -> wake_at == now -> immediate kickNow (no scheduleOnce).
        randomValue.set(0.0);
        assertThat(wakeService.submitIncomingBurst(burst(101L, List.of("friend", "instant_pickup"), 1L, "ping")))
                .isTrue();
        assertThat(recordingScheduler.kicks).hasSize(1);
        assertThat(recordingScheduler.scheduled).isEmpty();

        recordingScheduler.kicks.getFirst().run();
        DialogTurnContext firstTurn = dispatchedTurns.poll(2, TimeUnit.SECONDS);
        assertThat(firstTurn).isNotNull();
        assertThat(firstTurn.chatId()).isEqualTo(101L);

        // 2. instant_pickup with random=0.5 -> sub-poll delay (< 5s pollInterval) -> scheduleOnce.
        recordingScheduler.clear();
        randomValue.set(0.5);
        Instant t0 = clock.instant();
        assertThat(wakeService.submitIncomingBurst(burst(102L, List.of("friend", "instant_pickup"), 2L, "soon")))
                .isTrue();
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).hasSize(1);
        ScheduledCall scheduledCall = recordingScheduler.scheduled.getFirst();
        assertThat(scheduledCall.delay()).isPositive().isLessThan(Duration.ofSeconds(5));
        assertThat(scheduledCall.wakeAt()).isEqualTo(t0.plus(scheduledCall.delay()));

        clock.advance(scheduledCall.delay());
        scheduledCall.task().run();
        DialogTurnContext secondTurn = dispatchedTurns.poll(2, TimeUnit.SECONDS);
        assertThat(secondTurn).isNotNull();
        assertThat(secondTurn.chatId()).isEqualTo(102L);

        // 3. wake_at - now >= pollInterval (friend in quiet hours / 30s..5m) -> no fast-path.
        recordingScheduler.clear();
        randomValue.set(1.0);
        assertThat(wakeService.submitIncomingBurst(burst(104L, List.of("friend"), 4L, "quiet-hours")))
                .isTrue();
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).isEmpty();
    }

    @Test
    void classifyAndAccelerateTriggersKickOrSubPollTimerOutsidePerChatLock() throws Exception {
        long chatId = 201L;
        ResolvedPolicy friendPolicy = policyResolver.resolve(chatId, List.of("friend"));

        // Persist cold-start delayed burst in quiet hours (10:00 +03:00 = 07:00Z).
        assertThat(wakeService.submitIncomingBurst(burst(chatId, List.of("friend"), 10L, "help"))).isTrue();
        long wakeId = wakeRepo.findPendingByChatId(chatId).getFirst().id();
        recordingScheduler.clear();

        // Verify fast-path runs outside synchronized(lockFor(chatId)) by cancelling another chat or probing
        // non-blocking lock acquisition on a helper thread during the kick callback.
        AtomicBoolean lockFreeDuringCallback = new AtomicBoolean(false);
        recordingScheduler.onCallback = () -> {
            Thread probe = Thread.ofVirtual().start(() -> {
                wakeService.cancelPendingByReason(chatId, "nonexistent_reason");
                lockFreeDuringCallback.set(true);
            });
            try {
                probe.join(1_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };

        // 1. EMERGENCY with random=0.0 (emergency_min_delay = 0s) -> wake_at == now -> immediate kickNow.
        randomValue.set(0.0);
        stubUrgency.set(WakeUrgency.EMERGENCY);
        wakeService.classifyAndAccelerate(wakeId, chatId, friendPolicy, List.of());
        assertThat(recordingScheduler.kicks).hasSize(1);
        assertThat(recordingScheduler.scheduled).isEmpty();
        assertThat(lockFreeDuringCallback.get()).isTrue();

        // 2. EMERGENCY with random=0.5 (0s..4s -> 2s < 5s pollInterval) -> scheduleOnce(2s).
        recordingScheduler.clear();
        recordingScheduler.onCallback = null;
        long chatId2 = 202L;
        assertThat(wakeService.submitIncomingBurst(burst(chatId2, List.of("friend"), 11L, "help2"))).isTrue();
        long wakeId2 = wakeRepo.findPendingByChatId(chatId2).getFirst().id();
        recordingScheduler.clear();

        randomValue.set(0.5);
        stubUrgency.set(WakeUrgency.EMERGENCY);
        Instant beforeAccel = clock.instant();
        wakeService.classifyAndAccelerate(wakeId2, chatId2, friendPolicy, List.of());
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).hasSize(1);
        assertThat(recordingScheduler.scheduled.getFirst().wakeAt()).isEqualTo(beforeAccel.plusSeconds(2));
        assertThat(recordingScheduler.scheduled.getFirst().delay()).isEqualTo(Duration.ofSeconds(2));

        // 3. URGENT (>= 5s pollInterval: urgentMin=10s, urgentMax=10s) -> no kick and no timer.
        clock.set(Instant.parse("2026-11-28T09:00:00Z")); // 12:00 +03:00 inside availability (cold-start 30s..5m)
        long chatId3 = 203L;
        assertThat(wakeService.submitIncomingBurst(burst(chatId3, List.of("friend"), 12L, "soon"))).isTrue();
        long wakeId3 = wakeRepo.findPendingByChatId(chatId3).getFirst().id();
        recordingScheduler.clear();

        stubUrgency.set(WakeUrgency.URGENT);
        wakeService.classifyAndAccelerate(wakeId3, chatId3, friendPolicy, List.of());
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).isEmpty();
    }

    @Test
    void scheduleProactiveWakeCoversImmediateSubPollAndLongDelayPaths() {
        Instant now = clock.instant();

        // 1. wake_at <= now (equal and past) -> immediate kickNow.
        wakeService.scheduleProactiveWake(301L, "mission_outreach", now, now, "normal", null, null, null);
        wakeService.scheduleProactiveWake(302L, "mission_outreach", now.minusSeconds(1), now.minusSeconds(1), "normal", null, null, null);
        assertThat(recordingScheduler.kicks).hasSize(2);
        assertThat(recordingScheduler.scheduled).isEmpty();

        // 2. 0 < wake_at - now < pollInterval -> scheduleOnce.
        recordingScheduler.clear();
        Instant soon = now.plusSeconds(3);
        wakeService.scheduleProactiveWake(303L, "mission_outreach", soon, soon, "normal", null, null, null);
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).hasSize(1);
        assertThat(recordingScheduler.scheduled.getFirst().wakeAt()).isEqualTo(soon);
        assertThat(recordingScheduler.scheduled.getFirst().delay()).isEqualTo(Duration.ofSeconds(3));

        // 3. wake_at - now >= pollInterval (exact boundary 5s and longer 30s) -> no fast-path.
        recordingScheduler.clear();
        wakeService.scheduleProactiveWake(304L, "mission_outreach", now.plusSeconds(5), now.plusSeconds(5), "normal", null, null, null);
        wakeService.scheduleProactiveWake(305L, "mission_outreach", now.plusSeconds(30), now.plusSeconds(30), "normal", null, null, null);
        assertThat(recordingScheduler.kicks).isEmpty();
        assertThat(recordingScheduler.scheduled).isEmpty();
    }

    @Test
    void defaultWakeupSchedulerDispatchesImmediateAndSubPollWakesWithoutPollerAndClosesCleanly()
            throws Exception {
        Clock systemClock = Clock.systemUTC();
        try (ScheduledWakeService liveFastService = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        new FocusPacingEngine(catalogProvider, () -> 0.5),
                        new MacroAvailabilityPlanner(catalogProvider, runnerProps, () -> 0.0),
                        SchedulerFixtures.llmUrgencyClassifier(dummyRouter(), catalogProvider),
                        new TgCadenceMcpProperties(
                                "http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        systemClock)
                .contactSettingsService(contactSettingsService)
                .build()) {

            Instant now = systemClock.instant();
            long immediateId = liveFastService.scheduleProactiveWake(
                    401L, "mission_outreach", now, now, "normal", null, null, null);
            long timerId = liveFastService.scheduleProactiveWake(
                    402L, "mission_outreach", now.plusMillis(30), now.plusMillis(30), "normal", null, null, null);

            List<Long> seenChats = new ArrayList<>();
            DialogTurnContext first = dispatchedTurns.poll(2, TimeUnit.SECONDS);
            DialogTurnContext second = dispatchedTurns.poll(2, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            seenChats.add(first.chatId());
            seenChats.add(second.chatId());
            assertThat(seenChats).containsExactlyInAnyOrder(401L, 402L);

            Instant deadline = Instant.now().plusSeconds(2);
            while (Instant.now().isBefore(deadline)
                    && (!"completed".equals(wakeRepo.findById(immediateId).orElseThrow().status())
                            || !"completed".equals(wakeRepo.findById(timerId).orElseThrow().status()))) {
                Thread.sleep(10);
            }
            assertThat(wakeRepo.findById(immediateId).orElseThrow().status()).isEqualTo("completed");
            assertThat(wakeRepo.findById(timerId).orElseThrow().status()).isEqualTo("completed");
        }
    }

    @Test
    void skipsDuplicateUrgencyClassificationWhenCoalescingOntoEmergencyWake() throws Exception {
        long chatId = 204L;
        AtomicInteger classifyCalls = new AtomicInteger();
        CountDownLatch firstClassifyDone = new CountDownLatch(1);
        LlmUrgencyClassifier countingClassifier = new LlmUrgencyClassifier(
                dummyRouter(), catalogProvider, com.impatient0.envoy.observability.EnvoyMetrics.noop()) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public WakeUrgency classify(long cid, List<WebhookBurstMessage> burstMessages) {
                classifyCalls.incrementAndGet();
                firstClassifyDone.countDown();
                return WakeUrgency.EMERGENCY;
            }
        };

        try (ScheduledWakeService service = SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        new FocusPacingEngine(catalogProvider, () -> 1.0),
                        new MacroAvailabilityPlanner(catalogProvider, runnerProps, () -> 1.0),
                        countingClassifier,
                        new TgCadenceMcpProperties(
                                "http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        clock)
                .wakeupScheduler(recordingScheduler)
                .contactSettingsService(contactSettingsService)
                .build()) {
            // First burst schedules a NORMAL wake and runs urgency classification once -> upgrades to EMERGENCY.
            assertThat(service.submitIncomingBurst(burst(chatId, List.of("friend"), 1L, "locked out!"))).isTrue();
            assertThat(firstClassifyDone.await(2, TimeUnit.SECONDS)).isTrue();
            Instant deadline = Instant.now().plusSeconds(2);
            while (Instant.now().isBefore(deadline)
                    && !"emergency".equals(wakeRepo.findPendingByChatId(chatId).getFirst().urgency())) {
                Thread.sleep(10);
            }
            assertThat(wakeRepo.findPendingByChatId(chatId).getFirst().urgency()).isEqualTo("emergency");
            assertThat(classifyCalls.get()).isEqualTo(1);

            // Follow-up burst coalescing onto an already-EMERGENCY pending wake MUST NOT spawn urgencyClassifier again.
            clock.advance(Duration.ofSeconds(1));
            assertThat(service.submitIncomingBurst(burst(chatId, List.of("friend"), 2L, "still outside"))).isTrue();
            Thread.sleep(150);
            assertThat(classifyCalls.get()).isEqualTo(1);
        }
    }

    private ScheduledWakeService createService(Clock serviceClock, ScheduledWakeService.WakeupScheduler wakeup) {
        LlmUrgencyClassifier classifier = new LlmUrgencyClassifier(
                dummyRouter(), catalogProvider, com.impatient0.envoy.observability.EnvoyMetrics.noop()) {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public WakeUrgency classify(long chatId, List<WebhookBurstMessage> burstMessages) {
                return stubUrgency.get();
            }
        };
        return SchedulerFixtures.scheduledWakeServiceBuilder(
                        schedulerProps,
                        policyResolver,
                        new CacheSessionStore(),
                        wakeRepo,
                        coordinator,
                        new FocusPacingEngine(catalogProvider, () -> randomValue.get()),
                        new MacroAvailabilityPlanner(catalogProvider, runnerProps, () -> randomValue.get()),
                        classifier,
                        new TgCadenceMcpProperties(
                                "http://tg-cadence:8765", null, null, Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        JSON_MAPPER,
                        serviceClock)
                .wakeupScheduler(wakeup)
                .contactSettingsService(contactSettingsService)
                .build();
    }

    private static LlmRouter dummyRouter() {
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        return LlmFixtures.router(llmProps, Duration.ofSeconds(5));
    }

    private static PolicyCatalog withDelays(
            PolicyCatalog base,
            Duration jitter,
            Duration urgentMin,
            Duration urgentMax,
            Duration emergencyMin,
            Duration emergencyMax) {
        return PolicyFixtures.withDefaults(
                base,
                PolicyFixtures.defaultsBuilder(base.defaults())
                        .availabilityJitter(jitter)
                        .urgentMinDelay(urgentMin)
                        .urgentMaxDelay(urgentMax)
                        .emergencyMinDelay(emergencyMin)
                        .emergencyMaxDelay(emergencyMax)
                        .build());
    }

    private static IncomingBurstWebhookPayload burst(long chatId, List<String> ignoredTags, long msgId, String text) {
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

    private record ScheduledCall(Instant wakeAt, Duration delay, Runnable task) {}

    private static final class RecordingWakeupScheduler implements ScheduledWakeService.WakeupScheduler {
        final List<Runnable> kicks = new ArrayList<>();
        final List<ScheduledCall> scheduled = new ArrayList<>();
        Runnable onCallback;

        @Override
        public void kickNow(Runnable task) {
            kicks.add(task);
            if (onCallback != null) {
                onCallback.run();
            }
        }

        @Override
        public void scheduleOnce(Instant wakeAt, Duration delay, Runnable task) {
            scheduled.add(new ScheduledCall(wakeAt, delay, task));
            if (onCallback != null) {
                onCallback.run();
            }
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
