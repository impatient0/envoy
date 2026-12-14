package com.impatient0.envoy.pacing;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.pacing.PacingSessionCleaner.CleanedPacingDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.testsupport.SimulatorFixtures;
import java.util.List;
import org.junit.jupiter.api.Test;

class PacingSessionCleanerTest {

    private final PacingSessionCleaner cleaner = new PacingSessionCleaner();

    @Test
    void excludesWholeDaemonTouchedSessionsAndIsolatesCrossSessionUnansweredPeerTurns() {
        long t0 = 1_700_000_000L;
        List<TraceMessage> messages = List.of(
                // Session 1 (clean): peer @ 0 -> human @ 25 (25s), then unanswered peer @ 120
                TraceMessage.metadataOnly(101L, 1L, false, "peer", t0, 10, false, null, null),
                TraceMessage.metadataOnly(101L, 2L, true, "human", t0 + 25, 12, false, null, null),
                TraceMessage.metadataOnly(101L, 3L, false, "peer", t0 + 120, 18, true, null, null),
                // Session 2 (>= 1h gap, contains daemon): peer @ 4000, daemon @ 4015, human @ 4500 -> whole session excluded
                TraceMessage.metadataOnly(101L, 4L, false, "peer", t0 + 4_000, 14, false, null, null),
                TraceMessage.metadataOnly(101L, 5L, true, "daemon", t0 + 4_015, 22, false, null, null),
                TraceMessage.metadataOnly(101L, 6L, true, "human", t0 + 4_500, 15, false, null, null),
                // Session 3 (>= 1h gap, clean): starts with owner-initiated human @ 8500, then peer @ 8600 -> unknown @ 8640 (40s)
                TraceMessage.metadataOnly(101L, 7L, true, "human", t0 + 8_500, 11, false, null, null),
                TraceMessage.metadataOnly(101L, 8L, false, "peer", t0 + 8_600, 20, true, null, null),
                TraceMessage.metadataOnly(101L, 9L, true, "unknown", t0 + 8_640, 16, false, null, null));

        TraceDataset raw = SimulatorFixtures.traceDataset(
                List.of(new ContactTrace(101L, "Alice", List.of("friend"), null, messages)),
                messages.size());

        CleanedPacingDataset cleaned = cleaner.clean(raw);

        assertThat(cleaned.cleanHumanSessions()).isEqualTo(2);
        assertThat(cleaned.excludedDaemonSessions()).isEqualTo(1);
        assertThat(cleaned.excludedSpanMs()).isEqualTo(500_000L);
        assertThat(cleaned.interiorExcludedSpanMs()).isEqualTo(500_000L);
        assertThat(cleaned.totalRawMessages()).isEqualTo(9);
        assertThat(cleaned.totalRetainedMessages()).isEqualTo(6);
        assertThat(cleaned.chatsWithCleanHistory()).isEqualTo(1);
        assertThat(cleaned.chatsWithCleanReplyPairs()).isEqualTo(1);

        // Msg 3 (unanswered peer @ t0+120 in Session 1) MUST NOT pair with Msg 7 (owner-initiated @ t0+8500 in Session 3).
        assertThat(cleaned.humanReplyDelaysSec()).containsExactly(25.0, 40.0);

        List<Long> retainedMsgIds = cleaned.cleanedDataset().contacts().getFirst().messages().stream()
                .map(TraceMessage::msgId)
                .toList();
        assertThat(retainedMsgIds).containsExactly(1L, 2L, 3L, 7L, 8L, 9L);
    }

    @Test
    void boundaryExcludedDaemonSessionsDoNotShrinkInteriorSpan() {
        long t0 = 1_700_000_000L;
        List<TraceMessage> messages = List.of(
                // Leading daemon session at t0..t0+1000
                TraceMessage.metadataOnly(102L, 1L, false, "peer", t0, 10, false, null, null),
                TraceMessage.metadataOnly(102L, 2L, true, "daemon", t0 + 1_000, 10, false, null, null),
                // Clean session at t0+5000..t0+5100
                TraceMessage.metadataOnly(102L, 3L, false, "peer", t0 + 5_000, 10, false, null, null),
                TraceMessage.metadataOnly(102L, 4L, true, "human", t0 + 5_100, 10, false, null, null));

        TraceDataset raw = SimulatorFixtures.traceDataset(
                List.of(new ContactTrace(102L, "Bob", List.of("friend"), null, messages)),
                messages.size());

        CleanedPacingDataset cleaned = cleaner.clean(raw);
        assertThat(cleaned.excludedDaemonSessions()).isEqualTo(1);
        assertThat(cleaned.excludedSpanMs()).isEqualTo(1_000_000L);
        assertThat(cleaned.interiorExcludedSpanMs()).isZero();
        assertThat(cleaned.humanReplyDelaysSec()).containsExactly(100.0);
    }
}
