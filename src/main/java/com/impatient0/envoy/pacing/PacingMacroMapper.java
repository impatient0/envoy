package com.impatient0.envoy.pacing;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalog.Defaults.Focus;
import com.impatient0.envoy.policy.PolicyCatalog.FocusPatch;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Bidirectional smooth log-linear mapping between human-legible macro controls
 * ({@code engagement} and {@code eagerness} in {@code [0, 100]}, anchored at {@code 50} = stock
 * {@code config/policies.yaml} defaults) and the 7 behavioral {@code focus.*} leaf fields (ADR 0008 §3).
 */
public final class PacingMacroMapper {

    public static final double STOCK_MACRO = 50.0;

    // Engagement [0..100] anchors (50 -> stock defaults)
    private static final double HALF_LIFE_0 = 40.0;
    private static final double HALF_LIFE_50 = 150.0;
    private static final double HALF_LIFE_100 = 420.0;

    private static final double HIGH_HOLD_0 = 15.0;
    private static final double HIGH_HOLD_50 = 75.0;
    private static final double HIGH_HOLD_100 = 180.0;

    private static final double LOW_HOLD_0 = 4.0;
    private static final double LOW_HOLD_50 = 8.0;
    private static final double LOW_HOLD_100 = 16.0;

    private static final double PEER_BOOST_0 = 0.06;
    private static final double PEER_BOOST_50 = 0.10;
    private static final double PEER_BOOST_100 = 0.25;

    // Warm-Up Eagerness [0..100] anchors (50 -> stock defaults)
    private static final double PICKUP_EXP_0 = 0.55;
    private static final double PICKUP_EXP_50 = 1.0;
    private static final double PICKUP_EXP_100 = 2.2;

    private static final double WARM_MIN_0 = 3.0;
    private static final double WARM_MIN_50 = 1.0;
    private static final double WARM_MIN_100 = 0.5;

    private static final double WARM_MAX_0 = 15.0;
    private static final double WARM_MAX_50 = 4.0;
    private static final double WARM_MAX_100 = 2.0;

    private static final double CUSTOM_RAW_MIX_REL_TOLERANCE = 0.12;

    private PacingMacroMapper() {}

    public record MacroProjection(
            @JsonProperty("engagement") double engagement,
            @JsonProperty("eagerness") double eagerness,
            @JsonProperty("custom_raw_mix") boolean customRawMix) {}

    public static FocusPatch toFocusPatch(double engagement, double eagerness, Duration maxHold) {
        Objects.requireNonNull(maxHold, "maxHold must not be null");
        double eng = clampMacro(engagement);
        double eag = clampMacro(eagerness);

        Duration halfLife = Duration.ofSeconds(Math.max(1L, Math.round(evalLogLinear(eng, HALF_LIFE_0, HALF_LIFE_50, HALF_LIFE_100))));
        double peerBoost = roundDouble(evalLogLinear(eng, PEER_BOOST_0, PEER_BOOST_50, PEER_BOOST_100), 3);
        double pickupExp = roundDouble(evalLogLinear(eag, PICKUP_EXP_0, PICKUP_EXP_50, PICKUP_EXP_100), 3);

        Duration warmMin = roundDurationStepMs(evalLogLinear(eag, WARM_MIN_0, WARM_MIN_50, WARM_MIN_100), 50L, 50L);
        Duration warmMax = roundDurationStepMs(evalLogLinear(eag, WARM_MAX_0, WARM_MAX_50, WARM_MAX_100), 100L, warmMin.toMillis());

        long maxHoldMs = Math.max(1_000L, maxHold.toMillis());
        Duration lowHold = roundDurationStepMs(evalLogLinear(eng, LOW_HOLD_0, LOW_HOLD_50, LOW_HOLD_100), 100L, 1_000L);
        if (lowHold.toMillis() > maxHoldMs) {
            lowHold = Duration.ofMillis(maxHoldMs);
        }
        long rawHighHoldSec = Math.max(1L, Math.round(evalLogLinear(eng, HIGH_HOLD_0, HIGH_HOLD_50, HIGH_HOLD_100)));
        long highHoldMs = Math.min(maxHoldMs, Math.max(lowHold.toMillis(), rawHighHoldSec * 1_000L));
        Duration highHold = Duration.ofMillis(highHoldMs);

        return new FocusPatch(halfLife, peerBoost, pickupExp, warmMin, warmMax, highHold, lowHold);
    }

    public static Focus applyMacros(Focus baseFocus, double engagement, double eagerness) {
        Objects.requireNonNull(baseFocus, "baseFocus must not be null");
        return baseFocus.applyPatch(toFocusPatch(engagement, eagerness, baseFocus.maxHold()));
    }

    public static Map<String, Object> toCanonicalOverrides(
            double engagement, double eagerness, Duration maxHold) {
        FocusPatch patch = toFocusPatch(engagement, eagerness, maxHold);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("focus.half_life", formatDuration(patch.halfLife()));
        out.put("focus.peer_message_boost", patch.peerMessageBoost());
        out.put("focus.pickup_exponent", patch.pickupExponent());
        out.put("focus.warm_min_delay", formatDuration(patch.warmMinDelay()));
        out.put("focus.warm_max_delay", formatDuration(patch.warmMaxDelay()));
        out.put("focus.high_focus_mean_hold", formatDuration(patch.highFocusMeanHold()));
        out.put("focus.low_focus_mean_hold", formatDuration(patch.lowFocusMeanHold()));
        return Map.copyOf(out);
    }

    public static MacroProjection fromFocus(Focus focus) {
        Objects.requireNonNull(focus, "focus must not be null");
        double halfLifeSec = focus.halfLife().toMillis() / 1000.0;
        double highHoldSec = focus.highFocusMeanHold().toMillis() / 1000.0;
        double lowHoldSec = focus.lowFocusMeanHold().toMillis() / 1000.0;
        double maxHoldSec = focus.maxHold().toMillis() / 1000.0;
        double peerBoost = focus.peerMessageBoost();

        double uHalfLife = invertLogLinear(halfLifeSec, HALF_LIFE_0, HALF_LIFE_50, HALF_LIFE_100);
        double uHighHold = invertLogLinear(highHoldSec, HIGH_HOLD_0, HIGH_HOLD_50, HIGH_HOLD_100);
        double uLowHold = invertLogLinear(lowHoldSec, LOW_HOLD_0, LOW_HOLD_50, LOW_HOLD_100);
        double uPeerBoost = invertLogLinear(peerBoost, PEER_BOOST_0, PEER_BOOST_50, PEER_BOOST_100);

        double engagement;
        boolean highHoldCapped = maxHoldSec < HIGH_HOLD_100 && highHoldSec >= maxHoldSec - 1e-6;
        double meanWithoutHighHold = (uHalfLife + uLowHold + uPeerBoost) / 3.0;
        if (highHoldCapped && meanWithoutHighHold > uHighHold) {
            engagement = meanWithoutHighHold;
        } else {
            engagement = (uHalfLife + uHighHold + uLowHold + uPeerBoost) / 4.0;
        }

        double pickupExp = focus.pickupExponent();
        double warmMinSec = focus.warmMinDelay().toMillis() / 1000.0;
        double warmMaxSec = focus.warmMaxDelay().toMillis() / 1000.0;

        double wPickupExp = invertLogLinear(pickupExp, PICKUP_EXP_0, PICKUP_EXP_50, PICKUP_EXP_100);
        double wWarmMin = invertLogLinear(warmMinSec, WARM_MIN_0, WARM_MIN_50, WARM_MIN_100);
        double wWarmMax = invertLogLinear(warmMaxSec, WARM_MAX_0, WARM_MAX_50, WARM_MAX_100);
        double eagerness = (wPickupExp + wWarmMin + wWarmMax) / 3.0;

        engagement = roundDouble(clampMacro(engagement), 2);
        eagerness = roundDouble(clampMacro(eagerness), 2);

        Focus projected = applyMacros(focus, engagement, eagerness);
        double maxRelDiff = maxRelativeDeviation(focus, projected);
        boolean customRawMix = maxRelDiff > CUSTOM_RAW_MIX_REL_TOLERANCE;
        return new MacroProjection(engagement, eagerness, customRawMix);
    }

    static double evalLogLinear(double u, double v0, double v50, double v100) {
        double clamped = clampMacro(u);
        if (clamped <= 50.0) {
            double t = clamped / 50.0;
            return Math.exp((1.0 - t) * Math.log(v0) + t * Math.log(v50));
        }
        double t = (clamped - 50.0) / 50.0;
        return Math.exp((1.0 - t) * Math.log(v50) + t * Math.log(v100));
    }

    static double invertLogLinear(double value, double v0, double v50, double v100) {
        if (!Double.isFinite(value) || value <= 0.0) {
            return v0 < v100 ? 0.0 : 100.0;
        }
        boolean increasing = v100 >= v0;
        double lo = Math.min(v0, v100);
        double hi = Math.max(v0, v100);
        double clamped = Math.max(lo, Math.min(hi, value));

        boolean inFirstHalf = increasing ? (clamped <= v50) : (clamped >= v50);
        if (inFirstHalf) {
            double denom = Math.log(v50) - Math.log(v0);
            if (Math.abs(denom) < 1e-12) {
                return 0.0;
            }
            double t = (Math.log(clamped) - Math.log(v0)) / denom;
            return clampMacro(50.0 * t);
        }
        double denom = Math.log(v100) - Math.log(v50);
        if (Math.abs(denom) < 1e-12) {
            return 100.0;
        }
        double t = (Math.log(clamped) - Math.log(v50)) / denom;
        return clampMacro(50.0 + 50.0 * t);
    }

    private static double maxRelativeDeviation(Focus actual, Focus projected) {
        double max = 0.0;
        max = Math.max(max, relDiff(actual.halfLife().toMillis(), projected.halfLife().toMillis()));
        max = Math.max(max, relDiff(actual.highFocusMeanHold().toMillis(), projected.highFocusMeanHold().toMillis()));
        max = Math.max(max, relDiff(actual.lowFocusMeanHold().toMillis(), projected.lowFocusMeanHold().toMillis()));
        max = Math.max(max, relDiff(actual.peerMessageBoost(), projected.peerMessageBoost()));
        max = Math.max(max, relDiff(actual.pickupExponent(), projected.pickupExponent()));
        max = Math.max(max, relDiff(actual.warmMinDelay().toMillis(), projected.warmMinDelay().toMillis()));
        max = Math.max(max, relDiff(actual.warmMaxDelay().toMillis(), projected.warmMaxDelay().toMillis()));
        return max;
    }

    private static double relDiff(double a, double b) {
        return Math.abs(a - b) / Math.max(1e-9, Math.abs(b));
    }

    public static double clampMacro(double value) {
        if (!Double.isFinite(value)) {
            return STOCK_MACRO;
        }
        return Math.max(0.0, Math.min(100.0, value));
    }

    private static Duration roundDurationStepMs(double seconds, long stepMs, long minMs) {
        long rawMs = Math.round((seconds * 1000.0) / stepMs) * stepMs;
        return Duration.ofMillis(Math.max(minMs, rawMs));
    }

    private static double roundDouble(double val, int decimals) {
        double scale = Math.pow(10.0, decimals);
        return Math.round(val * scale) / scale;
    }

    public static String formatDuration(Duration d) {
        if (d.isZero()) {
            return "0s";
        }
        if (d.toMillisPart() != 0) {
            return d.toMillis() + "ms";
        }
        return d.toSeconds() + "s";
    }
}
