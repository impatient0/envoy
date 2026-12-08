package com.impatient0.envoy.scheduler;

import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.PickupCurve;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.RunnerProperties;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Computes macro-availability clamped wake timestamps with deterministic daily edge jitter (ADR 0004 §3).
 * Reads behavioral jitter and urgent delay bounds dynamically from {@link PolicyCatalogProvider}.
 */
public class MacroAvailabilityPlanner {

    public static final String CLAMP_REASON_QUIET_HOURS = "quiet_hours";
    public static final String CLAMP_REASON_TAKEOVER_BLACKOUT = "takeover_blackout";
    public static final String CLAMP_REASON_BOTH = "both";

    private final PolicyCatalogProvider catalogProvider;
    private final RunnerProperties runnerProperties;
    private final DoubleSupplier randomDouble;

    public MacroAvailabilityPlanner(
            PolicyCatalogProvider catalogProvider, RunnerProperties runnerProperties) {
        this(catalogProvider, runnerProperties, () -> ThreadLocalRandom.current().nextDouble());
    }

    public MacroAvailabilityPlanner(
            PolicyCatalogProvider catalogProvider,
            RunnerProperties runnerProperties,
            DoubleSupplier randomDouble) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.runnerProperties = Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        this.randomDouble = Objects.requireNonNull(randomDouble, "randomDouble must not be null");
    }

    public MacroAvailabilityPlanner(PolicyCatalog catalog, RunnerProperties runnerProperties) {
        this(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                runnerProperties);
    }

    public MacroAvailabilityPlanner(
            PolicyCatalog catalog, RunnerProperties runnerProperties, DoubleSupplier randomDouble) {
        this(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                runnerProperties,
                randomDouble);
    }

    public boolean isInsideAvailability(ResolvedPolicy policy, long chatId, Instant instant) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(instant, "instant must not be null");
        List<AvailabilityWindow> base = policy.availabilityWindows();
        if (AvailabilityWindow.isAlwaysAvailable(base)) {
            return true;
        }
        ZoneId zoneId = runnerProperties.resolvedZoneId();
        ZonedDateTime zdt = instant.atZone(zoneId);
        Duration jitter = catalogProvider.current().defaults().availabilityJitter();
        List<AvailabilityWindow> effective = AvailabilityWindow.applyDailyJitter(
                base, chatId, zdt.toLocalDate(), jitter);
        return AvailabilityWindow.contains(effective, zdt.toLocalTime());
    }

    public boolean isAvailable(ResolvedPolicy policy, long chatId, Instant instant) {
        return isAvailable(policy, chatId, instant, null);
    }

    /**
     * Unified availability check combining recurring {@code availability_windows} and one-time
     * Envoy behavioral takeover blackouts (ADR 0011 §3).
     */
    public boolean isAvailable(
            ResolvedPolicy policy, long chatId, Instant instant, Instant blackoutUntil) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(instant, "instant must not be null");
        if (blackoutUntil != null && instant.isBefore(blackoutUntil)) {
            return false;
        }
        return isInsideAvailability(policy, chatId, instant);
    }

    public Instant clampToAvailability(ResolvedPolicy policy, long chatId, Instant targetInstant) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(targetInstant, "targetInstant must not be null");
        List<AvailabilityWindow> base = policy.availabilityWindows();
        if (AvailabilityWindow.isAlwaysAvailable(base)) {
            return targetInstant;
        }
        ZoneId zoneId = runnerProperties.resolvedZoneId();
        Duration jitter = catalogProvider.current().defaults().availabilityJitter();
        ZonedDateTime targetLocal = targetInstant.atZone(zoneId);
        LocalDate today = targetLocal.toLocalDate();
        LocalTime nowTime = targetLocal.toLocalTime();

        List<AvailabilityWindow> todayWindows = AvailabilityWindow.applyDailyJitter(base, chatId, today, jitter);
        if (AvailabilityWindow.contains(todayWindows, nowTime)) {
            return targetInstant;
        }

        LocalTime nextToday = findEarliestStartAfter(todayWindows, nowTime);
        if (nextToday != null) {
            return today.atTime(nextToday).atZone(zoneId).toInstant();
        }

        LocalDate tomorrow = today.plusDays(1);
        List<AvailabilityWindow> tomorrowWindows = AvailabilityWindow.applyDailyJitter(base, chatId, tomorrow, jitter);
        LocalTime earliestTomorrow = findEarliestOpenTimeOfDay(tomorrowWindows);
        return tomorrow.atTime(earliestTomorrow).atZone(zoneId).toInstant();
    }

    /**
     * Clamps {@code targetInstant} past {@code blackoutUntil} (when active) and into the next
     * recurring availability window (ADR 0011 §3).
     */
    public Instant clampToAvailability(
            ResolvedPolicy policy, long chatId, Instant targetInstant, Instant blackoutUntil) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(targetInstant, "targetInstant must not be null");
        Instant effectiveTarget = (blackoutUntil != null && blackoutUntil.isAfter(targetInstant))
                ? blackoutUntil
                : targetInstant;
        return clampToAvailability(policy, chatId, effectiveTarget);
    }

    /**
     * Classifies why a wake's materialized {@code effectiveWakeAt} was delayed past
     * {@code rawWakeAt}, returning {@code "quiet_hours"}, {@code "takeover_blackout"},
     * {@code "both"}, or {@code null} when unclamped (ADR 0011 §3, §5).
     */
    public String classifyClampReason(
            ResolvedPolicy policy,
            long chatId,
            Instant rawWakeAt,
            Instant effectiveWakeAt,
            Instant blackoutUntil) {
        Objects.requireNonNull(policy, "policy must not be null");
        if (rawWakeAt == null || effectiveWakeAt == null || !effectiveWakeAt.isAfter(rawWakeAt)) {
            return null;
        }
        boolean blackoutApplied = blackoutUntil != null && rawWakeAt.isBefore(blackoutUntil);
        boolean quietHoursApplied = !isInsideAvailability(policy, chatId, rawWakeAt)
                || (blackoutApplied
                        && !isInsideAvailability(policy, chatId, blackoutUntil)
                        && effectiveWakeAt.isAfter(blackoutUntil));
        if (blackoutApplied && quietHoursApplied) {
            return CLAMP_REASON_BOTH;
        }
        if (blackoutApplied) {
            return CLAMP_REASON_TAKEOVER_BLACKOUT;
        }
        return CLAMP_REASON_QUIET_HOURS;
    }

    public Instant planWake(
            ResolvedPolicy policy, long chatId, Instant now, Duration pickupDelay) {
        return planWake(policy, chatId, now, pickupDelay, null);
    }

    public Instant planWake(
            ResolvedPolicy policy, long chatId, Instant now, Duration pickupDelay, Instant blackoutUntil) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Duration safeDelay = (pickupDelay == null || pickupDelay.isNegative()) ? Duration.ZERO : pickupDelay;
        Instant rawWakeAt = now.plus(safeDelay);
        return clampToAvailability(policy, chatId, rawWakeAt, blackoutUntil);
    }

    public Instant sampleAcceleratedRawWake(
            ResolvedPolicy policy, Instant now, WakeUrgency urgency) {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(urgency, "urgency must not be null");
        if (urgency == WakeUrgency.NORMAL) {
            PickupCurve curve = policy.pickupCurve();
            long delayMs = sampleDelayMs(curve.minDelay(), curve.maxDelay());
            return now.plusMillis(Math.max(0L, delayMs));
        }
        PolicyCatalog.Defaults defaults = catalogProvider.current().defaults();
        // ADR 0004 §1, §3: EMERGENCY samples dedicated near-zero [emergencyMinDelay, emergencyMaxDelay],
        // while URGENT samples [urgentMinDelay, urgentMaxDelay].
        Duration min = urgency == WakeUrgency.EMERGENCY
                ? defaults.emergencyMinDelay()
                : defaults.urgentMinDelay();
        Duration max = urgency == WakeUrgency.EMERGENCY
                ? defaults.emergencyMaxDelay()
                : defaults.urgentMaxDelay();
        if (max.compareTo(min) < 0) {
            max = min;
        }
        long delayMs = sampleDelayMs(min, max);
        return now.plusMillis(delayMs);
    }

    public Instant planAcceleratedWake(
            ResolvedPolicy policy, long chatId, Instant now, WakeUrgency urgency) {
        return planAcceleratedWake(policy, chatId, now, urgency, null);
    }

    public Instant planAcceleratedWake(
            ResolvedPolicy policy, long chatId, Instant now, WakeUrgency urgency, Instant blackoutUntil) {
        Instant rawWakeAt = sampleAcceleratedRawWake(policy, now, urgency);
        if (urgency == WakeUrgency.EMERGENCY && policy.allowEmergencyQuietHoursBypass()) {
            return rawWakeAt;
        }
        return clampToAvailability(policy, chatId, rawWakeAt, blackoutUntil);
    }

    private long sampleDelayMs(Duration minDelay, Duration maxDelay) {
        long minMs = Math.max(0L, minDelay.toMillis());
        long maxMs = Math.max(minMs, maxDelay.toMillis());
        if (maxMs == minMs) {
            return minMs;
        }
        double unit = Math.clamp(randomDouble.getAsDouble(), 0.0, 1.0);
        return minMs + Math.round(unit * (maxMs - minMs));
    }

    private static LocalTime findEarliestStartAfter(List<AvailabilityWindow> windows, LocalTime after) {
        LocalTime best = null;
        for (AvailabilityWindow w : windows) {
            LocalTime start = w.startTime();
            if (start.isAfter(after) && (best == null || start.isBefore(best))) {
                best = start;
            }
        }
        return best;
    }

    private static LocalTime findEarliestOpenTimeOfDay(List<AvailabilityWindow> windows) {
        LocalTime best = LocalTime.MAX;
        for (AvailabilityWindow w : windows) {
            if (w.isOvernight()) {
                return LocalTime.MIDNIGHT;
            }
            LocalTime start = w.startTime();
            if (start.isBefore(best)) {
                best = start;
            }
        }
        return best == LocalTime.MAX ? LocalTime.MIDNIGHT : best;
    }
}
