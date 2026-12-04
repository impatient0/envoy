package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class AvailabilityWindowTest {

    @Test
    void parsesStandardOvernightAndFull24hWindowsAndRejectsInvalidSpecs() {
        AvailabilityWindow day = AvailabilityWindow.parse("08:30-19:30");
        assertThat(day.isOvernight()).isFalse();
        assertThat(day.isAlwaysAvailable()).isFalse();
        assertThat(day.contains(LocalTime.of(8, 30))).isTrue();
        assertThat(day.contains(LocalTime.of(19, 30))).isTrue();
        assertThat(day.contains(LocalTime.of(8, 29))).isFalse();
        assertThat(day.contains(LocalTime.of(19, 31))).isFalse();

        AvailabilityWindow overnight = AvailabilityWindow.parse("11:00-01:00");
        assertThat(overnight.isOvernight()).isTrue();
        assertThat(overnight.isAlwaysAvailable()).isFalse();
        assertThat(overnight.contains(LocalTime.of(23, 59))).isTrue();
        assertThat(overnight.contains(LocalTime.of(0, 30))).isTrue();
        assertThat(overnight.contains(LocalTime.of(1, 0))).isTrue();
        assertThat(overnight.contains(LocalTime.of(11, 0))).isTrue();
        assertThat(overnight.contains(LocalTime.of(5, 0))).isFalse();

        AvailabilityWindow always = AvailabilityWindow.parse("00:00-23:59");
        assertThat(always.isAlwaysAvailable()).isTrue();
        assertThat(always.contains(LocalTime.MIDNIGHT)).isTrue();
        assertThat(always.contains(LocalTime.of(23, 59))).isTrue();

        assertThatThrownBy(() -> AvailabilityWindow.parse("8:00-19:00"))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> AvailabilityWindow.parse("24:00-23:59"))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> AvailabilityWindow.parse("08:60-19:00"))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> AvailabilityWindow.parse(""))
                .isInstanceOf(PolicyValidationException.class);
    }

    @Test
    void computesIntervalUnionIncludingOvernightAdjacentAndDisconnectedRanges() {
        List<AvailabilityWindow> merged = AvailabilityWindow.union(List.of(
                AvailabilityWindow.parse("11:00-23:00"),
                AvailabilityWindow.parse("08:00-19:00")));
        assertThat(merged).containsExactly(AvailabilityWindow.parse("08:00-23:00"));

        List<AvailabilityWindow> full24h = AvailabilityWindow.union(List.of(
                AvailabilityWindow.parse("00:00-12:00"),
                AvailabilityWindow.parse("12:01-23:59")));
        assertThat(AvailabilityWindow.isAlwaysAvailable(full24h)).isTrue();

        List<AvailabilityWindow> splitWithOvernight = AvailabilityWindow.union(List.of(
                AvailabilityWindow.parse("22:00-02:00"),
                AvailabilityWindow.parse("09:00-12:00")));
        assertThat(splitWithOvernight).containsExactly(
                AvailabilityWindow.parse("09:00-12:00"),
                AvailabilityWindow.parse("22:00-02:00"));

        List<AvailabilityWindow> overnightMerged = AvailabilityWindow.union(List.of(
                AvailabilityWindow.parse("22:00-01:00"),
                AvailabilityWindow.parse("00:30-03:00")));
        assertThat(overnightMerged).containsExactly(AvailabilityWindow.parse("22:00-03:00"));
    }

    @Test
    void appliesDeterministicDailyJitterAndSkipsFull24hAvailability() {
        List<AvailabilityWindow> base = List.of(AvailabilityWindow.parse("08:00-23:30"));
        LocalDate day1 = LocalDate.of(2026, 11, 29);
        LocalDate day2 = LocalDate.of(2026, 11, 30);

        List<AvailabilityWindow> j1a = AvailabilityWindow.applyDailyJitter(base, 100L, day1, Duration.ofMinutes(20));
        List<AvailabilityWindow> j1b = AvailabilityWindow.applyDailyJitter(base, 100L, day1, Duration.ofMinutes(20));
        List<AvailabilityWindow> j2 = AvailabilityWindow.applyDailyJitter(base, 100L, day2, Duration.ofMinutes(20));

        assertThat(j1a).isEqualTo(j1b);
        assertThat(j1a).hasSize(1);
        assertThat(j1a.getFirst().startMinute()).isBetween(8 * 60 - 20, 8 * 60 + 20);
        assertThat(j1a.getFirst().endMinute()).isBetween(23 * 60 + 30 - 20, 23 * 60 + 30 + 20);
        assertThat(j2).hasSize(1);

        List<AvailabilityWindow> always = List.of(AvailabilityWindow.ALWAYS_AVAILABLE);
        assertThat(AvailabilityWindow.applyDailyJitter(always, 100L, day1, Duration.ofMinutes(20)))
                .containsExactly(AvailabilityWindow.ALWAYS_AVAILABLE);
    }
}
