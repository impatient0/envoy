package com.impatient0.envoy.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class FocusPacingEngineTest {

    private final PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
    private final PolicyResolver resolver = new PolicyResolver(catalog);

    @Test
    void decaysExponentiallyReconcilesViewportAndResetsOnTakeover() {
        FocusPacingEngine engine = new FocusPacingEngine(catalog, () -> 0.5);
        Instant t0 = Instant.parse("2026-12-01T12:00:00Z");

        assertThat(engine.currentFocus(1L, t0)).isZero();

        // 1 bubble boost: 1 - (1 - 0) * (1 - 0.10)^1 = 0.10
        double f1 = engine.recordPeerMessages(1L, 1, false, null, t0);
        assertThat(f1).isCloseTo(0.10, within(1e-9));

        // 2 more bubbles immediately: 1 - (1 - 0.10) * 0.90^2 = 1 - 0.729 = 0.271
        double f2 = engine.recordPeerMessages(1L, 2, false, null, t0);
        assertThat(f2).isCloseTo(0.271, within(1e-9));

        // Half-life = 150s -> after 150s focus halves cleanly
        assertThat(engine.currentFocus(1L, t0.plus(Duration.ofSeconds(150)))).isCloseTo(0.271 / 2.0, within(1e-9));

        // Restart viewport reconciliation: daemon_in_chat=true floors at in_chat_reconcile_focus (0.75)
        double reconciledInChat = engine.reconcileViewport(2L, true, null, t0);
        assertThat(reconciledInChat).isCloseTo(0.75, within(1e-9));

        // Restart viewport reconciliation: last_daemon_in_chat_at 150s ago floors at 0.75 / 2 = 0.375
        double reconciledRecent = engine.reconcileViewport(3L, false, t0.minus(Duration.ofSeconds(150)).getEpochSecond(), t0);
        assertThat(reconciledRecent).isCloseTo(0.375, within(1e-9));

        // human_takeover zeroes focus immediately
        engine.resetOnTakeover(1L);
        assertThat(engine.currentFocus(1L, t0)).isZero();

        // Saturating outbound boosts: f' = 1 - (1 - f) * (1 - boost) (never snaps directly to 1.0)
        double afterHighDwell = engine.recordOutboundSend(4L, 0.60, t0);
        assertThat(afterHighDwell).isCloseTo(0.60, within(1e-9));
        double afterSecondHighDwell = engine.recordOutboundSend(4L, 0.60, t0);
        assertThat(afterSecondHighDwell).isCloseTo(0.84, within(1e-9));
        double afterAck = engine.recordOutboundAck(4L, t0);
        assertThat(afterAck).isCloseTo(1.0 - (1.0 - 0.84) * (1.0 - 0.15), within(1e-9));
    }

    @Test
    void interpolatesPickupDelaySmoothlyAndReturnsZeroWhenDaemonInChat() {
        FocusPacingEngine engine = new FocusPacingEngine(catalog, () -> 1.0);
        ResolvedPolicy friend = resolver.resolve(10L, List.of("friend")); // 30s..20m

        // Active viewport -> 0s pickup delay
        assertThat(engine.samplePickupDelay(friend, 0.0, true)).isEqualTo(Duration.ZERO);

        // Cold start (focus = 0.0) -> maxDelay (20m) with random=1.0
        assertThat(engine.samplePickupDelay(friend, 0.0, false)).isEqualTo(Duration.ofMinutes(20));

        // Max focus (focus = 1.0) -> warmMaxDelay (4s) with random=1.0
        assertThat(engine.samplePickupDelay(friend, 1.0, false)).isEqualTo(Duration.ofSeconds(4));

        // Mid focus (focus = 0.5) -> strictly between warm floor and cold max
        Duration mid = engine.samplePickupDelay(friend, 0.5, false);
        assertThat(mid).isGreaterThan(Duration.ofSeconds(4)).isLessThan(Duration.ofMinutes(20));

        // Shifted log-uniform at u=0.5 produces geometric-like median (~192s), well below linear midpoint (615s)
        FocusPacingEngine medianEngine = new FocusPacingEngine(catalog, () -> 0.5);
        Duration coldMedian = medianEngine.samplePickupDelay(friend, 0.0, false);
        assertThat(coldMedian).isGreaterThan(Duration.ofSeconds(150)).isLessThan(Duration.ofSeconds(240));

        // Proportional pending wake acceleration shrinks monotonically by (1 - fAfter)/(1 - fBefore)
        Duration accelerated = engine.acceleratePendingDelay(friend, Duration.ofSeconds(400), 0.10, 0.19, false);
        assertThat(accelerated).isEqualTo(Duration.ofSeconds(360));
        assertThat(engine.acceleratePendingDelay(friend, Duration.ofSeconds(400), 0.10, 0.19, true))
                .isEqualTo(Duration.ZERO);

        // Warm floor never exceeds profile cold bounds (untagged 0s..0s -> 0s)
        ResolvedPolicy untagged = resolver.resolve(11L, List.of());
        assertThat(engine.samplePickupDelay(untagged, 0.9, false)).isEqualTo(Duration.ZERO);
    }

    @Test
    void samplesExactClosedFormWeibullSurvivalTimesAndReadBeatBounds() {
        double u = Math.exp(-1.0); // -ln(u) = 1.0
        FocusPacingEngine engine = new FocusPacingEngine(catalog, () -> u);

        // With hold_shape = 1.8 and f0 = 0.0: T = tauLow * (-ln u)^(1/k) / Gamma(1 + 1/k)
        PolicyCatalog.Defaults.Focus cfg = catalog.defaults().focus();
        double k = cfg.holdShape();
        double gammaFactor = FocusPacingEngine.gamma(1.0 + 1.0 / k);
        assertThat(k).isEqualTo(1.8);
        assertThat(FocusPacingEngine.gamma(2.0)).isCloseTo(1.0, within(1e-12));
        assertThat(FocusPacingEngine.gamma(1.5)).isCloseTo(Math.sqrt(Math.PI) / 2.0, within(1e-12));

        double lowHold = engine.sampleHoldInChatSec(0.0);
        assertThat(lowHold).isCloseTo(8.0 / gammaFactor, within(1e-6));

        // Monotonicity in focus0 and verify exact Weibull-decay cumulative hazard identity:
        // [Gamma(1 + 1/k) * Lambda_1(T)]^k == -ln(u)
        double midHold = engine.sampleHoldInChatSec(0.5);
        double highHold = engine.sampleHoldInChatSec(0.8);
        double fullHold = engine.sampleHoldInChatSec(1.0);
        assertThat(lowHold).isLessThan(midHold);
        assertThat(midHold).isLessThan(highHold);
        assertThat(highHold).isLessThan(fullHold);
        assertThat(fullHold).isLessThanOrEqualTo(240.0);

        double tauLow = cfg.lowFocusMeanHold().toMillis() / 1000.0;
        double tauHigh = cfg.highFocusMeanHold().toMillis() / 1000.0;
        double deltaTau = tauHigh - tauLow;
        double kd = Math.log(2.0) / (cfg.halfLife().toMillis() / 1000.0);
        double lambda1 = (1.0 / (kd * tauLow))
                * Math.log((tauLow * Math.exp(kd * highHold) + deltaTau * 0.8) / (tauLow + deltaTau * 0.8));
        assertThat(Math.pow(gammaFactor * lambda1, k)).isCloseTo(1.0, within(1e-6));

        // k = 1.0 reduces cleanly to exponential survival at f0 = 0 (T = tauLow * (-ln u) = 8.0s)
        PolicyCatalog k1Catalog = withFocusOverrides(catalog, 1.0, cfg.halfLife(), Duration.ofSeconds(240));
        FocusPacingEngine k1Engine = new FocusPacingEngine(k1Catalog, () -> u);
        assertThat(k1Engine.sampleHoldInChatSec(0.0)).isCloseTo(8.0, within(1e-6));
        double k1High = k1Engine.sampleHoldInChatSec(0.8);
        double k1Lambda1 = (1.0 / (kd * tauLow))
                * Math.log((tauLow * Math.exp(kd * k1High) + deltaTau * 0.8) / (tauLow + deltaTau * 0.8));
        assertThat(k1Lambda1).isCloseTo(1.0, within(1e-6));

        // Monotonicity in uniform draw U (smaller U -> longer survival)
        FocusPacingEngine p90Engine = new FocusPacingEngine(catalog, () -> 0.1);
        FocusPacingEngine p10Engine = new FocusPacingEngine(catalog, () -> 0.9);
        assertThat(p90Engine.sampleHoldInChatSec(0.5)).isGreaterThan(p10Engine.sampleHoldInChatSec(0.5));

        // Empirical constant-focus mean at f0 = 0 matches tauLow = 8.0s via Gamma(1 + 1/k) normalization
        double sum = 0.0;
        int n = 1000;
        for (int i = 0; i < n; i++) {
            double ui = (i + 0.5) / n;
            FocusPacingEngine sampleEngine = new FocusPacingEngine(catalog, () -> ui);
            sum += sampleEngine.sampleHoldInChatSec(0.0);
        }
        assertThat(sum / n).isCloseTo(8.0, within(0.15));

        // Overflow safety under extreme tail u = 1e-12 and fast half-life (kd * tauLow * eEff >> 1000)
        PolicyCatalog extremeCatalog = withFocusOverrides(catalog, 1.8, Duration.ofMillis(10), Duration.ofSeconds(100_000));
        FocusPacingEngine extremeTailEngine = new FocusPacingEngine(extremeCatalog, () -> 1e-12);
        double extremeHold = extremeTailEngine.sampleHoldInChatSec(1.0);
        assertThat(extremeHold).isFinite().isPositive().isLessThanOrEqualTo(100_000.0);

        // Offline linger scales smoothly with focus and clamps to [minOffline, maxOffline]
        double lowOff = engine.sampleOfflineDelaySec(0.0);
        double highOff = engine.sampleOfflineDelaySec(1.0);
        assertThat(lowOff).isCloseTo(10.0, within(1e-6));
        assertThat(highOff).isCloseTo(30.0, within(1e-6));

        // Char-scaled in-chat read/think beat: clamp(1.2 + max(0, unreadChars) / 35.0, 1.2, 4.5)
        assertThat(engine.computeInChatReadBeatSec(-10)).isCloseTo(1.2, within(1e-9));
        assertThat(engine.computeInChatReadBeatSec(0)).isCloseTo(1.2, within(1e-9));
        assertThat(engine.computeInChatReadBeatSec(35)).isCloseTo(2.2, within(1e-9));
        assertThat(engine.computeInChatReadBeatSec(500)).isCloseTo(4.5, within(1e-9));
    }

    private static PolicyCatalog withFocusOverrides(
            PolicyCatalog base, double holdShape, Duration halfLife, Duration maxHold) {
        PolicyCatalog.Defaults d = base.defaults();
        PolicyCatalog.Defaults.Focus f = d.focus();
        PolicyCatalog.Defaults.Focus updatedFocus = new PolicyCatalog.Defaults.Focus(
                halfLife,
                f.peerMessageBoost(),
                f.ackBoost(),
                f.inChatReconcileFocus(),
                f.pickupExponent(),
                f.warmMinDelay(),
                f.warmMaxDelay(),
                f.highFocusMeanHold(),
                f.lowFocusMeanHold(),
                maxHold,
                f.lowFocusMeanOffline(),
                f.highFocusMeanOffline(),
                f.minOffline(),
                f.maxOffline(),
                f.earlyReadHeadroom(),
                holdShape,
                f.readBeatMin(),
                f.readBeatMax(),
                f.readBeatCps());
        return new PolicyCatalog(
                d.withFocus(updatedFocus),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
    }
}
