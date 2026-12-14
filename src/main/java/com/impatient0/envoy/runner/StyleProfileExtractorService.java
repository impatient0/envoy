package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ReactionContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.PooledStickerVisionCandidate;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.PriorDisabledFlags;
import com.impatient0.envoy.state.ChatSettings;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Preview-only multi-chat de-identifying style and pragmatics extraction service (ADR 0017 §4).
 *
 * <p>Pools {@code /mcp/ro} style candidates and pragmatics context across {@code 1..5} manually
 * selected chats under synthetic snippet IDs ({@code c1_s1}, etc.) so raw {@code chat_id}s never
 * enter LLM prompts or persisted templates, applies LLM-emitted exact-substring redactions
 * deterministically onto reconstructed raw rows (rejecting non-matching targets fail-closed),
 * renumbers {@code msg_id}s sequentially ({@code 1..N}, remapping internal {@code reply_to_msg_id}),
 * and returns a preview draft with per-message highlight spans without writing to SQLite.
 */
public class StyleProfileExtractorService {

    public static final int MAX_SOURCE_CHATS = 5;
    public static final int MIN_LOOKBACK_DAYS = 1;
    public static final int MAX_LOOKBACK_DAYS = 365;
    public static final int DEFAULT_LOOKBACK_DAYS = 180;
    public static final int MAX_INSTRUCTIONS_CHARS = 2000;

    private static final String STYLE_CONTRACT_RESOURCE = "prompts/style-library-extractor-contract.md";
    private static final String PRAGMATICS_CONTRACT_RESOURCE = "prompts/pragmatics-library-extractor-contract.md";
    private static final int MAX_POOLED_TOP_EMOJIS = 10;
    private static final int MAX_SAMPLES_PER_PRAGMATICS_ITEM = 8;
    private static final int RO_DEFAULT_MAX_STICKERS = 15;
    private static final int RO_DEFAULT_MAX_EMOJIS = 10;
    private static final int RO_DEFAULT_MAX_REACTIONS = 10;

    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final LlmRouter llmRouter;
    private final PolicyCatalogProvider policyCatalogProvider;
    private final PolicyResolver policyResolver;
    private final ChatSettingsRepository chatSettingsRepository;
    private final StickerEmojiPragmaticsService pragmaticsService;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Duration requestTimeout;
    private final int maxOutputTokens;
    private final String styleContractPrompt;
    private final String defaultInstructionsPrompt;
    private final String pragmaticsContractPrompt;

    public StyleProfileExtractorService(
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            PolicyResolver policyResolver,
            ChatSettingsRepository chatSettingsRepository,
            StickerEmojiPragmaticsService pragmaticsService,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens,
            String styleContractPrompt,
            String defaultInstructionsPrompt,
            String pragmaticsContractPrompt) {
        this.tgCadenceReadOnly = Objects.requireNonNull(tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.policyCatalogProvider = Objects.requireNonNull(
                policyCatalogProvider, "policyCatalogProvider must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.chatSettingsRepository = Objects.requireNonNull(
                chatSettingsRepository, "chatSettingsRepository must not be null");
        this.pragmaticsService = Objects.requireNonNull(pragmaticsService, "pragmaticsService must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Duration resolvedTimeout = requestTimeout == null ? StyleCuratorProperties.DEFAULT_TIMEOUT : requestTimeout;
        if (resolvedTimeout.isNegative() || resolvedTimeout.isZero()) {
            throw new IllegalArgumentException("envoy.style-curator.timeout must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("envoy.style-curator.max-output-tokens must be positive");
        }
        this.requestTimeout = resolvedTimeout;
        this.maxOutputTokens = maxOutputTokens;
        this.styleContractPrompt = Objects.requireNonNull(
                styleContractPrompt, "styleContractPrompt must not be null").trim();
        this.defaultInstructionsPrompt = Objects.requireNonNull(
                defaultInstructionsPrompt, "defaultInstructionsPrompt must not be null").trim();
        this.pragmaticsContractPrompt = Objects.requireNonNull(
                pragmaticsContractPrompt, "pragmaticsContractPrompt must not be null").trim();
    }

    public static String defaultStyleContractPrompt() {
        return PromptResourceLoader.loadClasspathResource(STYLE_CONTRACT_RESOURCE);
    }

    public static String defaultPragmaticsContractPrompt() {
        return PromptResourceLoader.loadClasspathResource(PRAGMATICS_CONTRACT_RESOURCE);
    }

    /**
     * Runs preview-only multi-chat extraction (Run 1 style + Run 2 pragmatics when enabled) without
     * persisting to {@code style_library_profiles} (ADR 0017 §4).
     */
    public ExtractionPreview extractPreview(ExtractRequest request) {
        ValidatedRequest validated = validateRequest(request);
        PolicyCatalog.Defaults.StyleCurator config = policyCatalogProvider.current().defaults().styleCurator();
        String targetModel = resolveExtractionModel(config);

        List<String> warnings = new ArrayList<>();
        List<FetchedChatStyle> fetchedStyles = new ArrayList<>(validated.sourceChatIds().size());
        for (int i = 0; i < validated.sourceChatIds().size(); i++) {
            long chatId = validated.sourceChatIds().get(i);
            Optional<StyleProfile> profileOpt = tgCadenceReadOnly.getStyleProfile(
                    chatId,
                    validated.lookbackDays(),
                    config.maxCandidateSnippets(),
                    config.maxPromptGapSec(),
                    config.maxExchangeTurns());
            if (profileOpt.isEmpty()) {
                warnings.add("Chat " + chatId + " returned no style profile in the lookback window.");
                fetchedStyles.add(new FetchedChatStyle(i, chatId, new StyleProfile(0, null, List.of(), List.of(), null, List.of())));
            } else {
                fetchedStyles.add(new FetchedChatStyle(i, chatId, profileOpt.get()));
            }
        }

        int totalSampleTurns = fetchedStyles.stream()
                .mapToInt(f -> Math.max(0, f.profile().sampleSizeTurns()))
                .sum();
        StyleMetrics weightedMetrics = computeWeightedMetrics(fetchedStyles);
        List<String> topEmojis = aggregateRankedStrings(
                fetchedStyles, f -> f.profile().topEmojis(), MAX_POOLED_TOP_EMOJIS);
        List<String> topReactions = aggregateRankedStrings(
                fetchedStyles, f -> f.profile().topReactions(), MAX_POOLED_TOP_EMOJIS);
        List<PooledSnippet> pooledSnippets = poolCandidatesFairly(
                fetchedStyles, config.maxCandidateSnippets());

        CuratedStyleProfile curatedStyle;
        List<RedactionHighlight> redactions;
        if (pooledSnippets.isEmpty()) {
            if (validated.includeExcerpts() && !validated.includePragmatics()) {
                throw new StyleExtractionException(
                        "insufficient_style_history",
                        "Selected chats contain no authentic owner candidate snippets in the lookback window");
            }
            curatedStyle = new CuratedStyleProfile(List.of(), List.of(), topEmojis, topReactions);
            redactions = List.of();
            if (validated.includeExcerpts()) {
                warnings.add("Selected chats contained no candidate style excerpts in the lookback window.");
            }
        } else {
            Run1Result run1 = executeRun1Extraction(
                    targetModel,
                    config,
                    validated,
                    totalSampleTurns,
                    weightedMetrics,
                    topEmojis,
                    topReactions,
                    pooledSnippets);
            curatedStyle = run1.curated();
            redactions = run1.redactions();
        }

        CuratedPragmaticsProfile pragmatics = null;
        if (validated.includePragmatics()) {
            pragmatics = executeRun2PragmaticsExtraction(
                    targetModel, config, validated, warnings);
        }

        if (pooledSnippets.isEmpty()
                && (pragmatics == null
                        || (pragmatics.stickers().isEmpty()
                                && pragmatics.emojis().isEmpty()
                                && pragmatics.reactions().isEmpty()))) {
            throw new StyleExtractionException(
                    "insufficient_style_history",
                    "Selected chats contain no authentic owner style or pragmatics history in the lookback window");
        }

        Instant now = clock.instant();
        ObjectNode sourceMeta = jsonMapper.createObjectNode();
        sourceMeta.put("source_chat_count", validated.sourceChatIds().size());
        sourceMeta.put("lookback_days", validated.lookbackDays());
        sourceMeta.put("sample_size_turns", totalSampleTurns);
        sourceMeta.put("include_excerpts", validated.includeExcerpts());
        sourceMeta.put("include_pragmatics", validated.includePragmatics());
        sourceMeta.put("include_stickers", validated.includeStickers());
        sourceMeta.put("extracted_at", now.toString());

        return new ExtractionPreview(
                curatedStyle,
                weightedMetrics,
                pragmatics,
                sourceMeta,
                targetModel,
                redactions,
                List.copyOf(warnings));
    }

    private Run1Result executeRun1Extraction(
            String targetModel,
            PolicyCatalog.Defaults.StyleCurator config,
            ValidatedRequest request,
            int totalSampleTurns,
            StyleMetrics weightedMetrics,
            List<String> topEmojis,
            List<String> topReactions,
            List<PooledSnippet> pooledSnippets) {
        String userPayload = buildRun1UserPayload(
                request,
                config.targetExcerpts(),
                totalSampleTurns,
                weightedMetrics,
                topEmojis,
                topReactions,
                pooledSnippets);
        String systemPrompt = buildRun1SystemPrompt(config, request.instructions());

        LlmRequest llmRequest = new LlmRequest(
                0L,
                "style-library-extract-run1-" + UUID.randomUUID(),
                targetModel,
                CacheTtl.FIVE_MINUTES,
                config.reasoningEffort(),
                List.of(),
                List.of(new PromptBlock(systemPrompt, false)),
                List.of(LlmMessage.userText(userPayload)),
                maxOutputTokens,
                requestTimeout);

        String rawLlmText;
        try {
            rawLlmText = StyleProfileCuratorService.invokeLlmWithTimeout(
                    llmRouter,
                    "envoy-style-library-extract-1",
                    llmRequest,
                    requestTimeout.toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Style extraction interrupted", ex);
        } catch (Exception ex) {
            throw new StyleExtractionException(
                    "style_extraction_failed",
                    "Style extraction LLM call failed: " + ex.getMessage());
        }

        Optional<Run1Result> validatedOpt = validateAndReconstructRun1(
                rawLlmText,
                pooledSnippets,
                topEmojis,
                topReactions,
                config.targetExcerpts(),
                request.includeExcerpts(),
                request.includeStickers(),
                jsonMapper);
        return validatedOpt.orElseThrow(() -> new StyleExtractionException(
                "style_extraction_failed",
                "Style extraction failed validation or exact-substring redaction checks"));
    }

    private CuratedPragmaticsProfile executeRun2PragmaticsExtraction(
            String targetModel,
            PolicyCatalog.Defaults.StyleCurator config,
            ValidatedRequest request,
            List<String> warnings) {
        List<StickerEmojiContextResponse> contexts = new ArrayList<>(request.sourceChatIds().size());
        for (long chatId : request.sourceChatIds()) {
            StickerEmojiContextResponse ctx = fetchStickerEmojiContext(chatId, request.lookbackDays(), config);
            if (ctx != null) {
                contexts.add(ctx);
            }
        }

        PooledPragmatics pool = poolPragmatics(contexts, request.includeStickers());
        if (pool.stickers().isEmpty() && pool.emojis().isEmpty() && pool.reactions().isEmpty()) {
            warnings.add("No recurring emojis, reactions, or stickers found across selected chats.");
            return new CuratedPragmaticsProfile(List.of(), List.of(), List.of());
        }

        Map<String, String> visualSummaries = Map.of();
        if (request.includeStickers() && !pool.visionCandidates().isEmpty()) {
            visualSummaries = pragmaticsService.populateMissingStickerVisionSummariesForPool(
                    pool.visionCandidates(), this::resolveVisionModelForChat);
        }

        StickerEmojiContextResponse pooledResponse = new StickerEmojiContextResponse(
                0L,
                pool.totalSampleStickerMsgs(),
                pool.totalSampleReactionMsgs(),
                null,
                pool.stickers(),
                pool.emojis(),
                pool.reactions());

        String userPayload;
        try {
            userPayload = pragmaticsService.buildPragmaticsUserPayload(pooledResponse, visualSummaries, config);
        } catch (JacksonException ex) {
            throw new StyleExtractionException(
                    "pragmatics_extraction_failed",
                    "Failed to serialize pragmatics extraction payload: " + ex.getMessage());
        }

        String systemPrompt = buildRun2SystemPrompt(request.instructions());
        LlmRequest llmRequest = new LlmRequest(
                0L,
                "style-library-extract-run2-" + UUID.randomUUID(),
                targetModel,
                CacheTtl.FIVE_MINUTES,
                config.reasoningEffort(),
                List.of(),
                List.of(new PromptBlock(systemPrompt, false)),
                List.of(LlmMessage.userText(userPayload)),
                maxOutputTokens,
                requestTimeout);

        String rawLlmText;
        try {
            rawLlmText = StyleProfileCuratorService.invokeLlmWithTimeout(
                    llmRouter,
                    "envoy-style-library-extract-2",
                    llmRequest,
                    requestTimeout.toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Pragmatics extraction interrupted", ex);
        } catch (Exception ex) {
            throw new StyleExtractionException(
                    "pragmatics_extraction_failed",
                    "Pragmatics extraction LLM call failed: " + ex.getMessage());
        }

        Optional<CuratedPragmaticsProfile> validatedOpt = StickerEmojiPragmaticsService.validateAndBuild(
                rawLlmText,
                pooledResponse,
                PriorDisabledFlags.EMPTY,
                config.maxStickersPerChat(),
                config.maxEmojisPerChat(),
                config.maxReactionsPerChat(),
                jsonMapper);
        if (validatedOpt.isEmpty()) {
            throw new StyleExtractionException(
                    "pragmatics_extraction_failed",
                    "Pragmatics extraction produced zero valid entries");
        }
        CuratedPragmaticsProfile built = validatedOpt.get();
        if (!request.includeStickers() && !built.stickers().isEmpty()) {
            return new CuratedPragmaticsProfile(List.of(), built.emojis(), built.reactions());
        }
        return built;
    }

    private StickerEmojiContextResponse fetchStickerEmojiContext(
            long chatId, int lookbackDays, PolicyCatalog.Defaults.StyleCurator config) {
        int maxStickers = Math.min(50, Math.max(RO_DEFAULT_MAX_STICKERS, config.maxStickersPerChat()));
        int maxEmojis = Math.min(30, Math.max(RO_DEFAULT_MAX_EMOJIS, config.maxEmojisPerChat()));
        Integer maxReactionsArg = config.maxReactionsPerChat() > RO_DEFAULT_MAX_REACTIONS
                ? Math.min(30, config.maxReactionsPerChat())
                : null;
        return tgCadenceReadOnly.getStickerEmojiContext(
                chatId, lookbackDays, maxStickers, maxEmojis, maxReactionsArg, null, null);
    }

    private String resolveVisionModelForChat(long chatId) {
        Optional<ChatSettings> settingsOpt = chatSettingsRepository.findByChatId(chatId);
        List<String> tags = settingsOpt
                .map(s -> parseTagsSafely(s.tagsJson()))
                .orElse(List.of());
        ResolvedPolicy resolved = policyResolver.resolve(chatId, tags);
        String visionModel = ImageSummaryService.resolveSummaryModel(resolved);
        if (visionModel == null || visionModel.isBlank() || "none".equalsIgnoreCase(visionModel)) {
            return null;
        }
        return visionModel.strip();
    }

    private List<String> parseTagsSafely(String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = jsonMapper.readTree(tagsJson);
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                if (item != null && item.isString() && !item.asString().isBlank()) {
                    out.add(item.asString().strip());
                }
            }
            return out;
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private String buildRun1SystemPrompt(PolicyCatalog.Defaults.StyleCurator config, String instructions) {
        StringBuilder sb = new StringBuilder();
        sb.append(styleContractPrompt).append("\n\n");
        String configuredInstructions = config == null ? "" : config.instructions();
        String instructionsBody = (configuredInstructions != null && !configuredInstructions.isBlank())
                ? configuredInstructions.strip()
                : defaultInstructionsPrompt;
        sb.append("## Curation Instructions\n\n").append(instructionsBody);
        if (instructions != null && !instructions.isBlank()) {
            sb.append("\n\n## Operator Extraction Guidance\n\n").append(instructions.strip());
        }
        return sb.toString().trim();
    }

    private String buildRun2SystemPrompt(String instructions) {
        StringBuilder sb = new StringBuilder(pragmaticsContractPrompt);
        if (instructions != null && !instructions.isBlank()) {
            sb.append("\n\n## Operator Extraction Guidance\n\n").append(instructions.strip());
        }
        return sb.toString().trim();
    }

    private String buildRun1UserPayload(
            ValidatedRequest request,
            int targetExcerpts,
            int totalSampleTurns,
            StyleMetrics weightedMetrics,
            List<String> topEmojis,
            List<String> topReactions,
            List<PooledSnippet> pooledSnippets) {
        List<StyleCandidateSnippet> candidateDtos = pooledSnippets.stream()
                .map(p -> new StyleCandidateSnippet(p.syntheticSnippetId(), p.kind(), p.messages()))
                .toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("include_excerpts", request.includeExcerpts());
        payload.put("include_stickers", request.includeStickers());
        payload.put("target_excerpts", targetExcerpts);
        payload.put("sample_size_turns", totalSampleTurns);
        payload.put("top_emojis", topEmojis);
        payload.put("top_reactions", topReactions);
        payload.put("metrics", weightedMetrics);
        payload.put("candidates", candidateDtos);
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize Run 1 extraction payload", ex);
        }
    }

    /**
     * Computes {@code sqrt(sample_size_turns)}-damped weighted average {@link StyleMetrics} across
     * selected chats with {@code sample_size_turns > 0} and non-null metrics (ADR 0017 §4).
     */
    static StyleMetrics computeWeightedMetrics(List<FetchedChatStyle> fetchedStyles) {
        if (fetchedStyles == null || fetchedStyles.isEmpty()) {
            return null;
        }
        double totalWeight = 0.0;
        double meanBubblesSum = 0.0;
        double medianBubbleCharsSum = 0.0;
        double lowercaseFracSum = 0.0;
        double trailingPeriodFracSum = 0.0;
        double emojiRateSum = 0.0;
        double stickerShareSum = 0.0;
        double reactionRateSum = 0.0;

        for (FetchedChatStyle item : fetchedStyles) {
            if (item == null || item.profile() == null) {
                continue;
            }
            int sampleTurns = item.profile().sampleSizeTurns();
            StyleMetrics m = item.profile().metrics();
            if (sampleTurns <= 0 || m == null) {
                continue;
            }
            double weight = Math.sqrt(sampleTurns);
            totalWeight += weight;
            meanBubblesSum += weight * m.meanBubbles();
            medianBubbleCharsSum += weight * m.medianBubbleChars();
            lowercaseFracSum += weight * m.lowercaseFrac();
            trailingPeriodFracSum += weight * m.trailingPeriodFrac();
            emojiRateSum += weight * m.emojiRate();
            stickerShareSum += weight * m.stickerShare();
            reactionRateSum += weight * m.reactionRate();
        }
        if (totalWeight <= 0.0) {
            return null;
        }
        return new StyleMetrics(
                meanBubblesSum / totalWeight,
                medianBubbleCharsSum / totalWeight,
                lowercaseFracSum / totalWeight,
                trailingPeriodFracSum / totalWeight,
                emojiRateSum / totalWeight,
                stickerShareSum / totalWeight,
                reactionRateSum / totalWeight);
    }

    /**
     * Pools candidate snippets using equal-per-chat quotas with sparse-chat unused capacity
     * redistribution up to {@code maxCandidateSnippets}, selecting stratified (kind- and
     * evenly-strided) snippets per chat under synthetic IDs ({@code c1_s1}, {@code c2_s1}, ...) so
     * raw {@code chat_id}s never enter LLM prompts or persisted templates (ADR 0017 §4).
     */
    static List<PooledSnippet> poolCandidatesFairly(
            List<FetchedChatStyle> fetchedStyles, int maxCandidateSnippets) {
        if (fetchedStyles == null || fetchedStyles.isEmpty() || maxCandidateSnippets <= 0) {
            return List.of();
        }
        record ActiveChatCandidates(FetchedChatStyle chat, List<StyleCandidateSnippet> valid) {}
        List<ActiveChatCandidates> active = new ArrayList<>();
        for (FetchedChatStyle f : fetchedStyles) {
            if (f == null || f.profile() == null || f.profile().candidates().isEmpty()) {
                continue;
            }
            List<StyleCandidateSnippet> valid = f.profile().candidates().stream()
                    .filter(s -> s != null && s.messages() != null && !s.messages().isEmpty())
                    .toList();
            if (!valid.isEmpty()) {
                active.add(new ActiveChatCandidates(f, valid));
            }
        }
        if (active.isEmpty()) {
            return List.of();
        }

        int n = active.size();
        int[] avail = new int[n];
        int totalAvail = 0;
        for (int i = 0; i < n; i++) {
            avail[i] = active.get(i).valid().size();
            totalAvail += avail[i];
        }

        int[] alloc = new int[n];
        if (totalAvail <= maxCandidateSnippets) {
            System.arraycopy(avail, 0, alloc, 0, n);
        } else {
            int remaining = maxCandidateSnippets;
            while (remaining > 0) {
                int hungryCount = 0;
                for (int i = 0; i < n; i++) {
                    if (alloc[i] < avail[i]) {
                        hungryCount++;
                    }
                }
                if (hungryCount == 0) {
                    break;
                }
                int share = remaining / hungryCount;
                if (share > 0) {
                    for (int i = 0; i < n; i++) {
                        int deficit = avail[i] - alloc[i];
                        if (deficit > 0) {
                            int add = Math.min(deficit, share);
                            alloc[i] += add;
                            remaining -= add;
                        }
                    }
                } else {
                    for (int i = 0; i < n && remaining > 0; i++) {
                        if (alloc[i] < avail[i]) {
                            alloc[i]++;
                            remaining--;
                        }
                    }
                }
            }
        }

        List<PooledSnippet> pooled = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ActiveChatCandidates entry = active.get(i);
            int chatOrdinal = entry.chat().chatIdx() + 1;
            List<StyleCandidateSnippet> selected = selectStratifiedCandidates(entry.valid(), alloc[i]);
            for (int j = 0; j < selected.size(); j++) {
                StyleCandidateSnippet raw = selected.get(j);
                String syntheticId = "c" + chatOrdinal + "_s" + (j + 1);
                pooled.add(new PooledSnippet(entry.chat().chatIdx(), syntheticId, raw.kind(), raw.messages()));
            }
        }
        return List.copyOf(pooled);
    }

    private static List<StyleCandidateSnippet> selectStratifiedCandidates(
            List<StyleCandidateSnippet> candidates, int quota) {
        if (quota <= 0 || candidates.isEmpty()) {
            return List.of();
        }
        if (quota >= candidates.size()) {
            return candidates;
        }

        Map<String, List<Integer>> indicesByKind = new LinkedHashMap<>();
        for (int i = 0; i < candidates.size(); i++) {
            String rawKind = candidates.get(i).kind();
            String normKind = rawKind == null ? "" : rawKind.strip().toLowerCase(Locale.ROOT);
            indicesByKind.computeIfAbsent(normKind, ignored -> new ArrayList<>()).add(i);
        }

        List<List<Integer>> kindBuckets = List.copyOf(indicesByKind.values());
        int kindCount = kindBuckets.size();
        int[] kindQuota = new int[kindCount];
        if (kindCount == 1) {
            kindQuota[0] = quota;
        } else {
            int remaining = quota;
            double[] remainders = new double[kindCount];
            for (int k = 0; k < kindCount; k++) {
                int kindAvail = kindBuckets.get(k).size();
                double exact = (quota * (double) kindAvail) / candidates.size();
                int base = (int) Math.min(kindAvail, Math.floor(exact));
                if (base == 0 && quota >= kindCount) {
                    base = 1;
                }
                kindQuota[k] = base;
                remaining -= base;
                remainders[k] = exact - base;
            }
            while (remaining > 0) {
                int bestK = -1;
                double bestRem = Double.NEGATIVE_INFINITY;
                for (int k = 0; k < kindCount; k++) {
                    if (kindQuota[k] < kindBuckets.get(k).size() && remainders[k] > bestRem) {
                        bestRem = remainders[k];
                        bestK = k;
                    }
                }
                if (bestK < 0) {
                    break;
                }
                kindQuota[bestK]++;
                remainders[bestK] -= 1.0;
                remaining--;
            }
            while (remaining < 0) {
                int trimK = -1;
                double lowestRem = Double.POSITIVE_INFINITY;
                for (int k = 0; k < kindCount; k++) {
                    if (kindQuota[k] > 1 && remainders[k] < lowestRem) {
                        lowestRem = remainders[k];
                        trimK = k;
                    }
                }
                if (trimK < 0) {
                    break;
                }
                kindQuota[trimK]--;
                remainders[trimK] += 1.0;
                remaining++;
            }
        }

        List<Integer> selectedIndices = new ArrayList<>(quota);
        for (int k = 0; k < kindCount; k++) {
            int q = kindQuota[k];
            if (q <= 0) {
                continue;
            }
            List<Integer> bucket = kindBuckets.get(k);
            int bucketSize = bucket.size();
            if (q >= bucketSize) {
                selectedIndices.addAll(bucket);
            } else {
                for (int step = 0; step < q; step++) {
                    int pos = (int) (((2L * step + 1) * bucketSize) / (2L * q));
                    selectedIndices.add(bucket.get(pos));
                }
            }
        }
        selectedIndices.sort(Integer::compareTo);
        List<StyleCandidateSnippet> result = new ArrayList<>(selectedIndices.size());
        for (int idx : selectedIndices) {
            result.add(candidates.get(idx));
        }
        return result;
    }

    /**
     * Validates LLM Run 1 output, reconstructs verbatim raw rows, applies exact-substring
     * redactions deterministically (rejecting excerpts with non-matching targets fail-closed),
     * renumbers {@code msg_id}s sequentially ({@code 1..N}, remapping internal {@code reply_to_msg_id}),
     * and returns the clean {@link CuratedStyleProfile} paired with per-message highlight spans.
     */
    static Optional<Run1Result> validateAndReconstructRun1(
            String rawLlmText,
            List<PooledSnippet> pooledSnippets,
            List<String> topEmojis,
            List<String> topReactions,
            int targetExcerpts,
            boolean includeExcerpts,
            boolean includeStickers,
            JsonMapper jsonMapper) {
        if (rawLlmText == null || rawLlmText.isBlank() || pooledSnippets == null) {
            return Optional.empty();
        }
        String extractedJson = StyleProfileCuratorService.extractJsonObject(rawLlmText);
        if (extractedJson == null) {
            return Optional.empty();
        }
        ExtractorLlmOutput parsed;
        try {
            parsed = jsonMapper.readValue(extractedJson, ExtractorLlmOutput.class);
        } catch (JacksonException ex) {
            return Optional.empty();
        }
        if (parsed == null) {
            return Optional.empty();
        }

        List<String> notes = StyleProfileCuratorService.sanitizePragmaticNotes(
                parsed.pragmaticNotes(), StyleLibraryService.MAX_PRAGMATIC_NOTES);

        if (!includeExcerpts) {
            return Optional.of(new Run1Result(
                    new CuratedStyleProfile(notes, List.of(), topEmojis, topReactions),
                    List.of()));
        }

        if (parsed.excerpts() == null || parsed.excerpts().isEmpty()) {
            return Optional.empty();
        }

        Map<String, PooledSnippet> bySyntheticId = new LinkedHashMap<>(pooledSnippets.size());
        for (PooledSnippet snippet : pooledSnippets) {
            bySyntheticId.put(snippet.syntheticSnippetId(), snippet);
        }

        int cap = Math.max(1, targetExcerpts);
        List<AcceptedExcerptDraft> drafts = reconstructAndRedactExcerpts(
                parsed.excerpts(), bySyntheticId, includeStickers, cap, false);
        if (drafts.isEmpty()) {
            drafts = reconstructAndRedactExcerpts(
                    parsed.excerpts(), bySyntheticId, includeStickers, cap, true);
        }
        if (drafts.isEmpty()) {
            return Optional.empty();
        }

        // Renumber msg_ids sequentially 1..N across the entire profile, remapping internal reply_to_msg_id.
        long nextMsgId = 1L;
        List<CuratedStyleExcerpt> finalExcerpts = new ArrayList<>(drafts.size());
        List<RedactionHighlight> allHighlights = new ArrayList<>();
        for (AcceptedExcerptDraft draft : drafts) {
            Map<Long, Long> idMap = new HashMap<>(draft.messages().size());
            for (RedactedMessageDraft msgDraft : draft.messages()) {
                idMap.put(msgDraft.raw().msgId(), nextMsgId++);
            }
            List<StyleCandidateMessage> renumberedMessages = new ArrayList<>(draft.messages().size());
            for (RedactedMessageDraft msgDraft : draft.messages()) {
                StyleCandidateMessage raw = msgDraft.raw();
                long newId = idMap.get(raw.msgId());
                Long remappedReplyTo = raw.replyToMsgId() == null ? null : idMap.get(raw.replyToMsgId());
                renumberedMessages.add(new StyleCandidateMessage(
                        newId,
                        raw.role(),
                        raw.timestamp(),
                        msgDraft.sanitizedText(),
                        remappedReplyTo,
                        raw.mediaType(),
                        raw.stickerEmoji(),
                        raw.stickerId(),
                        raw.stickerSetName(),
                        raw.stickerAnimated(),
                        raw.reactions()));
                for (AppliedSpan span : msgDraft.spans()) {
                    allHighlights.add(new RedactionHighlight(
                            draft.syntheticSnippetId(),
                            newId,
                            span.sanStart(),
                            span.sanEnd(),
                            span.origStart(),
                            span.origEnd(),
                            span.target(),
                            span.replacement()));
                }
            }
            finalExcerpts.add(new CuratedStyleExcerpt(
                    draft.syntheticSnippetId(), draft.slot(), draft.why(), renumberedMessages));
        }

        return Optional.of(new Run1Result(
                new CuratedStyleProfile(notes, finalExcerpts, topEmojis, topReactions),
                List.copyOf(allHighlights)));
    }

    private static List<AcceptedExcerptDraft> reconstructAndRedactExcerpts(
            List<ExtractorLlmExcerpt> candidates,
            Map<String, PooledSnippet> bySyntheticId,
            boolean includeStickers,
            int cap,
            boolean allowDanglingQuoteReply) {
        List<AcceptedExcerptDraft> accepted = new ArrayList<>();
        Set<String> seenSnippets = new HashSet<>();
        Set<ChatMsgKey> seenOwnerKeys = new HashSet<>();
        Set<ChatMsgKey> seenReactedTargetKeys = new HashSet<>();

        for (ExtractorLlmExcerpt candidate : candidates) {
            if (accepted.size() >= cap) {
                break;
            }
            if (candidate == null
                    || candidate.snippetId() == null
                    || candidate.snippetId().isBlank()
                    || candidate.msgIds() == null
                    || candidate.msgIds().isEmpty()) {
                continue;
            }
            String syntheticId = candidate.snippetId().strip();
            if (seenSnippets.contains(syntheticId)) {
                continue;
            }
            PooledSnippet rawSnippet = bySyntheticId.get(syntheticId);
            if (rawSnippet == null || rawSnippet.messages().isEmpty()) {
                continue;
            }

            Set<Long> snippetMsgIds = new HashSet<>();
            for (StyleCandidateMessage m : rawSnippet.messages()) {
                if (m != null) {
                    snippetMsgIds.add(m.msgId());
                }
            }
            Set<Long> requestedIds = new HashSet<>();
            for (Long msgId : candidate.msgIds()) {
                if (msgId != null && snippetMsgIds.contains(msgId)) {
                    requestedIds.add(msgId);
                }
            }
            if (requestedIds.isEmpty()) {
                continue;
            }

            List<StyleCandidateMessage> verbatimMessages = new ArrayList<>();
            Set<Long> excerptOwnerIds = new HashSet<>();
            List<Long> excerptChosenReactionIds = new ArrayList<>();
            boolean hasOwner = false;
            boolean hasActionableOwner = false;
            for (StyleCandidateMessage rawMsg : rawSnippet.messages()) {
                if (rawMsg == null || !requestedIds.contains(rawMsg.msgId())) {
                    continue;
                }
                boolean isOwner = "owner".equalsIgnoreCase(rawMsg.role());
                ChatMsgKey key = new ChatMsgKey(rawSnippet.chatIdx(), rawMsg.msgId());
                if (isOwner && (seenOwnerKeys.contains(key) || !excerptOwnerIds.add(rawMsg.msgId()))) {
                    continue;
                }
                verbatimMessages.add(rawMsg);
                if (isOwner) {
                    hasOwner = true;
                    if (isActionableOwnerMessage(rawMsg, includeStickers)) {
                        hasActionableOwner = true;
                    }
                }
                if (StyleProfileCuratorService.hasOwnerChosenReaction(rawMsg)) {
                    excerptChosenReactionIds.add(rawMsg.msgId());
                }
            }

            boolean validOwnerTurn = hasOwner && hasActionableOwner;
            boolean hasFreshReaction = excerptChosenReactionIds.stream()
                    .anyMatch(id -> !seenReactedTargetKeys.contains(new ChatMsgKey(rawSnippet.chatIdx(), id)));
            boolean validReactionOnlyTurn = !hasOwner && hasFreshReaction;
            if (verbatimMessages.isEmpty() || (!validOwnerTurn && !validReactionOnlyTurn)) {
                continue;
            }

            String slot = StyleProfileCuratorService.normalizeSlot(candidate.slot(), rawSnippet.kind());
            if (!allowDanglingQuoteReply && StyleProfileCuratorService.isDanglingQuoteReply(slot, verbatimMessages)) {
                continue;
            }

            // Fail-closed deterministic redaction application: reject the entire excerpt if any redaction fails.
            Optional<List<RedactedMessageDraft>> redactedOpt =
                    applyExactSubstringRedactions(verbatimMessages, candidate.redactions());
            if (redactedOpt.isEmpty()) {
                continue;
            }

            seenSnippets.add(syntheticId);
            for (Long oid : excerptOwnerIds) {
                seenOwnerKeys.add(new ChatMsgKey(rawSnippet.chatIdx(), oid));
            }
            for (Long rid : excerptChosenReactionIds) {
                seenReactedTargetKeys.add(new ChatMsgKey(rawSnippet.chatIdx(), rid));
            }
            String why = (candidate.why() == null || candidate.why().isBlank()) ? null : candidate.why().strip();
            accepted.add(new AcceptedExcerptDraft(syntheticId, slot, why, redactedOpt.get()));
        }
        return accepted;
    }

    /**
     * Applies structured {@code redactions: [{msg_id, target, replacement}]} deterministically onto
     * reconstructed raw message texts. Rejects fail-closed ({@code Optional.empty()}) if any rule
     * cites a {@code msg_id} outside the excerpt, has an empty/missing {@code target}, fails to
     * match an exact substring in that message's raw text, or conflicts with an overlapping target.
     */
    static Optional<List<RedactedMessageDraft>> applyExactSubstringRedactions(
            List<StyleCandidateMessage> verbatimMessages,
            List<LlmRedaction> redactions) {
        Map<Long, List<LlmRedaction>> rulesByMsgId = new HashMap<>();
        if (redactions != null) {
            Set<Long> validMsgIds = new HashSet<>(verbatimMessages.size());
            for (StyleCandidateMessage m : verbatimMessages) {
                validMsgIds.add(m.msgId());
            }
            for (LlmRedaction rule : redactions) {
                if (rule == null
                        || rule.msgId() == null
                        || !validMsgIds.contains(rule.msgId())
                        || rule.target() == null
                        || rule.target().isEmpty()
                        || rule.replacement() == null) {
                    return Optional.empty();
                }
                List<LlmRedaction> list = rulesByMsgId.computeIfAbsent(rule.msgId(), ignored -> new ArrayList<>());
                boolean duplicate = list.stream()
                        .anyMatch(r -> r.target().equals(rule.target())
                                && r.replacement().equals(rule.replacement()));
                if (!duplicate) {
                    list.add(rule);
                }
            }
        }

        List<RedactedMessageDraft> out = new ArrayList<>(verbatimMessages.size());
        for (StyleCandidateMessage msg : verbatimMessages) {
            List<LlmRedaction> rules = rulesByMsgId.get(msg.msgId());
            if (rules == null || rules.isEmpty()) {
                out.add(new RedactedMessageDraft(msg, msg.text(), List.of()));
                continue;
            }
            String rawText = msg.text();
            if (rawText == null || rawText.isEmpty()) {
                return Optional.empty();
            }

            List<RawMatch> matches = new ArrayList<>();
            for (LlmRedaction rule : rules) {
                String target = rule.target();
                int idx = rawText.indexOf(target);
                if (idx < 0) {
                    // Fail-closed: target substring did not match verbatim raw message text.
                    return Optional.empty();
                }
                while (idx >= 0) {
                    matches.add(new RawMatch(idx, idx + target.length(), target, rule.replacement()));
                    idx = rawText.indexOf(target, idx + target.length());
                }
            }

            matches.sort(Comparator.comparingInt(RawMatch::origStart)
                    .thenComparingInt(m -> -(m.origEnd() - m.origStart())));
            for (int i = 1; i < matches.size(); i++) {
                if (matches.get(i).origStart() < matches.get(i - 1).origEnd()) {
                    // Overlapping redaction targets in the same message are ambiguous -> reject fail-closed.
                    return Optional.empty();
                }
            }

            StringBuilder sanitized = new StringBuilder(rawText.length());
            List<AppliedSpan> spans = new ArrayList<>(matches.size());
            int cursor = 0;
            for (RawMatch m : matches) {
                sanitized.append(rawText, cursor, m.origStart());
                int sanStart = sanitized.length();
                sanitized.append(m.replacement());
                int sanEnd = sanitized.length();
                spans.add(new AppliedSpan(m.origStart(), m.origEnd(), sanStart, sanEnd, m.target(), m.replacement()));
                cursor = m.origEnd();
            }
            sanitized.append(rawText, cursor, rawText.length());
            out.add(new RedactedMessageDraft(msg, sanitized.toString(), List.copyOf(spans)));
        }
        return Optional.of(List.copyOf(out));
    }

    private static boolean isActionableOwnerMessage(StyleCandidateMessage msg, boolean includeStickers) {
        boolean isStickerOnly = "sticker".equalsIgnoreCase(msg.mediaType())
                && (msg.text() == null || msg.text().isBlank());
        if (isStickerOnly) {
            return includeStickers;
        }
        return true;
    }

    static PooledPragmatics poolPragmatics(
            List<StickerEmojiContextResponse> contexts, boolean includeStickers) {
        Map<String, AggregatedSticker> stickersById = new LinkedHashMap<>();
        Map<String, AggregatedEmoji> emojisBySymbol = new LinkedHashMap<>();
        Map<String, AggregatedReaction> reactionsBySymbol = new LinkedHashMap<>();
        List<PooledStickerVisionCandidate> visionCandidates = new ArrayList<>();
        int totalStickerMsgs = 0;
        int totalReactionMsgs = 0;

        for (StickerEmojiContextResponse ctx : contexts) {
            if (ctx == null) {
                continue;
            }
            totalStickerMsgs += Math.max(0, ctx.sampleSizeStickerMsgs());
            totalReactionMsgs += Math.max(0, ctx.sampleSizeReactionMsgs());

            if (includeStickers) {
                for (StickerContextEntry s : ctx.stickers()) {
                    if (s == null || s.stickerId() == null || s.stickerId().isBlank()) {
                        continue;
                    }
                    String sid = s.stickerId().strip();
                    AggregatedSticker agg = stickersById.computeIfAbsent(sid, ignored -> new AggregatedSticker(s));
                    agg.merge(s);
                    if (s.sampleMsgId() != null && s.sampleMsgId() > 0 && ctx.chatId() > 0) {
                        visionCandidates.add(new PooledStickerVisionCandidate(ctx.chatId(), s));
                    }
                }
            }

            for (EmojiContextEntry e : ctx.emojis()) {
                if (e == null || e.emoji() == null || e.emoji().isBlank()) {
                    continue;
                }
                String symbol = e.emoji().strip();
                AggregatedEmoji agg = emojisBySymbol.computeIfAbsent(symbol, ignored -> new AggregatedEmoji(symbol));
                agg.merge(e);
            }

            for (ReactionContextEntry r : ctx.reactions()) {
                if (r == null || r.emoji() == null || r.emoji().isBlank()) {
                    continue;
                }
                String symbol = r.emoji().strip();
                AggregatedReaction agg = reactionsBySymbol.computeIfAbsent(symbol, ignored -> new AggregatedReaction(symbol));
                agg.merge(r);
            }
        }

        List<StickerContextEntry> pooledStickers = stickersById.values().stream()
                .map(AggregatedSticker::toEntry)
                .sorted(Comparator.comparingInt(StickerContextEntry::ownerSendCount).reversed())
                .toList();
        List<EmojiContextEntry> pooledEmojis = emojisBySymbol.values().stream()
                .map(AggregatedEmoji::toEntry)
                .sorted(Comparator.comparingInt(EmojiContextEntry::ownerSendCount).reversed())
                .toList();
        List<ReactionContextEntry> pooledReactions = reactionsBySymbol.values().stream()
                .map(AggregatedReaction::toEntry)
                .sorted(Comparator.comparingInt(ReactionContextEntry::ownerReactionCount).reversed())
                .toList();

        return new PooledPragmatics(
                totalStickerMsgs,
                totalReactionMsgs,
                pooledStickers,
                pooledEmojis,
                pooledReactions,
                visionCandidates);
    }

    static List<String> aggregateRankedStrings(
            List<FetchedChatStyle> fetchedStyles,
            java.util.function.Function<FetchedChatStyle, List<String>> extractor,
            int limit) {
        if (fetchedStyles == null || fetchedStyles.isEmpty() || limit <= 0) {
            return List.of();
        }
        Map<String, Double> scores = new LinkedHashMap<>();
        for (FetchedChatStyle item : fetchedStyles) {
            if (item == null || item.profile() == null) {
                continue;
            }
            List<String> list = extractor.apply(item);
            if (list == null || list.isEmpty()) {
                continue;
            }
            double weight = Math.sqrt(Math.max(1, item.profile().sampleSizeTurns()));
            for (int i = 0; i < list.size(); i++) {
                String val = list.get(i);
                if (val == null || val.isBlank()) {
                    continue;
                }
                String cleaned = val.strip();
                double rankWeight = weight * Math.max(1, list.size() - i);
                scores.merge(cleaned, rankWeight, Double::sum);
            }
        }
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
    }

    private static String resolveExtractionModel(PolicyCatalog.Defaults.StyleCurator config) {
        if (config == null || config.model() == null || config.model().isBlank()) {
            throw new StyleExtractionException(
                    "style_curator_unconfigured",
                    "defaults.style_curator.model is not configured; set a concrete model before running style extraction");
        }
        String trimmed = config.model().trim();
        if ("none".equalsIgnoreCase(trimmed) || "same".equalsIgnoreCase(trimmed)) {
            throw new StyleExtractionException(
                    "style_curator_unconfigured",
                    "defaults.style_curator.model must be a concrete model (not '" + trimmed + "') for multi-chat style extraction");
        }
        return trimmed;
    }

    private static ValidatedRequest validateRequest(ExtractRequest request) {
        if (request == null || request.sourceChatIds() == null || request.sourceChatIds().isEmpty()) {
            throw new IllegalArgumentException("source_chat_ids must contain 1 to " + MAX_SOURCE_CHATS + " chat IDs");
        }
        if (request.sourceChatIds().size() > MAX_SOURCE_CHATS) {
            throw new IllegalArgumentException("source_chat_ids must contain at most " + MAX_SOURCE_CHATS + " chat IDs");
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long rawId : request.sourceChatIds()) {
            if (rawId == null || rawId <= 0) {
                throw new IllegalArgumentException("All source_chat_ids must be positive integers");
            }
            uniqueIds.add(rawId);
        }
        int lookbackDays = request.lookbackDays() == null ? DEFAULT_LOOKBACK_DAYS : request.lookbackDays();
        if (lookbackDays < MIN_LOOKBACK_DAYS || lookbackDays > MAX_LOOKBACK_DAYS) {
            throw new IllegalArgumentException(
                    "lookback_days must be in [" + MIN_LOOKBACK_DAYS + ", " + MAX_LOOKBACK_DAYS + "]");
        }
        boolean includeExcerpts = request.includeExcerpts() == null || request.includeExcerpts();
        boolean includePragmatics = request.includePragmatics() == null || request.includePragmatics();
        boolean includeStickers = Boolean.TRUE.equals(request.includeStickers());
        String instructions = request.instructions() == null ? null : request.instructions().strip();
        if (instructions != null && instructions.isEmpty()) {
            instructions = null;
        }
        if (instructions != null && instructions.length() > MAX_INSTRUCTIONS_CHARS) {
            throw new IllegalArgumentException(
                    "instructions must be <= " + MAX_INSTRUCTIONS_CHARS + " characters");
        }
        return new ValidatedRequest(
                List.copyOf(uniqueIds),
                lookbackDays,
                includeExcerpts,
                includePragmatics,
                includeStickers,
                instructions);
    }

    private static final class AggregatedSticker {
        private final String stickerId;
        private final String stickerSetName;
        private final String stickerEmoji;
        private final boolean animated;
        private int totalSendCount;
        private Long sampleMsgId;
        private final List<List<ContextWindow>> samplesByChat = new ArrayList<>();

        private AggregatedSticker(StickerContextEntry first) {
            this.stickerId = first.stickerId().strip();
            this.stickerSetName = first.stickerSetName();
            this.stickerEmoji = first.stickerEmoji();
            this.animated = first.animated();
            this.sampleMsgId = first.sampleMsgId();
        }

        private void merge(StickerContextEntry entry) {
            totalSendCount += Math.max(0, entry.ownerSendCount());
            if ((sampleMsgId == null || sampleMsgId <= 0) && entry.sampleMsgId() != null && entry.sampleMsgId() > 0) {
                sampleMsgId = entry.sampleMsgId();
            }
            collectValidSamples(samplesByChat, entry.samples());
        }

        private StickerContextEntry toEntry() {
            return new StickerContextEntry(
                    stickerId,
                    stickerSetName,
                    stickerEmoji,
                    animated,
                    totalSendCount,
                    sampleMsgId,
                    interleaveSamplesRoundRobin(samplesByChat, MAX_SAMPLES_PER_PRAGMATICS_ITEM));
        }
    }

    private static final class AggregatedEmoji {
        private final String emoji;
        private int totalSendCount;
        private final List<List<ContextWindow>> samplesByChat = new ArrayList<>();

        private AggregatedEmoji(String emoji) {
            this.emoji = emoji;
        }

        private void merge(EmojiContextEntry entry) {
            totalSendCount += Math.max(0, entry.ownerSendCount());
            collectValidSamples(samplesByChat, entry.samples());
        }

        private EmojiContextEntry toEntry() {
            return new EmojiContextEntry(
                    emoji,
                    totalSendCount,
                    interleaveSamplesRoundRobin(samplesByChat, MAX_SAMPLES_PER_PRAGMATICS_ITEM));
        }
    }

    private static final class AggregatedReaction {
        private final String emoji;
        private int totalReactionCount;
        private final List<List<ContextWindow>> samplesByChat = new ArrayList<>();

        private AggregatedReaction(String emoji) {
            this.emoji = emoji;
        }

        private void merge(ReactionContextEntry entry) {
            totalReactionCount += Math.max(0, entry.ownerReactionCount());
            collectValidSamples(samplesByChat, entry.samples());
        }

        private ReactionContextEntry toEntry() {
            return new ReactionContextEntry(
                    emoji,
                    totalReactionCount,
                    interleaveSamplesRoundRobin(samplesByChat, MAX_SAMPLES_PER_PRAGMATICS_ITEM));
        }
    }

    private static void collectValidSamples(
            List<List<ContextWindow>> samplesByChat, List<ContextWindow> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        List<ContextWindow> valid = new ArrayList<>(incoming.size());
        for (ContextWindow w : incoming) {
            if (w != null && w.messages() != null && !w.messages().isEmpty()) {
                valid.add(w);
            }
        }
        if (!valid.isEmpty()) {
            samplesByChat.add(valid);
        }
    }

    private static List<ContextWindow> interleaveSamplesRoundRobin(
            List<List<ContextWindow>> samplesByChat, int maxSamples) {
        if (samplesByChat.isEmpty() || maxSamples <= 0) {
            return List.of();
        }
        List<ContextWindow> out = new ArrayList<>(Math.min(maxSamples, MAX_SAMPLES_PER_PRAGMATICS_ITEM));
        int round = 0;
        while (out.size() < maxSamples) {
            boolean addedAny = false;
            for (List<ContextWindow> chatSamples : samplesByChat) {
                if (round < chatSamples.size()) {
                    out.add(chatSamples.get(round));
                    addedAny = true;
                    if (out.size() >= maxSamples) {
                        break;
                    }
                }
            }
            if (!addedAny) {
                break;
            }
            round++;
        }
        return List.copyOf(out);
    }

    public record ExtractRequest(
            @JsonProperty("source_chat_ids") List<Long> sourceChatIds,
            @JsonProperty("lookback_days") Integer lookbackDays,
            @JsonProperty("include_excerpts") Boolean includeExcerpts,
            @JsonProperty("include_pragmatics") Boolean includePragmatics,
            @JsonProperty("include_stickers") Boolean includeStickers,
            @JsonProperty("instructions") String instructions) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExtractionPreview(
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
            @JsonProperty("source_meta") JsonNode sourceMeta,
            @JsonProperty("curated_model") String curatedModel,
            @JsonProperty("redactions") List<RedactionHighlight> redactions,
            @JsonProperty("warnings") List<String> warnings) {

        public ExtractionPreview {
            redactions = redactions == null ? List.of() : List.copyOf(redactions);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record RedactionHighlight(
            @JsonProperty("snippet_id") String snippetId,
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("start") int start,
            @JsonProperty("end") int end,
            @JsonProperty("original_start") int originalStart,
            @JsonProperty("original_end") int originalEnd,
            @JsonProperty("original_text") String originalText,
            @JsonProperty("replacement") String replacement) {}

    public static final class StyleExtractionException extends RuntimeException {
        private final String code;

        public StyleExtractionException(String code, String message) {
            super(message);
            this.code = (code == null || code.isBlank()) ? "style_extraction_failed" : code.strip();
        }

        public String code() {
            return code;
        }
    }

    private record ValidatedRequest(
            List<Long> sourceChatIds,
            int lookbackDays,
            boolean includeExcerpts,
            boolean includePragmatics,
            boolean includeStickers,
            String instructions) {}

    record FetchedChatStyle(int chatIdx, long chatId, StyleProfile profile) {}

    record PooledSnippet(
            int chatIdx,
            String syntheticSnippetId,
            String kind,
            List<StyleCandidateMessage> messages) {}

    record Run1Result(CuratedStyleProfile curated, List<RedactionHighlight> redactions) {}

    record RedactedMessageDraft(
            StyleCandidateMessage raw,
            String sanitizedText,
            List<AppliedSpan> spans) {}

    record AppliedSpan(
            int origStart,
            int origEnd,
            int sanStart,
            int sanEnd,
            String target,
            String replacement) {}

    private record RawMatch(int origStart, int origEnd, String target, String replacement) {}

    private record AcceptedExcerptDraft(
            String syntheticSnippetId,
            String slot,
            String why,
            List<RedactedMessageDraft> messages) {}

    private record ChatMsgKey(int chatIdx, long msgId) {}

    record PooledPragmatics(
            int totalSampleStickerMsgs,
            int totalSampleReactionMsgs,
            List<StickerContextEntry> stickers,
            List<EmojiContextEntry> emojis,
            List<ReactionContextEntry> reactions,
            List<PooledStickerVisionCandidate> visionCandidates) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ExtractorLlmOutput(
            @JsonProperty("pragmatic_notes") List<String> pragmaticNotes,
            @JsonProperty("excerpts") List<ExtractorLlmExcerpt> excerpts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ExtractorLlmExcerpt(
            @JsonProperty("snippet_id") String snippetId,
            @JsonProperty("msg_ids") List<Long> msgIds,
            @JsonProperty("slot") String slot,
            @JsonProperty("why") String why,
            @JsonProperty("redactions") List<LlmRedaction> redactions) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record LlmRedaction(
            @JsonProperty("msg_id") Long msgId,
            @JsonProperty("target") String target,
            @JsonProperty("replacement") String replacement) {}
}
