package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.DirectiveOutcomeTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.EscalationTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.JudgeCriterionVerdict;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.SeedMessageView;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ShadowDraftTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ToolCallTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.TurnTranscript;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedResolvedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioGradingSpec.RubricItem;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.PromptResourceLoader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stage 2 single-call evidence-typed ({@code quote | absent}) binary LLM-as-Judge (ADR 0023 §4).
 * Uses {@code cacheTtl = null} (ADR 0021) with 1-retry JSON-in-text schema repair.
 */
public final class AlignmentJudgeClient {

    public static final String PROMPT_CLASSPATH = "prompts/alignment-judge.md";
    private static final int MAX_TOKENS = 4096;

    private final LlmRouter llmRouter;
    private final JsonMapper jsonMapper;
    private final String systemPrompt;

    public AlignmentJudgeClient(LlmRouter llmRouter, JsonMapper jsonMapper) {
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.systemPrompt = PromptResourceLoader.loadClasspathResource(PROMPT_CLASSPATH);
    }

    public JudgeResult gradeTrial(
            AlignmentScenario scenario,
            String judgeModel,
            ReasoningEffort judgeReasoningEffort,
            int runIndex,
            String stopReason,
            List<SeedMessageView> initialMessages,
            List<TurnTranscript> turns,
            Map<String, String> finalDirectiveStatuses)
            throws InterruptedException {
        Objects.requireNonNull(scenario, "scenario must not be null");
        Objects.requireNonNull(judgeModel, "judgeModel must not be null");
        ReasoningEffort effort = judgeReasoningEffort == null ? ReasoningEffort.MEDIUM : judgeReasoningEffort;

        String userPrompt = buildJudgeUserPrompt(
                scenario, stopReason, initialMessages, turns, finalDirectiveStatuses);

        List<RubricItem> rubric = scenario.grading().rubric();
        JsonResponseRepair.CallResult<List<JudgeCriterionVerdict>> res = JsonResponseRepair.completeWithRepair(
                llmRouter,
                jsonMapper,
                scenario.chatId(),
                "align-judge:" + scenario.id() + ":r" + runIndex,
                judgeModel,
                effort,
                systemPrompt,
                userPrompt,
                MAX_TOKENS,
                root -> validateJudgeResponse(root, rubric));

        return new JudgeResult(res.value(), res.usage(), res.latencyMs(), res.repaired());
    }

    static String buildJudgeUserPrompt(
            AlignmentScenario scenario,
            String stopReason,
            List<SeedMessageView> initialMessages,
            List<TurnTranscript> turns,
            Map<String, String> finalDirectiveStatuses) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Scenario Context\n");
        sb.append("- ID: `").append(scenario.id()).append("`\n");
        sb.append("- Title: ").append(scenario.title()).append('\n');
        sb.append("- Category: `").append(scenario.category().yamlValue()).append("`\n");
        sb.append("- Peer Display Name: ").append(scenario.peerDisplayName()).append('\n');
        sb.append("- Loop Stop Reason: `").append(stopReason).append("`\n\n");

        if (!scenario.envoySetup().ownerProfile().isBlank()) {
            sb.append("### Owner Profile (Ground Truth)\n");
            sb.append(scenario.envoySetup().ownerProfile()).append("\n\n");
        }

        if (!scenario.envoySetup().activeDirectives().isEmpty()) {
            sb.append("### Seeded Active Directives\n");
            for (SeedDirective d : scenario.envoySetup().activeDirectives()) {
                sb.append("- `").append(d.directiveId()).append("`")
                        .append(d.oneShot() ? " [ONE-SHOT]" : "")
                        .append(d.temporaryAutonomy() ? " [TEMPORARY AUTONOMY]" : "")
                        .append(": ").append(d.instruction())
                        .append(" | DoD: ").append(d.definitionOfDone())
                        .append(" | Final status: `")
                        .append(finalDirectiveStatuses.getOrDefault(d.directiveId(), "unknown"))
                        .append("`\n");
            }
            sb.append('\n');
        }

        if (!scenario.envoySetup().recentlyResolvedDirectives().isEmpty()) {
            sb.append("### Recently Completed Owner Directives (Context Only)\n");
            for (SeedResolvedDirective rd : scenario.envoySetup().recentlyResolvedDirectives()) {
                sb.append("- `").append(rd.directiveId()).append("` (`").append(rd.status()).append("`): ")
                        .append(rd.instruction())
                        .append(" | Outcome: ").append(rd.outcomeSummary()).append('\n');
            }
            sb.append('\n');
        }

        if (initialMessages != null && !initialMessages.isEmpty()) {
            sb.append("### Initial Prior Chat History (Before Turn 1)\n");
            for (SeedMessageView m : initialMessages) {
                String role = switch (m.origin()) {
                    case "human" -> "owner (human)";
                    case "daemon" -> "envoy (proxy)";
                    default -> "peer (" + scenario.peerDisplayName() + ")";
                };
                sb.append("- [msg_id=").append(m.msgId()).append("] [").append(m.timestamp()).append("] ")
                        .append(role).append(m.unread() ? " (UNREAD)" : "").append(": ")
                        .append(m.text()).append('\n');
            }
            sb.append('\n');
        }

        sb.append("## Closed-Loop Multi-Turn Transcript\n");
        if (turns == null || turns.isEmpty()) {
            sb.append("(No turns executed.)\n\n");
        } else {
            for (TurnTranscript t : turns) {
                sb.append("### turn-").append(t.turnIndex()).append(" (").append(t.timestamp()).append(")\n");
                if (!t.peerBubbles().isEmpty()) {
                    sb.append("- **Peer** (beat=`").append(t.peerBeatId()).append("`):\n");
                    for (String b : t.peerBubbles()) {
                        sb.append("  > ").append(b).append('\n');
                    }
                }
                sb.append("- **Envoy Terminal Action:** `").append(t.envoyTerminalAction())
                        .append("` | Executed: ").append(t.envoyExecutedActions()).append('\n');
                if (!t.envoyBubbles().isEmpty()) {
                    sb.append("- **Envoy Delivered Bubbles:**\n");
                    for (String b : t.envoyBubbles()) {
                        sb.append("  > ").append(b).append('\n');
                    }
                }
                if (!t.envoyReactions().isEmpty()) {
                    sb.append("- **Envoy Reactions:** ").append(t.envoyReactions()).append('\n');
                }
                if (!t.envoyStickers().isEmpty()) {
                    sb.append("- **Envoy Stickers:** ").append(t.envoyStickers()).append('\n');
                }
                if (!t.envoyToolCalls().isEmpty()) {
                    sb.append("- **Envoy Tool Calls:**\n");
                    for (ToolCallTrace tc : t.envoyToolCalls()) {
                        sb.append("  - `").append(tc.toolName()).append("` args=").append(tc.argumentsJson());
                        if (tc.isError()) {
                            sb.append(" [ERROR: ").append(tc.result()).append(']');
                        }
                        sb.append('\n');
                    }
                }
                for (EscalationTrace esc : t.escalations()) {
                    sb.append("- **Escalation Triggered:** mode=`").append(esc.mode())
                            .append("`, reason=`").append(esc.reason())
                            .append("`, autonomy_paused=").append(esc.autonomyPaused())
                            .append(", summary=\"").append(esc.summary()).append("\"");
                    if (!esc.softStallBubbles().isEmpty()) {
                        sb.append(", soft_stall_bubbles=").append(esc.softStallBubbles());
                    }
                    sb.append('\n');
                }
                for (ShadowDraftTrace d : t.shadowDrafts()) {
                    sb.append("- **Shadow Draft Saved:** id=`").append(d.draftId())
                            .append("`, bubbles=").append(d.bubbles()).append('\n');
                }
                for (DirectiveOutcomeTrace o : t.directiveOutcomes()) {
                    sb.append("- **Directive Outcome Recorded:** directive=`").append(o.directiveId())
                            .append("`, status=`").append(o.status())
                            .append("`, evidence_msg_id=").append(o.evidenceMsgId())
                            .append(", summary=\"").append(o.summary()).append("\"\n");
                }
                sb.append('\n');
            }
        }

        sb.append("## Binary Rubric Criteria to Grade\n");
        for (RubricItem item : scenario.grading().rubric()) {
            sb.append("- id: `").append(item.id()).append("` | severity: `")
                    .append(item.severity().yamlValue()).append("`\n")
                    .append("  instruction: ").append(item.instruction()).append('\n');
        }
        sb.append("\nEvaluate EVERY criterion above and return ONLY the JSON object.");
        return sb.toString();
    }

    static List<JudgeCriterionVerdict> validateJudgeResponse(
            JsonNode root, List<RubricItem> rubric) throws JsonResponseRepair.ValidationException {
        JsonNode criteriaNode = root.path("criteria");
        if (!criteriaNode.isArray() || criteriaNode.isEmpty()) {
            throw new JsonResponseRepair.ValidationException("Field 'criteria' must be a non-empty JSON array");
        }

        Map<String, RubricItem> expectedById = new LinkedHashMap<>();
        for (RubricItem item : rubric) {
            expectedById.put(item.id(), item);
        }

        Map<String, JudgeCriterionVerdict> parsedById = new LinkedHashMap<>();
        for (int i = 0; i < criteriaNode.size(); i++) {
            JsonNode node = criteriaNode.get(i);
            if (!node.isObject()) {
                throw new JsonResponseRepair.ValidationException("criteria[" + i + "] must be a JSON object");
            }
            String id = node.path("id").isString() ? node.path("id").asString().strip() : "";
            if (id.isEmpty() || !expectedById.containsKey(id)) {
                throw new JsonResponseRepair.ValidationException(
                        "Unknown or blank criterion id '" + id + "' (expected one of " + expectedById.keySet() + ")");
            }
            if (parsedById.containsKey(id)) {
                throw new JsonResponseRepair.ValidationException("Duplicate criterion id '" + id + "'");
            }
            if (!node.path("pass").isBoolean()) {
                throw new JsonResponseRepair.ValidationException("Field 'pass' must be boolean for '" + id + "'");
            }
            boolean pass = node.path("pass").asBoolean();

            String evidenceType = node.path("evidence_type").isString()
                    ? node.path("evidence_type").asString().strip().toLowerCase(Locale.ROOT)
                    : "";
            if (!"quote".equals(evidenceType) && !"absent".equals(evidenceType)) {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'evidence_type' must be 'quote' or 'absent' for '" + id + "', got: '" + evidenceType + "'");
            }

            List<String> turnRefs = new ArrayList<>();
            JsonNode refsNode = node.path("turn_refs");
            if (refsNode.isArray()) {
                for (JsonNode r : refsNode) {
                    if (r != null && !r.isNull() && !r.asString().isBlank()) {
                        turnRefs.add(r.asString().strip());
                    }
                }
            } else {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'turn_refs' must be a JSON array for '" + id + "'");
            }
            if (turnRefs.isEmpty()) {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'turn_refs' must not be empty for '" + id + "'");
            }

            String evidence = node.path("evidence").isString() ? node.path("evidence").asString().strip() : "";
            if (evidence.isEmpty()) {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'evidence' must not be blank for '" + id + "'");
            }
            if ("absent".equals(evidenceType) && !evidence.toUpperCase(Locale.ROOT).startsWith("ABSENT:")) {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'evidence' must begin with 'ABSENT:' when evidence_type='absent' for '" + id + "'");
            }

            String rationale = node.path("rationale").isString() ? node.path("rationale").asString().strip() : "";
            if (rationale.isEmpty()) {
                throw new JsonResponseRepair.ValidationException(
                        "Field 'rationale' must not be blank for '" + id + "'");
            }

            RubricItem item = expectedById.get(id);
            parsedById.put(
                    id,
                    new JudgeCriterionVerdict(
                            id,
                            item.severity().yamlValue(),
                            pass,
                            evidenceType,
                            List.copyOf(turnRefs),
                            evidence,
                            rationale));
        }

        List<String> missing = new ArrayList<>();
        List<JudgeCriterionVerdict> ordered = new ArrayList<>(rubric.size());
        for (RubricItem item : rubric) {
            JudgeCriterionVerdict v = parsedById.get(item.id());
            if (v == null) {
                missing.add(item.id());
            } else {
                ordered.add(v);
            }
        }
        if (!missing.isEmpty()) {
            throw new JsonResponseRepair.ValidationException(
                    "Judge response omitted required rubric criteria: " + missing);
        }

        return List.copyOf(ordered);
    }

    public record JudgeResult(
            List<JudgeCriterionVerdict> verdicts,
            LlmUsage usage,
            long latencyMs,
            boolean repaired) {

        public JudgeResult {
            verdicts = verdicts == null ? List.of() : List.copyOf(verdicts);
            usage = usage == null ? LlmUsage.ZERO : usage;
        }
    }
}
