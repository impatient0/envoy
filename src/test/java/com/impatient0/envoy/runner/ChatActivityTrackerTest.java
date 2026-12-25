package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.testsupport.RunnerFixtures;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class ChatActivityTrackerTest {

    @Test
    void tracksActivePhasesClearsCleanlyAndRecordsNoopAndErrorsWithBoundedLru() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        ChatActivityTracker tracker = RunnerFixtures.chatActivityTracker(3, clock);

        assertThat(tracker.maxEntries()).isEqualTo(3);
        assertThat(tracker.findByChatId(101L)).isEmpty();

        tracker.startReadingChat(101L);
        assertThat(tracker.activePhase(101L)).contains(
                new ChatActivityTracker.ActiveTurnPhase(
                        ChatActivityTracker.TurnPhaseKind.READING_CHAT, null, null, clock.instant()));

        clock.advance(Duration.ofSeconds(1));
        tracker.startProcessingMedia(101L);
        assertThat(tracker.activePhase(101L).orElseThrow().phase())
                .isEqualTo(ChatActivityTracker.TurnPhaseKind.PROCESSING_MEDIA);

        clock.advance(Duration.ofSeconds(1));
        tracker.startCallingLlm(101L, 2);
        ChatActivityTracker.ActiveTurnPhase llmPhase = tracker.activePhase(101L).orElseThrow();
        assertThat(llmPhase.phase()).isEqualTo(ChatActivityTracker.TurnPhaseKind.CALLING_LLM);
        assertThat(llmPhase.round()).isEqualTo(2);
        assertThat(llmPhase.toolName()).isNull();
        assertThat(llmPhase.startedAt()).isEqualTo(clock.instant());

        clock.advance(Duration.ofSeconds(1));
        tracker.startExecutingTool(101L, "send_message");
        ChatActivityTracker.ActiveTurnPhase toolPhase = tracker.activePhase(101L).orElseThrow();
        assertThat(toolPhase.phase()).isEqualTo(ChatActivityTracker.TurnPhaseKind.EXECUTING_TOOL);
        assertThat(toolPhase.toolName()).isEqualTo("send_message");
        assertThat(tracker.activePhases()).containsOnlyKeys(101L);

        clock.advance(Duration.ofSeconds(1));
        tracker.startEscalating(101L);
        assertThat(tracker.activePhase(101L).orElseThrow().phase())
                .isEqualTo(ChatActivityTracker.TurnPhaseKind.ESCALATING);

        tracker.clearPhase(101L);
        assertThat(tracker.activePhase(101L)).isEmpty();
        assertThat(tracker.activePhases()).isEmpty();

        // Record noop and error for chat 101, then fill LRU beyond cap=3 to verify bounded eviction.
        Instant noopTime = clock.instant();
        tracker.recordNoop(101L, "already_resolved", noopTime);
        clock.advance(Duration.ofSeconds(2));
        Instant errTime = clock.instant();
        tracker.recordError(101L, "turn_error", "LLM timeout", errTime);

        ChatActivityTracker.ChatActivity activity101 = tracker.findByChatId(101L).orElseThrow();
        assertThat(activity101.lastNoopReason()).isEqualTo("already_resolved");
        assertThat(activity101.lastNoopAt()).isEqualTo(noopTime);
        assertThat(activity101.lastError()).isEqualTo("LLM timeout");
        assertThat(activity101.lastErrorAt()).isEqualTo(errTime);

        tracker.recordNoop(102L, "r2", clock.instant());
        tracker.recordNoop(103L, "r3", clock.instant());
        // Touch 101 so 102 becomes eldest before adding 104.
        assertThat(tracker.findByChatId(101L)).isPresent();
        tracker.recordNoop(104L, "r4", clock.instant());

        assertThat(tracker.size()).isEqualTo(3);
        assertThat(tracker.findByChatId(102L)).isEmpty();
        assertThat(tracker.findByChatId(101L)).isPresent();
        assertThat(tracker.findByChatId(103L)).isPresent();
        assertThat(tracker.findByChatId(104L)).isPresent();
    }

    @Test
    void activePhaseSurvivesHistoryLruEviction() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        ChatActivityTracker tracker = RunnerFixtures.chatActivityTracker(2, clock);

        tracker.startCallingLlm(901L, 1);
        tracker.recordNoop(1L, "n1", clock.instant());
        tracker.recordNoop(2L, "n2", clock.instant());
        tracker.recordNoop(3L, "n3", clock.instant());

        assertThat(tracker.size()).isEqualTo(2);
        assertThat(tracker.activePhase(901L)).isPresent();
        assertThat(tracker.findByChatId(901L).orElseThrow().activePhase().phase())
                .isEqualTo(ChatActivityTracker.TurnPhaseKind.CALLING_LLM);
    }

    @Test
    void recordsInterruptionsAndErrorsInBoundedRingBufferAndClearsUnresolvedBannersOnCleanCompletion() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        ChatActivityTracker tracker = RunnerFixtures.chatActivityTracker(clock);

        Instant tNoop = clock.instant();
        tracker.recordNoop(202L, "nothing_to_say", tNoop);

        clock.advance(Duration.ofSeconds(5));
        Instant tInt1 = clock.instant();
        tracker.recordInterruption(202L, "peer_preempted", "Preempted by newer peer message", tInt1);

        clock.advance(Duration.ofSeconds(5));
        Instant tErr1 = clock.instant();
        tracker.recordError(202L, "turn_error", "LLM 502", tErr1);

        ChatActivityTracker.ChatActivity mid = tracker.findByChatId(202L).orElseThrow();
        assertThat(mid.lastInterruption()).isEqualTo("Preempted by newer peer message");
        assertThat(mid.lastInterruptionAt()).isEqualTo(tInt1);
        assertThat(mid.lastError()).isEqualTo("LLM 502");
        assertThat(mid.lastErrorAt()).isEqualTo(tErr1);
        assertThat(mid.lastNoopReason()).isEqualTo("nothing_to_say");
        assertThat(mid.recentEvents()).containsExactly(
                new ChatActivityTracker.TurnEvent(
                        ChatActivityTracker.TurnEventKind.ERROR, "turn_error", "LLM 502", tErr1),
                new ChatActivityTracker.TurnEvent(
                        ChatActivityTracker.TurnEventKind.INTERRUPTION,
                        "peer_preempted",
                        "Preempted by newer peer message",
                        tInt1));

        // Clean turn completion clears unresolved banners while keeping recent_events and last_noop intact.
        tracker.clearUnresolvedAlerts(202L);
        ChatActivityTracker.ChatActivity cleared = tracker.findByChatId(202L).orElseThrow();
        assertThat(cleared.lastError()).isNull();
        assertThat(cleared.lastErrorAt()).isNull();
        assertThat(cleared.lastInterruption()).isNull();
        assertThat(cleared.lastInterruptionAt()).isNull();
        assertThat(cleared.lastNoopReason()).isEqualTo("nothing_to_say");
        assertThat(cleared.recentEvents()).hasSize(2);

        // Ring buffer is capped at DEFAULT_MAX_RECENT_EVENTS (10), keeping newest-first.
        for (int i = 0; i < 12; i++) {
            clock.advance(Duration.ofSeconds(1));
            tracker.recordInterruption(202L, "peer_preempted", "burst-" + i, clock.instant());
        }
        ChatActivityTracker.ChatActivity capped = tracker.findByChatId(202L).orElseThrow();
        assertThat(capped.recentEvents()).hasSize(ChatActivityTracker.DEFAULT_MAX_RECENT_EVENTS);
        assertThat(capped.recentEvents().getFirst().message()).isEqualTo("burst-11");
        assertThat(capped.recentEvents().getLast().message()).isEqualTo("burst-2");
    }

    @Test
    void rejectsNonPositiveMaxEntries() {
        assertThatThrownBy(() -> RunnerFixtures.chatActivityTracker(0, Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            current = current.plus(delta);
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
