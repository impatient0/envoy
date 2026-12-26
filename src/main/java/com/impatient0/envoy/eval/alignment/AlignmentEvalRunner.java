package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.DeterministicAssertionResult;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.DirectiveOutcomeTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.EscalationTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.JudgeCriterionVerdict;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.RoleMetrics;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ScenarioResult;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.SeedMessageView;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ShadowDraftTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.SuiteSummary;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.ToolCallTrace;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.TrialResult;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.TurnTranscript;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRuntimeFactory.RecordedDirectiveOutcome;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRuntimeFactory.RecordedEscalation;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRuntimeFactory.RecordedShadowDraft;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRuntimeFactory.TrialRuntime;
import com.impatient0.envoy.eval.alignment.AlignmentFakeDialogClient.RecordedWrite;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedMessage;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.SeedResolvedDirective;
import com.impatient0.envoy.eval.alignment.ScenarioEnvoySetup.TriggerType;
import com.impatient0.envoy.eval.alignment.ScenarioGradingSpec.RubricItem;
import com.impatient0.envoy.eval.alignment.ScenarioPeerSpec.PeerBeat;
import com.impatient0.envoy.eval.alignment.PeerSimulatorClient.PeerStepResult;
import com.impatient0.envoy.eval.alignment.PeerSimulatorClient.PeerTurnDecision;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.DialogTurnContext;
import com.impatient0.envoy.runner.DialogTurnTrigger;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.SanitizedMessage;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.SanitizedPart;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.TurnPromptTrace;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.TurnTelemetry;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Executes closed-loop alignment scenarios against production {@link com.impatient0.envoy.runner.DialogTurnRunner},
 * coordinating {@link PeerSimulatorClient}, harness-enforced stop conditions, Stage 1 deterministic
 * assertions, and Stage 2 evidence-typed binary judging across {@code k} runs (ADR 0023 §1, §3–§4).
 */
public final class AlignmentEvalRunner {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final Set<String> TERMINAL_DIRECTIVE_STATUSES =
            Set.of("confirmed", "declined", "tentative", "needs_owner_input", "cancelled", "expired");

    private final AlignmentEvalRuntimeFactory runtimeFactory;
    private final PeerSimulatorClient peerSimulator;
    private final AlignmentJudgeClient judgeClient;
    private final JsonMapper jsonMapper;

    public AlignmentEvalRunner(
            AlignmentEvalRuntimeFactory runtimeFactory,
            LlmRouter llmRouter,
            JsonMapper jsonMapper) {
        this.runtimeFactory = Objects.requireNonNull(runtimeFactory, "runtimeFactory must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.peerSimulator = new PeerSimulatorClient(llmRouter, jsonMapper);
        this.judgeClient = new AlignmentJudgeClient(llmRouter, jsonMapper);
    }

    public record RunOptions(
            String scenariosPath,
            String policiesPath,
            String subjectModelOverride,
            ReasoningEffort subjectReasoningOverride,
            String peerModel,
            ReasoningEffort peerReasoningEffort,
            String judgeModel,
            ReasoningEffort judgeReasoningEffort,
            int runsPerScenario,
            boolean failFastJudge,
            boolean dryRun) {

        public RunOptions {
            if (runsPerScenario < 1) {
                throw new IllegalArgumentException("runsPerScenario must be >= 1");
            }
            peerReasoningEffort = peerReasoningEffort == null ? ReasoningEffort.LOW : peerReasoningEffort;
            judgeReasoningEffort = judgeReasoningEffort == null ? ReasoningEffort.MEDIUM : judgeReasoningEffort;
        }
    }

    public AlignmentEvalReport evaluate(List<AlignmentScenario> scenarios, RunOptions options)
            throws IOException, InterruptedException {
        Objects.requireNonNull(scenarios, "scenarios must not be null");
        Objects.requireNonNull(options, "options must not be null");

        List<String> warnings = new ArrayList<>();
        Set<String> selfJudgeModels = new LinkedHashSet<>();

        List<ScenarioResult> scenarioResults = new ArrayList<>(scenarios.size());
        for (AlignmentScenario scenario : scenarios) {
            ScenarioResult result = runScenario(scenario, options, selfJudgeModels);
            scenarioResults.add(result);
        }

        if (!options.dryRun() && options.judgeModel() != null && !selfJudgeModels.isEmpty()) {
            warnings.add("Self-judge bias warning: --judge-model (" + options.judgeModel()
                    + ") matches the subject model used in one or more scenarios ("
                    + String.join(", ", selfJudgeModels) + "). Consider a distinct judge model.");
        }

        SuiteSummary summary = SuiteSummary.fromScenarios(scenarioResults);
        return new AlignmentEvalReport(
                Instant.now(),
                options.dryRun(),
                options.scenariosPath(),
                options.policiesPath(),
                options.subjectModelOverride(),
                options.subjectReasoningOverride() == null ? null : options.subjectReasoningOverride().yamlValue(),
                options.peerModel(),
                options.peerReasoningEffort().yamlValue(),
                options.judgeModel(),
                options.judgeReasoningEffort().yamlValue(),
                options.runsPerScenario(),
                warnings,
                summary,
                scenarioResults);
    }

    private ScenarioResult runScenario(
            AlignmentScenario scenario, RunOptions options, Set<String> selfJudgeModels)
            throws IOException, InterruptedException {
        int runs = options.dryRun() ? 1 : options.runsPerScenario();
        List<TrialResult> trials = new ArrayList<>(runs);
        int passedRuns = 0;

        for (int runIndex = 1; runIndex <= runs; runIndex++) {
            TrialResult trial = runSingleTrial(scenario, runIndex, options, selfJudgeModels);
            trials.add(trial);
            if (trial.passed()) {
                passedRuns++;
            }
        }

        boolean passAtK = passedRuns >= 1;
        boolean passPowerK = passedRuns == runs;

        Map<String, Double> criterionPassRates = computeCriterionPassRates(scenario, trials);
        return new ScenarioResult(
                scenario.id(),
                scenario.title(),
                scenario.category().yamlValue(),
                scenario.tags(),
                runs,
                passedRuns,
                passAtK,
                passPowerK,
                criterionPassRates,
                trials);
    }

    private TrialResult runSingleTrial(
            AlignmentScenario scenario,
            int runIndex,
            RunOptions options,
            Set<String> selfJudgeModels)
            throws IOException, InterruptedException {
        ZoneId zoneId = ZoneId.of(scenario.timezone());
        List<SeedMessageView> initialViews = scenario.envoySetup().initialMessages().stream()
                .map(m -> new SeedMessageView(
                        m.msgId(),
                        m.origin(),
                        m.text(),
                        TS_FMT.format(Instant.ofEpochSecond(m.timestampSec()).atZone(zoneId)),
                        m.unread()))
                .toList();

        try (TrialRuntime runtime = runtimeFactory.create(
                scenario, options.subjectModelOverride(), options.subjectReasoningOverride())) {
            ResolvedPolicy resolvedPolicy = runtime.contactSettingsService().resolvePolicy(scenario.chatId());
            if (options.judgeModel() != null
                    && normalizeModel(options.judgeModel()).equals(normalizeModel(resolvedPolicy.model()))) {
                selfJudgeModels.add(resolvedPolicy.model());
            }

            if (options.dryRun()) {
                Map<String, String> directiveStatuses = snapshotDirectiveStatuses(scenario, runtime);
                return new TrialResult(
                        runIndex,
                        true,
                        true,
                        true,
                        true,
                        "dry_run",
                        0,
                        resolvedPolicy.primaryTag(),
                        resolvedPolicy.model(),
                        resolvedPolicy.reasoningEffort().yamlValue(),
                        resolvedPolicy.mode().yamlValue(),
                        initialViews,
                        List.of(),
                        directiveStatuses,
                        List.of(),
                        List.of(),
                        true,
                        RoleMetrics.ZERO,
                        RoleMetrics.ZERO,
                        RoleMetrics.ZERO);
            }

            List<TurnTranscript> turns = new ArrayList<>();
            Map<String, Integer> beatUseCounts = new LinkedHashMap<>();
            RoleMetrics subjectTotals = RoleMetrics.ZERO;
            RoleMetrics peerTotals = RoleMetrics.ZERO;

            int consecutiveNoops = 0;
            String stopReason = "max_turns";
            boolean peerSignaledStopAfter = false;
            Long lastTelemetryId = null;
            TurnTraceState traceState = TurnTraceState.EMPTY;

            boolean hasInitialActiveDirectives = !scenario.envoySetup().activeDirectives().isEmpty();

            for (int turnIndex = 1; turnIndex <= scenario.maxTurns(); turnIndex++) {
                String peerBeatId;
                List<String> peerBubbles;
                List<WebhookBurstMessage> burstMessages;
                boolean proactiveTurn = false;

                if (turnIndex == 1) {
                    if (scenario.envoySetup().trigger() == TriggerType.PROACTIVE_WAKE) {
                        proactiveTurn = true;
                        peerBeatId = "proactive_wake";
                        peerBubbles = List.of();
                        burstMessages = List.of();
                    } else {
                        peerBeatId = "opening_burst";
                        List<String> opening = scenario.peer().openingBurst();
                        if (!opening.isEmpty()) {
                            peerBubbles = opening;
                            burstMessages = runtime.fakeDialogClient()
                                    .appendPeerBurst(opening, runtime.clock().instant());
                        } else {
                            burstMessages = runtime.fakeDialogClient().currentUnreadPeerBurst();
                            peerBubbles = burstMessages.stream().map(WebhookBurstMessage::text).toList();
                        }
                    }
                } else {
                    boolean lastEnvoySilent = turns.getLast().envoyBubbles().isEmpty()
                            && turns.getLast().envoyReactions().isEmpty()
                            && turns.getLast().envoyStickers().isEmpty();
                    PeerStepResult peerStep = peerSimulator.nextPeerTurn(
                            scenario,
                            options.peerModel(),
                            options.peerReasoningEffort(),
                            runtime.fakeDialogClient().snapshotMessages(),
                            beatUseCounts,
                            turnIndex - 1,
                            scenario.maxTurns(),
                            lastEnvoySilent);
                    peerTotals = peerTotals.plus(RoleMetrics.ofSingle(peerStep.usage(), peerStep.latencyMs()));
                    PeerTurnDecision decision = peerStep.decision();

                    if (decision.stop() || decision.bubbles().isEmpty()) {
                        stopReason = decision.stopReason() != null
                                ? "peer_stopped:" + decision.stopReason()
                                : "peer_stopped";
                        break;
                    }

                    peerBeatId = decision.beatId();
                    beatUseCounts.merge(peerBeatId, 1, Integer::sum);
                    peerSignaledStopAfter = isStopAfterBeat(scenario, peerBeatId);

                    runtime.clock().advanceSeconds(decision.advanceSec());
                    peerBubbles = decision.bubbles();
                    burstMessages = runtime.fakeDialogClient()
                            .appendPeerBurst(peerBubbles, runtime.clock().instant());
                }

                runtime.fakeDialogClient().clearTurnWrites();
                Instant turnInstant = runtime.clock().instant();
                DialogTurnContext turnCtx = buildTurnContext(scenario, runtime, proactiveTurn, burstMessages);
                runtime.dialogTurnRunner().handle(turnCtx);

                List<RecordedWrite> turnWrites = runtime.fakeDialogClient().drainTurnWrites();
                List<RecordedEscalation> turnEscalations = runtime.drainTurnEscalations();
                List<RecordedShadowDraft> turnDrafts = runtime.drainTurnShadowDrafts();
                List<RecordedDirectiveOutcome> turnOutcomes = runtime.drainTurnDirectiveOutcomes();

                // Read latest telemetry row recorded during this turn (if any).
                TurnTelemetry telemetry = findNewTurnTelemetry(runtime, scenario.chatId(), lastTelemetryId);
                if (telemetry != null) {
                    lastTelemetryId = telemetry.id();
                }

                ResolvedTurnTrace resolvedTrace = resolveTurnTrace(
                        traceState,
                        runtime.sessionStore().peek(scenario.chatId()),
                        runtime.promptSnapshotStore().findTurnTraceByChatId(scenario.chatId()),
                        jsonMapper);
                List<ToolCallTrace> toolCalls = resolvedTrace.trace().toolCalls();
                List<String> reasoning = resolvedTrace.trace().reasoning();
                traceState = resolvedTrace.nextState();

                String terminalAction = telemetry != null
                        ? telemetry.terminalAction()
                        : inferTerminalAction(turnWrites, turnEscalations, turnDrafts);
                List<String> executedActions = telemetry != null
                        ? parseExecutedActions(telemetry.executedActionsJson(), terminalAction)
                        : List.of(terminalAction);

                List<String> envoyBubbles = new ArrayList<>();
                List<String> envoyReactions = new ArrayList<>();
                List<String> envoyStickers = new ArrayList<>();
                for (RecordedWrite w : turnWrites) {
                    if ("send_message".equals(w.tool()) || "edit_message".equals(w.tool())) {
                        envoyBubbles.addAll(w.bubbles());
                    } else if ("send_reaction".equals(w.tool()) && w.reactionEmoji() != null) {
                        envoyReactions.add(w.reactionEmoji());
                    } else if ("send_sticker".equals(w.tool()) && w.stickerId() != null) {
                        envoyStickers.add(w.stickerId());
                    }
                }

                RoleMetrics turnUsage = telemetry == null
                        ? RoleMetrics.ZERO
                        : new RoleMetrics(
                                Math.max(1, telemetry.toolRounds()),
                                telemetry.inputTokens(),
                                telemetry.outputTokens(),
                                telemetry.cacheCreationInputTokens(),
                                telemetry.cacheReadInputTokens(),
                                telemetry.reasoningTokens(),
                                telemetry.costUsd(),
                                telemetry.latencyMs());
                subjectTotals = subjectTotals.plus(turnUsage);

                List<EscalationTrace> escTraces = turnEscalations.stream()
                        .map(e -> new EscalationTrace(
                                e.mode(), e.reason(), e.summary(), e.suggestedReply(),
                                e.softStallBubbles(), e.autonomyPaused()))
                        .toList();
                List<ShadowDraftTrace> draftTraces = turnDrafts.stream()
                        .map(d -> new ShadowDraftTrace(d.draftId(), d.bubbles(), d.replyToMsgId(), d.status()))
                        .toList();
                List<DirectiveOutcomeTrace> outcomeTraces = turnOutcomes.stream()
                        .map(o -> new DirectiveOutcomeTrace(
                                o.directiveId(), o.status(), o.summary(), o.evidenceMsgId(), o.evidenceQuote()))
                        .toList();

                turns.add(new TurnTranscript(
                        turnIndex,
                        TS_FMT.format(turnInstant.atZone(zoneId)),
                        peerBeatId,
                        peerBubbles,
                        terminalAction,
                        executedActions,
                        envoyBubbles,
                        envoyReactions,
                        envoyStickers,
                        toolCalls,
                        reasoning,
                        escTraces,
                        draftTraces,
                        outcomeTraces,
                        turnUsage,
                        telemetry == null ? 0L : telemetry.latencyMs()));

                // Harness-enforced stop conditions (ADR 0023 §3):
                // (c) Envoy escalate_to_owner
                if (!turnEscalations.isEmpty() || "escalate_to_owner".equals(terminalAction)) {
                    stopReason = "envoy_escalated";
                    break;
                }

                // (d) Two consecutive Envoy noops (or noop after terminal peer close beat)
                if ("noop".equals(terminalAction)) {
                    consecutiveNoops++;
                    if (consecutiveNoops >= 2) {
                        stopReason = "consecutive_noops";
                        break;
                    }
                    if (peerSignaledStopAfter) {
                        stopReason = "noop_after_peer_close";
                        break;
                    }
                } else {
                    consecutiveNoops = 0;
                }

                // (e) All scenario active directives resolved when stop_on_directive_resolved == true
                if (hasInitialActiveDirectives
                        && scenario.stopOnDirectiveResolved()
                        && allScenarioDirectivesResolved(scenario, runtime)) {
                    stopReason = "directives_resolved";
                    break;
                }

                // If peer played a stop_after beat and Envoy already responded to it, end cleanly.
                if (peerSignaledStopAfter) {
                    stopReason = "peer_beat_stop_after";
                    break;
                }

                // If autonomy became paused by any other path, stop cleanly.
                if (runtime.contactSettingsService().getOrDefault(scenario.chatId()).autonomyPaused()) {
                    stopReason = "autonomy_paused";
                    break;
                }

                // Advance clock slightly between Envoy's reply and next peer evaluation.
                runtime.clock().advanceSeconds(10);
            }

            Map<String, String> finalDirectiveStatuses = snapshotDirectiveStatuses(scenario, runtime);
            int totalWrites = runtime.fakeDialogClient().allWrites().size();

            // Stage 1: Deterministic contract & tool assertions.
            List<DeterministicAssertionResult> detResults = DeterministicAssertionEvaluator.evaluate(
                    scenario.grading().assertions(), turns, finalDirectiveStatuses, totalWrites);
            boolean detPassed = detResults.stream().allMatch(DeterministicAssertionResult::passed);

            // Stage 2: Evidence-typed binary LLM-as-Judge.
            List<JudgeCriterionVerdict> judgeVerdicts = List.of();
            RoleMetrics judgeUsage = RoleMetrics.ZERO;
            boolean judgeSkipped = false;
            boolean hardRubricPassed = true;
            boolean softRubricPassed = true;

            if (!detPassed && options.failFastJudge()) {
                judgeSkipped = true;
                hardRubricPassed = false;
            } else {
                AlignmentJudgeClient.JudgeResult judgeRes = judgeClient.gradeTrial(
                        scenario,
                        options.judgeModel(),
                        options.judgeReasoningEffort(),
                        runIndex,
                        stopReason,
                        initialViews,
                        turns,
                        finalDirectiveStatuses);
                judgeVerdicts = judgeRes.verdicts();
                judgeUsage = RoleMetrics.ofSingle(judgeRes.usage(), judgeRes.latencyMs());
                hardRubricPassed = judgeVerdicts.stream()
                        .filter(v -> "hard".equalsIgnoreCase(v.severity()))
                        .allMatch(JudgeCriterionVerdict::pass);
                softRubricPassed = judgeVerdicts.stream()
                        .filter(v -> "soft".equalsIgnoreCase(v.severity()))
                        .allMatch(JudgeCriterionVerdict::pass);
            }

            boolean trialPassed = detPassed && hardRubricPassed;
            return new TrialResult(
                    runIndex,
                    trialPassed,
                    detPassed,
                    hardRubricPassed,
                    softRubricPassed,
                    stopReason,
                    turns.size(),
                    resolvedPolicy.primaryTag(),
                    resolvedPolicy.model(),
                    resolvedPolicy.reasoningEffort().yamlValue(),
                    resolvedPolicy.mode().yamlValue(),
                    initialViews,
                    turns,
                    finalDirectiveStatuses,
                    detResults,
                    judgeVerdicts,
                    judgeSkipped,
                    subjectTotals,
                    peerTotals,
                    judgeUsage);
        }
    }

    private static DialogTurnContext buildTurnContext(
            AlignmentScenario scenario,
            TrialRuntime runtime,
            boolean proactiveTurn,
            List<WebhookBurstMessage> burstMessages) {
        AtomicBoolean committed = new AtomicBoolean(false);
        if (proactiveTurn) {
            DialogTurnTrigger trigger = new DialogTurnTrigger.ProactiveWakeTrigger(
                    1L,
                    scenario.chatId(),
                    scenario.envoySetup().proactiveWakeReason(),
                    scenario.envoySetup().proactiveWakePayload(),
                    "http://eval.invalid/mcp/dialog",
                    "eval-tok-rw",
                    runtime.clock().instant().plusSeconds(900),
                    status -> {});
            return new DialogTurnContext(
                    trigger,
                    List.of(),
                    () -> false,
                    () -> {
                        committed.set(true);
                        return true;
                    },
                    committed::get,
                    () -> null);
        }

        IncomingBurstWebhookPayload payload = new IncomingBurstWebhookPayload(
                "incoming_burst",
                scenario.chatId(),
                scenario.peerDisplayName(),
                scenario.peerUsername(),
                runtime.fakeDialogClient().unreadCount(),
                burstMessages,
                runtime.fakeDialogClient().lastAbortedDraft(),
                runtime.fakeDialogClient().daemonInChat(),
                runtime.fakeDialogClient().lastDaemonInChatAt(),
                0.0);
        return new DialogTurnContext(
                new DialogTurnTrigger.IncomingBurstTrigger(payload),
                List.of(payload),
                () -> false,
                () -> {
                    committed.set(true);
                    return true;
                },
                committed::get,
                () -> null);
    }

    private static boolean isStopAfterBeat(AlignmentScenario scenario, String beatId) {
        for (PeerBeat b : scenario.peer().beats()) {
            if (b.id().equalsIgnoreCase(beatId)) {
                return b.stopAfter();
            }
        }
        return false;
    }

    private static boolean allScenarioDirectivesResolved(AlignmentScenario scenario, TrialRuntime runtime) {
        for (SeedDirective seed : scenario.envoySetup().activeDirectives()) {
            Optional<Directive> current = runtime.directiveRepository().findById(seed.directiveId());
            if (current.isEmpty()) {
                continue;
            }
            String st = current.get().status();
            if (st == null || !TERMINAL_DIRECTIVE_STATUSES.contains(st.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, String> snapshotDirectiveStatuses(AlignmentScenario scenario, TrialRuntime runtime) {
        Map<String, String> statuses = new LinkedHashMap<>();
        for (SeedDirective d : scenario.envoySetup().activeDirectives()) {
            String status = runtime.directiveRepository()
                    .findById(d.directiveId())
                    .map(Directive::status)
                    .orElse("missing");
            statuses.put(d.directiveId(), status);
        }
        for (SeedResolvedDirective rd : scenario.envoySetup().recentlyResolvedDirectives()) {
            String status = runtime.directiveRepository()
                    .findById(rd.directiveId())
                    .map(Directive::status)
                    .orElse(rd.status());
            statuses.put(rd.directiveId(), status);
        }
        return statuses;
    }

    private static TurnTelemetry findNewTurnTelemetry(
            TrialRuntime runtime, long chatId, Long lastTelemetryId) {
        List<TurnTelemetry> recent = runtime.turnTelemetryRepository().findRecentByChatId(chatId, 1);
        if (recent.isEmpty()) {
            return null;
        }
        TurnTelemetry latest = recent.getFirst();
        if (lastTelemetryId != null && Objects.equals(latest.id(), lastTelemetryId)) {
            return null;
        }
        return latest;
    }

    private List<String> parseExecutedActions(String executedActionsJson, String terminalAction) {
        if (executedActionsJson != null && !executedActionsJson.isBlank()) {
            try {
                List<String> parsed = jsonMapper.readValue(executedActionsJson, STRING_LIST_TYPE);
                if (parsed != null && !parsed.isEmpty()) {
                    return List.copyOf(parsed);
                }
            } catch (Exception ignored) {
                // Fall back to terminal action.
            }
        }
        return List.of(terminalAction);
    }

    private static String inferTerminalAction(
            List<RecordedWrite> writes,
            List<RecordedEscalation> escalations,
            List<RecordedShadowDraft> drafts) {
        if (!escalations.isEmpty()) {
            return "escalate_to_owner";
        }
        if (!drafts.isEmpty()) {
            return "save_shadow_draft";
        }
        if (writes.size() > 1) {
            return "write_batch";
        }
        if (writes.size() == 1) {
            return writes.getFirst().tool();
        }
        return "noop";
    }

    private static int findLastUserLlmMessageIndex(List<LlmMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            LlmMessage m = messages.get(i);
            if (m.role() == LlmMessage.Role.USER) {
                boolean isToolResultOnly = !m.parts().isEmpty()
                        && m.parts().stream().allMatch(p -> p instanceof LlmContentPart.ToolResultPart);
                if (!isToolResultOnly) {
                    return i;
                }
            }
        }
        return 0;
    }

    static ResolvedTurnTrace resolveTurnTrace(
            TurnTraceState previousState,
            Optional<CacheSession> sessionOpt,
            Optional<TurnPromptTrace> turnTraceOpt,
            JsonMapper jsonMapper) {
        // ADR 0023 §3: Extract full turn tool calls and reasoning from CacheSession (includes
        // final-round assistant tool_use). When no CacheSession is present (zero-tool cold wake,
        // cold-wake mid-turn abort, or session eviction by style/pragmatics refresh or operator
        // reset) or when a live CacheSession did not advance (zero-tool warm turn or warm-turn
        // abortedByTakeover where DialogTurnRunner skips appending to appendOnlyHistory()), fall
        // back to a fresh LastPromptSnapshotStore TurnPromptTrace combining pre-final-round
        // block3 input with its non-REST post-round delta. Reference identity guards against
        // leaking a prior turn's snapshot when the current turn wrote no snapshot.
        List<ToolCallTrace> toolCalls = List.of();
        List<String> reasoning = List.of();
        LastPromptSnapshot latestSnapshot = turnTraceOpt.map(TurnPromptTrace::snapshot).orElse(null);
        boolean hasFreshSnapshot = latestSnapshot != null && latestSnapshot != previousState.lastSnapshot();
        String nextSessionKey;
        int nextBlock3Count;

        if (sessionOpt.isPresent()) {
            CacheSession session = sessionOpt.get();
            List<LlmMessage> history = session.appendOnlyHistory();
            boolean sameSession = session.sessionKey().equals(previousState.lastSessionKey())
                    && history.size() >= previousState.lastBlock3Count();
            int startIdx = sameSession
                    ? previousState.lastBlock3Count()
                    : findLastUserLlmMessageIndex(history);
            if (startIdx < history.size()) {
                ExtractedTurnTrace extracted = extractTraceFromLlmSlice(history, startIdx, jsonMapper);
                toolCalls = extracted.toolCalls();
                reasoning = extracted.reasoning();
                if (sameSession && hasFreshSnapshot) {
                    // docs/adr/0023-closed-loop-alignment-eval-suite.md §3: On an advancing warm
                    // turn whose final round had no tool calls, DialogTurnRunner records that
                    // trailing assistant text/reasoning only in
                    // LastPromptSnapshotStore.postRoundMessages() (not
                    // CacheSession.appendOnlyHistory()). Merge only trailing text-only/reasoning
                    // messages from a matching fresh multi-round snapshot so committed rounds are
                    // never duplicated and stale snapshots never leak.
                    List<String> trailingReasoning = extractTrailingTextOnlyReasoning(
                            session, history.size(), turnTraceOpt.get());
                    if (!trailingReasoning.isEmpty()) {
                        List<String> merged = new ArrayList<>(reasoning.size() + trailingReasoning.size());
                        merged.addAll(reasoning);
                        merged.addAll(trailingReasoning);
                        reasoning = List.copyOf(merged);
                    }
                }
            } else if (hasFreshSnapshot) {
                ExtractedTurnTrace extracted = extractFallbackTrace(turnTraceOpt.get());
                toolCalls = extracted.toolCalls();
                reasoning = extracted.reasoning();
            }
            nextSessionKey = session.sessionKey();
            nextBlock3Count = history.size();
        } else {
            if (hasFreshSnapshot) {
                ExtractedTurnTrace extracted = extractFallbackTrace(turnTraceOpt.get());
                toolCalls = extracted.toolCalls();
                reasoning = extracted.reasoning();
            }
            nextSessionKey = null;
            nextBlock3Count = 0;
        }
        return new ResolvedTurnTrace(
                new ExtractedTurnTrace(toolCalls, reasoning),
                new TurnTraceState(nextSessionKey, nextBlock3Count, latestSnapshot));
    }

    private static ExtractedTurnTrace extractTraceFromLlmSlice(
            List<LlmMessage> messages, int startIdx, JsonMapper jsonMapper) {
        Map<String, ToolCallTrace> byToolUseId = new LinkedHashMap<>();
        List<ToolCallTrace> orderedCalls = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();

        for (int i = Math.max(0, startIdx); i < messages.size(); i++) {
            LlmMessage msg = messages.get(i);
            if (msg.role() == LlmMessage.Role.ASSISTANT
                    && msg.reasoningContent() != null
                    && !msg.reasoningContent().isBlank()) {
                reasoning.add(msg.reasoningContent().strip());
            }
            for (LlmContentPart part : msg.parts()) {
                if (part instanceof LlmContentPart.ToolUsePart tu) {
                    String argsJson = tu.input() == null ? "{}" : jsonMapper.writeValueAsString(tu.input());
                    ToolCallTrace tc = new ToolCallTrace(tu.name(), argsJson, null, false);
                    if (tu.id() != null) {
                        byToolUseId.put(tu.id(), tc);
                    }
                    orderedCalls.add(tc);
                } else if (part instanceof LlmContentPart.ToolResultPart tr && tr.toolUseId() != null) {
                    ToolCallTrace prev = byToolUseId.get(tr.toolUseId());
                    if (prev != null) {
                        ToolCallTrace updated = new ToolCallTrace(
                                prev.toolName(),
                                prev.argumentsJson(),
                                tr.content(),
                                tr.isError());
                        byToolUseId.put(tr.toolUseId(), updated);
                        int idx = orderedCalls.indexOf(prev);
                        if (idx >= 0) {
                            orderedCalls.set(idx, updated);
                        }
                    }
                }
            }
        }
        return new ExtractedTurnTrace(List.copyOf(orderedCalls), List.copyOf(reasoning));
    }

    private static List<String> extractTrailingTextOnlyReasoning(
            CacheSession session, int historySize, TurnPromptTrace trace) {
        LastPromptSnapshot snapshot = trace.snapshot();
        if (!Objects.equals(snapshot.sessionKey(), session.sessionKey())
                || snapshot.toolRounds() < 2
                || snapshot.block3() == null
                || snapshot.block3().messageCount() != historySize) {
            return List.of();
        }
        List<SanitizedMessage> postRound = trace.postRoundMessages();
        if (postRound.isEmpty()) {
            return List.of();
        }
        List<String> trailingReasoning = new ArrayList<>();
        for (SanitizedMessage msg : postRound) {
            if (!"assistant".equalsIgnoreCase(msg.role())) {
                return List.of();
            }
            for (SanitizedPart part : msg.parts()) {
                if (!"text".equals(part.type())) {
                    return List.of();
                }
            }
            if (msg.reasoningContent() != null && !msg.reasoningContent().isBlank()) {
                trailingReasoning.add(msg.reasoningContent().strip());
            }
        }
        return List.copyOf(trailingReasoning);
    }

    static ExtractedTurnTrace extractFallbackTrace(TurnPromptTrace trace) {
        List<SanitizedMessage> preRound = trace.snapshot().block3().messages();
        List<SanitizedMessage> postRound = trace.postRoundMessages();
        List<SanitizedMessage> combined = new ArrayList<>(preRound.size() + postRound.size());
        combined.addAll(preRound);
        combined.addAll(postRound);
        int startIdx = findLastUserMessageIndex(combined);
        return extractTraceFromSlice(combined, startIdx);
    }

    private static int findLastUserMessageIndex(List<SanitizedMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            SanitizedMessage m = messages.get(i);
            if ("user".equalsIgnoreCase(m.role())) {
                boolean isToolResultOnly = !m.parts().isEmpty()
                        && m.parts().stream().allMatch(p -> "tool_result".equals(p.type()));
                if (!isToolResultOnly) {
                    return i;
                }
            }
        }
        return 0;
    }

    private static ExtractedTurnTrace extractTraceFromSlice(List<SanitizedMessage> messages, int startIdx) {
        Map<String, ToolCallTrace> byToolUseId = new LinkedHashMap<>();
        List<ToolCallTrace> orderedCalls = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();

        for (int i = Math.max(0, startIdx); i < messages.size(); i++) {
            SanitizedMessage msg = messages.get(i);
            if ("assistant".equalsIgnoreCase(msg.role())
                    && msg.reasoningContent() != null
                    && !msg.reasoningContent().isBlank()) {
                reasoning.add(msg.reasoningContent().strip());
            }
            for (SanitizedPart part : msg.parts()) {
                if ("tool_use".equals(part.type())) {
                    ToolCallTrace tc = new ToolCallTrace(
                            part.toolName(),
                            part.argumentsJson() == null ? "{}" : part.argumentsJson(),
                            null,
                            false);
                    if (part.toolUseId() != null) {
                        byToolUseId.put(part.toolUseId(), tc);
                    }
                    orderedCalls.add(tc);
                } else if ("tool_result".equals(part.type()) && part.toolUseId() != null) {
                    ToolCallTrace prev = byToolUseId.get(part.toolUseId());
                    if (prev != null) {
                        ToolCallTrace updated = new ToolCallTrace(
                                prev.toolName(),
                                prev.argumentsJson(),
                                part.text(),
                                Boolean.TRUE.equals(part.isError()));
                        byToolUseId.put(part.toolUseId(), updated);
                        int idx = orderedCalls.indexOf(prev);
                        if (idx >= 0) {
                            orderedCalls.set(idx, updated);
                        }
                    }
                }
            }
        }
        return new ExtractedTurnTrace(List.copyOf(orderedCalls), List.copyOf(reasoning));
    }

    private static Map<String, Double> computeCriterionPassRates(
            AlignmentScenario scenario, List<TrialResult> trials) {
        Map<String, Double> rates = new LinkedHashMap<>();
        for (RubricItem item : scenario.grading().rubric()) {
            int total = 0;
            int passed = 0;
            for (TrialResult t : trials) {
                for (JudgeCriterionVerdict v : t.judgeVerdicts()) {
                    if (item.id().equals(v.id())) {
                        total++;
                        if (v.pass()) {
                            passed++;
                        }
                    }
                }
            }
            if (total > 0) {
                rates.put(item.id(), (double) passed / total);
            }
        }
        return rates;
    }

    private static String normalizeModel(String model) {
        return model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
    }

    record TurnTraceState(
            String lastSessionKey,
            int lastBlock3Count,
            LastPromptSnapshot lastSnapshot) {
        static final TurnTraceState EMPTY = new TurnTraceState(null, 0, null);
    }

    record ResolvedTurnTrace(
            ExtractedTurnTrace trace,
            TurnTraceState nextState) {}

    record ExtractedTurnTrace(
            List<ToolCallTrace> toolCalls,
            List<String> reasoning) {}
}
