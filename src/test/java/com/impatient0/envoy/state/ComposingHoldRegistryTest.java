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

class ComposingHoldRegistryTest {

    @Test
    void validatesTtlBounds() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC);
        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        ComposingHoldRegistry.ExpiryScheduler scheduler = ComposingHoldRegistry.defaultExpiryScheduler();
        assertThatThrownBy(() -> new ComposingHoldRegistry(Duration.ZERO, clock, bus, scheduler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ComposingHoldRegistry(Duration.ofSeconds(-5), clock, bus, scheduler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ComposingHoldRegistry(Duration.ofSeconds(61), clock, bus, scheduler))
                .isInstanceOf(IllegalArgumentException.class);

        try (ComposingHoldRegistry maxRegistry =
                new ComposingHoldRegistry(Duration.ofSeconds(60), clock, bus, scheduler)) {
            assertThat(maxRegistry.defaultTtl()).isEqualTo(Duration.ofSeconds(60));
        }
    }

    @Test
    void acquiresRefreshesReleasesAndExpiresWithNotifications() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T12:00:00Z"));
        LiveMonitorEventBus bus = new LiveMonitorEventBus();
        List<Long> snapshotEvents = new ArrayList<>();
        List<Long> releaseEvents = new ArrayList<>();
        bus.addListener(new LiveMonitorEventBus.Listener() {
            @Override
            public void onSnapshotChanged(long chatId) {
                snapshotEvents.add(chatId);
            }
        });
        ManualExpiryScheduler scheduler = new ManualExpiryScheduler();

        try (ComposingHoldRegistry registry =
                new ComposingHoldRegistry(Duration.ofSeconds(30), clock, bus, scheduler)) {
            registry.addReleaseListener(releaseEvents::add);

            ComposingHoldRegistry.HoldSnapshot acquired = registry.acquireOrRefresh(101L);
            assertThat(acquired.active()).isTrue();
            assertThat(acquired.ttlSec()).isEqualTo(30L);
            assertThat(acquired.expiresAt()).isEqualTo(Instant.parse("2026-12-07T12:00:30Z"));
            assertThat(registry.isHeld(101L)).isTrue();
            assertThat(registry.heldChatIds()).containsExactly(101L);
            assertThat(snapshotEvents).containsExactly(101L);

            // Refresh extends expiry and cancels previous timer.
            clock.advance(Duration.ofSeconds(20));
            ComposingHoldRegistry.HoldSnapshot refreshed = registry.acquireOrRefresh(101L);
            assertThat(refreshed.expiresAt()).isEqualTo(Instant.parse("2026-12-07T12:00:50Z"));
            assertThat(scheduler.cancelledCount).isEqualTo(1);

            // Advance past refreshed expiry and fire scheduled expiry callback.
            clock.advance(Duration.ofSeconds(31));
            scheduler.runLatest();
            assertThat(registry.isHeld(101L)).isFalse();
            assertThat(registry.heldChatIds()).isEmpty();
            assertThat(releaseEvents).containsExactly(101L);
            assertThat(snapshotEvents).hasSize(3);

            // Re-acquire and explicitly release.
            registry.acquireOrRefresh(202L);
            ComposingHoldRegistry.HoldSnapshot released = registry.release(202L);
            assertThat(released.active()).isFalse();
            assertThat(released.expiresAt()).isNull();
            assertThat(registry.isHeld(202L)).isFalse();
            assertThat(releaseEvents).containsExactly(101L, 202L);
        }
    }

    private static final class ManualExpiryScheduler implements ComposingHoldRegistry.ExpiryScheduler {
        private Runnable latestTask;
        private int cancelledCount;

        @Override
        public ComposingHoldRegistry.Cancellable schedule(Duration delay, Runnable task) {
            this.latestTask = task;
            return () -> cancelledCount++;
        }

        void runLatest() {
            if (latestTask != null) {
                latestTask.run();
            }
        }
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
