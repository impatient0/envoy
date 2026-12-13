package com.impatient0.envoy.pacing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.pacing.PacingEcdfMath.EcdfPoint;
import com.impatient0.envoy.pacing.PacingEcdfMath.QuantileSummary;
import com.impatient0.envoy.pacing.PacingMacroMapper.MacroProjection;
import com.impatient0.envoy.policy.PickupCurve;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalog.Defaults.Focus;
import com.impatient0.envoy.policy.PolicyCatalog.PolicyPatch;
import com.impatient0.envoy.policy.PolicyCatalog.FocusPatch;
import com.impatient0.envoy.policy.PolicyCatalog.PrimaryProfile;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.OfflinePacingSimulator;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.PooledSimulationResult;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

/**
 * Pure-Java deterministic preview-only Auto-Fit optimizer (ADR 0008 §3).
 * Uses Latin-hypercube + heuristic seeding followed by bounded coordinate / Powell refinement
 * minimizing {@code KS + 0.15 * log10_W1 + 0.01 * anchor_L2} across pooled seeds without ever
 * mutating {@code policy_overrides} or the live {@link PolicyCatalog}.
 */
public final class PacingAutoFitService {

    public static final int DEFAULT_POOL_SEEDS = 8;
    public static final int MAX_EVALS_2D = 80;
    public static final int MAX_EVALS_4D = 150;
    public static final long HARD_WALL_CLOCK_MS = 5_000L;

    private static final double MIN_UPPER_DELAY_SEC = 14_400.0; // 4h
    private static final double MAX_UPPER_DELAY_SEC = 86_400.0; // 24h

    private final OfflinePacingSimulator simulator;

    public PacingAutoFitService(OfflinePacingSimulator simulator) {
        this.simulator = Objects.requireNonNull(simulator, "simulator must not be null");
    }

    public AutoFitResult autoFit(
            ScopeType scopeType,
            String scopeKey,
            PolicyCatalog baseCatalog,
            List<String> contactTags,
            TraceDataset cleanedDataset,
            double[] humanReplyDelaysSec,
            SimulationConfig baseSimConfig,
            int poolSeeds,
            boolean fitFocus) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        Objects.requireNonNull(scopeKey, "scopeKey must not be null");
        Objects.requireNonNull(baseCatalog, "baseCatalog must not be null");
        Objects.requireNonNull(cleanedDataset, "cleanedDataset must not be null");
        Objects.requireNonNull(baseSimConfig, "baseSimConfig must not be null");
        if (humanReplyDelaysSec == null || humanReplyDelaysSec.length == 0) {
            throw new IllegalArgumentException(
                    "No clean human reply pairs available in this window for auto-fit; try widening lookback_days");
        }
        if (scopeType == ScopeType.MODIFIER) {
            throw new IllegalArgumentException("Pacing workbench does not support scope_type 'modifier'");
        }
        if (poolSeeds <= 0) {
            throw new IllegalArgumentException("poolSeeds must be positive: " + poolSeeds);
        }

        FitProblem problem = FitProblem.create(
                scopeType,
                scopeKey,
                baseCatalog,
                contactTags,
                humanReplyDelaysSec,
                fitFocus);

        long startNs = System.nanoTime();
        long deadlineNs = startNs + HARD_WALL_CLOCK_MS * 1_000_000L;
        int maxEvals = problem.dim() == 2 ? MAX_EVALS_2D : MAX_EVALS_4D;

        Map<String, EvalOutcome> cache = new HashMap<>();
        EvalCounter counter = new EvalCounter(maxEvals, deadlineNs);

        // 1. Evaluate current configuration (baseline before fit)
        EvalOutcome baselineOutcome = evaluate(
                problem, problem.initialU(), cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
        EvalOutcome bestOutcome = baselineOutcome;

        // 2. Evaluate anchor point if distinct
        EvalOutcome anchorOutcome = evaluateIfBudget(
                problem, problem.anchorU(), cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
        if (anchorOutcome != null && anchorOutcome.loss() < bestOutcome.loss()) {
            bestOutcome = anchorOutcome;
        }

        // 3. Evaluate quantile-informed heuristic point if this problem optimizes pickup delays
        if (problem.optimizesDelays()) {
            double[] quantileGuess = problem.quantileHeuristicU(humanReplyDelaysSec);
            EvalOutcome guessOutcome = evaluateIfBudget(
                    problem, quantileGuess, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
            if (guessOutcome != null && guessOutcome.loss() < bestOutcome.loss()) {
                bestOutcome = guessOutcome;
            }
        }

        // 4. Deterministic Latin-Hypercube seeding
        int lhsSamples = problem.dim() == 2 ? 22 : 42;
        List<double[]> lhsPoints = generateLhsPoints(
                problem.dim(), lhsSamples, problem.optimizesDelays(), baseSimConfig.seed() ^ 0x9E3779B97F4A7C15L);
        for (double[] pt : lhsPoints) {
            EvalOutcome outcome = evaluateIfBudget(
                    problem, pt, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
            if (outcome == null) {
                break;
            }
            if (outcome.loss() < bestOutcome.loss()) {
                bestOutcome = outcome;
            }
        }

        // 5. Bounded coordinate / Powell pattern refinement
        boolean converged = false;
        double[] stepSizes = {0.20, 0.08, 0.03, 0.01};
        for (double step : stepSizes) {
            if (!counter.canContinue()) {
                break;
            }
            boolean improvedInPass = true;
            int innerLoops = 0;
            while (improvedInPass && innerLoops < 3 && counter.canContinue()) {
                improvedInPass = false;
                innerLoops++;
                double[] cycleStartU = bestOutcome.u().clone();
                double cycleStartLoss = bestOutcome.loss();

                for (int d = 0; d < problem.dim() && counter.canContinue(); d++) {
                    double[] bounds = problem.axisBounds(bestOutcome.u(), d);
                    double lo = bounds[0];
                    double hi = bounds[1];

                    double[] plusU = bestOutcome.u().clone();
                    plusU[d] = Math.min(hi, plusU[d] + step);
                    EvalOutcome plusOut = evaluateIfBudget(
                            problem, plusU, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
                    if (plusOut != null && plusOut.loss() + 1e-6 < bestOutcome.loss()) {
                        bestOutcome = plusOut;
                        improvedInPass = true;
                        // Extrapolate one extra step in improving direction
                        double[] extraU = bestOutcome.u().clone();
                        extraU[d] = Math.min(hi, extraU[d] + step);
                        EvalOutcome extraOut = evaluateIfBudget(
                                problem, extraU, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
                        if (extraOut != null && extraOut.loss() + 1e-6 < bestOutcome.loss()) {
                            bestOutcome = extraOut;
                        }
                        continue;
                    }

                    if (!counter.canContinue()) {
                        break;
                    }
                    double[] minusU = bestOutcome.u().clone();
                    minusU[d] = Math.max(lo, minusU[d] - step);
                    EvalOutcome minusOut = evaluateIfBudget(
                            problem, minusU, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
                    if (minusOut != null && minusOut.loss() + 1e-6 < bestOutcome.loss()) {
                        bestOutcome = minusOut;
                        improvedInPass = true;
                        double[] extraU = bestOutcome.u().clone();
                        extraU[d] = Math.max(lo, extraU[d] - step);
                        EvalOutcome extraOut = evaluateIfBudget(
                                problem, extraU, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
                        if (extraOut != null && extraOut.loss() + 1e-6 < bestOutcome.loss()) {
                            bestOutcome = extraOut;
                        }
                    }
                }

                // Powell conjugate pattern extrapolation
                if (counter.canContinue()) {
                    double[] dir = new double[problem.dim()];
                    double normSq = 0.0;
                    for (int d = 0; d < problem.dim(); d++) {
                        dir[d] = bestOutcome.u()[d] - cycleStartU[d];
                        normSq += dir[d] * dir[d];
                    }
                    if (normSq > 1e-6) {
                        for (double alpha : new double[] {0.5, 1.0}) {
                            if (!counter.canContinue()) {
                                break;
                            }
                            double[] extrapolated = problem.clampValid(addScaled(bestOutcome.u(), dir, alpha));
                            EvalOutcome extOut = evaluateIfBudget(
                                    problem,
                                    extrapolated,
                                    cleanedDataset,
                                    humanReplyDelaysSec,
                                    baseSimConfig,
                                    poolSeeds,
                                    cache,
                                    counter);
                            if (extOut != null && extOut.loss() + 1e-6 < bestOutcome.loss()) {
                                bestOutcome = extOut;
                                improvedInPass = true;
                            }
                        }
                    }
                }

                if (cycleStartLoss - bestOutcome.loss() < 1e-4 && step <= 0.03) {
                    converged = true;
                }
            }
        }
        if (!counter.timedOut() && counter.evals() < maxEvals) {
            converged = true;
        }

        long durationMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        return new AutoFitResult(
                bestOutcome.proposedOverrides(),
                bestOutcome.proposedMacros(),
                baselineOutcome.loss(),
                bestOutcome.loss(),
                counter.evals(),
                durationMs,
                converged,
                baselineOutcome.metrics(),
                bestOutcome.metrics(),
                bestOutcome.ecdfPoints());
    }

    private EvalOutcome evaluateIfBudget(
            FitProblem problem,
            double[] u,
            TraceDataset cleanedDataset,
            double[] humanReplyDelaysSec,
            SimulationConfig baseSimConfig,
            int poolSeeds,
            Map<String, EvalOutcome> cache,
            EvalCounter counter) {
        if (!counter.canContinue()) {
            return null;
        }
        return evaluate(problem, u, cleanedDataset, humanReplyDelaysSec, baseSimConfig, poolSeeds, cache, counter);
    }

    private EvalOutcome evaluate(
            FitProblem problem,
            double[] u,
            TraceDataset cleanedDataset,
            double[] humanReplyDelaysSec,
            SimulationConfig baseSimConfig,
            int poolSeeds,
            Map<String, EvalOutcome> cache,
            EvalCounter counter) {
        CandidateParams params = problem.decode(u);
        String key = params.cacheKey();
        EvalOutcome cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        counter.increment();

        PolicyCatalog candidateCatalog = problem.applyToCatalog(params);
        PooledSimulationResult pooled = simulator.simulatePooled(
                cleanedDataset, candidateCatalog, baseSimConfig, poolSeeds);

        double ks = PacingEcdfMath.ksDistance(pooled.replyDelaysSec(), humanReplyDelaysSec);
        double w1 = PacingEcdfMath.log10Wasserstein1(pooled.replyDelaysSec(), humanReplyDelaysSec);
        double anchorL2 = problem.anchorL2(params);
        double loss = PacingEcdfMath.computeLoss(ks, w1, anchorL2);

        PacingMetrics metrics = new PacingMetrics(
                pooled.simulatedTurns(),
                PacingEcdfMath.quantiles(pooled.replyDelaysSec()),
                ks,
                w1,
                loss,
                pooled.onlineDutyCycle(),
                pooled.inChatTurns(),
                pooled.warmTurns(),
                pooled.coldTurns(),
                pooled.quietClampedTurns());
        List<EcdfPoint> ecdf = PacingEcdfMath.ecdfPoints(
                pooled.replyDelaysSec(), PacingEcdfMath.DEFAULT_MAX_ECDF_POINTS);

        EvalOutcome outcome = new EvalOutcome(
                params.canonicalU(),
                params.proposedOverrides(),
                params.proposedMacros(),
                loss,
                metrics,
                ecdf);
        cache.put(key, outcome);
        return outcome;
    }

    private static List<double[]> generateLhsPoints(
            int dim, int count, boolean orderFirstTwo, long seed) {
        Random rng = new Random(seed);
        int[][] perms = new int[dim][count];
        for (int d = 0; d < dim; d++) {
            for (int i = 0; i < count; i++) {
                perms[d][i] = i;
            }
            for (int i = count - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                int tmp = perms[d][i];
                perms[d][i] = perms[d][j];
                perms[d][j] = tmp;
            }
        }
        List<double[]> points = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            double[] pt = new double[dim];
            for (int d = 0; d < dim; d++) {
                pt[d] = (perms[d][i] + rng.nextDouble()) / (double) count;
            }
            if (orderFirstTwo && dim >= 2 && pt[0] > pt[1]) {
                double tmp = pt[0];
                pt[0] = pt[1];
                pt[1] = tmp;
            }
            points.add(pt);
        }
        return points;
    }

    private static double[] addScaled(double[] base, double[] dir, double scale) {
        double[] out = new double[base.length];
        for (int i = 0; i < base.length; i++) {
            out[i] = base[i] + scale * dir[i];
        }
        return out;
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) {
            return 0.5;
        }
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static final class EvalCounter {
        private final int maxEvals;
        private final long deadlineNs;
        private int evals;

        EvalCounter(int maxEvals, long deadlineNs) {
            this.maxEvals = maxEvals;
            this.deadlineNs = deadlineNs;
        }

        boolean canContinue() {
            return evals < maxEvals && System.nanoTime() < deadlineNs;
        }

        boolean timedOut() {
            return System.nanoTime() >= deadlineNs;
        }

        void increment() {
            evals++;
        }

        int evals() {
            return evals;
        }
    }

    public record PacingMetrics(
            int simulatedTurns,
            QuantileSummary simulatedQuantiles,
            double ksDistance,
            double log10Wasserstein1,
            double loss,
            double onlineDutyCycle,
            int inChatTurns,
            int warmTurns,
            int coldTurns,
            int quietClampedTurns) {}

    public record AutoFitResult(
            Map<String, Object> proposedOverrides,
            MacroState proposedMacros,
            double baselineLoss,
            double fittedLoss,
            int evaluations,
            long durationMs,
            boolean converged,
            PacingMetrics beforeMetrics,
            PacingMetrics afterMetrics,
            List<EcdfPoint> ecdfAfter) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MacroState(
            @JsonProperty("engagement") double engagement,
            @JsonProperty("eagerness") double eagerness,
            @JsonProperty("custom_raw_mix") boolean customRawMix,
            @JsonProperty("cold_min_delay_sec") Double coldMinDelaySec,
            @JsonProperty("cold_max_delay_sec") Double coldMaxDelaySec) {}

    private record CandidateParams(
            double[] canonicalU,
            Duration minDelay,
            Duration maxDelay,
            double engagement,
            double eagerness,
            Map<String, Object> proposedOverrides,
            MacroState proposedMacros) {

        String cacheKey() {
            StringBuilder sb = new StringBuilder();
            if (minDelay != null && maxDelay != null) {
                sb.append(minDelay.toMillis()).append(':').append(maxDelay.toMillis()).append(':');
            }
            sb.append(Math.round(engagement * 100.0)).append(':').append(Math.round(eagerness * 100.0));
            return sb.toString();
        }
    }

    private record EvalOutcome(
            double[] u,
            Map<String, Object> proposedOverrides,
            MacroState proposedMacros,
            double loss,
            PacingMetrics metrics,
            List<EcdfPoint> ecdfPoints) {}

    private record FitProblem(
            ScopeType scopeType,
            String scopeKey,
            PolicyCatalog baseCatalog,
            int dim,
            boolean optimizesDelays,
            boolean optimizesFocus,
            double upperDelaySec,
            double[] initialU,
            double[] anchorU,
            double fixedMinDelaySec,
            double fixedMaxDelaySec,
            double fixedEngagement,
            double fixedEagerness,
            boolean fixedCustomRawMix,
            Duration maxHold) {

        static FitProblem create(
                ScopeType scopeType,
                String scopeKey,
                PolicyCatalog baseCatalog,
                List<String> contactTags,
                double[] humanReplyDelaysSec,
                boolean fitFocus) {
            Focus globalFocus = baseCatalog.defaults().focus();
            Duration maxHold = globalFocus.maxHold();
            MacroProjection globalProj = PacingMacroMapper.fromFocus(globalFocus);

            QuantileSummary humanQ = PacingEcdfMath.quantiles(humanReplyDelaysSec);
            double humanP90 = humanQ.p90() != null ? humanQ.p90() : 3_600.0;

            return switch (scopeType) {
                case DEFAULTS -> {
                    double[] initU = {globalProj.engagement() / 100.0, globalProj.eagerness() / 100.0};
                    double[] anchorU = {PacingMacroMapper.STOCK_MACRO / 100.0, PacingMacroMapper.STOCK_MACRO / 100.0};
                    yield new FitProblem(
                            scopeType,
                            scopeKey,
                            baseCatalog,
                            2,
                            false,
                            true,
                            MIN_UPPER_DELAY_SEC,
                            initU,
                            anchorU,
                            0.0,
                            0.0,
                            globalProj.engagement(),
                            globalProj.eagerness(),
                            globalProj.customRawMix(),
                            maxHold);
                }
                case PRIMARY_PROFILE -> {
                    PrimaryProfile profile = baseCatalog.primaryProfiles().get(scopeKey);
                    if (profile == null) {
                        throw new IllegalArgumentException("Unknown primary_profile: " + scopeKey);
                    }
                    double curMin = profile.pickupCurve().minDelay().toMillis() / 1000.0;
                    double curMax = profile.pickupCurve().maxDelay().toMillis() / 1000.0;
                    Focus curFocus = globalFocus.applyPatch(profile.focus());
                    MacroProjection curProj = PacingMacroMapper.fromFocus(curFocus);

                    double upperDelay = computeUpperDelay(curMax, humanP90);
                    double[] initU = {
                            delayToU(curMin, upperDelay),
                            delayToU(curMax, upperDelay),
                            curProj.engagement() / 100.0,
                            curProj.eagerness() / 100.0
                    };
                    double[] anchorU = {
                            delayToU(curMin, upperDelay),
                            delayToU(curMax, upperDelay),
                            globalProj.engagement() / 100.0,
                            globalProj.eagerness() / 100.0
                    };
                    yield new FitProblem(
                            scopeType,
                            scopeKey,
                            baseCatalog,
                            4,
                            true,
                            true,
                            upperDelay,
                            initU,
                            anchorU,
                            curMin,
                            curMax,
                            curProj.engagement(),
                            curProj.eagerness(),
                            curProj.customRawMix(),
                            maxHold);
                }
                case CHAT -> {
                    long chatId = Long.parseLong(scopeKey);
                    PolicyResolver resolver = PolicyResolver.forStaticCatalog(baseCatalog);
                    ResolvedPolicy current = resolver.resolve(chatId, contactTags);
                    // Resolve inherited defaults -> primary -> modifiers without chat overrides for anchor.
                    ResolvedPolicy inherited = resolver.resolve(-1L, contactTags);

                    double curMin = current.pickupCurve().minDelay().toMillis() / 1000.0;
                    double curMax = current.pickupCurve().maxDelay().toMillis() / 1000.0;
                    double inhMin = inherited.pickupCurve().minDelay().toMillis() / 1000.0;
                    double inhMax = inherited.pickupCurve().maxDelay().toMillis() / 1000.0;

                    MacroProjection curProj = PacingMacroMapper.fromFocus(current.focus());
                    MacroProjection inhProj = PacingMacroMapper.fromFocus(inherited.focus());

                    double upperDelay = computeUpperDelay(Math.max(curMax, inhMax), humanP90);
                    if (!fitFocus) {
                        double[] initU = {delayToU(curMin, upperDelay), delayToU(curMax, upperDelay)};
                        double[] anchorU = {delayToU(inhMin, upperDelay), delayToU(inhMax, upperDelay)};
                        yield new FitProblem(
                                scopeType,
                                scopeKey,
                                baseCatalog,
                                2,
                                true,
                                false,
                                upperDelay,
                                initU,
                                anchorU,
                                curMin,
                                curMax,
                                curProj.engagement(),
                                curProj.eagerness(),
                                curProj.customRawMix(),
                                maxHold);
                    }
                    double[] initU = {
                            delayToU(curMin, upperDelay),
                            delayToU(curMax, upperDelay),
                            curProj.engagement() / 100.0,
                            curProj.eagerness() / 100.0
                    };
                    double[] anchorU = {
                            delayToU(inhMin, upperDelay),
                            delayToU(inhMax, upperDelay),
                            inhProj.engagement() / 100.0,
                            inhProj.eagerness() / 100.0
                    };
                    yield new FitProblem(
                            scopeType,
                            scopeKey,
                            baseCatalog,
                            4,
                            true,
                            true,
                            upperDelay,
                            initU,
                            anchorU,
                            curMin,
                            curMax,
                            curProj.engagement(),
                            curProj.eagerness(),
                            curProj.customRawMix(),
                            maxHold);
                }
                case MODIFIER -> throw new IllegalArgumentException(
                        "Pacing workbench does not support scope_type 'modifier'");
            };
        }

        double[] clampValid(double[] u) {
            double[] out = new double[dim];
            for (int i = 0; i < dim; i++) {
                out[i] = clamp01(u[i]);
            }
            if (optimizesDelays && out[1] < out[0]) {
                out[1] = out[0];
            }
            return out;
        }

        double[] axisBounds(double[] currentU, int axis) {
            if (!optimizesDelays) {
                return new double[] {0.0, 1.0};
            }
            if (axis == 0) {
                return new double[] {0.0, currentU[1]};
            }
            if (axis == 1) {
                return new double[] {currentU[0], 1.0};
            }
            return new double[] {0.0, 1.0};
        }

        double[] quantileHeuristicU(double[] humanDelays) {
            QuantileSummary q = PacingEcdfMath.quantiles(humanDelays);
            double p10 = q.p10() != null ? q.p10() : 30.0;
            double p90 = q.p90() != null ? q.p90() : 600.0;
            double lo = Math.max(0.0, Math.min(p10, p90));
            double hi = Math.max(lo, p90);
            if (dim == 2) {
                return new double[] {delayToU(lo, upperDelaySec), delayToU(hi, upperDelaySec)};
            }
            return new double[] {
                    delayToU(lo, upperDelaySec),
                    delayToU(hi, upperDelaySec),
                    anchorU[2],
                    anchorU[3]
            };
        }

        CandidateParams decode(double[] rawU) {
            double[] u = clampValid(rawU);
            Map<String, Object> overrides = new LinkedHashMap<>();
            Duration minDelay = null;
            Duration maxDelay = null;
            Double coldMinSec = null;
            Double coldMaxSec = null;
            double engagement = fixedEngagement;
            double eagerness = fixedEagerness;

            if (optimizesDelays) {
                double rawMin = uToDelay(u[0], upperDelaySec);
                double rawMax = uToDelay(u[1], upperDelaySec);
                long minSec = Math.max(0L, Math.round(rawMin));
                long maxSec = Math.max(minSec, Math.round(rawMax));
                minDelay = Duration.ofSeconds(minSec);
                maxDelay = Duration.ofSeconds(maxSec);
                coldMinSec = (double) minSec;
                coldMaxSec = (double) maxSec;
                overrides.put("pickup_curve.min_delay", PacingMacroMapper.formatDuration(minDelay));
                overrides.put("pickup_curve.max_delay", PacingMacroMapper.formatDuration(maxDelay));
            } else if (scopeType != ScopeType.DEFAULTS) {
                coldMinSec = fixedMinDelaySec;
                coldMaxSec = fixedMaxDelaySec;
            }

            if (optimizesFocus) {
                int engIdx = optimizesDelays ? 2 : 0;
                int eagIdx = optimizesDelays ? 3 : 1;
                engagement = Math.round(u[engIdx] * 1000.0) / 10.0;
                eagerness = Math.round(u[eagIdx] * 1000.0) / 10.0;
                overrides.putAll(PacingMacroMapper.toCanonicalOverrides(engagement, eagerness, maxHold));
            }

            double[] canonicalU = new double[dim];
            if (optimizesDelays) {
                canonicalU[0] = delayToU(minDelay.toSeconds(), upperDelaySec);
                canonicalU[1] = delayToU(maxDelay.toSeconds(), upperDelaySec);
                if (optimizesFocus) {
                    canonicalU[2] = engagement / 100.0;
                    canonicalU[3] = eagerness / 100.0;
                }
            } else {
                canonicalU[0] = engagement / 100.0;
                canonicalU[1] = eagerness / 100.0;
            }

            MacroState macroState = new MacroState(
                    engagement,
                    eagerness,
                    !optimizesFocus && fixedCustomRawMix,
                    coldMinSec,
                    coldMaxSec);
            return new CandidateParams(
                    canonicalU,
                    minDelay,
                    maxDelay,
                    engagement,
                    eagerness,
                    Map.copyOf(overrides),
                    macroState);
        }

        double anchorL2(CandidateParams params) {
            double[] u = params.canonicalU();
            double sum = 0.0;
            for (int i = 0; i < dim; i++) {
                double diff = u[i] - anchorU[i];
                sum += diff * diff;
            }
            return sum;
        }

        PolicyCatalog applyToCatalog(CandidateParams params) {
            return switch (scopeType) {
                case DEFAULTS -> {
                    Focus nextFocus = PacingMacroMapper.applyMacros(
                            baseCatalog.defaults().focus(), params.engagement(), params.eagerness());
                    yield new PolicyCatalog(
                            baseCatalog.defaults().withFocus(nextFocus),
                            baseCatalog.toolpacks(),
                            baseCatalog.primaryProfiles(),
                            baseCatalog.modifiers(),
                            baseCatalog.chatOverrides());
                }
                case PRIMARY_PROFILE -> {
                    PrimaryProfile existing = baseCatalog.primaryProfiles().get(scopeKey);
                    PickupCurve nextCurve = new PickupCurve(
                            params.minDelay(),
                            params.maxDelay(),
                            existing.pickupCurve().urgencyMultiplier(),
                            existing.pickupCurve().availabilityWindows(),
                            existing.pickupCurve().allowEmergencyQuietHoursBypass());
                    FocusPatch nextFocusPatch = PacingMacroMapper.toFocusPatch(
                            params.engagement(), params.eagerness(), maxHold);
                    PrimaryProfile updated = new PrimaryProfile(
                            existing.name(),
                            existing.priority(),
                            existing.mode(),
                            existing.honchoSync(),
                            existing.allowedHonchoScopes(),
                            existing.toolpack(),
                            existing.model(),
                            existing.reasoningEffort(),
                            existing.cacheTtl(),
                            existing.sessionIdleTtl(),
                            existing.coldStartVoiceNotes(),
                            existing.instructions(),
                            nextCurve,
                            existing.mediaRules(),
                            existing.explicitAvailabilityWindows(),
                            existing.explicitAllowEmergencyQuietHoursBypass(),
                            existing.earlyReadBeforeLlm(),
                            existing.styleSampleTurns(),
                            existing.sttModel(),
                            existing.sttExtractTone(),
                            existing.visionSummaryModel(),
                            existing.initialHistoryBudgetTokens(),
                            existing.dynamicContextBudgetTokens(),
                            existing.typingPatience(),
                            existing.description(),
                            nextFocusPatch,
                            existing.takeoverCooldown(),
                            existing.styleProfile(),
                            existing.explicitStyleProfile());
                    Map<String, PrimaryProfile> nextProfiles = new LinkedHashMap<>(baseCatalog.primaryProfiles());
                    nextProfiles.put(scopeKey, updated);
                    yield new PolicyCatalog(
                            baseCatalog.defaults(),
                            baseCatalog.toolpacks(),
                            nextProfiles,
                            baseCatalog.modifiers(),
                            baseCatalog.chatOverrides());
                }
                case CHAT -> {
                    long chatId = Long.parseLong(scopeKey);
                    PolicyPatch existing = baseCatalog.chatOverrides().get(chatId);
                    PickupCurve.Patch existingCurve = existing != null ? existing.pickupCurve() : null;
                    PickupCurve.Patch nextCurve = new PickupCurve.Patch(
                            params.minDelay(),
                            params.maxDelay(),
                            existingCurve != null ? existingCurve.urgencyMultiplier() : null,
                            existingCurve != null ? existingCurve.availabilityWindows() : null,
                            existingCurve != null ? existingCurve.allowEmergencyQuietHoursBypass() : null);
                    FocusPatch nextFocusPatch = optimizesFocus
                            ? PacingMacroMapper.toFocusPatch(params.engagement(), params.eagerness(), maxHold)
                            : (existing != null ? existing.focus() : null);
                    PolicyPatch updated = existing == null
                            ? new PolicyPatch(
                                    null, null, null, null, null, null, null, null, null, null,
                                    nextCurve, null, null, null, null, null, null, null, null, null,
                                    nextFocusPatch, null, null)
                            : new PolicyPatch(
                                    existing.mode(),
                                    existing.honchoSync(),
                                    existing.allowedHonchoScopes(),
                                    existing.toolpack(),
                                    existing.model(),
                                    existing.reasoningEffort(),
                                    existing.cacheTtl(),
                                    existing.sessionIdleTtl(),
                                    existing.coldStartVoiceNotes(),
                                    existing.instructions(),
                                    nextCurve,
                                    existing.mediaRules(),
                                    existing.earlyReadBeforeLlm(),
                                    existing.styleSampleTurns(),
                                    existing.sttModel(),
                                    existing.sttExtractTone(),
                                    existing.visionSummaryModel(),
                                    existing.initialHistoryBudgetTokens(),
                                    existing.dynamicContextBudgetTokens(),
                                    existing.typingPatience(),
                                    nextFocusPatch,
                                    existing.takeoverCooldown(),
                                    existing.styleProfile());
                    Map<Long, PolicyPatch> nextChats = new LinkedHashMap<>(baseCatalog.chatOverrides());
                    nextChats.put(chatId, updated);
                    yield new PolicyCatalog(
                            baseCatalog.defaults(),
                            baseCatalog.toolpacks(),
                            baseCatalog.primaryProfiles(),
                            baseCatalog.modifiers(),
                            nextChats);
                }
                case MODIFIER -> throw new IllegalArgumentException(
                        "Pacing workbench does not support scope_type 'modifier'");
            };
        }

        private static double computeUpperDelay(double currentMaxDelaySec, double humanP90Sec) {
            double raw = Math.max(MIN_UPPER_DELAY_SEC, Math.max(currentMaxDelaySec * 2.0, humanP90Sec * 2.5));
            return Math.min(MAX_UPPER_DELAY_SEC, raw);
        }

        private static double delayToU(double sec, double upperSec) {
            return clamp01(Math.log1p(Math.max(0.0, sec)) / Math.log1p(upperSec));
        }

        private static double uToDelay(double u, double upperSec) {
            return Math.expm1(clamp01(u) * Math.log1p(upperSec));
        }
    }
}
