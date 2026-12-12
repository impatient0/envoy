package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.testsupport.AdminTestFixtures;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AdminLoginRateLimiterTest {

    @Test
    void blocksAfterFiveFailuresWithinSixtySecondsAndUnblocksAfterWindowOrSuccess() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-03T12:00:00Z"));
        Clock clock = new Clock() {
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
                return now.get();
            }
        };

        AdminLoginRateLimiter limiter = AdminTestFixtures.loginRateLimiter(clock);
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.isBlocked("10.0.0.5")).isFalse();
            limiter.recordFailure("10.0.0.5");
        }
        assertThat(limiter.isBlocked("10.0.0.5")).isTrue();
        assertThat(limiter.isBlocked("10.0.0.6")).isFalse();

        // Advance past 60s sliding window -> unblocked
        now.set(Instant.parse("2026-12-03T12:01:00Z"));
        assertThat(limiter.isBlocked("10.0.0.5")).isFalse();

        // Success clears prior failure count
        limiter.recordFailure("10.0.0.5");
        limiter.recordFailure("10.0.0.5");
        limiter.recordSuccess("10.0.0.5");
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.isBlocked("10.0.0.5")).isFalse();
            limiter.recordFailure("10.0.0.5");
        }
        assertThat(limiter.isBlocked("10.0.0.5")).isTrue();
    }
}
