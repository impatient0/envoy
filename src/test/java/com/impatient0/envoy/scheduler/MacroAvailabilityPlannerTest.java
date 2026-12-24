package com.impatient0.envoy.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.MediaRules;
import com.impatient0.envoy.policy.PickupCurve;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.TakeoverCooldown;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.SchedulerFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MacroAvailabilityPlannerTest {

    @Test
    void clampsQuietHoursToNextAvailableWindowAndAppliesUrgencyScaling() {
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = withSchedulingDefaults(
                base, Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(10));
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps, () -> 1.0);

        ResolvedPolicy daytimePolicy = policy(
                base,
                Duration.ofMinutes(1),
                Duration.ofMinutes(10),
                0.25,
                List.of(AvailabilityWindow.parse("09:00-20:00")),
                false);

        // 03:17 local (+03:00) = 00:17Z -> quiet hours, clamped to 09:00 local = 06:00Z
        Instant night = Instant.parse("2026-11-28T00:17:00Z");
        assertThat(planner.isInsideAvailability(daytimePolicy, 1L, night)).isFalse();
        assertThat(planner.planWake(daytimePolicy, 1L, night, Duration.ofMinutes(10)))
                .isEqualTo(Instant.parse("2026-11-28T06:00:00Z"));

        // 21:30 local (+03:00) = 18:30Z -> past today's close, clamped to tomorrow 09:00 local
        Instant lateNight = Instant.parse("2026-11-28T18:30:00Z");
        assertThat(planner.planWake(daytimePolicy, 1L, lateNight, Duration.ofMinutes(10)))
                .isEqualTo(Instant.parse("2026-11-29T06:00:00Z"));

        // 12:00 local (+03:00) = 09:00Z -> inside window; returns now + pickupDelay directly
        Instant noon = Instant.parse("2026-11-28T09:00:00Z");
        assertThat(planner.isInsideAvailability(daytimePolicy, 1L, noon)).isTrue();
        assertThat(planner.planWake(daytimePolicy, 1L, noon, Duration.ofSeconds(150)))
                .isEqualTo(noon.plusSeconds(150));
    }

    @Test
    void enforcesEmergencyQuietHoursBypassFlagWhileClampingUrgentAndNonBypassEmergency() {
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = withSchedulingDefaults(
                base,
                Duration.ZERO,
                Duration.ofSeconds(10),
                Duration.ofSeconds(20),
                Duration.ZERO,
                Duration.ofSeconds(4));
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");

        MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps, () -> 0.5);
        Instant night = Instant.parse("2026-11-28T00:17:00Z"); // 03:17 local
        Instant noon = Instant.parse("2026-11-28T09:00:00Z"); // 12:00 local

        ResolvedPolicy noBypass = policy(
                base, Duration.ofMinutes(1), Duration.ofMinutes(5), 0.5,
                List.of(AvailabilityWindow.parse("09:00-20:00")), false);
        ResolvedPolicy withBypass = policy(
                base, Duration.ofMinutes(1), Duration.ofMinutes(5), 0.5,
                List.of(AvailabilityWindow.parse("09:00-20:00")), true);

        // URGENT inside availability samples [urgentMinDelay, urgentMaxDelay] (10s..20s -> +15s).
        Instant urgentNoon = planner.sampleAcceleratedRawWake(withBypass, noon, WakeUrgency.URGENT);
        assertThat(planner.clampToAvailability(withBypass, 1L, urgentNoon))
                .isEqualTo(noon.plusSeconds(15));
        // URGENT always clamps to availability even if bypass is true.
        Instant urgentNight = planner.sampleAcceleratedRawWake(withBypass, night, WakeUrgency.URGENT);
        assertThat(planner.clampToAvailability(withBypass, 1L, urgentNight))
                .isEqualTo(Instant.parse("2026-11-28T06:00:00Z"));
        // EMERGENCY without bypass clamps to availability.
        Instant emergencyNoBypass = planner.sampleAcceleratedRawWake(noBypass, night, WakeUrgency.EMERGENCY);
        assertThat(noBypass.allowEmergencyQuietHoursBypass()).isFalse();
        assertThat(planner.clampToAvailability(noBypass, 1L, emergencyNoBypass))
                .isEqualTo(Instant.parse("2026-11-28T06:00:00Z"));
        // EMERGENCY with bypass samples [emergencyMinDelay, emergencyMaxDelay] (0s..4s -> +2s).
        assertThat(withBypass.allowEmergencyQuietHoursBypass()).isTrue();
        assertThat(planner.sampleAcceleratedRawWake(withBypass, night, WakeUrgency.EMERGENCY))
                .isEqualTo(night.plusSeconds(2));
    }

    @Test
    void handlesOvernightWindowsAndDeterministicDailyJitter() {
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = withSchedulingDefaults(
                base, Duration.ofMinutes(20), Duration.ofSeconds(1), Duration.ofSeconds(60));
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("UTC");

        MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps, () -> 0.0);

        ResolvedPolicy overnight = policy(
                base, Duration.ZERO, Duration.ZERO, 1.0,
                List.of(AvailabilityWindow.parse("22:00-02:00")), false);
        assertThat(planner.isInsideAvailability(overnight, 42L, Instant.parse("2026-11-28T01:00:00Z"))).isTrue();
        assertThat(planner.isInsideAvailability(overnight, 42L, Instant.parse("2026-11-28T12:00:00Z"))).isFalse();

        ResolvedPolicy always = policy(
                base, Duration.ofSeconds(30), Duration.ofSeconds(30), 1.0,
                List.of(AvailabilityWindow.ALWAYS_AVAILABLE), false);
        Instant midnight = Instant.parse("2026-11-28T00:00:00Z");
        assertThat(planner.isInsideAvailability(always, 42L, midnight)).isTrue();
        assertThat(planner.planWake(always, 42L, midnight, Duration.ofSeconds(30))).isEqualTo(midnight.plusSeconds(30));
    }

    @Test
    void reflectsHotReloadedUrgentDelayAndJitterFromPolicyCatalogProvider() {
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        AtomicReference<PolicyCatalog> ref = new AtomicReference<>(withSchedulingDefaults(
                base,
                Duration.ZERO,
                Duration.ofSeconds(10),
                Duration.ofSeconds(10),
                Duration.ofSeconds(3),
                Duration.ofSeconds(3)));
        PolicyCatalogProvider provider = new PolicyCatalogProvider() {
            @Override
            public PolicyCatalog current() {
                return ref.get();
            }

            @Override
            public ReloadResult reload() {
                return ReloadResult.success(false, ref.get(), Instant.now());
            }
        };
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        MacroAvailabilityPlanner planner = new MacroAvailabilityPlanner(provider, runnerProps, () -> 1.0);

        ResolvedPolicy withBypass = policy(
                base, Duration.ofMinutes(1), Duration.ofMinutes(5), 0.5,
                List.of(AvailabilityWindow.parse("09:00-20:00")), true);
        Instant night = Instant.parse("2026-11-28T00:17:00Z");
        Instant noon = Instant.parse("2026-11-28T09:00:00Z");
        assertThat(planner.sampleAcceleratedRawWake(withBypass, noon, WakeUrgency.URGENT))
                .isEqualTo(noon.plusSeconds(10));
        assertThat(planner.sampleAcceleratedRawWake(withBypass, night, WakeUrgency.EMERGENCY))
                .isEqualTo(night.plusSeconds(3));

        ref.set(withSchedulingDefaults(
                base,
                Duration.ZERO,
                Duration.ofSeconds(45),
                Duration.ofSeconds(45),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1)));
        assertThat(planner.sampleAcceleratedRawWake(withBypass, noon, WakeUrgency.URGENT))
                .isEqualTo(noon.plusSeconds(45));
        assertThat(planner.sampleAcceleratedRawWake(withBypass, night, WakeUrgency.EMERGENCY))
                .isEqualTo(night.plusSeconds(1));
    }

    @Test
    void unifiesBehavioralTakeoverBlackoutsWithRecurringAvailabilityAndClassifiesClampReasons() {
        PolicyCatalog base = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyCatalog catalog = withSchedulingDefaults(
                base, Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(10));
        RunnerProperties runnerProps = new RunnerProperties();
        runnerProps.setTimezone("+03:00");
        MacroAvailabilityPlanner planner = SchedulerFixtures.macroAvailabilityPlanner(catalog, runnerProps, () -> 0.5);

        ResolvedPolicy daytimePolicy = policy(
                base,
                Duration.ZERO,
                Duration.ZERO,
                1.0,
                List.of(AvailabilityWindow.parse("09:00-20:00")),
                false);

        // 12:00 local (+03:00) = 09:00Z (inside window)
        Instant noon = Instant.parse("2026-11-28T09:00:00Z");
        Instant blackoutUntil = noon.plus(Duration.ofMinutes(15));
        assertThat(planner.isAvailable(daytimePolicy, 1L, noon, null)).isTrue();
        assertThat(planner.isAvailable(daytimePolicy, 1L, noon, blackoutUntil)).isFalse();
        assertThat(planner.isAvailable(daytimePolicy, 1L, blackoutUntil, blackoutUntil)).isTrue();

        Instant clampedBlackout = planner.clampToAvailability(
                daytimePolicy, 1L, noon.plusSeconds(30), blackoutUntil);
        assertThat(clampedBlackout).isEqualTo(blackoutUntil);
        assertThat(planner.classifyClampReason(
                daytimePolicy, 1L, noon.plusSeconds(30), clampedBlackout, blackoutUntil))
                .isEqualTo(MacroAvailabilityPlanner.CLAMP_REASON_TAKEOVER_BLACKOUT);

        // Unclamped wake returns null clamp reason
        assertThat(planner.classifyClampReason(
                daytimePolicy, 1L, blackoutUntil, blackoutUntil, blackoutUntil))
                .isNull();

        // 03:17 local (+03:00) = 00:17Z -> quiet hours only when no blackout
        Instant night = Instant.parse("2026-11-28T00:17:00Z");
        Instant openMorning = Instant.parse("2026-11-28T06:00:00Z");
        assertThat(planner.isAvailable(daytimePolicy, 1L, night, null)).isFalse();
        assertThat(planner.clampToAvailability(daytimePolicy, 1L, night, null)).isEqualTo(openMorning);
        assertThat(planner.classifyClampReason(daytimePolicy, 1L, night, openMorning, null))
                .isEqualTo(MacroAvailabilityPlanner.CLAMP_REASON_QUIET_HOURS);

        // 03:17 local with blackout until 03:32 local -> both quiet_hours and takeover_blackout
        Instant nightBlackout = night.plus(Duration.ofMinutes(15));
        assertThat(planner.clampToAvailability(daytimePolicy, 1L, night, nightBlackout))
                .isEqualTo(openMorning);
        assertThat(planner.classifyClampReason(daytimePolicy, 1L, night, openMorning, nightBlackout))
                .isEqualTo(MacroAvailabilityPlanner.CLAMP_REASON_BOTH);

        // 19:50 local (open) with blackout extending to 20:05 local (quiet hours) -> clamps to tomorrow 09:00 -> both
        Instant nearClose = Instant.parse("2026-11-28T16:50:00Z"); // 19:50 +03:00
        Instant pastCloseBlackout = Instant.parse("2026-11-28T17:05:00Z"); // 20:05 +03:00
        Instant tomorrowOpen = Instant.parse("2026-11-29T06:00:00Z"); // 09:00 +03:00
        assertThat(planner.clampToAvailability(daytimePolicy, 1L, nearClose, pastCloseBlackout))
                .isEqualTo(tomorrowOpen);
        assertThat(planner.classifyClampReason(
                daytimePolicy, 1L, nearClose, tomorrowOpen, pastCloseBlackout))
                .isEqualTo(MacroAvailabilityPlanner.CLAMP_REASON_BOTH);
    }

    private static PolicyCatalog withSchedulingDefaults(
            PolicyCatalog base, Duration jitter, Duration urgentMin, Duration urgentMax) {
        PolicyCatalog.Defaults d = base.defaults();
        return withSchedulingDefaults(
                base, jitter, urgentMin, urgentMax, d.emergencyMinDelay(), d.emergencyMaxDelay());
    }

    private static PolicyCatalog withSchedulingDefaults(
            PolicyCatalog base,
            Duration jitter,
            Duration urgentMin,
            Duration urgentMax,
            Duration emergencyMin,
            Duration emergencyMax) {
        PolicyCatalog.Defaults updated = PolicyFixtures.defaultsBuilder(base.defaults())
                .availabilityJitter(jitter)
                .urgentMinDelay(urgentMin)
                .urgentMaxDelay(urgentMax)
                .emergencyMinDelay(emergencyMin)
                .emergencyMaxDelay(emergencyMax)
                .build();
        return PolicyFixtures.withDefaults(base, updated);
    }

    private static ResolvedPolicy policy(
            PolicyCatalog base,
            Duration minDelay,
            Duration maxDelay,
            double multiplier,
            List<AvailabilityWindow> windows,
            boolean emergencyBypass) {
        MediaRules mediaRules = base.primaryProfiles().get("friend").mediaRules();
        return new ResolvedPolicy(
                1L,
                "friend",
                List.of(),
                false,
                PolicyMode.AUTONOMOUS,
                true,
                List.of(),
                "personal",
                "test-model",
                ReasoningEffort.LOW,
                CacheTtl.FIVE_MINUTES,
                Duration.ofMinutes(5),
                List.of(),
                List.of(),
                new PickupCurve(minDelay, maxDelay, multiplier, windows, emergencyBypass),
                mediaRules,
                PolicyFixtures.DEFAULT_STYLE_SAMPLE_TURNS,
                PolicyFixtures.DEFAULT_STT_MODEL,
                PolicyFixtures.DEFAULT_STT_EXTRACT_TONE,
                PolicyFixtures.DEFAULT_VISION_SUMMARY_MODEL,
                PolicyFixtures.DEFAULT_INITIAL_HISTORY_BUDGET_TOKENS,
                PolicyFixtures.DEFAULT_DYNAMIC_CONTEXT_BUDGET_TOKENS,
                PolicyFixtures.DEFAULT_TYPING_PATIENCE,
                PolicyFixtures.standardFocus(),
                PolicyFixtures.standardTakeoverCooldown(),
                PolicyCatalog.STYLE_PROFILE_CURATOR);
    }
}
