package com.impatient0.envoy.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TakeoverBlackoutRegistryTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

    @Test
    void validatesChatIdAndRecordsExtendsWithMaxAndStartedAtSemantics() {
        MutableClock clock = new MutableClock(T0);
        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        List<Long> snapshotChats = new ArrayList<>();
        bus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotChats.add(chatId);
            }
        });
        TakeoverBlackoutRegistry registry = new TakeoverBlackoutRegistry(clock, bus);

        assertThatThrownBy(() -> registry.record(0L, Duration.ofMinutes(15), "outgoing_message"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.clear(-1L))
                .isInstanceOf(IllegalArgumentException.class);

        // Non-positive duration is a no-op when inactive.
        assertThat(registry.record(101L, Duration.ZERO, "outgoing_message")).isEmpty();
        assertThat(registry.record(101L, Duration.ofSeconds(-5), "read_receipt")).isEmpty();
        assertThat(snapshotChats).isEmpty();

        // Starting fresh: 15m blackout from T0.
        TakeoverBlackoutRegistry.BlackoutState initial =
                registry.record(101L, Duration.ofMinutes(15), "outgoing_message").orElseThrow();
        assertThat(initial.blackoutUntil()).isEqualTo(T0.plus(Duration.ofMinutes(15)));
        assertThat(initial.triggerReason()).isEqualTo("outgoing_message");
        assertThat(initial.startedAt()).isEqualTo(T0);
        assertThat(registry.activeUntil(101L)).contains(T0.plus(Duration.ofMinutes(15)));
        assertThat(snapshotChats).containsExactly(101L);

        // Shorter trigger 1 minute later keeps max blackoutUntil and original startedAt, updating triggerReason.
        clock.advance(Duration.ofMinutes(1));
        TakeoverBlackoutRegistry.BlackoutState shorterTrigger =
                registry.record(101L, Duration.ofMinutes(2), "read_receipt").orElseThrow();
        assertThat(shorterTrigger.blackoutUntil()).isEqualTo(T0.plus(Duration.ofMinutes(15)));
        assertThat(shorterTrigger.triggerReason()).isEqualTo("read_receipt");
        assertThat(shorterTrigger.startedAt()).isEqualTo(T0);

        // Non-positive duration does not shorten or clear an active blackout.
        TakeoverBlackoutRegistry.BlackoutState zeroNoop =
                registry.record(101L, Duration.ZERO, "draft").orElseThrow();
        assertThat(zeroNoop).isEqualTo(shorterTrigger);

        // Extending past existing deadline updates blackoutUntil, startedAt=now, and triggerReason.
        clock.advance(Duration.ofMinutes(13)); // T0 + 14m (1m remaining)
        TakeoverBlackoutRegistry.BlackoutState extended =
                registry.record(101L, Duration.ofMinutes(3), "draft").orElseThrow();
        assertThat(extended.blackoutUntil()).isEqualTo(T0.plus(Duration.ofMinutes(17)));
        assertThat(extended.triggerReason()).isEqualTo("draft");
        assertThat(extended.startedAt()).isEqualTo(T0.plus(Duration.ofMinutes(14)));
    }

    @Test
    void lazilyEvictsExpiredEntriesAndSupportsClearAndActiveListing() {
        MutableClock clock = new MutableClock(T0);
        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        List<Long> snapshotChats = new ArrayList<>();
        bus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotChats.add(chatId);
            }
        });
        TakeoverBlackoutRegistry registry = new TakeoverBlackoutRegistry(clock, bus);

        registry.record(101L, Duration.ofMinutes(2), "read_receipt");
        registry.record(202L, Duration.ofMinutes(15), "outgoing_message");
        assertThat(registry.activeChatIds()).containsExactlyInAnyOrder(101L, 202L);
        assertThat(registry.activeEntries()).containsOnlyKeys(101L, 202L);

        // Exact boundary (!blackoutUntil.isAfter(now)) expires chat 101.
        clock.advance(Duration.ofMinutes(2));
        assertThat(registry.activeBlackout(101L)).isEmpty();
        assertThat(registry.activeUntil(101L)).isEmpty();
        assertThat(registry.isBlackedOut(101L)).isFalse();
        assertThat(registry.activeChatIds()).containsExactly(202L);
        assertThat(registry.activeEntries()).containsOnlyKeys(202L);

        // Clearing already-expired entry returns false and does not emit snapshot event.
        int eventsBeforeClear = snapshotChats.size();
        assertThat(registry.clear(101L)).isFalse();
        assertThat(snapshotChats).hasSize(eventsBeforeClear);

        // Clearing active entry returns true and emits snapshot event.
        assertThat(registry.clear(202L)).isTrue();
        assertThat(registry.clear(202L)).isFalse();
        assertThat(registry.activeEntries()).isEmpty();
        assertThat(snapshotChats).hasSize(eventsBeforeClear + 1);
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
