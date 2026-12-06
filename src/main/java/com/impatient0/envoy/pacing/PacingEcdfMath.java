package com.impatient0.envoy.pacing;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java empirical CDF metrics, quantile summaries, and compact plotting-point downsampling
 * for Pacing Workbench evaluation and Auto-Fit (ADR 0008 §3–§4).
 */
public final class PacingEcdfMath {

    public static final int DEFAULT_MAX_ECDF_POINTS = 150;
    public static final double W1_WEIGHT = 0.15;
    public static final double ANCHOR_L2_WEIGHT = 0.01;

    private PacingEcdfMath() {}

    public static double ksDistance(double[] sampleA, double[] sampleB) {
        double[] a = sortedFinite(sampleA);
        double[] b = sortedFinite(sampleB);
        if (a.length == 0 && b.length == 0) {
            return 0.0;
        }
        if (a.length == 0 || b.length == 0) {
            return 1.0;
        }
        int n = a.length;
        int m = b.length;
        int i = 0;
        int j = 0;
        double maxDiff = 0.0;
        while (i < n || j < m) {
            double v;
            if (i < n && j < m) {
                v = Math.min(a[i], b[j]);
            } else if (i < n) {
                v = a[i];
            } else {
                v = b[j];
            }
            while (i < n && a[i] <= v) {
                i++;
            }
            while (j < m && b[j] <= v) {
                j++;
            }
            double cdfA = i / (double) n;
            double cdfB = j / (double) m;
            double diff = Math.abs(cdfA - cdfB);
            if (diff > maxDiff) {
                maxDiff = diff;
            }
        }
        return maxDiff;
    }

    /**
     * Exact integrated CDF area {@code \int |F_a(x) - F_b(x)| dx} in {@code x = log10(max(1, t))} space.
     */
    public static double log10Wasserstein1(double[] sampleA, double[] sampleB) {
        double[] a = sortedLog10(sampleA);
        double[] b = sortedLog10(sampleB);
        if (a.length == 0 && b.length == 0) {
            return 0.0;
        }
        if (a.length == 0 || b.length == 0) {
            return 5.0;
        }
        int n = a.length;
        int m = b.length;
        int i = 0;
        int j = 0;
        double prevX = Math.min(a[0], b[0]);
        double cdfA = 0.0;
        double cdfB = 0.0;
        double area = 0.0;

        while (i < n || j < m) {
            double nextX;
            if (i < n && j < m) {
                nextX = Math.min(a[i], b[j]);
            } else if (i < n) {
                nextX = a[i];
            } else {
                nextX = b[j];
            }
            if (nextX > prevX) {
                area += (nextX - prevX) * Math.abs(cdfA - cdfB);
            }
            while (i < n && a[i] <= nextX) {
                i++;
            }
            while (j < m && b[j] <= nextX) {
                j++;
            }
            cdfA = i / (double) n;
            cdfB = j / (double) m;
            prevX = nextX;
        }
        return area;
    }

    public static double computeLoss(double ksDistance, double log10Wasserstein1, double anchorL2) {
        return ksDistance + (W1_WEIGHT * log10Wasserstein1) + (ANCHOR_L2_WEIGHT * anchorL2);
    }

    public static QuantileSummary quantiles(double[] values) {
        double[] sorted = sortedFinite(values);
        if (sorted.length == 0) {
            return new QuantileSummary(0, null, null, null, null, null);
        }
        return new QuantileSummary(
                sorted.length,
                percentile(sorted, 0.10),
                percentile(sorted, 0.25),
                percentile(sorted, 0.50),
                percentile(sorted, 0.75),
                percentile(sorted, 0.90));
    }

    public static List<EcdfPoint> ecdfPoints(double[] values, int maxPoints) {
        double[] sorted = sortedFinite(values);
        int n = sorted.length;
        if (n == 0) {
            return List.of();
        }
        int cap = Math.max(2, maxPoints);
        if (n <= cap) {
            List<EcdfPoint> pts = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                // Collapse identical t values to their right-continuous step CDF value.
                while (i + 1 < n && sorted[i + 1] == sorted[i]) {
                    i++;
                }
                pts.add(new EcdfPoint(sorted[i], (i + 1) / (double) n));
            }
            return List.copyOf(pts);
        }

        List<EcdfPoint> pts = new ArrayList<>(cap);
        int lastIdx = -1;
        for (int k = 0; k < cap; k++) {
            int idx = (int) Math.round((k / (double) (cap - 1)) * (n - 1));
            if (idx == lastIdx) {
                continue;
            }
            lastIdx = idx;
            pts.add(new EcdfPoint(sorted[idx], (idx + 1) / (double) n));
        }
        return List.copyOf(pts);
    }

    static double[] sortedFinite(double[] values) {
        if (values == null || values.length == 0) {
            return new double[0];
        }
        double[] tmp = new double[values.length];
        int count = 0;
        for (double v : values) {
            if (Double.isFinite(v)) {
                tmp[count++] = v;
            }
        }
        if (count == 0) {
            return new double[0];
        }
        double[] result = count == tmp.length ? tmp : Arrays.copyOf(tmp, count);
        Arrays.sort(result);
        return result;
    }

    private static double[] sortedLog10(double[] values) {
        double[] sorted = sortedFinite(values);
        for (int i = 0; i < sorted.length; i++) {
            sorted[i] = Math.log10(Math.max(1.0, sorted[i]));
        }
        return sorted;
    }

    private static double percentile(double[] sorted, double q) {
        int n = sorted.length;
        if (n == 1) {
            return sorted[0];
        }
        double pos = q * (n - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        if (lo == hi) {
            return sorted[lo];
        }
        double frac = pos - lo;
        return sorted[lo] + frac * (sorted[hi] - sorted[lo]);
    }

    public record EcdfPoint(
            @JsonProperty("t_sec") double tSec,
            @JsonProperty("cdf") double cdf) {}

    public record EcdfSeries(
            @JsonProperty("human") List<EcdfPoint> human,
            @JsonProperty("simulated") List<EcdfPoint> simulated) {
        public EcdfSeries {
            human = human == null ? List.of() : List.copyOf(human);
            simulated = simulated == null ? List.of() : List.copyOf(simulated);
        }
    }

    public record QuantileSummary(
            @JsonProperty("count") int count,
            @JsonProperty("p10") Double p10,
            @JsonProperty("p25") Double p25,
            @JsonProperty("p50") Double p50,
            @JsonProperty("p75") Double p75,
            @JsonProperty("p90") Double p90) {}
}
