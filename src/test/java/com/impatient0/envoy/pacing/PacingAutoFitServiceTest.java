package com.impatient0.envoy.pacing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.pacing.PacingAutoFitService.AutoFitResult;
import com.impatient0.envoy.pacing.PacingSessionCleaner.CleanedPacingDataset;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.OfflinePacingSimulator;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import com.impatient0.envoy.testsupport.SimulatorFixtures;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PacingAutoFitServiceTest {

    private static final Path DEFAULT_POLICIES = Path.of("config/policies.yaml");

    @Test
    void convergesOnSyntheticSlowContactHistoryWithoutMutatingCatalog() throws Exception {
        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        PacingAutoFitService fitService = new PacingAutoFitService(new OfflinePacingSimulator());
        PacingSessionCleaner cleaner = new PacingSessionCleaner();

        // Synthetic contact who takes ~120s..480s to reply (much slower than friend's default 1s..40s).
        long baseSec = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond(); // 14:00 +03:00 (inside window)
        List<TraceMessage> messages = new ArrayList<>();
        long msgId = 1L;
        for (int i = 0; i < 20; i++) {
            long peerTs = baseSec + (i * 7_200L); // 2h apart -> separate cold starts
            long replyDelay = 120L + ((i * 37L) % 360L); // 120s..479s
            messages.add(TraceMessage.metadataOnly(1001L, msgId++, false, "peer", peerTs, 24, true, null, null));
            messages.add(TraceMessage.metadataOnly(1001L, msgId++, true, "human", peerTs + replyDelay, 18, false, null, null));
        }

        TraceDataset raw = SimulatorFixtures.traceDataset(
                List.of(new ContactTrace(1001L, "SlowFriend", List.of("friend"), null, messages)),
                messages.size());
        CleanedPacingDataset cleaned = cleaner.clean(raw);

        SimulationConfig simConfig = new SimulationConfig(
                3.0,
                42L,
                ZoneId.of("+03:00"),
                null,
                OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                true,
                true,
                0L,
                PacingSessionCleaner.SESSION_IDLE_GAP_SEC);

        // 2D Contact fit: (pickup_curve.min_delay, pickup_curve.max_delay)
        AutoFitResult fit2d = fitService.autoFit(
                ScopeType.CHAT,
                "1001",
                catalog,
                List.of("friend"),
                cleaned.cleanedDataset(),
                cleaned.humanReplyDelaysSec(),
                simConfig,
                4,
                false);

        assertThat(fit2d.evaluations()).isLessThanOrEqualTo(PacingAutoFitService.MAX_EVALS_2D);
        assertThat(fit2d.durationMs()).isLessThan(PacingAutoFitService.HARD_WALL_CLOCK_MS);
        assertThat(fit2d.fittedLoss()).isLessThan(fit2d.baselineLoss());
        assertThat(fit2d.afterMetrics().ksDistance()).isLessThan(fit2d.beforeMetrics().ksDistance());
        assertThat(fit2d.proposedOverrides()).containsOnlyKeys("pickup_curve.min_delay", "pickup_curve.max_delay");
        assertThat(fit2d.proposedMacros().coldMinDelaySec()).isGreaterThan(30.0);
        assertThat(fit2d.proposedMacros().coldMaxDelaySec()).isGreaterThan(180.0);
        assertThat(fit2d.ecdfAfter()).isNotEmpty();

        // Live catalog remains untouched
        assertThat(catalog.chatOverrides()).isEmpty();

        // 4D Contact fit (fit_focus = true)
        AutoFitResult fit4d = fitService.autoFit(
                ScopeType.CHAT,
                "1001",
                catalog,
                List.of("friend"),
                cleaned.cleanedDataset(),
                cleaned.humanReplyDelaysSec(),
                simConfig,
                4,
                true);

        assertThat(fit4d.evaluations()).isLessThanOrEqualTo(PacingAutoFitService.MAX_EVALS_4D);
        assertThat(fit4d.durationMs()).isLessThan(PacingAutoFitService.HARD_WALL_CLOCK_MS);
        assertThat(fit4d.fittedLoss()).isLessThan(fit4d.baselineLoss());
        assertThat(fit4d.proposedOverrides()).containsKeys(
                "pickup_curve.min_delay",
                "pickup_curve.max_delay",
                "focus.half_life",
                "focus.peer_message_boost",
                "focus.pickup_exponent",
                "focus.warm_min_delay",
                "focus.warm_max_delay",
                "focus.high_focus_mean_hold",
                "focus.low_focus_mean_hold");
    }

    @Test
    void supportsGlobalDefaults2dAndPrimaryProfile4dAutoFit() throws Exception {
        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        PacingAutoFitService fitService = new PacingAutoFitService(new OfflinePacingSimulator());
        PacingSessionCleaner cleaner = new PacingSessionCleaner();

        long baseSec = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();
        List<TraceMessage> messages = new ArrayList<>();
        long msgId = 1L;
        for (int i = 0; i < 12; i++) {
            long peerTs = baseSec + (i * 7_200L);
            messages.add(TraceMessage.metadataOnly(1001L, msgId++, false, "peer", peerTs, 20, true, null, null));
            messages.add(TraceMessage.metadataOnly(1001L, msgId++, true, "human", peerTs + 90L, 15, false, null, null));
        }
        TraceDataset raw = SimulatorFixtures.traceDataset(
                List.of(new ContactTrace(1001L, "Friend", List.of("friend"), null, messages)),
                messages.size());
        CleanedPacingDataset cleaned = cleaner.clean(raw);
        SimulationConfig simConfig = new SimulationConfig(
                3.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                true, true, 0L, PacingSessionCleaner.SESSION_IDLE_GAP_SEC);

        AutoFitResult globalFit = fitService.autoFit(
                ScopeType.DEFAULTS, "global", catalog, List.of(),
                cleaned.cleanedDataset(), cleaned.humanReplyDelaysSec(), simConfig, 3, true);
        assertThat(globalFit.evaluations()).isLessThanOrEqualTo(PacingAutoFitService.MAX_EVALS_2D);
        assertThat(globalFit.fittedLoss()).isLessThanOrEqualTo(globalFit.baselineLoss());
        assertThat(globalFit.proposedOverrides()).containsOnlyKeys(
                "focus.half_life",
                "focus.peer_message_boost",
                "focus.pickup_exponent",
                "focus.warm_min_delay",
                "focus.warm_max_delay",
                "focus.high_focus_mean_hold",
                "focus.low_focus_mean_hold");

        AutoFitResult profileFit = fitService.autoFit(
                ScopeType.PRIMARY_PROFILE, "friend", catalog, List.of(),
                cleaned.cleanedDataset(), cleaned.humanReplyDelaysSec(), simConfig, 3, true);
        assertThat(profileFit.evaluations()).isLessThanOrEqualTo(PacingAutoFitService.MAX_EVALS_4D);
        assertThat(profileFit.fittedLoss()).isLessThanOrEqualTo(profileFit.baselineLoss());
        assertThat(profileFit.proposedOverrides()).containsKeys(
                "pickup_curve.min_delay", "pickup_curve.max_delay", "focus.half_life");
    }

    @Test
    void rejectsEmptyHumanReplyPairs() throws Exception {
        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        PacingAutoFitService fitService = new PacingAutoFitService(new OfflinePacingSimulator());
        TraceDataset emptyDataset = SimulatorFixtures.traceDataset(
                List.of(new ContactTrace(1001L, "PeerOnly", List.of("friend"), null, List.of())),
                0);

        assertThatThrownBy(() -> fitService.autoFit(
                ScopeType.CHAT,
                "1001",
                catalog,
                List.of("friend"),
                emptyDataset,
                new double[0],
                SimulationConfig.defaults(),
                4,
                false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No clean human reply pairs");
    }
}
