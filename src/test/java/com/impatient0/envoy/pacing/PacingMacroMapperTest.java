package com.impatient0.envoy.pacing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.pacing.PacingMacroMapper.MacroProjection;
import com.impatient0.envoy.policy.PolicyCatalog.Defaults.Focus;
import com.impatient0.envoy.policy.PolicyCatalog.FocusPatch;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PacingMacroMapperTest {

    private static Focus stockYamlFocus() {
        return PolicyFixtures.standardFocus().applyPatch(new FocusPatch(
                Duration.ofSeconds(150),
                0.10,
                1.0,
                Duration.ofSeconds(1),
                Duration.ofSeconds(4),
                Duration.ofSeconds(75),
                Duration.ofSeconds(8)));
    }

    @Test
    void mapsStockAnchorAt50AndEndpointsAt0And100() {
        FocusPatch at50 = PacingMacroMapper.toFocusPatch(50.0, 50.0, Duration.ofSeconds(240));
        assertThat(at50.halfLife()).isEqualTo(Duration.ofSeconds(150));
        assertThat(at50.highFocusMeanHold()).isEqualTo(Duration.ofSeconds(75));
        assertThat(at50.lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(8));
        assertThat(at50.peerMessageBoost()).isEqualTo(0.10);
        assertThat(at50.pickupExponent()).isEqualTo(1.0);
        assertThat(at50.warmMinDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(at50.warmMaxDelay()).isEqualTo(Duration.ofSeconds(4));

        FocusPatch at0 = PacingMacroMapper.toFocusPatch(0.0, 0.0, Duration.ofSeconds(240));
        assertThat(at0.halfLife()).isEqualTo(Duration.ofSeconds(40));
        assertThat(at0.highFocusMeanHold()).isEqualTo(Duration.ofSeconds(15));
        assertThat(at0.lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(4));
        assertThat(at0.peerMessageBoost()).isEqualTo(0.06);
        assertThat(at0.pickupExponent()).isEqualTo(0.55);
        assertThat(at0.warmMinDelay()).isEqualTo(Duration.ofSeconds(3));
        assertThat(at0.warmMaxDelay()).isEqualTo(Duration.ofSeconds(15));

        FocusPatch at100 = PacingMacroMapper.toFocusPatch(100.0, 100.0, Duration.ofSeconds(240));
        assertThat(at100.halfLife()).isEqualTo(Duration.ofSeconds(420));
        assertThat(at100.highFocusMeanHold()).isEqualTo(Duration.ofSeconds(180));
        assertThat(at100.lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(16));
        assertThat(at100.peerMessageBoost()).isEqualTo(0.25);
        assertThat(at100.pickupExponent()).isEqualTo(2.2);
        assertThat(at100.warmMinDelay()).isEqualTo(Duration.ofMillis(500));
        assertThat(at100.warmMaxDelay()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void roundTripsMacroProjectionsWithoutTriggeringCustomRawMix() {
        Focus base = stockYamlFocus();
        for (double eng : new double[] {0.0, 20.0, 50.0, 75.0, 100.0}) {
            for (double eag : new double[] {0.0, 30.0, 50.0, 80.0, 100.0}) {
                Focus applied = PacingMacroMapper.applyMacros(base, eng, eag);
                MacroProjection proj = PacingMacroMapper.fromFocus(applied);
                assertThat(proj.engagement()).isCloseTo(eng, within(1.0));
                assertThat(proj.eagerness()).isCloseTo(eag, within(1.0));
                assertThat(proj.customRawMix()).isFalse();
            }
        }

        Map<String, Object> canonical = PacingMacroMapper.toCanonicalOverrides(50.0, 50.0, Duration.ofSeconds(240));
        assertThat(canonical).containsEntry("focus.half_life", "150s");
        assertThat(canonical).containsEntry("focus.peer_message_boost", 0.1);
        assertThat(canonical).containsEntry("focus.pickup_exponent", 1.0);
        assertThat(canonical).containsEntry("focus.warm_min_delay", "1s");
        assertThat(canonical).containsEntry("focus.warm_max_delay", "4s");
        assertThat(canonical).containsEntry("focus.high_focus_mean_hold", "75s");
        assertThat(canonical).containsEntry("focus.low_focus_mean_hold", "8s");
    }

    @Test
    void detectsUncoupledCustomRawMixAndRespectsMaxHoldClamping() {
        Focus base = stockYamlFocus();
        Focus uncoupled = base.applyPatch(new FocusPatch(
                Duration.ofSeconds(360), null, null, null, null, null, null));
        MacroProjection uncoupledProj = PacingMacroMapper.fromFocus(uncoupled);
        assertThat(uncoupledProj.customRawMix()).isTrue();

        Focus cappedBase = new Focus(
                base.halfLife(),
                base.peerMessageBoost(),
                base.ackBoost(),
                base.inChatReconcileFocus(),
                base.pickupExponent(),
                base.warmMinDelay(),
                base.warmMaxDelay(),
                Duration.ofSeconds(75),
                base.lowFocusMeanHold(),
                Duration.ofSeconds(100), // lowered max_hold
                base.lowFocusMeanOffline(),
                base.highFocusMeanOffline(),
                base.minOffline(),
                base.maxOffline(),
                base.earlyReadHeadroom(),
                base.holdShape(),
                base.minIngestionDelay(),
                base.maxIngestionDelay(),
                base.readingCharsPerSec(),
                base.mediaIngestionSpeed());

        Focus highEngCapped = PacingMacroMapper.applyMacros(cappedBase, 95.0, 50.0);
        assertThat(highEngCapped.highFocusMeanHold()).isLessThanOrEqualTo(Duration.ofSeconds(100));
        MacroProjection cappedProj = PacingMacroMapper.fromFocus(highEngCapped);
        assertThat(cappedProj.customRawMix()).isFalse();
        assertThat(cappedProj.engagement()).isCloseTo(95.0, within(1.5));
    }
}
