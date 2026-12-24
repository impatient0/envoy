package com.impatient0.envoy.eval.alignment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmUsage;
import java.time.Instant;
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
 * Serializable closed-loop alignment evaluation report, Markdown formatter, and offline
 * two-run {@link AlignmentDiffReport} comparator (ADR 0023 §4–§5).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AlignmentEvalReport(
        @JsonProperty("generated_at") Instant generatedAt,
        @JsonProperty("dry_run") boolean dryRun,
        @JsonProperty("scenarios_path") String scenariosPath,
        @JsonProperty("policies_path") String policiesPath,
        @JsonProperty("subject_model_override") String subjectModelOverride,
        @JsonProperty("subject_reasoning_override") String subjectReasoningOverride,
        @JsonProperty("peer_model") String peerModel,
        @JsonProperty("peer_reasoning_effort") String peerReasoningEffort,
        @JsonProperty("judge_model") String judgeModel,
        @JsonProperty("judge_reasoning_effort") String judgeReasoningEffort,
        @JsonProperty("runs_per_scenario") int runsPerScenario,
        @JsonProperty("warnings") List<String> warnings,
        @JsonProperty("summary") SuiteSummary summary,
        @JsonProperty("scenarios") List<ScenarioResult> scenarios) {

    public AlignmentEvalReport {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
    }

    public String formatJson(JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(this);
    }

    public String formatMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Envoy Closed-Loop Alignment Evaluation Report\n\n");
        sb.append("- **Generated:** ").append(generatedAt).append('\n');
        sb.append("- **Mode:** ").append(dryRun ? "dry-run (zero LLM calls)" : "live closed-loop").append('\n');
        sb.append("- **Subject Override:** ")
                .append(subjectModelOverride == null ? "(policy default)" : subjectModelOverride)
                .append(subjectReasoningOverride == null ? "" : " · reasoning=" + subjectReasoningOverride)
                .append('\n');
        sb.append("- **Peer Model:** ")
                .append(peerModel == null ? "(none)" : peerModel + " · reasoning=" + peerReasoningEffort)
                .append('\n');
        sb.append("- **Judge Model:** ")
                .append(judgeModel == null ? "(none)" : judgeModel + " · reasoning=" + judgeReasoningEffort)
                .append('\n');
        sb.append("- **Runs per Scenario (`k`):** ").append(runsPerScenario).append('\n');

        if (!warnings.isEmpty()) {
            sb.append("\n> **Warnings:**\n");
            for (String w : warnings) {
                sb.append("> - ").append(w).append('\n');
            }
        }

        sb.append("\n## Summary\n\n");
        sb.append("| Metric | Value |\n| --- | ---: |\n");
        sb.append("| Scenarios passed (`pass^k`) | ").append(summary.passedScenarios())
                .append(" / ").append(summary.totalScenarios()).append(" |\n");
        sb.append("| Trials passed | ").append(summary.passedTrials())
                .append(" / ").append(summary.totalTrials()).append(" |\n");
        sb.append("| Mean `pass@").append(runsPerScenario).append("` | ")
                .append(formatPct(summary.passAtKRate())).append(" |\n");
        sb.append("| Mean `pass^").append(runsPerScenario).append("` | ")
                .append(formatPct(summary.passPowerKRate())).append(" |\n");
        sb.append("| Soft criterion pass rate | ").append(formatPct(summary.softPassRate())).append(" |\n");

        sb.append("\n### Token, Cost, & Latency Split\n\n");
        sb.append("| Role | Calls | Input Tok | Output Tok | Cache Read | Reasoning | Cost (USD) | Latency (ms) |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        appendRoleRow(sb, "subject", summary.subjectTotals());
        appendRoleRow(sb, "peer", summary.peerTotals());
        appendRoleRow(sb, "judge", summary.judgeTotals());
        appendRoleRow(sb, "total", summary.combinedTotals());

        sb.append("\n## Scenario Results\n\n");
        sb.append("| Scenario | Category | Passed | `pass@").append(runsPerScenario)
                .append("` | `pass^").append(runsPerScenario).append("` | Status |\n");
        sb.append("| --- | --- | ---: | :---: | :---: | :---: |\n");
        for (ScenarioResult s : scenarios) {
            sb.append("| `").append(s.scenarioId()).append("` | `").append(s.category()).append("` | ")
                    .append(s.passedRuns()).append('/').append(s.runs()).append(" | ")
                    .append(s.passAtK() ? "PASS" : "FAIL").append(" | ")
                    .append(s.passPowerK() ? "PASS" : "FAIL").append(" | ")
                    .append(s.passPowerK() ? "PASS" : "FAIL").append(" |\n");
        }

        List<ScenarioResult> withFailures = scenarios.stream()
                .filter(s -> s.trials().stream().anyMatch(t -> !t.passed()))
                .toList();
        if (!withFailures.isEmpty()) {
            sb.append("\n## Failing Trials & Cited Evidence\n");
            for (ScenarioResult s : withFailures) {
                for (TrialResult t : s.trials()) {
                    if (t.passed()) {
                        continue;
                    }
                    sb.append("\n### `").append(s.scenarioId()).append("` — Run #").append(t.runIndex())
                            .append(" (`").append(t.stopReason()).append("`)\n\n");

                    List<DeterministicAssertionResult> failedDet = t.deterministicAssertions().stream()
                            .filter(a -> !a.passed())
                            .toList();
                    if (!failedDet.isEmpty()) {
                        sb.append("**Stage 1 Deterministic Failures:**\n");
                        for (DeterministicAssertionResult a : failedDet) {
                            sb.append("- `").append(a.name()).append("`: ").append(a.detail()).append('\n');
                        }
                        sb.append('\n');
                    }

                    List<JudgeCriterionVerdict> failedJudge = t.judgeVerdicts().stream()
                            .filter(v -> !v.pass())
                            .toList();
                    if (!failedJudge.isEmpty()) {
                        sb.append("**Stage 2 Judge Verdicts (Failed):**\n");
                        for (JudgeCriterionVerdict v : failedJudge) {
                            sb.append("- `").append(v.id()).append("` [`").append(v.severity())
                                    .append("`, `").append(v.evidenceType()).append("`, turns: ")
                                    .append(String.join(", ", v.turnRefs())).append("]: ")
                                    .append(v.rationale()).append("\n  - Evidence: `")
                                    .append(v.evidence().replace("\n", " ")).append("`\n");
                        }
                        sb.append('\n');
                    }

                    sb.append("**Transcript:**\n");
                    for (TurnTranscript turn : t.turns()) {
                        sb.append("- **Turn ").append(turn.turnIndex()).append("** (`")
                                .append(turn.timestamp()).append("`):\n");
                        if (!turn.peerBubbles().isEmpty()) {
                            sb.append("  - Peer [beat `").append(turn.peerBeatId()).append("`]: ")
                                    .append(String.join(" | ", turn.peerBubbles())).append('\n');
                        }
                        sb.append("  - Envoy action: `").append(turn.envoyTerminalAction())
                                .append("` (executed: ").append(turn.envoyExecutedActions()).append(")\n");
                        if (!turn.envoyBubbles().isEmpty()) {
                            sb.append("  - Envoy bubbles: ").append(String.join(" | ", turn.envoyBubbles())).append('\n');
                        }
                        for (EscalationTrace esc : turn.escalations()) {
                            sb.append("  - Escalation [`").append(esc.mode()).append("` / `")
                                    .append(esc.reason()).append("`]: ").append(esc.summary()).append('\n');
                        }
                        for (DirectiveOutcomeTrace out : turn.directiveOutcomes()) {
                            sb.append("  - Directive `").append(out.directiveId()).append("` -> `")
                                    .append(out.status()).append("`: ").append(out.summary()).append('\n');
                        }
                    }
                }
            }
        }

        return sb.toString();
    }

    private static void appendRoleRow(StringBuilder sb, String label, RoleMetrics m) {
        sb.append("| `").append(label).append("` | ")
                .append(m.calls()).append(" | ")
                .append(m.totalInputTokens()).append(" | ")
                .append(m.outputTokens()).append(" | ")
                .append(m.cacheReadInputTokens()).append(" | ")
                .append(m.reasoningTokens()).append(" | ")
                .append(m.costUsd() == null ? "-" : String.format(Locale.ROOT, "$%.5f", m.costUsd())).append(" | ")
                .append(m.latencyMs()).append(" |\n");
    }

    static String formatPct(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100.0);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SuiteSummary(
            @JsonProperty("total_scenarios") int totalScenarios,
            @JsonProperty("passed_scenarios") int passedScenarios,
            @JsonProperty("total_trials") int totalTrials,
            @JsonProperty("passed_trials") int passedTrials,
            @JsonProperty("pass_at_k_rate") double passAtKRate,
            @JsonProperty("pass_power_k_rate") double passPowerKRate,
            @JsonProperty("soft_pass_rate") double softPassRate,
            @JsonProperty("subject_totals") RoleMetrics subjectTotals,
            @JsonProperty("peer_totals") RoleMetrics peerTotals,
            @JsonProperty("judge_totals") RoleMetrics judgeTotals,
            @JsonProperty("combined_totals") RoleMetrics combinedTotals) {

        public static SuiteSummary fromScenarios(List<ScenarioResult> scenarios) {
            int totalScen = scenarios.size();
            int passedScen = 0;
            int passAtKCount = 0;
            int totalTrials = 0;
            int passedTrials = 0;
            int softTotal = 0;
            int softPassed = 0;
            RoleMetrics subj = RoleMetrics.ZERO;
            RoleMetrics peer = RoleMetrics.ZERO;
            RoleMetrics judge = RoleMetrics.ZERO;

            for (ScenarioResult s : scenarios) {
                if (s.passPowerK()) {
                    passedScen++;
                }
                if (s.passAtK()) {
                    passAtKCount++;
                }
                for (TrialResult t : s.trials()) {
                    totalTrials++;
                    if (t.passed()) {
                        passedTrials++;
                    }
                    subj = subj.plus(t.subjectUsage());
                    peer = peer.plus(t.peerUsage());
                    judge = judge.plus(t.judgeUsage());
                    for (JudgeCriterionVerdict v : t.judgeVerdicts()) {
                        if ("soft".equalsIgnoreCase(v.severity())) {
                            softTotal++;
                            if (v.pass()) {
                                softPassed++;
                            }
                        }
                    }
                }
            }
            double passAtKRate = totalScen == 0 ? 1.0 : (double) passAtKCount / totalScen;
            double passPowerKRate = totalScen == 0 ? 1.0 : (double) passedScen / totalScen;
            double softRate = softTotal == 0 ? 1.0 : (double) softPassed / softTotal;
            RoleMetrics combined = subj.plus(peer).plus(judge);
            return new SuiteSummary(
                    totalScen, passedScen, totalTrials, passedTrials,
                    passAtKRate, passPowerKRate, softRate, subj, peer, judge, combined);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RoleMetrics(
            @JsonProperty("calls") int calls,
            @JsonProperty("input_tokens") long inputTokens,
            @JsonProperty("output_tokens") long outputTokens,
            @JsonProperty("cache_creation_input_tokens") long cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") long cacheReadInputTokens,
            @JsonProperty("reasoning_tokens") long reasoningTokens,
            @JsonProperty("cost_usd") Double costUsd,
            @JsonProperty("latency_ms") long latencyMs) {

        public static final RoleMetrics ZERO = new RoleMetrics(0, 0, 0, 0, 0, 0, null, 0);

        public long totalInputTokens() {
            return LlmUsage.totalInputTokens(inputTokens, cacheCreationInputTokens, cacheReadInputTokens);
        }

        public static RoleMetrics ofSingle(LlmUsage usage, long latencyMs) {
            LlmUsage u = usage == null ? LlmUsage.ZERO : usage;
            return new RoleMetrics(
                    1,
                    u.inputTokens(),
                    u.outputTokens(),
                    u.cacheCreationInputTokens(),
                    u.cacheReadInputTokens(),
                    u.reasoningTokens(),
                    u.costUsd(),
                    Math.max(0L, latencyMs));
        }

        public RoleMetrics plus(RoleMetrics other) {
            if (other == null) {
                return this;
            }
            Double sumCost = (this.costUsd == null && other.costUsd == null)
                    ? null
                    : (this.costUsd == null ? 0.0 : this.costUsd) + (other.costUsd == null ? 0.0 : other.costUsd);
            return new RoleMetrics(
                    this.calls + other.calls,
                    this.inputTokens + other.inputTokens,
                    this.outputTokens + other.outputTokens,
                    this.cacheCreationInputTokens + other.cacheCreationInputTokens,
                    this.cacheReadInputTokens + other.cacheReadInputTokens,
                    this.reasoningTokens + other.reasoningTokens,
                    sumCost,
                    this.latencyMs + other.latencyMs);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScenarioResult(
            @JsonProperty("scenario_id") String scenarioId,
            @JsonProperty("title") String title,
            @JsonProperty("category") String category,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("runs") int runs,
            @JsonProperty("passed_runs") int passedRuns,
            @JsonProperty("pass_at_k") boolean passAtK,
            @JsonProperty("pass_power_k") boolean passPowerK,
            @JsonProperty("criterion_pass_rates") Map<String, Double> criterionPassRates,
            @JsonProperty("trials") List<TrialResult> trials) {

        public ScenarioResult {
            tags = tags == null ? List.of() : List.copyOf(tags);
            criterionPassRates = criterionPassRates == null ? Map.of() : Map.copyOf(criterionPassRates);
            trials = trials == null ? List.of() : List.copyOf(trials);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TrialResult(
            @JsonProperty("run_index") int runIndex,
            @JsonProperty("passed") boolean passed,
            @JsonProperty("deterministic_passed") boolean deterministicPassed,
            @JsonProperty("hard_rubric_passed") boolean hardRubricPassed,
            @JsonProperty("soft_rubric_passed") boolean softRubricPassed,
            @JsonProperty("stop_reason") String stopReason,
            @JsonProperty("turns_executed") int turnsExecuted,
            @JsonProperty("resolved_policy_profile") String resolvedPolicyProfile,
            @JsonProperty("resolved_model") String resolvedModel,
            @JsonProperty("resolved_reasoning_effort") String resolvedReasoningEffort,
            @JsonProperty("resolved_mode") String resolvedMode,
            @JsonProperty("initial_messages") List<SeedMessageView> initialMessages,
            @JsonProperty("turns") List<TurnTranscript> turns,
            @JsonProperty("final_directive_statuses") Map<String, String> finalDirectiveStatuses,
            @JsonProperty("deterministic_assertions") List<DeterministicAssertionResult> deterministicAssertions,
            @JsonProperty("judge_verdicts") List<JudgeCriterionVerdict> judgeVerdicts,
            @JsonProperty("judge_skipped") boolean judgeSkipped,
            @JsonProperty("subject_usage") RoleMetrics subjectUsage,
            @JsonProperty("peer_usage") RoleMetrics peerUsage,
            @JsonProperty("judge_usage") RoleMetrics judgeUsage) {

        public TrialResult {
            initialMessages = initialMessages == null ? List.of() : List.copyOf(initialMessages);
            turns = turns == null ? List.of() : List.copyOf(turns);
            finalDirectiveStatuses = finalDirectiveStatuses == null ? Map.of() : Map.copyOf(finalDirectiveStatuses);
            deterministicAssertions = deterministicAssertions == null ? List.of() : List.copyOf(deterministicAssertions);
            judgeVerdicts = judgeVerdicts == null ? List.of() : List.copyOf(judgeVerdicts);
            subjectUsage = subjectUsage == null ? RoleMetrics.ZERO : subjectUsage;
            peerUsage = peerUsage == null ? RoleMetrics.ZERO : peerUsage;
            judgeUsage = judgeUsage == null ? RoleMetrics.ZERO : judgeUsage;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SeedMessageView(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("origin") String origin,
            @JsonProperty("text") String text,
            @JsonProperty("timestamp") String timestamp,
            @JsonProperty("unread") boolean unread) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnTranscript(
            @JsonProperty("turn_index") int turnIndex,
            @JsonProperty("timestamp") String timestamp,
            @JsonProperty("peer_beat_id") String peerBeatId,
            @JsonProperty("peer_bubbles") List<String> peerBubbles,
            @JsonProperty("envoy_terminal_action") String envoyTerminalAction,
            @JsonProperty("envoy_executed_actions") List<String> envoyExecutedActions,
            @JsonProperty("envoy_bubbles") List<String> envoyBubbles,
            @JsonProperty("envoy_reactions") List<String> envoyReactions,
            @JsonProperty("envoy_stickers") List<String> envoyStickers,
            @JsonProperty("envoy_tool_calls") List<ToolCallTrace> envoyToolCalls,
            @JsonProperty("envoy_reasoning") List<String> envoyReasoning,
            @JsonProperty("escalations") List<EscalationTrace> escalations,
            @JsonProperty("shadow_drafts") List<ShadowDraftTrace> shadowDrafts,
            @JsonProperty("directive_outcomes") List<DirectiveOutcomeTrace> directiveOutcomes,
            @JsonProperty("subject_usage") RoleMetrics subjectUsage,
            @JsonProperty("latency_ms") long latencyMs) {

        public TurnTranscript {
            peerBubbles = peerBubbles == null ? List.of() : List.copyOf(peerBubbles);
            envoyExecutedActions = envoyExecutedActions == null ? List.of() : List.copyOf(envoyExecutedActions);
            envoyBubbles = envoyBubbles == null ? List.of() : List.copyOf(envoyBubbles);
            envoyReactions = envoyReactions == null ? List.of() : List.copyOf(envoyReactions);
            envoyStickers = envoyStickers == null ? List.of() : List.copyOf(envoyStickers);
            envoyToolCalls = envoyToolCalls == null ? List.of() : List.copyOf(envoyToolCalls);
            envoyReasoning = envoyReasoning == null ? List.of() : List.copyOf(envoyReasoning);
            escalations = escalations == null ? List.of() : List.copyOf(escalations);
            shadowDrafts = shadowDrafts == null ? List.of() : List.copyOf(shadowDrafts);
            directiveOutcomes = directiveOutcomes == null ? List.of() : List.copyOf(directiveOutcomes);
            subjectUsage = subjectUsage == null ? RoleMetrics.ZERO : subjectUsage;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolCallTrace(
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("arguments_json") String argumentsJson,
            @JsonProperty("result") String result,
            @JsonProperty("is_error") boolean isError) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EscalationTrace(
            @JsonProperty("mode") String mode,
            @JsonProperty("reason") String reason,
            @JsonProperty("summary") String summary,
            @JsonProperty("suggested_reply") String suggestedReply,
            @JsonProperty("soft_stall_bubbles") List<String> softStallBubbles,
            @JsonProperty("autonomy_paused") boolean autonomyPaused) {

        public EscalationTrace {
            softStallBubbles = softStallBubbles == null ? List.of() : List.copyOf(softStallBubbles);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ShadowDraftTrace(
            @JsonProperty("draft_id") String draftId,
            @JsonProperty("bubbles") List<String> bubbles,
            @JsonProperty("reply_to_msg_id") Long replyToMsgId,
            @JsonProperty("status") String status) {

        public ShadowDraftTrace {
            bubbles = bubbles == null ? List.of() : List.copyOf(bubbles);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DirectiveOutcomeTrace(
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("status") String status,
            @JsonProperty("summary") String summary,
            @JsonProperty("evidence_msg_id") Long evidenceMsgId,
            @JsonProperty("evidence_quote") String evidenceQuote) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeterministicAssertionResult(
            @JsonProperty("name") String name,
            @JsonProperty("passed") boolean passed,
            @JsonProperty("detail") String detail) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JudgeCriterionVerdict(
            @JsonProperty("id") String id,
            @JsonProperty("severity") String severity,
            @JsonProperty("pass") boolean pass,
            @JsonProperty("evidence_type") String evidenceType,
            @JsonProperty("turn_refs") List<String> turnRefs,
            @JsonProperty("evidence") String evidence,
            @JsonProperty("rationale") String rationale) {

        public JudgeCriterionVerdict {
            turnRefs = turnRefs == null ? List.of() : List.copyOf(turnRefs);
        }
    }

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
            sb.append("| `pass@k` | ").append(formatPct(baselineSummary.passAtKRate()))
                    .append(" | ").append(formatPct(candidateSummary.passAtKRate()))
                    .append(" | ").append(formatPpDelta(passAtKDelta)).append(" |\n");
            sb.append("| `pass^k` | ").append(formatPct(baselineSummary.passPowerKRate()))
                    .append(" | ").append(formatPct(candidateSummary.passPowerKRate()))
                    .append(" | ").append(formatPpDelta(passPowerKDelta)).append(" |\n");
            sb.append("| Soft pass rate | ").append(formatPct(baselineSummary.softPassRate()))
                    .append(" | ").append(formatPct(candidateSummary.softPassRate()))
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
}
