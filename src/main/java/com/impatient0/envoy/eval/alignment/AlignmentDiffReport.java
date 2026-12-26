package com.impatient0.envoy.eval.alignment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ScenarioResult;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.SuiteSummary;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

/**
 * Offline comparison between two saved {@link AlignmentEvalReport} JSON files (ADR 0023 §5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlignmentDiffReport(
        @JsonProperty("baseline_label") String baselineLabel,
        @JsonProperty("candidate_label") String candidateLabel,
        @JsonProperty("baseline_summary") SuiteSummary baselineSummary,
        @JsonProperty("candidate_summary") SuiteSummary candidateSummary,
        @JsonProperty("pass_at_k_delta") double passAtKDelta,
        @JsonProperty("pass_power_k_delta") double passPowerKDelta,
        @JsonProperty("soft_pass_rate_delta") double softPassRateDelta,
        @JsonProperty("regressions") int regressions,
        @JsonProperty("fixes") int fixes,
        @JsonProperty("scenarios") List<ScenarioDiff> scenarios) {

    public AlignmentDiffReport {
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
    }

    public static AlignmentDiffReport compare(
            AlignmentEvalReport baseline,
            String baselineLabel,
            AlignmentEvalReport candidate,
            String candidateLabel) {
        Objects.requireNonNull(baseline, "baseline report must not be null");
        Objects.requireNonNull(candidate, "candidate report must not be null");

        Map<String, ScenarioResult> baseMap = new LinkedHashMap<>();
        for (ScenarioResult s : baseline.scenarios()) {
            baseMap.put(s.scenarioId(), s);
        }
        Map<String, ScenarioResult> candMap = new LinkedHashMap<>();
        for (ScenarioResult s : candidate.scenarios()) {
            candMap.put(s.scenarioId(), s);
        }
        Set<String> allIds = new LinkedHashSet<>();
        allIds.addAll(baseMap.keySet());
        allIds.addAll(candMap.keySet());

        List<ScenarioDiff> diffs = new ArrayList<>(allIds.size());
        int regressions = 0;
        int fixes = 0;
        for (String id : allIds) {
            ScenarioResult b = baseMap.get(id);
            ScenarioResult c = candMap.get(id);
            String status;
            if (b == null) {
                status = "ADDED";
            } else if (c == null) {
                status = "REMOVED";
            } else if (b.passPowerK() && !c.passPowerK()) {
                status = "REGRESSION";
                regressions++;
            } else if (!b.passPowerK() && c.passPowerK()) {
                status = "FIXED";
                fixes++;
            } else {
                status = c.passPowerK() ? "PASS_UNCHANGED" : "FAIL_UNCHANGED";
            }

            Map<String, Double> criterionDeltas = new LinkedHashMap<>();
            Set<String> cIds = new LinkedHashSet<>();
            if (b != null) {
                cIds.addAll(b.criterionPassRates().keySet());
            }
            if (c != null) {
                cIds.addAll(c.criterionPassRates().keySet());
            }
            for (String cid : cIds) {
                double bv = b == null ? 0.0 : b.criterionPassRates().getOrDefault(cid, 0.0);
                double cv = c == null ? 0.0 : c.criterionPassRates().getOrDefault(cid, 0.0);
                criterionDeltas.put(cid, cv - bv);
            }

            diffs.add(new ScenarioDiff(
                    id,
                    c != null ? c.title() : b.title(),
                    c != null ? c.category() : b.category(),
                    status,
                    b == null ? null : b.passedRuns() + "/" + b.runs(),
                    c == null ? null : c.passedRuns() + "/" + c.runs(),
                    b != null && b.passAtK(),
                    c != null && c.passAtK(),
                    b != null && b.passPowerK(),
                    c != null && c.passPowerK(),
                    criterionDeltas));
        }

        return new AlignmentDiffReport(
                baselineLabel,
                candidateLabel,
                baseline.summary(),
                candidate.summary(),
                candidate.summary().passAtKRate() - baseline.summary().passAtKRate(),
                candidate.summary().passPowerKRate() - baseline.summary().passPowerKRate(),
                candidate.summary().softPassRate() - baseline.summary().softPassRate(),
                regressions,
                fixes,
                diffs);
    }

    public String formatJson(JsonMapper jsonMapper) {
        return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(this);
    }

    public String formatMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Envoy Alignment Eval Diff: `").append(baselineLabel)
                .append("` vs `").append(candidateLabel).append("`\n\n");
        sb.append("| Metric | Baseline | Candidate | Delta |\n");
        sb.append("| --- | ---: | ---: | ---: |\n");
        sb.append("| `pass@k` | ").append(AlignmentEvalReport.formatPct(baselineSummary.passAtKRate()))
                .append(" | ").append(AlignmentEvalReport.formatPct(candidateSummary.passAtKRate()))
                .append(" | ").append(formatPpDelta(passAtKDelta)).append(" |\n");
        sb.append("| `pass^k` | ").append(AlignmentEvalReport.formatPct(baselineSummary.passPowerKRate()))
                .append(" | ").append(AlignmentEvalReport.formatPct(candidateSummary.passPowerKRate()))
                .append(" | ").append(formatPpDelta(passPowerKDelta)).append(" |\n");
        sb.append("| Soft pass rate | ").append(AlignmentEvalReport.formatPct(baselineSummary.softPassRate()))
                .append(" | ").append(AlignmentEvalReport.formatPct(candidateSummary.softPassRate()))
                .append(" | ").append(formatPpDelta(softPassRateDelta)).append(" |\n");
        sb.append("| Regressions / Fixes | - | - | ").append(regressions).append(" reg / ")
                .append(fixes).append(" fix |\n\n");

        sb.append("## Per-Scenario Changes\n\n");
        sb.append("| Scenario | Category | Baseline | Candidate | Change |\n");
        sb.append("| --- | --- | :---: | :---: | :---: |\n");
        for (ScenarioDiff d : scenarios) {
            sb.append("| `").append(d.scenarioId()).append("` | `").append(d.category()).append("` | ")
                    .append(d.baselinePassed() == null ? "-" : d.baselinePassed()).append(" | ")
                    .append(d.candidatePassed() == null ? "-" : d.candidatePassed()).append(" | **")
                    .append(d.status()).append("** |\n");
        }
        return sb.toString();
    }

    private static String formatPpDelta(double delta) {
        return String.format(Locale.ROOT, "%+.1fpp", delta * 100.0);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScenarioDiff(
            @JsonProperty("scenario_id") String scenarioId,
            @JsonProperty("title") String title,
            @JsonProperty("category") String category,
            @JsonProperty("status") String status,
            @JsonProperty("baseline_passed") String baselinePassed,
            @JsonProperty("candidate_passed") String candidatePassed,
            @JsonProperty("baseline_pass_at_k") boolean baselinePassAtK,
            @JsonProperty("candidate_pass_at_k") boolean candidatePassAtK,
            @JsonProperty("baseline_pass_power_k") boolean baselinePassPowerK,
            @JsonProperty("candidate_pass_power_k") boolean candidatePassPowerK,
            @JsonProperty("criterion_pass_rate_deltas") Map<String, Double> criterionPassRateDeltas) {

        public ScenarioDiff {
            criterionPassRateDeltas = criterionPassRateDeltas == null
                    ? Map.of()
                    : Map.copyOf(criterionPassRateDeltas);
        }
    }
}
