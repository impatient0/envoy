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
import com.impatient0.envoy.runner.DialogTurnRunner;
import com.impatient0.envoy.runner.DialogTurnRunner.ValidatedWriteSpec;
import com.impatient0.envoy.runner.DialogTurnRunner.WriteValidationResult;
import com.impatient0.envoy.runner.HistoryTranscriptRenderer;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.ResolvedPragmaticsProfile;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleLibraryService;
import com.impatient0.envoy.runner.TokenEstimator;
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
        Set<String> candidateGroundedStickerIds = extractGroundedStickerIds(resolvedPragmatics);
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

        int maxStartIndex = Math.max(0, candidateInitial.size() - 1);
        for (int i = 0; i < candidateInitial.size(); i++) {
            if (candidateInitial.get(i).msgId() == firstPeerMsg.msgId()) {
                maxStartIndex = i;
                break;
            }
        }

        // ADR 0003 §1, ADR 0014 §6: render bounded-tail multi-turn cold-start history (or flat when N=0)
        // and trim older prior context to initial_history_budget_tokens while preserving Turn 0's peer burst.
        Map<Long, CacheSession.MessageSnapshot> snapshots = new LinkedHashMap<>();
        List<MessageRecord> keptMessages = candidateInitial;
        int budget = policy.initialHistoryBudgetTokens();

        List<LlmMessage> initialHistory = promptAssembler.renderColdStartHistory(
                candidateInitial,
                snapshots,
                zoneId,
                contact.mediaArtifacts(),
                Set.of(),
                effectiveStickerVisuals,
                shapedToolNames,
                sessionGroundedStickerIds,
                effectiveColdStartTurns);
        int initialBlock3Tokens = estimateMessagesTokens(initialHistory);
        if (initialBlock3Tokens > budget && maxStartIndex > 0) {
            int low = 1;
            int high = maxStartIndex;
            int bestIdx = maxStartIndex;
            List<LlmMessage> bestHistory = null;
            Map<Long, CacheSession.MessageSnapshot> bestSnapshots = null;
            int bestTokens = 0;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                List<MessageRecord> slice = candidateInitial.subList(mid, candidateInitial.size());
                Map<Long, CacheSession.MessageSnapshot> sliceSnaps = new LinkedHashMap<>();
                List<LlmMessage> sliceHistory = promptAssembler.renderColdStartHistory(
                        slice,
                        sliceSnaps,
                        zoneId,
                        contact.mediaArtifacts(),
                        Set.of(),
                        effectiveStickerVisuals,
                        shapedToolNames,
                        sessionGroundedStickerIds,
                        effectiveColdStartTurns);
                int sliceTokens = estimateMessagesTokens(sliceHistory);
                if (sliceTokens <= budget) {
                    bestIdx = mid;
                    bestHistory = sliceHistory;
                    bestSnapshots = sliceSnaps;
                    bestTokens = sliceTokens;
                    high = mid - 1;
                } else {
                    low = mid + 1;
                }
            }
            keptMessages = candidateInitial.subList(bestIdx, candidateInitial.size());
            if (bestHistory == null) {
                bestSnapshots = new LinkedHashMap<>();
                bestHistory = promptAssembler.renderColdStartHistory(
                        keptMessages,
                        bestSnapshots,
                        zoneId,
                        contact.mediaArtifacts(),
                        Set.of(),
                        effectiveStickerVisuals,
                        shapedToolNames,
                        sessionGroundedStickerIds,
                        effectiveColdStartTurns);
                bestTokens = estimateMessagesTokens(bestHistory);
            }
            initialHistory = bestHistory;
            snapshots = bestSnapshots;
            initialBlock3Tokens = bestTokens;
        }

        long initialLastMsgId = firstTurnMaxPeerMsg.msgId();
        Long initialLastTs = firstTurnMaxPeerMsg.timestamp();
        Long windowStartMsgId = keptMessages.isEmpty() ? null : keptMessages.getFirst().msgId();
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
                    + estimateMessagesTokens(stableBlock3)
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
                        variant,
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
            PromptFormatVariant variant,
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
        List<CommittedEvalWrite> committedWritesInTurn = new ArrayList<>();
        List<String> accumulatedBubbles = new ArrayList<>();
        List<BubbleSummary> accumulatedStructuredBubbles = new ArrayList<>();
        Long envoyReplyToMsgId = null;
        String envoyReactionEmoji = null;
        String envoyStickerId = null;
        List<String> accumulatedReactions = new ArrayList<>();
        List<String> accumulatedStickerIds = new ArrayList<>();
        int invalidStickerIdCount = 0;

        for (int round = 0; round < maxRounds; round++) {
            List<LlmMessage> requestMessages = assembleRequestMessages(workingHistory, block4Suffix);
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
                        ? resolveCommittedEvalTerminalAction(committedWritesInTurn)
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

            int firstActionIdx = 0;
            while (firstActionIdx < calls.size()) {
                String name = calls.get(firstActionIdx).name();
                if (DialogTurnRunner.isWriteTool(name) || DialogTurnRunner.isExclusiveControlTerminal(name)) {
                    break;
                }
                firstActionIdx++;
            }

            // 1. Execute any leading non-terminal tool calls sequentially.
            for (int i = 0; i < firstActionIdx; i++) {
                LlmToolCall call = calls.get(i);
                ToolEvalOutcome outcome = executeInMemoryTool(
                        call,
                        contact,
                        currentMaxPeerMsgId,
                        currentTurnPeerMsgIds,
                        session.groundedStickerIds(),
                        variant,
                        zoneId,
                        stickerVisualSummaries);
                resultSlots[i] = new LlmContentPart.ToolResultPart(
                        call.id(), call.name(), outcome.resultJson(), outcome.isError());
            }

            if (firstActionIdx < calls.size()) {
                LlmToolCall firstAction = calls.get(firstActionIdx);
                int tailSize = calls.size() - firstActionIdx;

                if (DialogTurnRunner.isExclusiveControlTerminal(firstAction.name())) {
                    if (tailSize > 1) {
                        String mixError = DialogTurnRunner.buildExclusiveMixingError(
                                firstAction.name(), !committedWritesInTurn.isEmpty(), jsonMapper);
                        for (int i = firstActionIdx; i < calls.size(); i++) {
                            LlmToolCall c = calls.get(i);
                            resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
                        }
                    } else if ("noop".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                        String reason = Objects.requireNonNullElse(asString(firstAction.arguments().get("reason")), "");
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(),
                                firstAction.name(),
                                toJson(DialogTurnRunner.orderedMap("status", "noop", "reason", reason)),
                                false);
                        terminalAction = resolveCommittedEvalTerminalAction(committedWritesInTurn);
                        turnFinished = true;
                    } else if ("save_shadow_draft".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(),
                                firstAction.name(),
                                DialogTurnRunner.buildEarlierQueuedError(
                                        "save_shadow_draft cannot be called after write tools were already committed in this turn",
                                        committedWritesInTurn.size(),
                                        jsonMapper),
                                true);
                    } else {
                        ToolEvalOutcome outcome = executeInMemoryTool(
                                firstAction,
                                contact,
                                currentMaxPeerMsgId,
                                currentTurnPeerMsgIds,
                                session.groundedStickerIds(),
                                variant,
                                zoneId,
                                stickerVisualSummaries);
                        resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                                firstAction.id(), firstAction.name(), outcome.resultJson(), outcome.isError());
                        if (outcome.terminal()) {
                            if ("escalate_to_owner".equals(outcome.terminalAction())) {
                                escalationCalled = true;
                            }
                            terminalAction = outcome.terminalAction();
                            if (committedWritesInTurn.isEmpty()) {
                                accumulatedBubbles.addAll(outcome.bubbles());
                                accumulatedStructuredBubbles.addAll(outcome.structuredBubbles());
                                if (envoyReplyToMsgId == null) {
                                    envoyReplyToMsgId = outcome.replyToMsgId();
                                }
                            }
                            turnFinished = true;
                        }
                    }
                } else {
                    // 2. Composable write batch parity with DialogTurnRunner (ADR 0016 §2, §5.4).
                    String mixedExclusive = DialogTurnRunner.findMixedExclusiveTerminal(calls, firstActionIdx);
                    if (mixedExclusive != null) {
                        String mixError = DialogTurnRunner.buildExclusiveMixingError(
                                mixedExclusive, !committedWritesInTurn.isEmpty(), jsonMapper);
                        for (int i = firstActionIdx; i < calls.size(); i++) {
                            LlmToolCall c = calls.get(i);
                            resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
                        }
                    } else {
                        int writeEndIdx = calls.size();
                        while (writeEndIdx > firstActionIdx && "noop".equals(calls.get(writeEndIdx - 1).name())) {
                            writeEndIdx--;
                        }

                        // Strict-prefix deduplication against committedWritesInTurn.
                        int maxDedup = Math.min(writeEndIdx - firstActionIdx, committedWritesInTurn.size());
                        int dedupCount = 0;
                        while (dedupCount < maxDedup) {
                            LlmToolCall dupCandidate = calls.get(firstActionIdx + dedupCount);
                            WriteValidationResult validated = DialogTurnRunner.validateWriteCall(
                                    dupCandidate, session.groundedStickerIds(), jsonMapper);
                            CommittedEvalWrite prior = committedWritesInTurn.get(dedupCount);
                            if (validated.spec() == null
                                    || !prior.toolName().equals(validated.spec().toolName())
                                    || !prior.canonicalArgsKey().equals(validated.spec().canonicalArgsKey())) {
                                break;
                            }
                            dedupCount++;
                        }
                        for (int d = 0; d < dedupCount; d++) {
                            LlmToolCall dupCall = calls.get(firstActionIdx + d);
                            CommittedEvalWrite prior = committedWritesInTurn.get(d);
                            resultSlots[firstActionIdx + d] = new LlmContentPart.ToolResultPart(
                                    dupCall.id(),
                                    dupCall.name(),
                                    toJson(DialogTurnRunner.orderedMap(
                                            "status", "already_queued",
                                            "origin", "envoy (proxy)",
                                            "deduplicated", true,
                                            "job_id", prior.jobId())),
                                    false);
                        }

                        int netStartIdx = firstActionIdx + dedupCount;
                        int netCount = writeEndIdx - netStartIdx;
                        if (netCount == 0) {
                            DialogTurnRunner.fillTrailingNoopResults(calls, writeEndIdx, resultSlots, jsonMapper);
                            terminalAction = resolveCommittedEvalTerminalAction(committedWritesInTurn);
                            turnFinished = true;
                        } else {
                            // Hybrid prefix pre-validation across 0..netCount-1.
                            List<ValidatedWriteSpec> validSpecs = new ArrayList<>(netCount);
                            String firstValidationError = null;
                            for (int j = 0; j < netCount; j++) {
                                LlmToolCall writeCall = calls.get(netStartIdx + j);
                                if (!DialogTurnRunner.isWriteTool(writeCall.name())) {
                                    firstValidationError = "Tool '" + writeCall.name()
                                            + "' cannot follow write tools in the same batch";
                                    break;
                                }
                                if (committedWritesInTurn.size() + j >= DialogTurnRunner.MAX_WRITES_PER_TURN) {
                                    firstValidationError = "Per-turn write limit ("
                                            + DialogTurnRunner.MAX_WRITES_PER_TURN
                                            + ") reached; do not emit more than "
                                            + DialogTurnRunner.MAX_WRITES_PER_TURN
                                            + " writes in a single turn";
                                    break;
                                }
                                WriteValidationResult validated = DialogTurnRunner.validateWriteCall(
                                        writeCall, session.groundedStickerIds(), jsonMapper);
                                if (validated.errorMessage() != null) {
                                    if (validated.invalidStickerId()) {
                                        invalidStickerIdCount++;
                                    }
                                    firstValidationError = validated.errorMessage();
                                    break;
                                }
                                validSpecs.add(validated.spec());
                            }

                            int prefixCount = validSpecs.size();
                            if (prefixCount == 0) {
                                String errorJson = !committedWritesInTurn.isEmpty()
                                        ? DialogTurnRunner.buildEarlierQueuedError(
                                                firstValidationError, committedWritesInTurn.size(), jsonMapper)
                                        : toJson(Map.of("error", firstValidationError));
                                LlmToolCall failedCall = calls.get(netStartIdx);
                                resultSlots[netStartIdx] = new LlmContentPart.ToolResultPart(
                                        failedCall.id(), failedCall.name(), errorJson, true);
                                DialogTurnRunner.fillSkippedErrors(
                                        calls,
                                        netStartIdx + 1,
                                        writeEndIdx,
                                        !committedWritesInTurn.isEmpty(),
                                        resultSlots,
                                        jsonMapper);
                                DialogTurnRunner.fillTrailingNoopResults(calls, writeEndIdx, resultSlots, jsonMapper);
                            } else {
                                boolean completeBatch = (prefixCount == netCount);
                                for (int j = 0; j < prefixCount; j++) {
                                    LlmToolCall writeCall = calls.get(netStartIdx + j);
                                    ValidatedWriteSpec spec = validSpecs.get(j);
                                    String jobId = "eval-" + spec.toolName() + "-" + (committedWritesInTurn.size() + 1);
                                    committedWritesInTurn.add(new CommittedEvalWrite(
                                            spec.toolName(), spec.canonicalArgsKey(), jobId));
                                    resultSlots[netStartIdx + j] = new LlmContentPart.ToolResultPart(
                                            writeCall.id(),
                                            writeCall.name(),
                                            toJson(DialogTurnRunner.orderedMap(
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

                                DialogTurnRunner.fillTrailingNoopResults(calls, writeEndIdx, resultSlots, jsonMapper);
                                if (completeBatch) {
                                    terminalAction = resolveCommittedEvalTerminalAction(committedWritesInTurn);
                                    turnFinished = true;
                                } else {
                                    LlmToolCall failedCall = calls.get(netStartIdx + prefixCount);
                                    resultSlots[netStartIdx + prefixCount] = new LlmContentPart.ToolResultPart(
                                            failedCall.id(),
                                            failedCall.name(),
                                            DialogTurnRunner.buildEarlierQueuedError(
                                                    firstValidationError, committedWritesInTurn.size(), jsonMapper),
                                            true);
                                    DialogTurnRunner.fillSkippedErrors(
                                            calls,
                                            netStartIdx + prefixCount + 1,
                                            writeEndIdx,
                                            true,
                                            resultSlots,
                                            jsonMapper);
                                }
                            }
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
            terminalAction = resolveCommittedEvalTerminalAction(committedWritesInTurn);
        }

        List<String> executedActions;
        if (!committedWritesInTurn.isEmpty()) {
            List<String> list = new ArrayList<>(committedWritesInTurn.size() + 1);
            for (CommittedEvalWrite cw : committedWritesInTurn) {
                list.add(cw.toolName());
            }
            if (escalationCalled) {
                list.add(terminalAction);
            }
            executedActions = List.copyOf(list);
        } else {
            executedActions = List.of(terminalAction);
        }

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

    private static String resolveCommittedEvalTerminalAction(List<CommittedEvalWrite> committedWritesInTurn) {
        if (committedWritesInTurn.size() >= 2) {
            return "write_batch";
        }
        return committedWritesInTurn.getFirst().toolName();
    }

    private record CommittedEvalWrite(String toolName, String canonicalArgsKey, String jobId) {}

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

    /**
     * Marks the trailing stable Block 3 entry with {@code cacheBreakpoint = true} (Breakpoint 3) and appends
     * Block 4 as an uncached trailing user entry (identical to {@code DialogTurnRunner.assembleRequestMessages}).
     */
    static List<LlmMessage> assembleRequestMessages(List<LlmMessage> block3History, String block4Suffix) {
        List<LlmMessage> result = new ArrayList<>(block3History.size() + 1);
        for (int i = 0; i < block3History.size(); i++) {
            boolean isBreakpoint = (i == block3History.size() - 1);
            result.add(block3History.get(i).withCacheBreakpoint(isBreakpoint));
        }
        result.add(LlmMessage.userText(block4Suffix));
        return result;
    }

    ToolEvalOutcome executeInMemoryTool(
            LlmToolCall call,
            ContactHistory contact,
            long maxAllowedMsgId,
            Set<Long> currentTurnPeerMsgIds,
            Set<String> groundedStickerIds,
            PromptFormatVariant variant,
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
                        asLong(args.get("before_msg_id")),
                        asLong(args.get("around_msg_id")),
                        asLong(args.get("after_msg_id")));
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
            case "send_message" -> {
                List<OutboundBubble> bubbles;
                try {
                    bubbles = DialogTurnRunner.parseSendMessageBubbles(args.get("bubbles"));
                } catch (IllegalArgumentException ex) {
                    yield ToolEvalOutcome.error(toJson(Map.of("error", ex.getMessage())));
                }
                List<String> bubbleTexts = bubbles.stream().map(OutboundBubble::text).toList();
                List<BubbleSummary> structuredBubbles = bubbles.stream()
                        .map(b -> new BubbleSummary(b.text(), b.replyToMsgId()))
                        .toList();
                Long replyTo = bubbles.stream()
                        .map(OutboundBubble::replyToMsgId)
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(null);
                yield ToolEvalOutcome.terminal(
                        "send_message",
                        bubbleTexts,
                        structuredBubbles,
                        replyTo,
                        null,
                        null,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-send")));
            }
            case "send_reaction" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield ToolEvalOutcome.error("{\"error\":\"msg_id is required\"}");
                }
                String emoji = asString(args.get("emoji"));
                yield ToolEvalOutcome.terminal(
                        "send_reaction",
                        List.of(),
                        List.of(),
                        null,
                        emoji,
                        null,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-react")));
            }
            case "send_sticker" -> {
                String rawStickerId = asString(args.get("sticker_id"));
                if (rawStickerId == null || rawStickerId.isBlank()) {
                    yield ToolEvalOutcome.invalidStickerIdError("{\"error\":\"sticker_id is required\"}");
                }
                String stickerId = rawStickerId.strip();
                // ADR 0013 §3, ADR 0014 §2: fail-closed anti-hallucination guard matching DialogTurnRunner.
                if (groundedStickerIds == null || !groundedStickerIds.contains(stickerId)) {
                    yield ToolEvalOutcome.invalidStickerIdError(toJson(Map.of(
                            "error", "sticker_id is not in this chat's active grounded Sticker library")));
                }
                Object rawReplyTo = args.get("reply_to_msg_id");
                Long replyToMsgId = asLong(rawReplyTo);
                if (rawReplyTo != null
                        && (replyToMsgId == null
                                || replyToMsgId <= 0L
                                || (rawReplyTo instanceof Double d && (!Double.isFinite(d) || Math.rint(d) != d))
                                || (rawReplyTo instanceof Float f && (!Float.isFinite(f) || Math.rint(f) != f)))) {
                    yield ToolEvalOutcome.error(toJson(Map.of(
                            "error", "reply_to_msg_id must be a positive integer message ID")));
                }
                yield ToolEvalOutcome.terminal(
                        "send_sticker",
                        List.of(),
                        List.of(),
                        replyToMsgId,
                        null,
                        stickerId,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-sticker")));
            }
            case "edit_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                String text = asString(args.get("text"));
                if (msgId == null || text == null || text.isBlank()) {
                    yield ToolEvalOutcome.error("{\"error\":\"msg_id and text are required\"}");
                }
                yield ToolEvalOutcome.terminal(
                        "edit_message",
                        List.of(text),
                        List.of(),
                        null,
                        null,
                        null,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-edit")));
            }
            case "delete_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield ToolEvalOutcome.error("{\"error\":\"msg_id is required\"}");
                }
                yield ToolEvalOutcome.terminal(
                        "delete_message",
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-delete")));
            }
            case "mark_as_read" -> {
                Long upTo = asLong(args.get("up_to_msg_id"));
                if (upTo == null) {
                    yield ToolEvalOutcome.error("{\"error\":\"up_to_msg_id is required\"}");
                }
                yield ToolEvalOutcome.terminal(
                        "mark_as_read",
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        toJson(DialogTurnRunner.orderedMap(
                                "status", "queued", "origin", "envoy (proxy)", "job_id", "eval-read")));
            }
            case "save_shadow_draft" -> {
                List<String> bubbles = extractBubbles(args.get("bubbles"));
                if (bubbles.isEmpty()) {
                    yield ToolEvalOutcome.error("{\"error\":\"bubbles must contain at least one non-blank string\"}");
                }
                yield ToolEvalOutcome.terminal(
                        "save_shadow_draft",
                        bubbles,
                        List.of(),
                        null,
                        null,
                        null,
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
                        List.of(),
                        null,
                        null,
                        null,
                        toJson(Map.of("status", "escalated", "reason", reason)));
            }
            case "noop" -> ToolEvalOutcome.terminal(
                    "noop",
                    List.of(),
                    List.of(),
                    null,
                    null,
                    null,
                    toJson(Map.of("status", "noop", "reason", Objects.requireNonNullElse(asString(args.get("reason")), ""))));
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

    private static Set<String> extractGroundedStickerIds(ResolvedPragmaticsProfile pragmatics) {
        if (pragmatics == null || pragmatics.stickers().isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ResolvedPragmaticsProfile.ResolvedSticker sticker : pragmatics.stickers()) {
            if (sticker != null && sticker.stickerId() != null && !sticker.stickerId().isBlank()) {
                ids.add(sticker.stickerId().strip());
            }
        }
        return Set.copyOf(ids);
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

    private static int estimateMessagesTokens(List<LlmMessage> messages) {
        int sum = 0;
        for (LlmMessage msg : messages) {
            sum += 4;
            for (LlmContentPart part : msg.parts()) {
                sum += switch (part) {
                    case LlmContentPart.TextPart tp -> TokenEstimator.estimateTokens(tp.text());
                    case LlmContentPart.ImagePart ignored -> 1200;
                    case LlmContentPart.AudioPart ap -> Math.clamp(ap.base64Data().length() / 256L, 256, 8192);
                    case LlmContentPart.ToolUsePart tu ->
                            TokenEstimator.estimateTokens(tu.name()) + TokenEstimator.estimateTokens(tu.input().toString());
                    case LlmContentPart.ToolResultPart tr -> TokenEstimator.estimateTokens(tr.content());
                };
            }
        }
        return sum;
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

    private static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        String text = value.toString().trim();
        if (text.startsWith("#")) {
            text = text.substring(1).trim();
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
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
            boolean invalidStickerId,
            String terminalAction,
            List<String> bubbles,
            List<BubbleSummary> structuredBubbles,
            Long replyToMsgId,
            String reactionEmoji,
            String stickerId,
            String resultJson) {

        static ToolEvalOutcome nonTerminal(String json) {
            return new ToolEvalOutcome(false, false, false, null, List.of(), List.of(), null, null, null, json);
        }

        static ToolEvalOutcome terminal(
                String action,
                List<String> bubbles,
                List<BubbleSummary> structuredBubbles,
                Long replyToMsgId,
                String reactionEmoji,
                String stickerId,
                String json) {
            return new ToolEvalOutcome(
                    true, false, false, action, bubbles, structuredBubbles, replyToMsgId, reactionEmoji, stickerId, json);
        }

        static ToolEvalOutcome error(String json) {
            return new ToolEvalOutcome(false, true, false, null, List.of(), List.of(), null, null, null, json);
        }

        static ToolEvalOutcome invalidStickerIdError(String json) {
            return new ToolEvalOutcome(false, true, true, null, List.of(), List.of(), null, null, null, json);
        }
    }
}
