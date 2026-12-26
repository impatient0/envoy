package com.impatient0.envoy.eval;

import com.impatient0.envoy.eval.ReplayMessagesDbReader.ContactHistory;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ReplayDataset;
import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.PriorMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmToolCall;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.SearchMatch;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.runner.CacheSession;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.DialogWriteBatchEngine;
import com.impatient0.envoy.runner.HistoryTranscriptRenderer;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.ResolvedPragmaticsProfile;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.TokenEstimator;
import com.impatient0.envoy.runner.ValidatedWriteSpec;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.StyleLibraryProfile;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Teacher-forced append-only historical replay evaluator (ADR 0003 §1–§2).
 * Reuses production {@link PolicyResolver}, {@link ToolpackShaper}, {@link DialogToolCatalog},
 * {@link PromptAssembler}, {@link PromptResourceLoader}, {@link TokenEstimator}, and {@link LlmRouter}
 * with zero live MTProto/network writes and zero future message leakage.
 */
public final class HistoricalReplayEvaluator {

    private static final int DEFAULT_READ_CHAT_LIMIT = 50;
    private static final int MAX_READ_CHAT_LIMIT = 250;
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_LIMIT = 100;

    private final PolicyCatalog policyCatalog;
    private final PolicyResolver policyResolver;
    private final ToolpackShaper toolpackShaper;
    private final DialogToolCatalog toolCatalog;
    private final PromptAssembler promptAssembler;
    private final PromptResourceLoader promptResources;
    private final LlmRouter llmRouter;
    private final RunnerProperties runnerProperties;
    private final JsonMapper jsonMapper;
    private final DialogWriteBatchEngine writeBatchEngine;

    public HistoricalReplayEvaluator(
            PolicyCatalog policyCatalog,
            DialogToolCatalog toolCatalog,
            PromptAssembler promptAssembler,
            PromptResourceLoader promptResources,
            LlmRouter llmRouter,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper) {
        this.policyCatalog = Objects.requireNonNull(policyCatalog, "policyCatalog must not be null");
        this.policyResolver = PolicyResolver.forStaticCatalog(policyCatalog);
        this.toolpackShaper = ToolpackShaper.forStaticCatalog(policyCatalog);
        this.toolCatalog = Objects.requireNonNull(toolCatalog, "toolCatalog must not be null");
        this.promptAssembler = Objects.requireNonNull(promptAssembler, "promptAssembler must not be null");
        this.promptResources = Objects.requireNonNull(promptResources, "promptResources must not be null");
        this.llmRouter = llmRouter;
        this.runnerProperties = Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.writeBatchEngine = new DialogWriteBatchEngine(this.jsonMapper);
    }

    public ReplayReport evaluate(ReplayDataset dataset, EvalConfig config) throws InterruptedException {
        Objects.requireNonNull(dataset, "dataset must not be null");
        Objects.requireNonNull(config, "config must not be null");
        if (!config.dryRunPrompts() && llmRouter == null) {
            throw new IllegalStateException("LlmRouter is required when --dry-run-prompts is false");
        }

        Map<Long, PolicyMode> legacyModes = new LinkedHashMap<>();
        for (ContactHistory contact : dataset.contacts()) {
            if (contact.modeOverride() != null) {
                legacyModes.put(contact.chatId(), contact.modeOverride());
            }
        }
        PolicyCatalog effectiveCatalog = CompositePolicyCatalogProvider.composeOffline(
                policyCatalog,
                null,
                dataset.policyOverrides(),
                legacyModes,
                dataset.styleLibraryProfiles().keySet(),
                new PolicyLoader(),
                jsonMapper);
        PolicyResolver effectiveResolver = PolicyResolver.forStaticCatalog(effectiveCatalog);
        ToolpackShaper effectiveShaper = ToolpackShaper.forStaticCatalog(effectiveCatalog);

        List<EvaluatedContact> activeContacts = new ArrayList<>();
        for (ContactHistory contact : dataset.contacts()) {
            ResolvedPolicy resolved = effectiveResolver.resolve(contact.chatId(), contact.tags());
            if (resolved.mode() != PolicyMode.AUTONOMOUS && resolved.mode() != PolicyMode.SHADOW_DRAFT) {
                continue;
            }
            ResolvedPolicy effective = applyOverrides(
                    resolved, config.modelOverride(), config.reasoningEffortOverride());
            activeContacts.add(new EvaluatedContact(contact, effective));
        }

        List<CandidateWindow> candidates = new ArrayList<>();
        long sessionGapSec = (long) config.sessionGapMin() * 60L;
        for (EvaluatedContact ec : activeContacts) {
            candidates.addAll(extractCandidateWindows(ec, sessionGapSec, config.turnsPerWindow()));
        }

        candidates.sort(Comparator.comparingLong((CandidateWindow w) -> w.contact().contact().chatId())
                .thenComparingLong(w -> w.turns().getFirst().peerBurst().getFirst().msgId()));

        List<CandidateWindow> sampled = new ArrayList<>(candidates);
        Collections.shuffle(sampled, new Random(config.seed()));
        if (sampled.size() > config.windows()) {
            sampled = new ArrayList<>(sampled.subList(0, config.windows()));
        }
        sampled.sort(Comparator.comparingLong((CandidateWindow w) -> w.contact().contact().chatId())
                .thenComparingLong(w -> w.turns().getFirst().peerBurst().getFirst().msgId()));

        // ADR 0014 §3: isolate variant prompt assembly per EvalConfig without mutating production defaults.
        PromptFormatVariant variant = config.promptVariant();
        List<WindowSummary> windowSummaries = new ArrayList<>(sampled.size());
        List<TurnResult> allTurnResults = new ArrayList<>();

        PolicyCatalog.Defaults.StyleCurator styleCuratorConfig = effectiveCatalog.defaults().styleCurator();
        int coldStartMultiturnOwnerTurns = effectiveCatalog.defaults().coldStartMultiturnOwnerTurns();
        for (int windowIdx = 0; windowIdx < sampled.size(); windowIdx++) {
            CandidateWindow window = sampled.get(windowIdx);
            long chatId = window.contact().contact().chatId();
            ResolvedStyleProfile curatedFromDb = dataset.curatedStyleProfiles().get(chatId);
            ChatPragmaticsProfile rawPragmatics = dataset.curatedPragmaticsProfiles().get(chatId);
            WindowExecutionOutcome outcome = evaluateWindow(
                    window,
                    windowIdx,
                    config,
                    effectiveShaper,
                    styleCuratorConfig,
                    coldStartMultiturnOwnerTurns,
                    curatedFromDb,
                    rawPragmatics,
                    dataset.styleLibraryProfiles(),
                    dataset.stickerVisualSummaries());
            windowSummaries.add(outcome.summary());
            allTurnResults.addAll(outcome.turns());
        }

        TokenSummary tokenSummary = TokenSummary.fromTurns(allTurnResults);
        LatencyQuantiles latencyQuantiles = LatencyQuantiles.fromTurns(allTurnResults, config.dryRunPrompts());
        StyleTellAnalyzer.StyleComparison styleComparison = StyleTellAnalyzer.analyze(allTurnResults);

        return new ReplayReport(
                config.dbPathLabel(),
                config.envoyDbPathLabel(),
                config.styleProfilePathLabel(),
                config.policiesPathLabel(),
                config.timezone().getId(),
                config.seed(),
                config.dryRunPrompts(),
                variant.id(),
                config.modelOverride(),
                config.reasoningEffortOverride() == null ? null : config.reasoningEffortOverride().yamlValue(),
                config.sessionGapMin(),
                config.windows(),
                config.turnsPerWindow(),
                dataset.contacts().size(),
                activeContacts.size(),
                windowSummaries.size(),
                allTurnResults.size(),
                tokenSummary,
                latencyQuantiles,
                styleComparison,
                windowSummaries,
                allTurnResults);
    }

    private WindowExecutionOutcome evaluateWindow(
            CandidateWindow window,
            int windowIndex,
            EvalConfig config,
            ToolpackShaper effectiveShaper,
            PolicyCatalog.Defaults.StyleCurator styleCuratorConfig,
            int coldStartMultiturnOwnerTurns,
            ResolvedStyleProfile curatedFromDb,
            ChatPragmaticsProfile rawPragmatics,
            Map<String, StyleLibraryProfile> styleLibraryProfiles,
            Map<String, String> stickerVisualSummaries)
            throws InterruptedException {
        ContactHistory contact = window.contact().contact();
        ResolvedPolicy policy = window.contact().policy();
        ZoneId zoneId = config.timezone();
        Map<String, String> effectiveStickerVisuals =
                stickerVisualSummaries == null ? Map.of() : stickerVisualSummaries;

        StyleProfile styleProfile = null;
        ResolvedStyleProfile resolvedStyle;
        ResolvedPragmaticsProfile resolvedPragmatics;
        boolean pragmaticsCurationActive;
        String styleSelector = policy.styleProfile();
        if (PolicyCatalog.STYLE_PROFILE_OFF.equals(styleSelector)) {
            // ADR 0017 §2-§3: style_profile=off disables all style/pragmatics injection in replay too.
            resolvedStyle = null;
            resolvedPragmatics = null;
            pragmaticsCurationActive = false;
        } else if (PolicyCatalog.extractStyleLibrarySlug(styleSelector) != null) {
            String slug = PolicyCatalog.extractStyleLibrarySlug(styleSelector);
            StyleLibraryProfile libraryRow = styleLibraryProfiles == null ? null : styleLibraryProfiles.get(slug);
            resolvedStyle = StyleLibraryService.toResolvedStyleProfile(libraryRow, jsonMapper).orElse(null);
            resolvedPragmatics = StyleLibraryService.toResolvedPragmaticsProfile(
                    libraryRow, styleCuratorConfig, effectiveStickerVisuals, jsonMapper).orElse(null);
            pragmaticsCurationActive = false;
        } else {
            styleProfile = config.styleProfileSource().forChat(contact.chatId());
            // ADR 0012 §3.6: explicit --style-profile-json benchmarks mechanical v1.7 fallback;
            // otherwise use cached chat_style_profiles loaded from --envoy-db when available.
            resolvedStyle = styleProfile != null
                    ? ResolvedStyleProfile.fromMechanical(styleProfile, policy.styleSampleTurns())
                    : curatedFromDb;

            // ADR 0014 §2: resolve persisted V9/V10 pragmatics + sticker visual cache identically to DialogTurnRunner.
            resolvedPragmatics = StickerEmojiPragmaticsService.resolvePragmaticsForBlock2(
                    rawPragmatics, styleCuratorConfig, effectiveStickerVisuals, jsonMapper).orElse(null);
            boolean pragmaticsEnabledInConfig = styleCuratorConfig != null
                    && styleCuratorConfig.pragmaticsEnabled()
                    && (styleCuratorConfig.model() == null
                            || !"none".equalsIgnoreCase(styleCuratorConfig.model().trim()));
            pragmaticsCurationActive = pragmaticsEnabledInConfig
                    && (resolvedPragmatics != null || hasCuratorModelConfigured(styleCuratorConfig, policy));
        }
        Set<String> candidateGroundedStickerIds =
                ResolvedPragmaticsProfile.extractGroundedStickerIds(resolvedPragmatics);
        boolean hasGroundedStickerCatalog = !candidateGroundedStickerIds.isEmpty();

        List<String> shapedToolNames = effectiveShaper.shapeTools(
                policy, false, false, false, false, hasGroundedStickerCatalog);
        Set<String> sessionGroundedStickerIds = shapedToolNames.contains(ToolpackShaper.SEND_STICKER_TOOL)
                ? candidateGroundedStickerIds
                : Set.of();

        PromptFormatVariant variant = config.promptVariant();
        int effectiveColdStartTurns = variant.usesFlatColdStart() ? 0 : coldStartMultiturnOwnerTurns;

        String block1 = promptAssembler.buildBlock1(
                promptResources.runtimeRules(), promptResources.ownerProfile());
        String block2 = promptAssembler.buildBlock2Resolved(
                contact.chatId(),
                contact.displayName(),
                contact.username(),
                policy,
                resolvedStyle,
                resolvedPragmatics,
                pragmaticsCurationActive,
                null,
                List.of(),
                shapedToolNames);

        List<LlmToolDefinition> toolDefs = toolCatalog.resolve(shapedToolNames);
        List<PromptBlock> systemBlocks = List.of(
                new PromptBlock(block1, true),
                new PromptBlock(block2, true));

        List<PairedTurn> turns = window.turns();
        PairedTurn firstTurn = turns.getFirst();
        MessageRecord firstPeerMsg = firstTurn.peerBurst().getFirst();
        MessageRecord firstTurnMaxPeerMsg = firstTurn.peerBurst().getLast();

        List<MessageRecord> allMessages = contact.messages();
        int maxInitialCap = Math.max(runnerProperties.getMaxInitialHistoryMessages(), firstTurn.peerBurst().size());
        int upToFirstTurnEndIdx = findMessageIndex(allMessages, firstTurnMaxPeerMsg.msgId()) + 1;
        int startCapIdx = Math.max(0, upToFirstTurnEndIdx - maxInitialCap);
        List<MessageRecord> candidateInitial = new ArrayList<>(allMessages.subList(startCapIdx, upToFirstTurnEndIdx));
        Set<Long> firstTurnPeerMsgIds = collectMsgIds(firstTurn.peerBurst());
        // ADR 0014 §3, ADR 0016 §5.1: strip future chosen == true owner reactions from Turn 0's
        // peerBurst before renderColdStartHistory so PromptAssembler neither leaks owner reactions
        // nor synthesizes a future ASSISTANT(send_reaction) turn before Turn 0 is evaluated.
        for (int i = 0; i < candidateInitial.size(); i++) {
            MessageRecord m = candidateInitial.get(i);
            if (firstTurnPeerMsgIds.contains(m.msgId())) {
                candidateInitial.set(i, withoutChosenReactions(m));
            }
        }

        // ADR 0003 §1, ADR 0014 §6: render bounded-tail multi-turn cold-start history (or flat when N=0)
        // and trim older prior context to initial_history_budget_tokens while preserving Turn 0's peer burst.
        PromptAssembler.ColdStartHistoryWindow coldWindow = promptAssembler.renderColdStartHistoryWithinBudget(
                candidateInitial,
                Set.of(firstPeerMsg.msgId()),
                policy.initialHistoryBudgetTokens(),
                zoneId,
                contact.mediaArtifacts(),
                Set.of(),
                effectiveStickerVisuals,
                shapedToolNames,
                sessionGroundedStickerIds,
                effectiveColdStartTurns);
        List<MessageRecord> keptMessages = coldWindow.keptMessages();
        List<LlmMessage> initialHistory = coldWindow.history();
        Map<Long, CacheSession.MessageSnapshot> snapshots = coldWindow.snapshots();
        int initialBlock3Tokens = coldWindow.estimatedTokens();

        long initialLastMsgId = firstTurnMaxPeerMsg.msgId();
        Long initialLastTs = firstTurnMaxPeerMsg.timestamp();
        Long windowStartMsgId = coldWindow.windowStartMsgId();
        String stickySessionId = "tg-eval-" + contact.chatId() + "-w" + windowIndex;

        CacheSession session = new CacheSession(
                contact.chatId(),
                stickySessionId,
                stickySessionId,
                CacheSession.SessionFingerprint.of(policy, List.of()),
                styleProfile,
                sessionGroundedStickerIds,
                block1,
                List.of(),
                block2,
                List.of(),
                List.of(),
                Map.of(),
                windowStartMsgId,
                initialLastMsgId,
                initialLastTs,
                snapshots,
                initialHistory,
                Instant.ofEpochSecond(firstTurnMaxPeerMsg.timestamp()));

        int block1Tokens = TokenEstimator.estimateTokens(block1);
        int block2Tokens = TokenEstimator.estimateTokens(block2);

        long firstTurnPeerStartId = firstPeerMsg.msgId();
        List<MessageRecord> priorOnly = keptMessages.stream()
                .filter(m -> m.msgId() < firstTurnPeerStartId)
                .toList();
        int priorFrom = Math.max(0, priorOnly.size() - ReplayReport.MAX_PRIOR_CONTEXT_MESSAGES);
        List<PriorMessageSummary> priorContext = priorOnly.subList(priorFrom, priorOnly.size()).stream()
                .map(m -> new PriorMessageSummary(
                        m.msgId(),
                        m.timestamp(),
                        m.isOutgoing(),
                        m.origin(),
                        m.text(),
                        m.mediaType(),
                        m.replyToMsgId()))
                .toList();

        List<TurnResult> turnResults = new ArrayList<>(turns.size());
        int maxRounds = Math.max(1, runnerProperties.getMaxToolRounds());

        for (int turnIdx = 0; turnIdx < turns.size(); turnIdx++) {
            PairedTurn turn = turns.get(turnIdx);
            long currentMaxPeerMsgId = turn.peerBurst().getLast().msgId();
            Instant turnTime = Instant.ofEpochSecond(turn.peerBurst().getLast().timestamp());
            String block4Suffix = promptAssembler.buildBlock4VolatileSuffix(
                    turnTime, zoneId, turn.peerBurst().size(), null, List.of());

            List<LlmMessage> stableBlock3 = session.appendOnlyHistory();
            int estimatedPromptTokens = block1Tokens
                    + block2Tokens
                    + CacheSession.estimateMessages(stableBlock3)
                    + TokenEstimator.estimateTokens(block4Suffix);

            TurnResult result;
            if (config.dryRunPrompts()) {
                result = buildTurnResult(
                        contact.chatId(),
                        windowIndex,
                        turnIdx,
                        turn,
                        "dry_run",
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        List.of("dry_run"),
                        List.of(),
                        List.of(),
                        0,
                        0,
                        LlmUsage.ZERO,
                        0L,
                        estimatedPromptTokens);
            } else {
                result = executeLiveTurn(
                        contact,
                        policy,
                        session,
                        systemBlocks,
                        toolDefs,
                        stableBlock3,
                        block4Suffix,
                        windowIndex,
                        turnIdx,
                        turn,
                        currentMaxPeerMsgId,
                        maxRounds,
                        estimatedPromptTokens,
                        zoneId,
                        effectiveStickerVisuals);
            }
            turnResults.add(result);

            if (turnIdx + 1 < turns.size()) {
                advanceTeacherForcedBlock3(
                        contact,
                        session,
                        turn,
                        turns.get(turnIdx + 1),
                        turnIdx,
                        zoneId,
                        effectiveStickerVisuals,
                        shapedToolNames,
                        effectiveColdStartTurns);
            }
        }

        String styleProfileSource = resolvedStyle == null
                ? ReplayReport.STYLE_SOURCE_COLD_START
                : (resolvedStyle.isLibraryTemplate()
                        ? ReplayReport.STYLE_SOURCE_LIBRARY
                        : (resolvedStyle.curated()
                                ? ReplayReport.STYLE_SOURCE_CURATED
                                : ReplayReport.STYLE_SOURCE_JSON));
        String pragmaticsSource = resolvedPragmatics == null
                ? ReplayReport.PRAGMATICS_SOURCE_NONE
                : (resolvedPragmatics.isLibraryTemplate()
                        ? ReplayReport.PRAGMATICS_SOURCE_LIBRARY
                        : ReplayReport.PRAGMATICS_SOURCE_CURATED);
        WindowSummary summary = new WindowSummary(
                contact.chatId(),
                contact.displayName(),
                windowIndex,
                policy.primaryTag(),
                policy.model(),
                policy.reasoningEffort().yamlValue(),
                resolvedStyle != null,
                styleProfileSource,
                pragmaticsSource,
                sessionGroundedStickerIds.size(),
                shapedToolNames,
                block1Tokens,
                block2Tokens,
                initialBlock3Tokens,
                keptMessages.size(),
                priorContext,
                firstTurn.peerBurst().getFirst().timestamp(),
                turns.getLast().ownerMessages().getLast().timestamp());

        return new WindowExecutionOutcome(summary, turnResults);
    }

    private TurnResult executeLiveTurn(
            ContactHistory contact,
            ResolvedPolicy policy,
            CacheSession session,
            List<PromptBlock> systemBlocks,
            List<LlmToolDefinition> toolDefs,
            List<LlmMessage> initialBlock3,
            String block4Suffix,
            int windowIndex,
            int turnIndex,
            PairedTurn turn,
            long currentMaxPeerMsgId,
            int maxRounds,
            int estimatedPromptTokens,
            ZoneId zoneId,
            Map<String, String> stickerVisualSummaries)
            throws InterruptedException {
        List<LlmMessage> workingHistory = new ArrayList<>(initialBlock3);
        Set<Long> currentTurnPeerMsgIds = collectMsgIds(turn.peerBurst());
        LlmUsage totalUsage = LlmUsage.ZERO;
        long totalLatencyMs = 0L;
        int toolRounds = 0;

        String terminalAction = "noop";
        boolean escalationCalled = false;
        List<DialogWriteBatchEngine.CommittedWrite> committedWritesInTurn = new ArrayList<>();
        List<String> accumulatedBubbles = new ArrayList<>();
        List<BubbleSummary> accumulatedStructuredBubbles = new ArrayList<>();
        Long envoyReplyToMsgId = null;
        String envoyReactionEmoji = null;
        String envoyStickerId = null;
        List<String> accumulatedReactions = new ArrayList<>();
        List<String> accumulatedStickerIds = new ArrayList<>();
        int invalidStickerIdCount = 0;

        for (int round = 0; round < maxRounds; round++) {
            List<LlmMessage> requestMessages = PromptAssembler.assembleRequestMessages(workingHistory, block4Suffix);
            LlmRequest request = new LlmRequest(
                    contact.chatId(),
                    session.stickySessionId(),
                    policy.model(),
                    policy.cacheTtl(),
                    policy.reasoningEffort(),
                    toolDefs,
                    systemBlocks,
                    requestMessages,
                    null,
                    null);

            LlmResponse response = llmRouter.complete(request);
            totalUsage = totalUsage.plus(response.usage());
            totalLatencyMs += response.latencyMs();
            toolRounds++;

            if (!response.hasToolCalls()) {
                // ADR 0016 §2, §5.4: preserve already-committed writes on a trailing text-only round.
                terminalAction = !committedWritesInTurn.isEmpty()
                        ? DialogWriteBatchEngine.resolveCommittedTerminalAction(committedWritesInTurn)
                        : "noop";
                break;
            }

            List<LlmToolCall> calls = response.toolCalls();
            List<LlmContentPart> assistantParts = new ArrayList<>();
            if (response.textContent() != null && !response.textContent().isBlank()) {
                assistantParts.add(new LlmContentPart.TextPart(response.textContent()));
            }
            for (LlmToolCall call : calls) {
                assistantParts.add(new LlmContentPart.ToolUsePart(
                        call.id(), call.name(), call.arguments(), call.thoughtSignature(), false));
            }
            LlmMessage assistantMsg = new LlmMessage(
                    LlmMessage.Role.ASSISTANT,
                    assistantParts,
                    false,
                    response.reasoningContent(),
                    response.reasoningDetails());

            LlmContentPart.ToolResultPart[] resultSlots = new LlmContentPart.ToolResultPart[calls.size()];
            boolean turnFinished = false;
            int firstActionIdx = DialogWriteBatchEngine.findFirstActionIndex(calls);

            // 1. Execute any leading non-terminal tool calls sequentially.
            for (int i = 0; i < firstActionIdx; i++) {
                LlmToolCall call = calls.get(i);
                ToolEvalOutcome outcome = executeInMemoryTool(
                        call,
                        contact,
                        currentMaxPeerMsgId,
                        currentTurnPeerMsgIds,
                        zoneId,
                        stickerVisualSummaries);
                resultSlots[i] = new LlmContentPart.ToolResultPart(
                        call.id(), call.name(), outcome.resultJson(), outcome.isError());
            }

            if (firstActionIdx < calls.size()) {
                DialogWriteBatchEngine.ActionTailPlan tailPlan = writeBatchEngine.planActionTail(
                        calls, firstActionIdx, committedWritesInTurn, session.groundedStickerIds(), resultSlots);
                switch (tailPlan) {
                    case DialogWriteBatchEngine.ActionTailPlan.RetryRound retry ->
                            invalidStickerIdCount += retry.invalidStickerIdCount();
                    case DialogWriteBatchEngine.ActionTailPlan.CompletedOnCommittedWrites completed -> {
                        terminalAction = completed.terminalAction();
                        turnFinished = true;
                    }
                    case DialogWriteBatchEngine.ActionTailPlan.ExecuteExclusiveControl exclusive -> {
                        LlmToolCall firstAction = exclusive.call();
                        ToolEvalOutcome outcome = executeInMemoryTool(
                                firstAction,
                                contact,
                                currentMaxPeerMsgId,
                                currentTurnPeerMsgIds,
                                zoneId,
                                stickerVisualSummaries);
                        resultSlots[exclusive.callIndex()] = new LlmContentPart.ToolResultPart(
                                firstAction.id(), firstAction.name(), outcome.resultJson(), outcome.isError());
                        if (outcome.terminal()) {
                            if ("escalate_to_owner".equals(outcome.terminalAction())) {
                                escalationCalled = true;
                            }
                            terminalAction = outcome.terminalAction();
                            if (committedWritesInTurn.isEmpty()) {
                                accumulatedBubbles.addAll(outcome.bubbles());
                            }
                            turnFinished = true;
                        }
                    }
                    case DialogWriteBatchEngine.ActionTailPlan.ExecuteWritePrefix prefix -> {
                        invalidStickerIdCount += prefix.invalidStickerIdCount();
                        List<ValidatedWriteSpec> validSpecs = prefix.validSpecs();
                        for (int j = 0; j < validSpecs.size(); j++) {
                            LlmToolCall writeCall = calls.get(prefix.netStartIdx() + j);
                            ValidatedWriteSpec spec = validSpecs.get(j);
                            String jobId = "eval-" + spec.toolName() + "-" + (committedWritesInTurn.size() + 1);
                            committedWritesInTurn.add(new DialogWriteBatchEngine.CommittedWrite(
                                    spec.toolName(), spec.canonicalArgsKey(), jobId));
                            resultSlots[prefix.netStartIdx() + j] = new LlmContentPart.ToolResultPart(
                                    writeCall.id(),
                                    writeCall.name(),
                                    toJson(DialogWriteBatchEngine.orderedMap(
                                            "status", "queued",
                                            "origin", "envoy (proxy)",
                                            "job_id", jobId)),
                                    false);

                            switch (spec) {
                                case ValidatedWriteSpec.SendMessage sm -> {
                                    for (OutboundBubble bubble : sm.bubbles()) {
                                        accumulatedBubbles.add(bubble.text());
                                        accumulatedStructuredBubbles.add(
                                                new BubbleSummary(bubble.text(), bubble.replyToMsgId()));
                                        if (envoyReplyToMsgId == null && bubble.replyToMsgId() != null) {
                                            envoyReplyToMsgId = bubble.replyToMsgId();
                                        }
                                    }
                                }
                                case ValidatedWriteSpec.SendReaction sr -> {
                                    String cleanEmoji = sr.emoji() == null ? null : sr.emoji().strip();
                                    if (cleanEmoji != null && !cleanEmoji.isBlank()) {
                                        accumulatedReactions.add(cleanEmoji);
                                        if (envoyReactionEmoji == null) {
                                            envoyReactionEmoji = cleanEmoji;
                                        }
                                    }
                                }
                                case ValidatedWriteSpec.SendSticker st -> {
                                    accumulatedStickerIds.add(st.stickerId());
                                    if (envoyStickerId == null) {
                                        envoyStickerId = st.stickerId();
                                    }
                                    if (envoyReplyToMsgId == null && st.replyToMsgId() != null) {
                                        envoyReplyToMsgId = st.replyToMsgId();
                                    }
                                }
                                case ValidatedWriteSpec.EditMessage em -> accumulatedBubbles.add(em.text());
                                case ValidatedWriteSpec.DeleteMessage ignored -> {}
                                case ValidatedWriteSpec.MarkAsRead ignored -> {}
                            }
                        }

                        DialogWriteBatchEngine.PrefixCompletion completion = writeBatchEngine.completeWritePrefix(
                                calls, prefix, committedWritesInTurn, resultSlots);
                        if (completion.turnFinished()) {
                            terminalAction = completion.terminalAction();
                            turnFinished = true;
                        }
                    }
                }
            }

            LlmMessage toolResultMsg = new LlmMessage(
                    LlmMessage.Role.TOOL_RESULT,
                    List.copyOf(Arrays.asList(resultSlots)),
                    false,
                    null,
                    List.of());
            workingHistory.add(assistantMsg);
            workingHistory.add(toolResultMsg);

            if (turnFinished) {
                break;
            }
        }

        if (!escalationCalled && !committedWritesInTurn.isEmpty()) {
            terminalAction = DialogWriteBatchEngine.resolveCommittedTerminalAction(committedWritesInTurn);
        }

        List<String> executedActions = DialogWriteBatchEngine.buildExecutedActions(
                committedWritesInTurn, terminalAction, escalationCalled);

        return buildTurnResult(
                contact.chatId(),
                windowIndex,
                turnIndex,
                turn,
                terminalAction,
                List.copyOf(accumulatedBubbles),
                List.copyOf(accumulatedStructuredBubbles),
                envoyReplyToMsgId,
                envoyReactionEmoji,
                envoyStickerId,
                executedActions,
                List.copyOf(accumulatedReactions),
                List.copyOf(accumulatedStickerIds),
                invalidStickerIdCount,
                toolRounds,
                totalUsage,
                totalLatencyMs,
                estimatedPromptTokens);
    }

    /**
     * Advances Block 3 strictly append-only via teacher forcing (ADR 0003 §2, ADR 0014 §2, ADR 0016 §5.4):
     * emits chronological multi-tool batches ({@code [send_reaction, send_message, send_sticker, ...]})
     * with {@code synthetic = true} matching {@code PromptAssembler.renderColdStartHistory}, or {@code noop}
     * for un-tooled media-only turns, followed by the next turn's {@code <new_messages>} {@code USER} chunk
     * reconciling delivered {@code daemon} bubbles/stickers identically to {@code DialogTurnRunner.reconcileWarmSession}.
     */
    private void advanceTeacherForcedBlock3(
            ContactHistory contact,
            CacheSession session,
            PairedTurn completedTurn,
            PairedTurn nextTurn,
            int turnIndex,
            ZoneId zoneId,
            Map<String, String> stickerVisualSummaries,
            List<String> shapedToolNames,
            int effectiveColdStartTurns) {
        Set<Long> daemonSentIds = new LinkedHashSet<>();
        boolean hasReactionTool = shapedToolNames != null && shapedToolNames.contains("send_reaction");
        Set<String> groundedStickers = session.groundedStickerIds();

        List<LlmContentPart> assistantParts = new ArrayList<>();
        List<LlmContentPart> toolResultParts = new ArrayList<>();
        int callIdx = 0;

        if (hasReactionTool) {
            for (MessageRecord peerMsg : completedTurn.peerBurst()) {
                for (MessageReaction r : peerMsg.reactions()) {
                    if (r != null && r.chosen() && r.emoji() != null && !r.emoji().isBlank()) {
                        String callId = "hist_turn_" + turnIndex + "_" + (callIdx++) + "_" + peerMsg.msgId();
                        Map<String, Object> reactArgs = new LinkedHashMap<>();
                        reactArgs.put("msg_id", peerMsg.msgId());
                        reactArgs.put("emoji", r.emoji());
                        assistantParts.add(
                                new LlmContentPart.ToolUsePart(callId, "send_reaction", reactArgs, null, true));
                        toolResultParts.add(new LlmContentPart.ToolResultPart(
                                callId,
                                "send_reaction",
                                HistoryTranscriptRenderer.SYNTHETIC_OWNER_REACTION_RESULT_JSON,
                                false));
                    }
                }
            }
        }

        List<MessageRecord> pendingTextRun = new ArrayList<>();
        for (MessageRecord ownerMsg : completedTurn.ownerMessages()) {
            if (ownerMsg.text() != null && !ownerMsg.text().isBlank()) {
                pendingTextRun.add(ownerMsg);
                daemonSentIds.add(ownerMsg.msgId());
            } else if (isGroundedSticker(ownerMsg, groundedStickers)) {
                if (!pendingTextRun.isEmpty()) {
                    flushTeacherForcedTextRun(
                            turnIndex, callIdx++, pendingTextRun, assistantParts, toolResultParts);
                    pendingTextRun.clear();
                }
                String callId = "hist_turn_" + turnIndex + "_" + (callIdx++) + "_" + ownerMsg.msgId();
                String stickerId = ownerMsg.mediaMeta().stickerId().strip();
                Map<String, Object> stickerArgs = new LinkedHashMap<>();
                stickerArgs.put("sticker_id", stickerId);
                if (ownerMsg.replyToMsgId() != null) {
                    stickerArgs.put("reply_to_msg_id", ownerMsg.replyToMsgId());
                }
                daemonSentIds.add(ownerMsg.msgId());
                assistantParts.add(
                        new LlmContentPart.ToolUsePart(callId, "send_sticker", stickerArgs, null, true));
                toolResultParts.add(new LlmContentPart.ToolResultPart(
                        callId,
                        "send_sticker",
                        HistoryTranscriptRenderer.formatSentMsgIdsJson(List.of(ownerMsg.msgId())),
                        false));
            }
        }
        if (!pendingTextRun.isEmpty()) {
            flushTeacherForcedTextRun(turnIndex, callIdx++, pendingTextRun, assistantParts, toolResultParts);
            pendingTextRun.clear();
        }

        if (assistantParts.isEmpty()) {
            String toolCallId = "hist_turn_" + turnIndex + "_0_" + completedTurn.ownerMessages().getFirst().msgId();
            assistantParts.add(new LlmContentPart.ToolUsePart(toolCallId, "noop", Map.of(), null, true));
            toolResultParts.add(
                    new LlmContentPart.ToolResultPart(toolCallId, "noop", "{\"status\":\"ok\"}", false));
        }

        session.appendHistoryMessage(new LlmMessage(LlmMessage.Role.ASSISTANT, assistantParts, false, null, List.of()));
        session.appendHistoryMessage(new LlmMessage(LlmMessage.Role.TOOL_RESULT, toolResultParts, false, null, List.of()));

        // ADR 0014 §2: match DialogTurnRunner.reconcileWarmSession — render Turn k's tool-sent messages
        // with origin="daemon" in <new_messages> so reply-to #ids resolve and baseline Block 3 matches production,
        // while keeping un-tooled media-only owner messages intact without duplication.
        Set<Long> nextPeerMsgIds = collectMsgIds(nextTurn.peerBurst());
        long firstOwnerMsgId = completedTurn.ownerMessages().getFirst().msgId();
        long upToNextPeerMsgId = nextTurn.peerBurst().getLast().msgId();
        List<MessageRecord> nextMessages = new ArrayList<>();
        for (MessageRecord m : contact.messages()) {
            if (m.msgId() >= firstOwnerMsgId && m.msgId() <= upToNextPeerMsgId) {
                MessageRecord reconciled = daemonSentIds.contains(m.msgId()) ? withDaemonOrigin(m) : m;
                // ADR 0014 §3, ADR 0016 §5.4: strip future chosen == true owner reactions from the
                // next evaluated peerBurst before renderHistoryChunk so Turn k+1 never sees future
                // owner reactions in <new_messages>.
                if (nextPeerMsgIds.contains(reconciled.msgId())) {
                    reconciled = withoutChosenReactions(reconciled);
                }
                nextMessages.add(reconciled);
            }
        }
        if (nextMessages.isEmpty()) {
            nextMessages = nextTurn.peerBurst().stream()
                    .map(HistoricalReplayEvaluator::withoutChosenReactions)
                    .toList();
        }

        List<LlmMessage> nextHistory = promptAssembler.renderWarmHistory(
                nextMessages,
                session.seenSnapshots(),
                session.lastTimestampSec(),
                zoneId,
                contact.mediaArtifacts(),
                Set.of(),
                stickerVisualSummaries,
                shapedToolNames,
                session.groundedStickerIds(),
                effectiveColdStartTurns > 0 ? Integer.MAX_VALUE : 0,
                turnIndex + 1);
        for (LlmMessage msg : nextHistory) {
            session.appendHistoryMessage(msg);
        }
        for (MessageRecord m : nextMessages) {
            session.advanceWatermark(m.msgId(), m.timestamp());
        }
    }

    ToolEvalOutcome executeInMemoryTool(
            LlmToolCall call,
            ContactHistory contact,
            long maxAllowedMsgId,
            Set<Long> currentTurnPeerMsgIds,
            ZoneId zoneId,
            Map<String, String> stickerVisualSummaries) {
        Map<String, Object> args = call.arguments();
        return switch (call.name()) {
            case "read_chat" -> {
                ReadChatResponse resp = executeReadChatInMemory(
                        contact,
                        maxAllowedMsgId,
                        currentTurnPeerMsgIds,
                        asInteger(args.get("limit")),
                        DialogWriteBatchEngine.asLong(args.get("before_msg_id")),
                        DialogWriteBatchEngine.asLong(args.get("around_msg_id")),
                        DialogWriteBatchEngine.asLong(args.get("after_msg_id")));
                // ADR 0014 §6: render mid-turn read_chat in compact enriched Block 3 lines.
                String payload = promptAssembler.renderReadChatCompact(
                        resp, zoneId, contact.mediaArtifacts(), stickerVisualSummaries);
                yield ToolEvalOutcome.nonTerminal(payload);
            }
            case "search_chat_history" -> {
                String query = asString(args.get("query"));
                if (query == null || query.isBlank()) {
                    yield ToolEvalOutcome.error("{\"error\":\"query is required\"}");
                }
                SearchChatHistoryResponse resp = executeSearchInMemory(
                        contact, maxAllowedMsgId, query, asInteger(args.get("limit")));
                yield ToolEvalOutcome.nonTerminal(toJson(resp));
            }
            case "save_shadow_draft" -> {
                List<String> bubbles = extractBubbles(args.get("bubbles"));
                if (bubbles.isEmpty()) {
                    yield ToolEvalOutcome.error("{\"error\":\"bubbles must contain at least one non-blank string\"}");
                }
                yield ToolEvalOutcome.terminal(
                        "save_shadow_draft",
                        bubbles,
                        toJson(Map.of("draft_id", "eval-draft", "status", "pending")));
            }
            case "escalate_to_owner" -> {
                String reason = asString(args.get("reason"));
                if (reason == null || reason.isBlank()) {
                    reason = "unspecified";
                }
                List<String> stallBubbles = extractBubbles(args.get("soft_stall_bubbles"));
                yield ToolEvalOutcome.terminal(
                        "escalate_to_owner",
                        stallBubbles,
                        toJson(Map.of("status", "escalated", "reason", reason)));
            }
            case "noop" -> ToolEvalOutcome.terminal(
                    "noop",
                    List.of(),
                    toJson(Map.of(
                            "status",
                            "noop",
                            "reason",
                            Objects.requireNonNullElse(asString(args.get("reason")), ""))));
            default -> ToolEvalOutcome.error(
                    toJson(Map.of("error", "Tool '" + call.name() + "' is unavailable in offline replay mode")));
        };
    }

    /**
     * Serves {@code read_chat} strictly from the in-memory snapshot clamped to {@code msg_id <= maxAllowedMsgId}
     * to guarantee zero future message leakage (ADR 0003 §2), stripping future {@code chosen == true} owner
     * reactions from the currently evaluated {@code turn.peerBurst()} (ADR 0014 §3, ADR 0016 §5.1, §5.4).
     */
    static ReadChatResponse executeReadChatInMemory(
            ContactHistory contact,
            long maxAllowedMsgId,
            Set<Long> currentTurnPeerMsgIds,
            Integer limit,
            Long beforeMsgId,
            Long aroundMsgId,
            Long afterMsgId) {
        int effectiveLimit = limit == null ? DEFAULT_READ_CHAT_LIMIT : Math.clamp(limit, 1, MAX_READ_CHAT_LIMIT);
        List<MessageRecord> visible = contact.messages().stream()
                .filter(m -> m.msgId() <= maxAllowedMsgId)
                .toList();

        List<MessageRecord> slice;
        boolean hasMore;

        if (aroundMsgId != null) {
            if (visible.isEmpty()) {
                slice = List.of();
                hasMore = false;
            } else {
                int anchorIdx = 0;
                for (int i = 0; i < visible.size(); i++) {
                    if (visible.get(i).msgId() <= aroundMsgId) {
                        anchorIdx = i;
                    } else {
                        break;
                    }
                }
                int half = effectiveLimit / 2;
                int start = Math.max(0, anchorIdx - half);
                int end = Math.min(visible.size(), start + effectiveLimit);
                start = Math.max(0, end - effectiveLimit);
                slice = visible.subList(start, end);
                hasMore = start > 0 || end < visible.size();
            }
        } else if (afterMsgId != null) {
            List<MessageRecord> after = visible.stream()
                    .filter(m -> m.msgId() > afterMsgId)
                    .toList();
            int end = Math.min(effectiveLimit, after.size());
            slice = after.subList(0, end);
            hasMore = after.size() > effectiveLimit;
        } else if (beforeMsgId != null) {
            List<MessageRecord> before = visible.stream()
                    .filter(m -> m.msgId() < beforeMsgId)
                    .toList();
            int start = Math.max(0, before.size() - effectiveLimit);
            slice = before.subList(start, before.size());
            hasMore = start > 0;
        } else {
            int start = Math.max(0, visible.size() - effectiveLimit);
            slice = visible.subList(start, visible.size());
            hasMore = start > 0;
        }

        Set<Long> stripIds = currentTurnPeerMsgIds == null ? Set.of() : currentTurnPeerMsgIds;
        // ADR 0014 §3, ADR 0016 §5.1, §5.4: strip future chosen == true owner reactions from the
        // currently evaluated turn's peerBurst before PromptAssembler.renderReadChatCompact renders the slice.
        List<MessageRecord> sanitizedSlice = stripIds.isEmpty()
                ? List.copyOf(slice)
                : slice.stream()
                        .map(m -> stripIds.contains(m.msgId()) ? withoutChosenReactions(m) : m)
                        .toList();

        Long nextBefore = sanitizedSlice.isEmpty() ? null : sanitizedSlice.getFirst().msgId();
        Long nextAfter = sanitizedSlice.isEmpty() ? null : sanitizedSlice.getLast().msgId();
        Long lastHumanAt = visible.stream()
                .filter(ReplayMessagesDbReader::isAuthenticOwnerReply)
                .map(MessageRecord::timestamp)
                .max(Long::compareTo)
                .orElse(null);

        return new ReadChatResponse(
                contact.chatId(),
                contact.displayName(),
                contact.username(),
                null,
                null,
                false,
                0,
                false,
                lastHumanAt,
                null,
                null,
                sanitizedSlice,
                hasMore,
                nextBefore,
                nextAfter,
                false,
                null,
                false,
                null,
                null,
                null);
    }

    /**
     * Serves {@code search_chat_history} strictly from the in-memory snapshot clamped to
     * {@code msg_id <= maxAllowedMsgId} to guarantee zero future message leakage (ADR 0003 §2).
     */
    static SearchChatHistoryResponse executeSearchInMemory(
            ContactHistory contact,
            long maxAllowedMsgId,
            String query,
            Integer limit) {
        int effectiveLimit = limit == null ? DEFAULT_SEARCH_LIMIT : Math.clamp(limit, 1, MAX_SEARCH_LIMIT);
        String needle = query.strip().toLowerCase(Locale.ROOT);
        List<MessageRecord> visible = contact.messages().stream()
                .filter(m -> m.msgId() <= maxAllowedMsgId)
                .toList();

        List<SearchMatch> matches = new ArrayList<>();
        for (int i = visible.size() - 1; i >= 0 && matches.size() < effectiveLimit; i--) {
            MessageRecord m = visible.get(i);
            if (m.text() != null && m.text().toLowerCase(Locale.ROOT).contains(needle)) {
                matches.add(new SearchMatch(
                        m.msgId(),
                        m.timestamp(),
                        m.origin(),
                        m.isOutgoing(),
                        m.text(),
                        buildSnippet(m.text(), needle)));
            }
        }
        return new SearchChatHistoryResponse(contact.chatId(), query, matches);
    }

    private static String buildSnippet(String text, String needleLower) {
        if (text.length() <= 140) {
            return text;
        }
        int idx = text.toLowerCase(Locale.ROOT).indexOf(needleLower);
        if (idx < 0) {
            return text.substring(0, 140) + "...";
        }
        int start = Math.max(0, idx - 40);
        int end = Math.min(text.length(), idx + needleLower.length() + 80);
        return (start > 0 ? "..." : "") + text.substring(start, end) + (end < text.length() ? "..." : "");
    }

    static List<CandidateWindow> extractCandidateWindows(
            EvaluatedContact contact, long sessionGapSec, int turnsPerWindow) {
        List<MessageRecord> messages = contact.contact().messages();
        if (messages.isEmpty()) {
            return List.of();
        }

        List<List<MessageRecord>> sessions = new ArrayList<>();
        List<MessageRecord> currentSession = new ArrayList<>();
        MessageRecord prev = null;
        for (MessageRecord msg : messages) {
            if (prev != null && (msg.timestamp() - prev.timestamp()) >= sessionGapSec) {
                sessions.add(currentSession);
                currentSession = new ArrayList<>();
            }
            currentSession.add(msg);
            prev = msg;
        }
        if (!currentSession.isEmpty()) {
            sessions.add(currentSession);
        }

        List<CandidateWindow> windows = new ArrayList<>();
        for (List<MessageRecord> sessionMsgs : sessions) {
            List<PairedTurn> sessionTurns = pairSessionTurns(sessionMsgs);
            if (sessionTurns.size() < turnsPerWindow) {
                continue;
            }
            for (int start = 0; start + turnsPerWindow <= sessionTurns.size(); start += turnsPerWindow) {
                windows.add(new CandidateWindow(
                        contact,
                        List.copyOf(sessionTurns.subList(start, start + turnsPerWindow))));
            }
        }
        return windows;
    }

    private static List<PairedTurn> pairSessionTurns(List<MessageRecord> sessionMsgs) {
        List<PairedTurn> turns = new ArrayList<>();
        List<MessageRecord> pendingPeerBurst = new ArrayList<>();

        int i = 0;
        while (i < sessionMsgs.size()) {
            MessageRecord msg = sessionMsgs.get(i);
            if (!msg.isOutgoing()) {
                pendingPeerBurst.add(msg);
                i++;
            } else if (ReplayMessagesDbReader.isAuthenticOwnerReply(msg)) {
                List<MessageRecord> ownerGroup = new ArrayList<>();
                while (i < sessionMsgs.size() && ReplayMessagesDbReader.isAuthenticOwnerReply(sessionMsgs.get(i))) {
                    ownerGroup.add(sessionMsgs.get(i));
                    i++;
                }
                if (!pendingPeerBurst.isEmpty()) {
                    turns.add(new PairedTurn(List.copyOf(pendingPeerBurst), List.copyOf(ownerGroup)));
                    pendingPeerBurst.clear();
                }
            } else {
                // Outgoing daemon reply interrupts pairing between prior peer burst and later human replies.
                pendingPeerBurst.clear();
                i++;
            }
        }
        return turns;
    }

    private static int findMessageIndex(List<MessageRecord> messages, long targetMsgId) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).msgId() == targetMsgId) {
                return i;
            }
        }
        return messages.size() - 1;
    }

    private static ResolvedPolicy applyOverrides(
            ResolvedPolicy base, String modelOverride, ReasoningEffort effortOverride) {
        if ((modelOverride == null || modelOverride.isBlank()) && effortOverride == null) {
            return base;
        }
        String effectiveModel = (modelOverride == null || modelOverride.isBlank())
                ? base.model()
                : modelOverride.strip();
        ReasoningEffort effectiveEffort = effortOverride == null ? base.reasoningEffort() : effortOverride;
        return new ResolvedPolicy(
                base.chatId(),
                base.primaryTag(),
                base.appliedModifiers(),
                base.chatOverrideApplied(),
                base.mode(),
                base.honchoSync(),
                base.allowedHonchoScopes(),
                base.toolpack(),
                effectiveModel,
                effectiveEffort,
                base.cacheTtl(),
                base.sessionIdleTtl(),
                base.coldStartVoiceNotes(),
                base.instructions(),
                base.pickupCurve(),
                base.mediaRules(),
                base.styleSampleTurns(),
                base.sttModel(),
                base.sttExtractTone(),
                base.visionSummaryModel(),
                base.initialHistoryBudgetTokens(),
                base.dynamicContextBudgetTokens(),
                base.typingPatience(),
                base.focus(),
                base.takeoverCooldown(),
                base.styleProfile());
    }

    private static TurnResult buildTurnResult(
            long chatId,
            int windowIndex,
            int turnIndex,
            PairedTurn turn,
            String terminalAction,
            List<String> envoyBubbles,
            List<BubbleSummary> envoyBubblesStructured,
            Long envoyReplyToMsgId,
            String envoyReactionEmoji,
            String envoyStickerId,
            List<String> envoyExecutedActions,
            List<String> envoyReactions,
            List<String> envoyStickerIds,
            int invalidStickerIdCount,
            int toolRounds,
            LlmUsage usage,
            long latencyMs,
            int estimatedPromptTokens) {
        List<PeerMessageSummary> peerSummaries = turn.peerBurst().stream()
                .map(m -> new PeerMessageSummary(m.msgId(), m.timestamp(), m.text(), m.mediaType()))
                .toList();
        List<String> historicalBubbles = new ArrayList<>();
        List<BubbleSummary> historicalBubblesStructured = new ArrayList<>();
        String historicalOwnerStickerId = null;
        for (MessageRecord m : turn.ownerMessages()) {
            if (m.text() != null && !m.text().isBlank()) {
                historicalBubbles.add(m.text());
                historicalBubblesStructured.add(new BubbleSummary(m.text(), m.replyToMsgId()));
            }
            if (historicalOwnerStickerId == null
                    && m.mediaMeta() != null
                    && m.mediaMeta().stickerId() != null
                    && !m.mediaMeta().stickerId().isBlank()) {
                historicalOwnerStickerId = m.mediaMeta().stickerId().strip();
            }
        }
        Long historicalReplyTo = extractFirstReplyToMsgId(turn.ownerMessages());
        return new TurnResult(
                chatId,
                windowIndex,
                turnIndex,
                peerSummaries,
                historicalBubbles,
                historicalBubblesStructured,
                historicalReplyTo,
                historicalOwnerStickerId,
                terminalAction,
                envoyBubbles,
                envoyBubblesStructured,
                envoyReplyToMsgId,
                envoyReactionEmoji,
                envoyStickerId,
                envoyExecutedActions,
                envoyReactions,
                envoyStickerIds,
                invalidStickerIdCount,
                toolRounds,
                usage.inputTokens(),
                usage.outputTokens(),
                usage.reasoningTokens(),
                usage.cacheCreationInputTokens(),
                usage.cacheReadInputTokens(),
                usage.costUsd(),
                usage.costRub(),
                latencyMs,
                estimatedPromptTokens);
    }

    private static boolean hasCuratorModelConfigured(
            PolicyCatalog.Defaults.StyleCurator config, ResolvedPolicy policy) {
        if (config == null || config.model() == null || config.model().isBlank()) {
            return false;
        }
        String configured = config.model().trim();
        if ("same".equalsIgnoreCase(configured)) {
            if (policy == null || policy.model() == null || policy.model().isBlank()) {
                return false;
            }
            return !"none".equalsIgnoreCase(policy.model().trim());
        }
        return !"none".equalsIgnoreCase(configured);
    }

    private static void flushTeacherForcedTextRun(
            int turnIndex,
            int callIdx,
            List<MessageRecord> textRun,
            List<LlmContentPart> assistantParts,
            List<LlmContentPart> toolResultParts) {
        List<Map<String, Object>> structuredBubbles = new ArrayList<>(textRun.size());
        List<Long> sentMsgIds = new ArrayList<>(textRun.size());
        for (MessageRecord ownerMsg : textRun) {
            Map<String, Object> bubble = new LinkedHashMap<>();
            bubble.put("text", ownerMsg.text());
            if (ownerMsg.replyToMsgId() != null) {
                bubble.put("reply_to_msg_id", ownerMsg.replyToMsgId());
            }
            structuredBubbles.add(bubble);
            sentMsgIds.add(ownerMsg.msgId());
        }
        String callId = "hist_turn_" + turnIndex + "_" + callIdx + "_" + textRun.getFirst().msgId();
        Map<String, Object> sendArgs = new LinkedHashMap<>();
        sendArgs.put("bubbles", structuredBubbles);
        assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_message", sendArgs, null, true));
        toolResultParts.add(new LlmContentPart.ToolResultPart(
                callId, "send_message", HistoryTranscriptRenderer.formatSentMsgIdsJson(sentMsgIds), false));
    }

    private static boolean isGroundedSticker(MessageRecord msg, Set<String> groundedStickerIds) {
        return msg != null
                && groundedStickerIds != null
                && !groundedStickerIds.isEmpty()
                && "sticker".equalsIgnoreCase(msg.mediaType())
                && msg.mediaMeta() != null
                && msg.mediaMeta().stickerId() != null
                && groundedStickerIds.contains(msg.mediaMeta().stickerId().strip());
    }

    private static Set<Long> collectMsgIds(List<MessageRecord> messages) {
        if (messages == null || messages.isEmpty()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>(messages.size());
        for (MessageRecord m : messages) {
            if (m != null) {
                ids.add(m.msgId());
            }
        }
        return ids;
    }

    private static MessageRecord withoutChosenReactions(MessageRecord m) {
        if (m == null || m.reactions().isEmpty()) {
            return m;
        }
        boolean hasChosen = false;
        for (MessageReaction r : m.reactions()) {
            if (r != null && r.chosen()) {
                hasChosen = true;
                break;
            }
        }
        if (!hasChosen) {
            return m;
        }
        List<MessageReaction> stripped = new ArrayList<>(m.reactions().size());
        for (MessageReaction r : m.reactions()) {
            if (r == null) {
                continue;
            }
            if (r.chosen()) {
                if (r.count() >= 2) {
                    stripped.add(new MessageReaction(r.emoji(), r.count() - 1, false));
                }
            } else {
                stripped.add(r);
            }
        }
        return new MessageRecord(
                m.chatId(),
                m.msgId(),
                m.senderId(),
                m.isOutgoing(),
                m.origin(),
                m.text(),
                m.mediaType(),
                m.mediaMeta(),
                m.replyToMsgId(),
                m.timestamp(),
                m.editedAt(),
                m.deletedAt(),
                stripped,
                m.ingestedAt());
    }

    private static MessageRecord withDaemonOrigin(MessageRecord m) {
        if ("daemon".equals(m.origin())) {
            return m;
        }
        return new MessageRecord(
                m.chatId(),
                m.msgId(),
                m.senderId(),
                m.isOutgoing(),
                "daemon",
                m.text(),
                m.mediaType(),
                m.mediaMeta(),
                m.replyToMsgId(),
                m.timestamp(),
                m.editedAt(),
                m.deletedAt(),
                m.reactions(),
                m.ingestedAt());
    }

    private static Long extractFirstReplyToMsgId(List<MessageRecord> ownerMessages) {
        for (MessageRecord m : ownerMessages) {
            if (m.replyToMsgId() != null) {
                return m.replyToMsgId();
            }
        }
        return null;
    }

    private String toJson(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            return "{}";
        }
    }

    private static List<String> extractBubbles(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s);
        }
        if (raw instanceof Collection<?> col) {
            List<String> result = new ArrayList<>();
            for (Object item : col) {
                if (item != null) {
                    String str = item.toString();
                    if (!str.isBlank()) {
                        result.add(str);
                    }
                }
            }
            return List.copyOf(result);
        }
        return List.of();
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static Integer asInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public record StyleProfileSource(StyleProfile globalProfile, Map<Long, StyleProfile> byChatId) {
        public StyleProfileSource {
            byChatId = byChatId == null ? Map.of() : Map.copyOf(byChatId);
        }

        public static StyleProfileSource empty() {
            return new StyleProfileSource(null, Map.of());
        }

        public static StyleProfileSource single(StyleProfile profile) {
            return new StyleProfileSource(profile, Map.of());
        }

        public static StyleProfileSource perChat(Map<Long, StyleProfile> byChatId) {
            return new StyleProfileSource(null, byChatId);
        }

        public StyleProfile forChat(long chatId) {
            StyleProfile perChat = byChatId.get(chatId);
            return perChat != null ? perChat : globalProfile;
        }
    }

    public record EvalConfig(
            ZoneId timezone,
            int windows,
            int turnsPerWindow,
            int sessionGapMin,
            long seed,
            String modelOverride,
            ReasoningEffort reasoningEffortOverride,
            boolean dryRunPrompts,
            StyleProfileSource styleProfileSource,
            String dbPathLabel,
            String envoyDbPathLabel,
            String styleProfilePathLabel,
            String policiesPathLabel,
            PromptFormatVariant promptVariant) {

        public EvalConfig {
            Objects.requireNonNull(timezone, "timezone must not be null");
            if (windows <= 0) {
                throw new IllegalArgumentException("windows must be positive");
            }
            if (turnsPerWindow <= 0) {
                throw new IllegalArgumentException("turnsPerWindow must be positive");
            }
            if (sessionGapMin <= 0) {
                throw new IllegalArgumentException("sessionGapMin must be positive");
            }
            styleProfileSource = styleProfileSource == null ? StyleProfileSource.empty() : styleProfileSource;
            promptVariant = promptVariant == null ? PromptFormatVariant.BASELINE : promptVariant;
        }

        public EvalConfig withPromptVariant(PromptFormatVariant variant) {
            return new EvalConfig(
                    timezone,
                    windows,
                    turnsPerWindow,
                    sessionGapMin,
                    seed,
                    modelOverride,
                    reasoningEffortOverride,
                    dryRunPrompts,
                    styleProfileSource,
                    dbPathLabel,
                    envoyDbPathLabel,
                    styleProfilePathLabel,
                    policiesPathLabel,
                    variant);
        }
    }

    record EvaluatedContact(ContactHistory contact, ResolvedPolicy policy) {}

    record PairedTurn(List<MessageRecord> peerBurst, List<MessageRecord> ownerMessages) {}

    record CandidateWindow(EvaluatedContact contact, List<PairedTurn> turns) {}

    private record WindowExecutionOutcome(WindowSummary summary, List<TurnResult> turns) {}

    record ToolEvalOutcome(
            boolean terminal,
            boolean isError,
            String terminalAction,
            List<String> bubbles,
            String resultJson) {

        static ToolEvalOutcome nonTerminal(String json) {
            return new ToolEvalOutcome(false, false, null, List.of(), json);
        }

        static ToolEvalOutcome terminal(String action, List<String> bubbles, String json) {
            return new ToolEvalOutcome(true, false, action, bubbles, json);
        }

        static ToolEvalOutcome error(String json) {
            return new ToolEvalOutcome(false, true, null, List.of(), json);
        }
    }
}
