package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import java.time.ZoneId;
import java.util.List;

/**
 * Test-only factories and defaults for {@code com.impatient0.envoy.simulator} records,
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class SimulatorFixtures {

    private SimulatorFixtures() {}

    public static TraceDataset traceDataset(List<ContactTrace> contacts, int totalMessages) {
        return new TraceDataset(contacts, totalMessages, List.of());
    }

    public static TraceMessage traceMessage(
            long chatId,
            long msgId,
            boolean isOutgoing,
            String origin,
            String text,
            long timestampSec) {
        return TraceMessage.fromText(chatId, msgId, isOutgoing, origin, text, null, null, timestampSec);
    }

    public static SimulationConfig simulationConfig(
            double llmLatencySec,
            long seed,
            ZoneId timezone,
            TurnPacingClassifier.Level dwellOverride,
            long humanBaselineSessionCapSec) {
        return new SimulationConfig(
                llmLatencySec, seed, timezone, dwellOverride, humanBaselineSessionCapSec, true, false, 0L, 0L);
    }

    public static SimulationConfig simulationConfig(
            double llmLatencySec,
            long seed,
            ZoneId timezone,
            TurnPacingClassifier.Level dwellOverride,
            long humanBaselineSessionCapSec,
            boolean overlapInChatTyping) {
        return new SimulationConfig(
                llmLatencySec,
                seed,
                timezone,
                dwellOverride,
                humanBaselineSessionCapSec,
                overlapInChatTyping,
                false,
                0L,
                0L);
    }
}
