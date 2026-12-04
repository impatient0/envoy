package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Tag-conditioned macro-availability pickup timing parameters (ADR 0004 §3, ADR 0005 §2).
 * Binary {@code active_window} was superseded by the continuous probabilistic {@code focus} engine.
 */
public record PickupCurve(
        Duration minDelay,
        Duration maxDelay,
        double urgencyMultiplier,
        List<AvailabilityWindow> availabilityWindows,
        boolean allowEmergencyQuietHoursBypass) {

    public PickupCurve {
        Objects.requireNonNull(minDelay, "minDelay must not be null");
        Objects.requireNonNull(maxDelay, "maxDelay must not be null");
        Objects.requireNonNull(availabilityWindows, "availabilityWindows must not be null");
        if (availabilityWindows.isEmpty()) {
            throw new PolicyValidationException("pickup_curve.availability_windows must not be empty");
        }
        availabilityWindows = AvailabilityWindow.union(availabilityWindows);
        if (minDelay.isNegative()) {
            throw new PolicyValidationException("pickup_curve.min_delay must not be negative");
        }
        if (maxDelay.compareTo(minDelay) < 0) {
            throw new PolicyValidationException("pickup_curve.max_delay must be >= min_delay");
        }
        if (Double.isNaN(urgencyMultiplier) || urgencyMultiplier <= 0.0 || urgencyMultiplier > 1.0) {
            throw new PolicyValidationException("pickup_curve.urgency_multiplier must be in (0.0, 1.0]");
        }
    }

    public PickupCurve applyPatch(Patch patch) {
        if (patch == null) {
            return this;
        }
        Duration nextMinDelay = patch.minDelay() != null ? patch.minDelay() : minDelay;
        Duration nextMaxDelay = patch.maxDelay() != null ? patch.maxDelay() : maxDelay;
        double nextUrgency = patch.urgencyMultiplier() != null ? patch.urgencyMultiplier() : urgencyMultiplier;
        List<AvailabilityWindow> nextWindows = patch.availabilityWindows() != null
                ? patch.availabilityWindows()
                : availabilityWindows;
        boolean nextEmergencyBypass = patch.allowEmergencyQuietHoursBypass() != null
                ? patch.allowEmergencyQuietHoursBypass()
                : allowEmergencyQuietHoursBypass;
        return new PickupCurve(
                nextMinDelay, nextMaxDelay, nextUrgency, nextWindows, nextEmergencyBypass);
    }

    public PickupCurve withAvailability(
            List<AvailabilityWindow> resolvedWindows, boolean resolvedEmergencyBypass) {
        return new PickupCurve(
                minDelay, maxDelay, urgencyMultiplier, resolvedWindows, resolvedEmergencyBypass);
    }

    public record Patch(
            Duration minDelay,
            Duration maxDelay,
            Double urgencyMultiplier,
            List<AvailabilityWindow> availabilityWindows,
            Boolean allowEmergencyQuietHoursBypass) {

        public Patch {
            availabilityWindows = availabilityWindows != null
                    ? AvailabilityWindow.union(availabilityWindows)
                    : null;
        }
    }
}
