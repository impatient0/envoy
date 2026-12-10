package com.impatient0.envoy.eval;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleMetrics;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic A/B comparison report across 1+ {@link ReplayReport}s (ADR 0014 §4).
 * Computes signed deltas against the baseline arm (Arm 0) and distance-to-owner-baseline metrics
 * with zero LLM-as-judge calls.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayDiffReport(
        @JsonProperty("baseline_arm_id") String baselineArmId,
        @JsonProperty("owner_baseline") StyleMetrics ownerBaseline,
        @JsonProperty("alignment_warnings") List<String> alignmentWarnings,
        @JsonProperty("arms") List<ArmSummary> arms) {

    public ReplayDiffReport {
        alignmentWarnings = alignmentWarnings == null ? List.of() : List.copyOf(alignmentWarnings);
        arms = arms == null ? List.of() : List.copyOf(arms);
    }

    public static ReplayDiffReport compare(List<ReplayReport> reports) {
        return compare(reports, List.of());
    }

    public static ReplayDiffReport compare(List<ReplayReport> reports, List<String> sourceLabels) {
        Objects.requireNonNull(reports, "reports must not be null");
        if (reports.isEmpty()) {
            throw new IllegalArgumentException("At least one ReplayReport is required");
        }
        List<String> labels = sourceLabels == null ? List.of() : sourceLabels;

        List<String> resolvedModels = new ArrayList<>(reports.size());
        List<String> resolvedEfforts = new ArrayList<>(reports.size());
        List<String> resolvedVariants = new ArrayList<>(reports.size());
        for (ReplayReport r : reports) {
            Objects.requireNonNull(r, "report entry must not be null");
            resolvedModels.add(resolveModel(r));
            resolvedEfforts.add(resolveReasoningEffort(r));
            resolvedVariants.add(r.promptVariant());
        }

        boolean sameModelAndEffort = new LinkedHashSet<>(resolvedModels).size() == 1
                && new LinkedHashSet<>(resolvedEfforts).size() == 1;
        boolean distinctVariants = new LinkedHashSet<>(resolvedVariants).size() == reports.size();

        List<String> armIds = new ArrayList<>(reports.size());
        Set<String> usedIds = new LinkedHashSet<>();
        for (int i = 0; i < reports.size(); i++) {
            String base;
            if (sameModelAndEffort && distinctVariants) {
                base = resolvedVariants.get(i);
            } else {
                String shortModel = shortenModelSlug(resolvedModels.get(i));
                String eff = resolvedEfforts.get(i);
                String var = resolvedVariants.get(i);
                base = shortModel + " (" + (eff == null ? "-" : eff) + " · " + var + ")";
            }
            String candidate = base;
            if (!usedIds.add(candidate)) {
                String src = i < labels.size() ? labels.get(i) : null;
                candidate = (src != null && !src.isBlank()) ? base + " [" + src + "]" : base + " #" + (i + 1);
                if (!usedIds.add(candidate)) {
                    candidate = base + " #" + (i + 1);
                    usedIds.add(candidate);
                }
            }
            armIds.add(candidate);
        }

        ReplayReport baseReport = reports.getFirst();
        StyleMetrics baseEnvoy = safeMetrics(baseReport.styleTells() == null ? null : baseReport.styleTells().envoy());
        StyleMetrics baseOwner = safeMetrics(
                baseReport.styleTells() == null ? null : baseReport.styleTells().historicalBaseline());
        TokenSummary baseTokens = safeTokens(baseReport.tokens());
        LatencyQuantiles baseLatency = safeLatency(baseReport.latencyMs());
        DistanceToOwner baseOwnerDist = DistanceToOwner.compute(baseEnvoy, baseOwner, null);

        List<String> warnings = checkAlignment(reports, armIds);
        List<ArmSummary> armSummaries = new ArrayList<>(reports.size());
        for (int i = 0; i < reports.size(); i++) {
            ReplayReport r = reports.get(i);
            StyleMetrics envoy = safeMetrics(r.styleTells() == null ? null : r.styleTells().envoy());
            StyleMetrics owner = safeMetrics(r.styleTells() == null ? null : r.styleTells().historicalBaseline());
            TokenSummary tokens = safeTokens(r.tokens());
            LatencyQuantiles latency = safeLatency(r.latencyMs());

            DeltaVsBaseline delta = DeltaVsBaseline.compute(
                    envoy, baseEnvoy, tokens, baseTokens, latency, baseLatency);
            DistanceToOwner dist = DistanceToOwner.compute(envoy, owner, baseOwnerDist);

            String srcLabel = i < labels.size() && labels.get(i) != null && !labels.get(i).isBlank()
                    ? labels.get(i)
                    : armIds.get(i);
            armSummaries.add(new ArmSummary(
                    armIds.get(i),
                    armIds.get(i),
                    srcLabel,
                    resolvedVariants.get(i),
                    resolvedModels.get(i),
                    resolvedEfforts.get(i),
                    r.dryRun(),
                    r.windowsSampled(),
                    r.totalTurns(),
                    tokens,
                    latency,
                    envoy,
                    owner,
                    delta,
                    dist));
        }

        return new ReplayDiffReport(armIds.getFirst(), baseOwner, warnings, armSummaries);
    }

    public String formatJson(JsonMapper mapper) {
        Objects.requireNonNull(mapper, "mapper must not be null");
        JsonMapper pretty = mapper.rebuild().enable(SerializationFeature.INDENT_OUTPUT).build();
        return pretty.writeValueAsString(this);
    }

    public String formatMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Envoy Offline Replay A/B Comparison (ADR 0014 §4)\n\n");
        sb.append("- **Baseline Arm:** `").append(baselineArmId).append("`\n");
        sb.append("- **Arms Compared:** ")
                .append(arms.stream().map(a -> "`" + a.armId() + "`").reduce((a, b) -> a + ", " + b).orElse("-"))
                .append('\n');
        if (!arms.isEmpty()) {
            ArmSummary first = arms.getFirst();
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Coverage (Arm 0):** %d windows | %d turns | dry_run=%s%n",
                    first.windowsSampled(),
                    first.totalTurns(),
                    first.dryRun()));
        }
        if (!alignmentWarnings.isEmpty()) {
            sb.append("\n> **Alignment Warnings:**\n");
            for (String w : alignmentWarnings) {
                sb.append("> - ").append(w).append('\n');
            }
        }
        sb.append('\n');

        sb.append("## Prefix Cache, Token, Cost & Latency Comparison (vs. Baseline Arm)\n\n");
        sb.append("| Metric |");
        for (ArmSummary arm : arms) {
            sb.append(' ').append(arm.armId()).append(" |");
        }
        sb.append('\n').append("| --- |");
        for (int i = 0; i < arms.size(); i++) {
            sb.append(" ---: |");
        }
        sb.append('\n');

        appendArmMetricRow(sb, "Input tokens", a -> formatIntWithDelta(
                a.tokens().totalInputTokens(), a.deltaVsBaseline().inputTokensDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Output tokens", a -> formatIntWithDelta(
                a.tokens().totalOutputTokens(), a.deltaVsBaseline().outputTokensDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Reasoning tokens", a -> formatIntWithDelta(
                a.tokens().totalReasoningTokens(), a.deltaVsBaseline().reasoningTokensDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Cache read tokens", a -> Long.toString(a.tokens().totalCacheReadInputTokens()));
        appendArmMetricRow(sb, "Cache hit ratio", a -> formatPctWithDelta(
                a.tokens().cacheHitRatio(), a.deltaVsBaseline().cacheHitRatioDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Total cost (USD)", a -> formatCostWithDelta(
                a.tokens().totalCostUsd(), a.deltaVsBaseline().costUsdDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Latency p50 (ms)", a -> formatLatencyWithDelta(
                a.latencyMs().p50Ms(), a.deltaVsBaseline().p50MsDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Latency p90 (ms)", a -> formatLatencyWithDelta(
                a.latencyMs().p90Ms(), a.deltaVsBaseline().p90MsDelta(), isBaseline(a)));
        appendArmMetricRow(sb, "Latency max (ms)", a -> formatLatencyIntWithDelta(
                a.latencyMs().maxMs(), a.deltaVsBaseline().maxMsDelta(), isBaseline(a)));
        sb.append('\n');

        sb.append("## Style Tells & Distance-to-Owner-Baseline\n\n");
        sb.append("| Metric | Historical Owner |");
        for (ArmSummary arm : arms) {
            sb.append(' ').append(arm.armId()).append(" |");
        }
        sb.append('\n').append("| --- | ---: |");
        for (int i = 0; i < arms.size(); i++) {
            sb.append(" ---: |");
        }
        sb.append('\n');

        appendOwnerComparisonRow(sb, "Em-dash (`—`) count",
                Integer.toString(ownerBaseline.emDashCount()),
                a -> formatIntWithDelta(a.envoyStyle().emDashCount(), a.deltaVsBaseline().emDashCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "Guillemet (`«`/`»`) count",
                Integer.toString(ownerBaseline.guillemetCount()),
                a -> formatIntWithDelta(a.envoyStyle().guillemetCount(), a.deltaVsBaseline().guillemetCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "Markdown tells (`**`, headers, bullets)",
                Integer.toString(ownerBaseline.markdownTellCount()),
                a -> formatIntWithDelta(a.envoyStyle().markdownTellCount(), a.deltaVsBaseline().markdownTellCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "Avg bubbles / turn",
                String.format(Locale.ROOT, "%.2f", ownerBaseline.avgBubblesPerTurn()),
                a -> formatDoubleWithOwnerDelta(
                        a.envoyStyle().avgBubblesPerTurn(),
                        a.deltaVsBaseline().avgBubblesPerTurnDelta(),
                        a.distanceToOwner().avgBubblesPerTurnError(),
                        a.distanceToOwner().avgBubblesPerTurnAbsErrorDelta(),
                        2,
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Avg chars / bubble",
                String.format(Locale.ROOT, "%.1f", ownerBaseline.avgCharsPerBubble()),
                a -> formatDoubleWithOwnerDelta(
                        a.envoyStyle().avgCharsPerBubble(),
                        a.deltaVsBaseline().avgCharsPerBubbleDelta(),
                        a.distanceToOwner().avgCharsPerBubbleError(),
                        a.distanceToOwner().avgCharsPerBubbleAbsErrorDelta(),
                        1,
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Trailing-period rate",
                formatPct(ownerBaseline.trailingPeriodRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().trailingPeriodRate(),
                        a.deltaVsBaseline().trailingPeriodRateDelta(),
                        a.distanceToOwner().trailingPeriodRateError(),
                        a.distanceToOwner().trailingPeriodRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Trailing-question rate",
                formatPct(ownerBaseline.trailingQuestionRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().trailingQuestionRate(),
                        a.deltaVsBaseline().trailingQuestionRateDelta(),
                        a.distanceToOwner().trailingQuestionRateError(),
                        a.distanceToOwner().trailingQuestionRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Lowercase rate",
                formatPct(ownerBaseline.lowercaseRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().lowercaseRate(),
                        a.deltaVsBaseline().lowercaseRateDelta(),
                        a.distanceToOwner().lowercaseRateError(),
                        a.distanceToOwner().lowercaseRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Emoji rate",
                formatPct(ownerBaseline.emojiRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().emojiRate(),
                        a.deltaVsBaseline().emojiRateDelta(),
                        a.distanceToOwner().emojiRateError(),
                        a.distanceToOwner().emojiRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "Short-backchannel rate",
                formatPct(ownerBaseline.shortBackchannelRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().shortBackchannelRate(),
                        a.deltaVsBaseline().shortBackchannelRateDelta(),
                        a.distanceToOwner().shortBackchannelRateError(),
                        a.distanceToOwner().shortBackchannelRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "`noop` rate",
                formatPct(ownerBaseline.noopRate()),
                a -> formatPctWithOwnerDelta(
                        a.envoyStyle().noopRate(),
                        a.deltaVsBaseline().noopRateDelta(),
                        a.distanceToOwner().noopRateError(),
                        a.distanceToOwner().noopRateAbsErrorDelta(),
                        isBaseline(a)));
        appendOwnerComparisonRow(sb, "`reply_to_msg_id` count",
                Integer.toString(ownerBaseline.replyToMsgIdCount()),
                a -> formatIntWithDelta(a.envoyStyle().replyToMsgIdCount(), a.deltaVsBaseline().replyToMsgIdCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "`send_reaction` count",
                Integer.toString(ownerBaseline.sendReactionCount()),
                a -> formatIntWithDelta(a.envoyStyle().sendReactionCount(), a.deltaVsBaseline().sendReactionCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "`send_sticker` count",
                Integer.toString(ownerBaseline.sendStickerCount()),
                a -> formatIntWithDelta(a.envoyStyle().sendStickerCount(), a.deltaVsBaseline().sendStickerCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "Invalid sticker ID attempts",
                Integer.toString(ownerBaseline.invalidStickerIdCount()),
                a -> formatIntWithDelta(a.envoyStyle().invalidStickerIdCount(), a.deltaVsBaseline().invalidStickerIdCountDelta(), isBaseline(a)));
        appendOwnerComparisonRow(sb, "Mean rate abs error vs. owner",
                "0.00pp",
                a -> String.format(
                        Locale.ROOT,
                        "%.2fpp%s",
                        a.distanceToOwner().meanRateAbsError() * 100.0,
                        isBaseline(a)
                                ? ""
                                : String.format(
                                        Locale.ROOT,
                                        " (%+.2fpp)",
                                        a.distanceToOwner().meanRateAbsErrorDeltaVsBaseline() * 100.0)));

        return sb.toString();
    }

    private boolean isBaseline(ArmSummary arm) {
        return !arms.isEmpty() && arms.getFirst().armId().equals(arm.armId());
    }

    private void appendArmMetricRow(
            StringBuilder sb, String label, java.util.function.Function<ArmSummary, String> cellFn) {
        sb.append("| ").append(label).append(" |");
        for (ArmSummary arm : arms) {
            sb.append(' ').append(cellFn.apply(arm)).append(" |");
        }
        sb.append('\n');
    }

    private void appendOwnerComparisonRow(
            StringBuilder sb,
            String label,
            String ownerVal,
            java.util.function.Function<ArmSummary, String> cellFn) {
        sb.append("| ").append(label).append(" | ").append(ownerVal).append(" |");
        for (ArmSummary arm : arms) {
            sb.append(' ').append(cellFn.apply(arm)).append(" |");
        }
        sb.append('\n');
    }

    private static List<String> checkAlignment(List<ReplayReport> reports, List<String> armIds) {
        if (reports.size() <= 1) {
            return List.of();
        }
        List<String> warnings = new ArrayList<>();
        ReplayReport base = reports.getFirst();
        List<String> baseWinKeys = windowKeys(base.windows());
        for (int i = 1; i < reports.size(); i++) {
            ReplayReport other = reports.get(i);
            String armId = armIds.get(i);
            if (other.windowsSampled() != base.windowsSampled() || other.totalTurns() != base.totalTurns()) {
                warnings.add(String.format(
                        Locale.ROOT,
                        "Arm '%s' has %d windows / %d turns vs baseline '%s' %d windows / %d turns.",
                        armId,
                        other.windowsSampled(),
                        other.totalTurns(),
                        armIds.getFirst(),
                        base.windowsSampled(),
                        base.totalTurns()));
            } else if (!windowKeys(other.windows()).equals(baseWinKeys)) {
                warnings.add("Arm '" + armId + "' sampled different (chat_id, window_index) windows than '" + armIds.getFirst() + "'.");
            }
        }
        return warnings;
    }

    private static List<String> windowKeys(List<WindowSummary> windows) {
        return windows.stream().map(w -> w.chatId() + "#" + w.windowIndex()).toList();
    }

    static String resolveModel(ReplayReport report) {
        if (report.modelOverride() != null && !report.modelOverride().isBlank()) {
            return report.modelOverride().strip();
        }
        if (!report.windows().isEmpty()) {
            String m = report.windows().getFirst().model();
            if (m != null && !m.isBlank()) {
                return m.strip();
            }
        }
        return "default";
    }

    static String resolveReasoningEffort(ReplayReport report) {
        if (report.reasoningEffortOverride() != null && !report.reasoningEffortOverride().isBlank()) {
            return report.reasoningEffortOverride().strip();
        }
        if (!report.windows().isEmpty()) {
            String r = report.windows().getFirst().reasoningEffort();
            if (r != null && !r.isBlank()) {
                return r.strip();
            }
        }
        return null;
    }

    static String shortenModelSlug(String model) {
        if (model == null || model.isBlank()) {
            return "default";
        }
        int slash = model.lastIndexOf('/');
        String s = slash >= 0 && slash + 1 < model.length() ? model.substring(slash + 1) : model;
        int colon = s.lastIndexOf(':');
        return colon >= 0 && colon + 1 < s.length() ? s.substring(colon + 1) : s;
    }

    private static StyleMetrics safeMetrics(StyleMetrics m) {
        return m == null ? StyleMetrics.empty() : m;
    }

    private static TokenSummary safeTokens(TokenSummary t) {
        return t == null ? new TokenSummary(0L, 0L, 0L, 0L, 0L, 0.0, null, null) : t;
    }

    private static LatencyQuantiles safeLatency(LatencyQuantiles l) {
        return l == null ? new LatencyQuantiles(0, null, null, null) : l;
    }

    private static String formatIntWithDelta(long value, long delta, boolean baseline) {
        if (baseline) {
            return Long.toString(value);
        }
        return value + " (" + (delta >= 0 ? "+" : "") + delta + ")";
    }

    private static String formatPct(double rate) {
        return String.format(Locale.ROOT, "%.2f%%", rate * 100.0);
    }

    private static String formatPctWithDelta(double rate, double delta, boolean baseline) {
        if (baseline) {
            return formatPct(rate);
        }
        return String.format(Locale.ROOT, "%.2f%% (%+.2fpp)", rate * 100.0, delta * 100.0);
    }

    private static String formatCostWithDelta(Double cost, Double delta, boolean baseline) {
        if (cost == null) {
            return "-";
        }
        String base = String.format(Locale.ROOT, "$%.6f", cost);
        if (baseline || delta == null) {
            return base;
        }
        String sign = delta >= 0 ? "+$" : "-$";
        return base + String.format(Locale.ROOT, " (%s%.6f)", sign, Math.abs(delta));
    }

    private static String formatLatencyWithDelta(Double ms, Double delta, boolean baseline) {
        if (ms == null) {
            return "-";
        }
        String base = String.format(Locale.ROOT, "%.1f", ms);
        if (baseline || delta == null) {
            return base;
        }
        return base + String.format(Locale.ROOT, " (%+.1f)", delta);
    }

    private static String formatLatencyIntWithDelta(Long ms, Long delta, boolean baseline) {
        if (ms == null) {
            return "-";
        }
        String base = Long.toString(ms);
        if (baseline || delta == null) {
            return base;
        }
        return base + " (" + (delta >= 0 ? "+" : "") + delta + ")";
    }

    private static String formatDoubleWithOwnerDelta(
            double val, double armDelta, double ownerErr, double absErrDelta, int decimals, boolean baseline) {
        String fmt = "%." + decimals + "f";
        String valStr = String.format(Locale.ROOT, fmt, val);
        if (baseline) {
            return valStr + String.format(Locale.ROOT, " [err %+" + decimals + "f]", ownerErr).replace("[err +", "[err +");
        }
        String deltaStr = String.format(Locale.ROOT, "%+" + "." + decimals + "f", armDelta);
        String errDeltaStr = String.format(Locale.ROOT, "%+" + "." + decimals + "f", absErrDelta);
        return valStr + " (" + deltaStr + " | Δ|err| " + errDeltaStr + ")";
    }

    private static String formatPctWithOwnerDelta(
            double val, double armDelta, double ownerErr, double absErrDelta, boolean baseline) {
        String valStr = formatPct(val);
        if (baseline) {
            return valStr + String.format(Locale.ROOT, " [err %+.1fpp]", ownerErr * 100.0);
        }
        return String.format(
                Locale.ROOT,
                "%s (%+.1fpp | Δ|err| %+.1fpp)",
                valStr,
                armDelta * 100.0,
                absErrDelta * 100.0);
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    public record ArmSummary(
            @JsonProperty("arm_id") String armId,
            @JsonProperty("label") String label,
            @JsonProperty("source_label") String sourceLabel,
            @JsonProperty("prompt_variant") String promptVariant,
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") String reasoningEffort,
            @JsonProperty("dry_run") boolean dryRun,
            @JsonProperty("windows_sampled") int windowsSampled,
            @JsonProperty("total_turns") int totalTurns,
            @JsonProperty("tokens") TokenSummary tokens,
            @JsonProperty("latency_ms") LatencyQuantiles latencyMs,
            @JsonProperty("envoy_style") StyleMetrics envoyStyle,
            @JsonProperty("owner_baseline") StyleMetrics ownerBaseline,
            @JsonProperty("delta_vs_baseline") DeltaVsBaseline deltaVsBaseline,
            @JsonProperty("distance_to_owner") DistanceToOwner distanceToOwner) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeltaVsBaseline(
            @JsonProperty("em_dash_count_delta") int emDashCountDelta,
            @JsonProperty("guillemet_count_delta") int guillemetCountDelta,
            @JsonProperty("markdown_tell_count_delta") int markdownTellCountDelta,
            @JsonProperty("avg_bubbles_per_turn_delta") double avgBubblesPerTurnDelta,
            @JsonProperty("avg_chars_per_bubble_delta") double avgCharsPerBubbleDelta,
            @JsonProperty("trailing_period_rate_delta") double trailingPeriodRateDelta,
            @JsonProperty("trailing_question_rate_delta") double trailingQuestionRateDelta,
            @JsonProperty("lowercase_rate_delta") double lowercaseRateDelta,
            @JsonProperty("emoji_rate_delta") double emojiRateDelta,
            @JsonProperty("short_backchannel_rate_delta") double shortBackchannelRateDelta,
            @JsonProperty("noop_rate_delta") double noopRateDelta,
            @JsonProperty("reply_to_msg_id_count_delta") int replyToMsgIdCountDelta,
            @JsonProperty("send_reaction_count_delta") int sendReactionCountDelta,
            @JsonProperty("send_sticker_count_delta") int sendStickerCountDelta,
            @JsonProperty("invalid_sticker_id_count_delta") int invalidStickerIdCountDelta,
            @JsonProperty("cache_hit_ratio_delta") double cacheHitRatioDelta,
            @JsonProperty("total_input_tokens_delta") long inputTokensDelta,
            @JsonProperty("total_output_tokens_delta") long outputTokensDelta,
            @JsonProperty("total_reasoning_tokens_delta") long reasoningTokensDelta,
            @JsonProperty("total_cost_usd_delta") Double costUsdDelta,
            @JsonProperty("p50_ms_delta") Double p50MsDelta,
            @JsonProperty("p90_ms_delta") Double p90MsDelta,
            @JsonProperty("max_ms_delta") Long maxMsDelta) {

        static DeltaVsBaseline compute(
                StyleMetrics arm,
                StyleMetrics base,
                TokenSummary armTok,
                TokenSummary baseTok,
                LatencyQuantiles armLat,
                LatencyQuantiles baseLat) {
            Double costDelta = (armTok.totalCostUsd() != null && baseTok.totalCostUsd() != null)
                    ? armTok.totalCostUsd() - baseTok.totalCostUsd()
                    : null;
            Double p50Delta = (armLat.p50Ms() != null && baseLat.p50Ms() != null)
                    ? round4(armLat.p50Ms() - baseLat.p50Ms())
                    : null;
            Double p90Delta = (armLat.p90Ms() != null && baseLat.p90Ms() != null)
                    ? round4(armLat.p90Ms() - baseLat.p90Ms())
                    : null;
            Long maxDelta = (armLat.maxMs() != null && baseLat.maxMs() != null)
                    ? armLat.maxMs() - baseLat.maxMs()
                    : null;
            return new DeltaVsBaseline(
                    arm.emDashCount() - base.emDashCount(),
                    arm.guillemetCount() - base.guillemetCount(),
                    arm.markdownTellCount() - base.markdownTellCount(),
                    round4(arm.avgBubblesPerTurn() - base.avgBubblesPerTurn()),
                    round4(arm.avgCharsPerBubble() - base.avgCharsPerBubble()),
                    round4(arm.trailingPeriodRate() - base.trailingPeriodRate()),
                    round4(arm.trailingQuestionRate() - base.trailingQuestionRate()),
                    round4(arm.lowercaseRate() - base.lowercaseRate()),
                    round4(arm.emojiRate() - base.emojiRate()),
                    round4(arm.shortBackchannelRate() - base.shortBackchannelRate()),
                    round4(arm.noopRate() - base.noopRate()),
                    arm.replyToMsgIdCount() - base.replyToMsgIdCount(),
                    arm.sendReactionCount() - base.sendReactionCount(),
                    arm.sendStickerCount() - base.sendStickerCount(),
                    arm.invalidStickerIdCount() - base.invalidStickerIdCount(),
                    round4(armTok.cacheHitRatio() - baseTok.cacheHitRatio()),
                    armTok.totalInputTokens() - baseTok.totalInputTokens(),
                    armTok.totalOutputTokens() - baseTok.totalOutputTokens(),
                    armTok.totalReasoningTokens() - baseTok.totalReasoningTokens(),
                    costDelta,
                    p50Delta,
                    p90Delta,
                    maxDelta);
        }
    }

    public record DistanceToOwner(
            @JsonProperty("avg_bubbles_per_turn_error") double avgBubblesPerTurnError,
            @JsonProperty("avg_bubbles_per_turn_abs_error_delta") double avgBubblesPerTurnAbsErrorDelta,
            @JsonProperty("avg_chars_per_bubble_error") double avgCharsPerBubbleError,
            @JsonProperty("avg_chars_per_bubble_abs_error_delta") double avgCharsPerBubbleAbsErrorDelta,
            @JsonProperty("trailing_period_rate_error") double trailingPeriodRateError,
            @JsonProperty("trailing_period_rate_abs_error_delta") double trailingPeriodRateAbsErrorDelta,
            @JsonProperty("trailing_question_rate_error") double trailingQuestionRateError,
            @JsonProperty("trailing_question_rate_abs_error_delta") double trailingQuestionRateAbsErrorDelta,
            @JsonProperty("lowercase_rate_error") double lowercaseRateError,
            @JsonProperty("lowercase_rate_abs_error_delta") double lowercaseRateAbsErrorDelta,
            @JsonProperty("emoji_rate_error") double emojiRateError,
            @JsonProperty("emoji_rate_abs_error_delta") double emojiRateAbsErrorDelta,
            @JsonProperty("short_backchannel_rate_error") double shortBackchannelRateError,
            @JsonProperty("short_backchannel_rate_abs_error_delta") double shortBackchannelRateAbsErrorDelta,
            @JsonProperty("noop_rate_error") double noopRateError,
            @JsonProperty("noop_rate_abs_error_delta") double noopRateAbsErrorDelta,
            @JsonProperty("reply_to_msg_id_count_error") int replyToMsgIdCountError,
            @JsonProperty("send_reaction_count_error") int sendReactionCountError,
            @JsonProperty("send_sticker_count_error") int sendStickerCountError,
            @JsonProperty("invalid_sticker_id_count_error") int invalidStickerIdCountError,
            @JsonProperty("mean_rate_abs_error") double meanRateAbsError,
            @JsonProperty("mean_rate_abs_error_delta_vs_baseline") double meanRateAbsErrorDeltaVsBaseline) {

        static DistanceToOwner compute(StyleMetrics arm, StyleMetrics owner, DistanceToOwner baseDistance) {
            double bErr = round4(arm.avgBubblesPerTurn() - owner.avgBubblesPerTurn());
            double cErr = round4(arm.avgCharsPerBubble() - owner.avgCharsPerBubble());
            double tpErr = round4(arm.trailingPeriodRate() - owner.trailingPeriodRate());
            double tqErr = round4(arm.trailingQuestionRate() - owner.trailingQuestionRate());
            double lcErr = round4(arm.lowercaseRate() - owner.lowercaseRate());
            double emErr = round4(arm.emojiRate() - owner.emojiRate());
            double sbErr = round4(arm.shortBackchannelRate() - owner.shortBackchannelRate());
            double npErr = round4(arm.noopRate() - owner.noopRate());

            double meanRateAbs = round4((Math.abs(tpErr)
                    + Math.abs(tqErr)
                    + Math.abs(lcErr)
                    + Math.abs(emErr)
                    + Math.abs(sbErr)
                    + Math.abs(npErr)) / 6.0);

            double bAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(bErr) - Math.abs(baseDistance.avgBubblesPerTurnError()));
            double cAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(cErr) - Math.abs(baseDistance.avgCharsPerBubbleError()));
            double tpAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(tpErr) - Math.abs(baseDistance.trailingPeriodRateError()));
            double tqAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(tqErr) - Math.abs(baseDistance.trailingQuestionRateError()));
            double lcAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(lcErr) - Math.abs(baseDistance.lowercaseRateError()));
            double emAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(emErr) - Math.abs(baseDistance.emojiRateError()));
            double sbAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(sbErr) - Math.abs(baseDistance.shortBackchannelRateError()));
            double npAbsDelta = baseDistance == null ? 0.0 : round4(Math.abs(npErr) - Math.abs(baseDistance.noopRateError()));
            double meanAbsDelta = baseDistance == null ? 0.0 : round4(meanRateAbs - baseDistance.meanRateAbsError());

            return new DistanceToOwner(
                    bErr,
                    bAbsDelta,
                    cErr,
                    cAbsDelta,
                    tpErr,
                    tpAbsDelta,
                    tqErr,
                    tqAbsDelta,
                    lcErr,
                    lcAbsDelta,
                    emErr,
                    emAbsDelta,
                    sbErr,
                    sbAbsDelta,
                    npErr,
                    npAbsDelta,
                    arm.replyToMsgIdCount() - owner.replyToMsgIdCount(),
                    arm.sendReactionCount() - owner.sendReactionCount(),
                    arm.sendStickerCount() - owner.sendStickerCount(),
                    arm.invalidStickerIdCount() - owner.invalidStickerIdCount(),
                    meanRateAbs,
                    meanAbsDelta);
        }
    }
}
