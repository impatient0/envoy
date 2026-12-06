package com.impatient0.envoy.pacing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.impatient0.envoy.pacing.PacingEcdfMath.EcdfPoint;
import com.impatient0.envoy.pacing.PacingEcdfMath.QuantileSummary;
import java.util.List;
import org.junit.jupiter.api.Test;

class PacingEcdfMathTest {

    @Test
    void computesExactKsDistanceIncludingTiesAndDisjointSamples() {
        double[] a = {10.0, 20.0, 20.0, 40.0};
        double[] b = {10.0, 20.0, 20.0, 40.0};
        assertThat(PacingEcdfMath.ksDistance(a, b)).isCloseTo(0.0, within(1e-12));

        double[] c = {1.0, 2.0, 3.0};
        double[] d = {10.0, 20.0, 30.0};
        assertThat(PacingEcdfMath.ksDistance(c, d)).isCloseTo(1.0, within(1e-12));

        // Ties at 5.0: F_x(5) = 2/3, F_y(5) = 1/3 -> diff = 1/3
        double[] x = {5.0, 5.0, 10.0};
        double[] y = {5.0, 10.0, 10.0};
        assertThat(PacingEcdfMath.ksDistance(x, y)).isCloseTo(1.0 / 3.0, within(1e-12));
    }

    @Test
    void computesExactLog10Wasserstein1AndLoss() {
        double[] a = {10.0};
        double[] b = {100.0};
        // log10(10)=1, log10(100)=2 -> integrated |F_a - F_b| dx = 1.0
        assertThat(PacingEcdfMath.log10Wasserstein1(a, b)).isCloseTo(1.0, within(1e-12));

        // Below 1s clamped to log10(max(1, t)) = 0
        assertThat(PacingEcdfMath.log10Wasserstein1(new double[] {0.2}, new double[] {0.8}))
                .isCloseTo(0.0, within(1e-12));

        double loss = PacingEcdfMath.computeLoss(0.4, 1.0, 0.5);
        assertThat(loss).isCloseTo(0.4 + 0.15 + 0.005, within(1e-12));
    }

    @Test
    void computesQuantilesAndDownsampledMonotonicEcdfPoints() {
        double[] vals = new double[500];
        for (int i = 0; i < vals.length; i++) {
            vals[i] = i + 1;
        }
        QuantileSummary q = PacingEcdfMath.quantiles(vals);
        assertThat(q.count()).isEqualTo(500);
        assertThat(q.p10()).isLessThan(q.p25());
        assertThat(q.p25()).isLessThan(q.p50());
        assertThat(q.p50()).isLessThan(q.p75());
        assertThat(q.p75()).isLessThan(q.p90());

        List<EcdfPoint> ecdf = PacingEcdfMath.ecdfPoints(vals, 100);
        assertThat(ecdf).hasSizeLessThanOrEqualTo(100);
        assertThat(ecdf.getFirst().tSec()).isEqualTo(1.0);
        assertThat(ecdf.getLast().tSec()).isEqualTo(500.0);
        assertThat(ecdf.getLast().cdf()).isCloseTo(1.0, within(1e-12));
        for (int i = 1; i < ecdf.size(); i++) {
            assertThat(ecdf.get(i).tSec()).isGreaterThanOrEqualTo(ecdf.get(i - 1).tSec());
            assertThat(ecdf.get(i).cdf()).isGreaterThan(ecdf.get(i - 1).cdf());
        }
    }
}
