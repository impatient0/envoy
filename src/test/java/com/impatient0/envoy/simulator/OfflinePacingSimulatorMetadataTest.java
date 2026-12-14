package com.impatient0.envoy.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.OnlineInterval;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationOutcome;
import com.impatient0.envoy.simulator.SimulationTrace.TurnTrace;
import com.impatient0.envoy.testsupport.SimulatorFixtures;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class OfflinePacingSimulatorMetadataTest {

    private static final Path DEFAULT_POLICIES = Path.of("config/policies.yaml");

    @Test
    void simulatesMetadataOnlyTracesUsingCharLenAndEndsWithQuestionAndPreservesClosingTokensWhenTextPresent()
            throws Exception {
        PolicyCatalog catalog = new PolicyLoader().load(DEFAULT_POLICIES);
        OfflinePacingSimulator simulator = new OfflinePacingSimulator();
        long t0 = Instant.parse("2026-12-01T11:00:00Z").getEpochSecond();

        // Contact 1: metadata-only (text == null), outgoing turn 1 endsWithQuestion=true -> HIGH dwell;
        // outgoing turn 2 endsWithQuestion=false -> NORMAL dwell.
        ContactTrace metadataContact = new ContactTrace(
                501L,
                "MetaFriend",
                List.of("friend"),
                null,
                List.of(
                        TraceMessage.metadataOnly(501L, 1L, false, "peer", t0, 42, false, null, null),
                        TraceMessage.metadataOnly(501L, 2L, true, "human", t0 + 15, 28, true, null, null),
                        TraceMessage.metadataOnly(501L, 3L, false, "peer", t0 + 1_800, 16, false, null, null),
                        TraceMessage.metadataOnly(501L, 4L, true, "human", t0 + 1_815, 10, false, null, null)));

        // Contact 2: plaintext present -> CLOSING_TOKENS ("ok") must still classify as LOW dwell.
        ContactTrace plaintextContact = new ContactTrace(
                502L,
                "PlainFriend",
                List.of("friend"),
                null,
                List.of(
                        SimulatorFixtures.traceMessage(502L, 1L, false, "peer", "sound good?", t0),
                        SimulatorFixtures.traceMessage(502L, 2L, true, "human", "ok", t0 + 12)));

        // Contact 3: observe_only contact -> skipped when includeNonAutonomous=false, simulated when true.
        ContactTrace observeOnlyContact = new ContactTrace(
                503L,
                "ObserveFriend",
                List.of("friend"),
                PolicyMode.OBSERVE_ONLY,
                List.of(TraceMessage.metadataOnly(503L, 1L, false, "peer", t0, 15, false, null, null)));

        TraceDataset dataset = SimulatorFixtures.traceDataset(
                List.of(metadataContact, plaintextContact, observeOnlyContact), 7);

        SimulationConfig defaultCfg = SimulatorFixtures.simulationConfig(
                3.0, 42L, ZoneId.of("+03:00"), null, OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC);
        SimulationOutcome withoutNonAuto = simulator.simulateWithTrace(dataset, catalog, defaultCfg, "ro", "yaml");
        assertThat(withoutNonAuto.report().contactsSimulated()).isEqualTo(2);

        SimulationConfig workbenchCfg = new SimulationConfig(
                3.0,
                42L,
                ZoneId.of("+03:00"),
                null,
                OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                true,
                true,
                0L,
                3600L);
        SimulationOutcome withNonAuto = simulator.simulateWithTrace(dataset, catalog, workbenchCfg, "ro", "yaml");
        assertThat(withNonAuto.report().contactsSimulated()).isEqualTo(3);

        var metaInfo = withNonAuto.trace().contacts().stream()
                .filter(c -> c.chatId() == 501L)
                .findFirst()
                .orElseThrow();
        assertThat(metaInfo.peerMessages()).hasSize(2);
        assertThat(metaInfo.peerMessages().get(0).charLen()).isEqualTo(42);
        assertThat(metaInfo.peerMessages().get(1).charLen()).isEqualTo(16);

        var metaChat = withNonAuto.trace().scenarios().getFirst().chats().stream()
                .filter(c -> c.chatId() == 501L)
                .findFirst()
                .orElseThrow();
        List<TurnTrace> metaTurns = metaChat.turns();
        assertThat(metaTurns).hasSize(2);
        assertThat(metaTurns.get(0).unreadChars()).isEqualTo(42);
        assertThat(metaTurns.get(0).dwellLevel()).isEqualTo("high");
        assertThat(metaTurns.get(1).dwellLevel()).isEqualTo("normal");

        var plainChat = withNonAuto.trace().scenarios().getFirst().chats().stream()
                .filter(c -> c.chatId() == 502L)
                .findFirst()
                .orElseThrow();
        assertThat(plainChat.turns().getFirst().dwellLevel()).isEqualTo("low");
    }

    @Test
    void subtractsExcludedSpanMsFromOnlineDutyCycleDenominatorAndSplitsHumanSessions() {
        List<OnlineInterval> intervals = List.of(new OnlineInterval(0L, 10_000L));
        // Raw span 100s -> 10%; with 50s excluded span -> 10s / 50s = 20%.
        assertThat(OfflinePacingSimulator.computeMergedDutyCycle(intervals, 0L, 100_000L, 0L))
                .isCloseTo(0.10, within(1e-9));
        assertThat(OfflinePacingSimulator.computeMergedDutyCycle(intervals, 0L, 100_000L, 50_000L))
                .isCloseTo(0.20, within(1e-9));

        long t0 = 1_700_000_000L;
        ContactTrace contact = new ContactTrace(
                601L,
                "GapContact",
                List.of("friend"),
                null,
                List.of(
                        TraceMessage.metadataOnly(601L, 1L, false, "peer", t0, 10, false, null, null),
                        // 2h later (>= 3600s session gap)
                        TraceMessage.metadataOnly(601L, 2L, true, "human", t0 + 7_200L, 10, false, null, null)));

        // Without sessionGapSec -> pairs across 2h gap (count=1)
        assertThat(OfflinePacingSimulator.extractHumanBaseline(List.of(contact), 86_400L, 0L).count())
                .isEqualTo(1);
        // With sessionGapSec=3600 -> resets pendingPeerTurn at session boundary (count=0)
        assertThat(OfflinePacingSimulator.extractHumanBaseline(List.of(contact), 86_400L, 3_600L).count())
                .isZero();
    }
}
