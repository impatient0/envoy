package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ReactionContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.PerChatCurationCoordinator.InFlightRun;
import com.impatient0.envoy.runner.StickerVisionSummarizer.StickerVisionCandidate;
import com.impatient0.envoy.runner.StickerVisionSummarizer.VisionPopulationResult;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Decoupled async per-chat sticker &amp; emoji pragmatics curator and global cross-chat sticker
 * visual cache service (Run 2 under ADR 0013 §2).
 *
 * <p>Runs off the dialog hot path on virtual threads, coalesces concurrent curation runs per
 * {@code chat_id}, populates missing {@code sticker_visual_cache} rows via a hybrid 3-format
 * pipeline ({@code .webp} full image, {@code .webm} keyframes, {@code .tgs} thumbnail with
 * graceful metadata fallback), validates curated outputs strictly against raw
 * {@code get_sticker_emoji_context} entities while preserving operator {@code disabled} flags,
 * fails open without overwriting prior {@code ready} profiles, and performs targeted
 * {@link CacheSession} eviction on first-ever population, manual refresh, or operator edits.
 */
public class StickerEmojiPragmaticsService implements PragmaticsPort {

    private static final Logger log = LoggerFactory.getLogger(StickerEmojiPragmaticsService.class);
    private static final String CONTRACT_RESOURCE = "prompts/pragmatics-curator-contract.md";
    private static final int RO_DEFAULT_MAX_STICKERS = 15;
    private static final int RO_DEFAULT_MAX_EMOJIS = 10;
    private static final int RO_DEFAULT_MAX_REACTIONS = 10;

    public static final Duration DEFAULT_REQUEST_TIMEOUT = StyleCuratorProperties.DEFAULT_TIMEOUT;
    public static final Duration DEFAULT_VISION_SUMMARY_TIMEOUT = Duration.ofSeconds(20);
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = StyleCuratorProperties.DEFAULT_MAX_OUTPUT_TOKENS;
    public static final int DEFAULT_MAX_VISION_SUMMARIES_PER_RUN =
            StyleCuratorProperties.DEFAULT_MAX_VISION_SUMMARIES_PER_RUN;
    public static final int DEFAULT_TOKEN_TTL_SEC = 300;

    private static final TypeReference<List<CuratedStickerEntry>> STICKER_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedEmojiEntry>> EMOJI_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedReactionEntry>> REACTION_LIST_TYPE = new TypeReference<>() {};

    private static final HintMergeSpec<CuratedStickerEntry, StickerHintUpdate> STICKER_HINT_SPEC =
            new HintMergeSpec<>(
                    "sticker_id",
                    "stickers",
                    StickerHintUpdate::stickerId,
                    (sid, upd) -> {
                        if (upd.whenToUse() == null && upd.tone() == null && upd.disabled() == null) {
                            throw new IllegalArgumentException(
                                    "At least one of when_to_use, tone, or disabled must be provided for sticker_id '"
                                            + sid + "'");
                        }
                        if (upd.whenToUse() != null && upd.whenToUse().isBlank()) {
                            throw new IllegalArgumentException(
                                    "when_to_use must not be blank for sticker_id '" + sid + "'");
                        }
                    },
                    CuratedStickerEntry::stickerId,
                    (entry, upd) -> {
                        String nextWhen = upd.whenToUse() != null
                                ? upd.whenToUse().strip()
                                : entry.whenToUse();
                        String nextTone = upd.tone() != null
                                ? (upd.tone().isBlank() ? null : upd.tone().strip())
                                : entry.tone();
                        boolean nextDisabled = upd.disabled() != null
                                ? upd.disabled()
                                : entry.disabled();
                        boolean textChanged = !Objects.equals(nextWhen, entry.whenToUse())
                                || !Objects.equals(nextTone, entry.tone());
                        boolean disabledChanged = nextDisabled != entry.disabled();
                        return new HintEntryUpdate<>(
                                new CuratedStickerEntry(
                                        entry.stickerId(),
                                        entry.stickerSetName(),
                                        entry.stickerEmoji(),
                                        entry.animated(),
                                        entry.ownerSendCount(),
                                        nextWhen,
                                        nextTone,
                                        nextDisabled),
                                textChanged,
                                disabledChanged);
                    });

    private static final HintMergeSpec<CuratedEmojiEntry, EmojiHintUpdate> EMOJI_HINT_SPEC =
            new HintMergeSpec<>(
                    "emoji",
                    "emojis",
                    EmojiHintUpdate::emoji,
                    (em, upd) -> {
                        if (upd.meaningAndRegister() == null && upd.disabled() == null) {
                            throw new IllegalArgumentException(
                                    "At least one of meaning_and_register or disabled must be provided for emoji '"
                                            + em + "'");
                        }
                        if (upd.meaningAndRegister() != null && upd.meaningAndRegister().isBlank()) {
                            throw new IllegalArgumentException(
                                    "meaning_and_register must not be blank for emoji '" + em + "'");
                        }
                    },
                    CuratedEmojiEntry::emoji,
                    (entry, upd) -> {
                        String nextMeaning = upd.meaningAndRegister() != null
                                ? upd.meaningAndRegister().strip()
                                : entry.meaningAndRegister();
                        boolean nextDisabled = upd.disabled() != null
                                ? upd.disabled()
                                : entry.disabled();
                        boolean textChanged = !Objects.equals(nextMeaning, entry.meaningAndRegister());
                        boolean disabledChanged = nextDisabled != entry.disabled();
                        return new HintEntryUpdate<>(
                                new CuratedEmojiEntry(
                                        entry.emoji(), entry.ownerSendCount(), nextMeaning, nextDisabled),
                                textChanged,
                                disabledChanged);
                    });

    private static final HintMergeSpec<CuratedReactionEntry, ReactionHintUpdate> REACTION_HINT_SPEC =
            new HintMergeSpec<>(
                    "reaction emoji",
                    "reactions",
                    ReactionHintUpdate::emoji,
                    (em, upd) -> {
                        if (upd.whenToUse() == null && upd.disabled() == null) {
                            throw new IllegalArgumentException(
                                    "At least one of when_to_use or disabled must be provided for reaction emoji '"
                                            + em + "'");
                        }
                        if (upd.whenToUse() != null && upd.whenToUse().isBlank()) {
                            throw new IllegalArgumentException(
                                    "when_to_use must not be blank for reaction emoji '" + em + "'");
                        }
                    },
                    CuratedReactionEntry::emoji,
                    (entry, upd) -> {
                        String nextWhen = upd.whenToUse() != null
                                ? upd.whenToUse().strip()
                                : entry.whenToUse();
                        boolean nextDisabled = upd.disabled() != null
                                ? upd.disabled()
                                : entry.disabled();
                        boolean textChanged = !Objects.equals(nextWhen, entry.whenToUse());
                        boolean disabledChanged = nextDisabled != entry.disabled();
                        return new HintEntryUpdate<>(
                                new CuratedReactionEntry(
                                        entry.emoji(), entry.ownerReactionCount(), nextWhen, nextDisabled),
                                textChanged,
                                disabledChanged);
                    });

    private final ChatPragmaticsProfileRepository pragmaticsRepository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final LlmRouter llmRouter;
    private final PolicyCatalogProvider policyCatalogProvider;
    private final CacheSessionStore sessionStore;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Duration requestTimeout;
    private final int maxOutputTokens;
    private final String contractPrompt;
    private final StickerVisionSummarizer visionSummarizer;
    private final PerChatCurationCoordinator<PragmaticsCurationResult> curationCoordinator;

    public StickerEmojiPragmaticsService(
            StickerVisualCacheRepository visualCacheRepository,
            ChatPragmaticsProfileRepository pragmaticsRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            DialogTurnRunner.DialogTokenMinter tokenMinter,
            TgCadenceMediaClient mediaClient,
            VideoMediaProcessor videoMediaProcessor,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens,
            int maxVisionSummariesPerRun,
            Duration visionSummaryTimeout,
            int tokenTtlSec,
            String contractPrompt,
            String visionSystemPrompt) {
        this.pragmaticsRepository = Objects.requireNonNull(
                pragmaticsRepository, "pragmaticsRepository must not be null");
        this.tgCadenceReadOnly =
                Objects.requireNonNull(tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.llmRouter = Objects.requireNonNull(llmRouter, "llmRouter must not be null");
        this.policyCatalogProvider = Objects.requireNonNull(
                policyCatalogProvider, "policyCatalogProvider must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        Duration resolvedTimeout =
                Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        if (resolvedTimeout.isNegative() || resolvedTimeout.isZero()) {
            throw new IllegalArgumentException("envoy.style-curator.timeout must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("envoy.style-curator.max-output-tokens must be positive");
        }

        this.requestTimeout = resolvedTimeout;
        this.maxOutputTokens = maxOutputTokens;
        this.contractPrompt = Objects.requireNonNull(contractPrompt, "contractPrompt must not be null").trim();
        this.visionSummarizer = new StickerVisionSummarizer(
                visualCacheRepository,
                tokenMinter,
                mediaClient,
                videoMediaProcessor,
                llmRouter,
                clock,
                maxVisionSummariesPerRun,
                visionSummaryTimeout,
                tokenTtlSec,
                visionSystemPrompt);
        this.curationCoordinator = new PerChatCurationCoordinator<>(
                log,
                "pragmatics",
                "envoy-pragmatics-curator-",
                sessionStore,
                PragmaticsCurationResult::outcome,
                PragmaticsCurationResult::sessionEvicted,
                res -> new PragmaticsCurationResult(
                        res.chatId(), res.outcome(), true, res.visionSummariesAdded(), res.detail()),
                (id, detail) -> new PragmaticsCurationResult(id, CurationOutcome.FAILED, false, 0, detail),
                id -> pragmaticsRepository.markFailed(id, clock.instant()));
    }

    public static String defaultContractPrompt() {
        return PromptResourceLoader.loadClasspathResource(CONTRACT_RESOURCE);
    }

    public static String defaultVisionSystemPrompt() {
        return StickerVisionSummarizer.defaultVisionSystemPrompt();
    }

    public PolicyCatalog.Defaults.StyleCurator currentConfig() {
        return policyCatalogProvider.current().defaults().styleCurator();
    }

    @Override
    public boolean isEnabledFor(ResolvedPolicy policy) {
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        return config.pragmaticsEnabled()
                && StyleProfileCuratorService.resolveTargetModel(config, policy) != null;
    }

    /**
     * Resolves enabled per-chat sticker &amp; emoji pragmatics enriched with cached global
     * {@code visual_summary} strings from SQLite without blocking on network or LLM I/O
     * (ADR 0013 §2–§3).
     */
    @Override
    public Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        if (!config.pragmaticsEnabled() || isCuratorModelDisabled(config)) {
            return Optional.empty();
        }
        Optional<ChatPragmaticsProfile> rowOpt = pragmaticsRepository.findByChatId(chatId);
        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        return resolvePersistedPragmatics(rowOpt.get(), config, this::findVisualSummaries, jsonMapper);
    }

    /**
     * Resolves a persisted {@link ChatPragmaticsProfile} row into a {@link ResolvedPragmaticsProfile}
     * respecting {@code defaults.style_curator} caps, disabled-sticker filtering, and preloaded
     * {@code sticker_visual_cache} summaries (ADR 0013 §2–§3, ADR 0014 §2).
     */
    public static Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(
            ChatPragmaticsProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Map<String, String> stickerVisualSummaries,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (row == null) {
            return Optional.empty();
        }
        if (config != null
                && (!config.pragmaticsEnabled()
                        || (config.model() != null && "none".equalsIgnoreCase(config.model().trim())))) {
            return Optional.empty();
        }
        Map<String, String> safeMap = stickerVisualSummaries == null ? Map.of() : stickerVisualSummaries;
        return resolvePersistedPragmatics(row, config, ignored -> safeMap, jsonMapper);
    }

    private static Optional<ResolvedPragmaticsProfile> resolvePersistedPragmatics(
            ChatPragmaticsProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Function<List<String>, Map<String, String>> visualSummaryLookup,
            JsonMapper jsonMapper) {
        Optional<CuratedPragmaticsProfile> parsedOpt = parsePersistedProfile(row, jsonMapper);
        if (parsedOpt.isEmpty()) {
            return Optional.empty();
        }
        CuratedPragmaticsProfile parsed = parsedOpt.get();
        boolean reactionsCurated = row.reactionsJson() != null;
        return toResolvedPragmatics(parsed, reactionsCurated, null, config, visualSummaryLookup);
    }

    /**
     * Converts a parsed {@link CuratedPragmaticsProfile} (per-chat or reusable library template) into a
     * {@link ResolvedPragmaticsProfile} filtering {@code disabled == true} entries, enforcing configured
     * caps, and enriching enabled stickers with cached {@code sticker_visual_cache} descriptions
     * (ADR 0013 §2–§3, ADR 0015 §4, ADR 0017 §3).
     */
    public static Optional<ResolvedPragmaticsProfile> toResolvedPragmatics(
            CuratedPragmaticsProfile parsed,
            boolean reactionsCurated,
            String librarySlug,
            PolicyCatalog.Defaults.StyleCurator config,
            Function<List<String>, Map<String, String>> visualSummaryLookup) {
        if (parsed == null) {
            return Optional.empty();
        }
        int maxStickers = config != null
                ? config.maxStickersPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_STICKERS_PER_CHAT;
        int maxEmojis = config != null
                ? config.maxEmojisPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_EMOJIS_PER_CHAT;
        int maxReactions = config != null
                ? config.maxReactionsPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_REACTIONS_PER_CHAT;

        // Filter disabled stickers, emojis, and reactions before applying per-chat caps (ADR 0013 §2–§3, ADR 0014 §2, ADR 0015 §4).
        List<CuratedStickerEntry> enabledStickers = parsed.stickers().stream()
                .filter(Objects::nonNull)
                .filter(s -> !s.disabled())
                .limit(maxStickers)
                .toList();
        List<CuratedEmojiEntry> enabledEmojis = parsed.emojis().stream()
                .filter(Objects::nonNull)
                .filter(e -> !e.disabled())
                .limit(maxEmojis)
                .toList();
        List<CuratedReactionEntry> enabledReactions = parsed.reactions().stream()
                .filter(Objects::nonNull)
                .filter(r -> !r.disabled())
                .limit(maxReactions)
                .toList();

        if (enabledStickers.isEmpty() && enabledEmojis.isEmpty() && enabledReactions.isEmpty() && !reactionsCurated) {
            return Optional.empty();
        }

        Map<String, String> visualSummaries = enabledStickers.isEmpty()
                ? Map.of()
                : visualSummaryLookup.apply(
                        enabledStickers.stream().map(CuratedStickerEntry::stickerId).toList());
        Map<String, String> safeVisuals = visualSummaries == null ? Map.of() : visualSummaries;

        List<ResolvedPragmaticsProfile.ResolvedSticker> resolvedStickers = new ArrayList<>(enabledStickers.size());
        for (CuratedStickerEntry sticker : enabledStickers) {
            String stickerId = sticker.stickerId();
            String visualSummary = null;
            if (stickerId != null) {
                visualSummary = safeVisuals.get(stickerId);
                if (visualSummary == null) {
                    visualSummary = safeVisuals.get(stickerId.strip());
                }
            }
            resolvedStickers.add(new ResolvedPragmaticsProfile.ResolvedSticker(
                    stickerId,
                    sticker.stickerSetName(),
                    sticker.stickerEmoji(),
                    sticker.animated(),
                    sticker.ownerSendCount(),
                    visualSummary,
                    sticker.whenToUse(),
                    sticker.tone()));
        }
        return Optional.of(new ResolvedPragmaticsProfile(
                resolvedStickers, enabledEmojis, enabledReactions, reactionsCurated, librarySlug));
    }

    /**
     * Returns {@code true} iff pragmatics curation is active and the chat has at least one enabled
     * curated sticker in its grounded catalog (ADR 0013 §3).
     */
    public boolean hasGroundedStickerCatalog(long chatId) {
        return resolvePragmaticsForBlock2(chatId)
                .map(profile -> !profile.stickers().isEmpty())
                .orElse(false);
    }

    /**
     * Non-blocking batch lookup of cached global visual descriptions keyed by {@code sticker_id}
     * (ADR 0013 §2–§3).
     */
    @Override
    public Map<String, String> findVisualSummaries(Collection<String> stickerIds) {
        return visionSummarizer.findVisualSummaries(stickerIds);
    }

    /**
     * Parses persisted {@code stickers_json}, {@code emojis_json}, and {@code reactions_json} into a
     * {@link CuratedPragmaticsProfile} when at least one JSON payload is present and valid.
     */
    public Optional<CuratedPragmaticsProfile> parsePersistedProfile(ChatPragmaticsProfile row) {
        return parsePersistedProfile(row, jsonMapper);
    }

    /**
     * Parses persisted {@code stickers_json}, {@code emojis_json}, and {@code reactions_json} into a
     * {@link CuratedPragmaticsProfile} when at least one JSON payload is present and valid.
     */
    public static Optional<CuratedPragmaticsProfile> parsePersistedProfile(
            ChatPragmaticsProfile row, JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (row == null) {
            return Optional.empty();
        }
        boolean hasStickers = row.stickersJson() != null && !row.stickersJson().isBlank();
        boolean hasEmojis = row.emojisJson() != null && !row.emojisJson().isBlank();
        boolean hasReactions = row.reactionsJson() != null && !row.reactionsJson().isBlank();
        if (!hasStickers && !hasEmojis && !hasReactions) {
            return Optional.empty();
        }
        try {
            List<CuratedStickerEntry> stickers = hasStickers
                    ? jsonMapper.readValue(row.stickersJson(), STICKER_LIST_TYPE)
                    : List.of();
            List<CuratedEmojiEntry> emojis = hasEmojis
                    ? jsonMapper.readValue(row.emojisJson(), EMOJI_LIST_TYPE)
                    : List.of();
            List<CuratedReactionEntry> reactions = hasReactions
                    ? jsonMapper.readValue(row.reactionsJson(), REACTION_LIST_TYPE)
                    : List.of();
            return Optional.of(new CuratedPragmaticsProfile(stickers, emojis, reactions));
        } catch (JacksonException ex) {
            return Optional.empty();
        }
    }

    /**
     * Non-blocking cold-wake hook (ADR 0013 §2, ADR 0015 §2): triggers async sticker/emoji/reaction
     * pragmatics curation when {@code pragmatics_enabled == true}, curator model is configured, and
     * {@code !pinned} if either no curated row exists yet or {@code now - curated_at >= refresh_interval}.
     */
    @Override
    public Optional<CompletableFuture<PragmaticsCurationResult>> maybeTriggerBackgroundCurationOnColdWake(
            long chatId, ResolvedPolicy policy) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        if (!config.pragmaticsEnabled()) {
            return Optional.empty();
        }
        String targetModel = StyleProfileCuratorService.resolveTargetModel(config, policy);
        if (targetModel == null) {
            return Optional.empty();
        }
        Optional<ChatPragmaticsProfile> existingOpt = pragmaticsRepository.findByChatId(chatId);
        if (existingOpt.isPresent() && existingOpt.get().pinned()) {
            return Optional.empty();
        }
        // ADR 0015 §2.4: passive V9 upgrade keeps existing rows usable until refresh_interval elapses.
        boolean hasUsableCurated = existingOpt.isPresent()
                && (existingOpt.get().stickersJson() != null
                        || existingOpt.get().emojisJson() != null
                        || existingOpt.get().reactionsJson() != null);
        if (hasUsableCurated) {
            Instant curatedAt = existingOpt.get().curatedAt();
            Instant now = clock.instant();
            if (curatedAt != null && now.isBefore(curatedAt.plus(config.refreshInterval()))) {
                return Optional.empty();
            }
        }
        return Optional.of(launchCoalesced(chatId, policy, false));
    }

    /**
     * Triggers an immediate async manual pragmatics refresh (ADR 0013 §2), bypassing
     * {@code refresh_min_new_turns} / {@code pinned} checks and evicting {@link CacheSession}
     * immediately upon completion.
     */
    public CompletableFuture<PragmaticsCurationResult> triggerManualRefresh(
            long chatId, ResolvedPolicy policy) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        if (!config.pragmaticsEnabled()) {
            throw new IllegalStateException("Sticker/emoji pragmatics curation is disabled");
        }
        String targetModel = StyleProfileCuratorService.resolveTargetModel(config, policy);
        if (targetModel == null) {
            throw new IllegalStateException(
                    "Style curator is disabled (defaults.style_curator.model is blank or contact model is none)");
        }
        pragmaticsRepository.markRefreshing(chatId, clock.instant());
        return launchCoalesced(chatId, policy, true);
    }

    /**
     * Applies operator edits to persisted sticker usage hints ({@code when_to_use}, {@code tone}),
     * emoji register notes ({@code meaning_and_register}), reaction usage triggers
     * ({@code when_to_use}), per-item {@code disabled} flags across all three categories, and/or
     * {@code pinned} state (ADR 0013 §2, §3.4; ADR 0015 §3.4, §4).
     *
     * <p>Rejects unknown {@code sticker_id} or {@code emoji} entries fail-closed so operators never
     * invent ungrounded entities. Text edits auto-pin the pragmatics profile (unless {@code pinned}
     * is explicitly provided), whereas toggle-only {@code disabled} edits do not auto-pin because
     * {@code disabled} flags are preserved across refreshes; any effective change persists once and
     * immediately evicts any active {@link CacheSession} once.
     */
    public ChatPragmaticsProfile updatePersistedProfile(
            long chatId,
            List<StickerHintUpdate> stickerUpdates,
            List<EmojiHintUpdate> emojiUpdates,
            List<ReactionHintUpdate> reactionUpdates,
            Boolean pinned) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (stickerUpdates == null && emojiUpdates == null && reactionUpdates == null && pinned == null) {
            throw new IllegalArgumentException(
                    "At least one of stickers, emojis, reactions, or pinned must be provided");
        }
        ChatPragmaticsProfile existing = pragmaticsRepository.findByChatId(chatId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No curated pragmatics profile exists for chat_id=" + chatId));

        boolean stickersChanged = false;
        boolean emojisChanged = false;
        boolean reactionsChanged = false;
        boolean textEdited = false;
        String nextStickersJson = existing.stickersJson();
        String nextEmojisJson = existing.emojisJson();
        String nextReactionsJson = existing.reactionsJson();

        if (stickerUpdates != null || emojiUpdates != null || reactionUpdates != null) {
            CuratedPragmaticsProfile parsed = parsePersistedProfile(existing)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "No curated pragmatics profile exists for chat_id=" + chatId));

            HintMergeResult stickerResult = mergeHintUpdates(
                    chatId, nextStickersJson, parsed.stickers(), stickerUpdates, STICKER_HINT_SPEC);
            nextStickersJson = stickerResult.json();
            stickersChanged = stickerResult.changed();
            textEdited |= stickerResult.textEdited();

            HintMergeResult emojiResult = mergeHintUpdates(
                    chatId, nextEmojisJson, parsed.emojis(), emojiUpdates, EMOJI_HINT_SPEC);
            nextEmojisJson = emojiResult.json();
            emojisChanged = emojiResult.changed();
            textEdited |= emojiResult.textEdited();

            HintMergeResult reactionResult = mergeHintUpdates(
                    chatId, nextReactionsJson, parsed.reactions(), reactionUpdates, REACTION_HINT_SPEC);
            nextReactionsJson = reactionResult.json();
            reactionsChanged = reactionResult.changed();
            textEdited |= reactionResult.textEdited();
        }

        boolean contentEdited = stickersChanged || emojisChanged || reactionsChanged;
        boolean nextPinned = pinned != null ? pinned : (existing.pinned() || textEdited);
        if (!contentEdited && existing.pinned() == nextPinned) {
            return existing;
        }

        ChatPragmaticsProfile updated = new ChatPragmaticsProfile(
                chatId,
                nextStickersJson,
                nextEmojisJson,
                nextReactionsJson,
                existing.status(),
                existing.sourceSampleMsgs(),
                existing.sourceLatestMsgId(),
                existing.curatedModel(),
                existing.curatedAt(),
                nextPinned,
                clock.instant());
        pragmaticsRepository.upsert(updated);
        if (contentEdited) {
            sessionStore.evict(chatId);
        }
        return updated;
    }

    /**
     * Deletes any persisted pragmatics profile for {@code chatId} and immediately evicts any
     * active {@link CacheSession} if a row existed (ADR 0013 §2).
     */
    public boolean deletePersistedProfile(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        int deleted = pragmaticsRepository.deleteByChatId(chatId);
        if (deleted > 0) {
            sessionStore.evict(chatId);
        }
        return deleted > 0;
    }

    private <E, U> HintMergeResult mergeHintUpdates(
            long chatId,
            String existingJson,
            List<E> existingEntries,
            List<U> updates,
            HintMergeSpec<E, U> spec) {
        if (updates == null || updates.isEmpty()) {
            return new HintMergeResult(existingJson, false, false);
        }
        Map<String, U> updatesByKey = new LinkedHashMap<>();
        for (U upd : updates) {
            String rawKey = upd == null ? null : spec.updateKey().apply(upd);
            if (rawKey == null || rawKey.isBlank()) {
                throw new IllegalArgumentException(spec.itemLabel() + " must not be blank");
            }
            String key = rawKey.strip();
            spec.updateValidator().accept(key, upd);
            updatesByKey.put(key, upd);
        }
        Set<String> matchedKeys = new HashSet<>();
        boolean changed = false;
        boolean textEdited = false;
        List<E> updatedEntries = new ArrayList<>(existingEntries.size());
        for (E entry : existingEntries) {
            String key = entry == null ? null : spec.entryKey().apply(entry);
            if (entry != null && updatesByKey.containsKey(key)) {
                matchedKeys.add(key);
                HintEntryUpdate<E> merged = spec.entryMerger().apply(entry, updatesByKey.get(key));
                if (merged.textChanged()) {
                    textEdited = true;
                }
                if (merged.textChanged() || merged.disabledChanged()) {
                    changed = true;
                    updatedEntries.add(merged.entry());
                } else {
                    updatedEntries.add(entry);
                }
            } else {
                updatedEntries.add(entry);
            }
        }
        for (String requestedKey : updatesByKey.keySet()) {
            if (!matchedKeys.contains(requestedKey)) {
                throw new IllegalArgumentException(
                        "Unknown " + spec.itemLabel() + " '" + requestedKey + "' for chat_id=" + chatId);
            }
        }
        if (!changed) {
            return new HintMergeResult(existingJson, false, false);
        }
        try {
            return new HintMergeResult(
                    jsonMapper.writeValueAsString(updatedEntries), true, textEdited);
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Failed to serialize updated pragmatics " + spec.fieldLabel(), ex);
        }
    }

    private CompletableFuture<PragmaticsCurationResult> launchCoalesced(
            long chatId, ResolvedPolicy policy, boolean manual) {
        return curationCoordinator.launchCoalesced(
                chatId, manual, run -> executeCuration(chatId, policy, run));
    }

    private PragmaticsCurationResult executeCuration(
            long chatId, ResolvedPolicy policy, InFlightRun<PragmaticsCurationResult> run) {
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        if (!config.pragmaticsEnabled()) {
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.SKIPPED, false, 0, "pragmatics_enabled is false");
        }
        String targetModel = StyleProfileCuratorService.resolveTargetModel(config, policy);
        if (targetModel == null) {
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.FAILED, false, 0, "pragmatics_curator disabled");
        }

        ChatPragmaticsProfile existingBefore = pragmaticsRepository.findByChatId(chatId).orElse(null);
        boolean wasOnFallback = existingBefore == null
                || (existingBefore.stickersJson() == null
                        && existingBefore.emojisJson() == null
                        && existingBefore.reactionsJson() == null);
        boolean wasEffectivelyEmpty = isEffectivelyEmpty(existingBefore);

        StickerEmojiContextResponse rawContext;
        try {
            rawContext = fetchContext(chatId, config);
        } catch (RuntimeException ex) {
            log.warn("Pragmatics curator failed to fetch get_sticker_emoji_context for chat_id={}: {}",
                    chatId, ex.getMessage());
            pragmaticsRepository.markFailed(chatId, clock.instant());
            return new PragmaticsCurationResult(chatId, CurationOutcome.FAILED, false, 0, ex.getMessage());
        }

        // ADR 0013 §2 & ADR 0015 §2: skip LLM call cleanly when chat has zero owner stickers, recurring emojis, and reactions.
        if (rawContext == null || (rawContext.stickers().isEmpty()
                && rawContext.emojis().isEmpty()
                && rawContext.reactions().isEmpty())) {
            Instant now = clock.instant();
            int sampleMsgs = rawContext == null
                    ? 0
                    : rawContext.sampleSizeStickerMsgs() + rawContext.sampleSizeReactionMsgs();
            Long latestMsgId = rawContext == null ? null : rawContext.latestOwnerMsgId();
            if (wasOnFallback || run.forceBypassMinTurns().get()) {
                pragmaticsRepository.saveReady(
                        chatId, "[]", "[]", "[]", sampleMsgs, latestMsgId, null, now, now);
            } else {
                pragmaticsRepository.restoreReadyIfCurated(chatId, now);
            }
            boolean shouldEvict = run.evictOnSuccess().get() && !wasEffectivelyEmpty;
            if (shouldEvict) {
                sessionStore.evict(chatId);
            }
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.SKIPPED, shouldEvict, 0, "no stickers, emojis, or reactions in context");
        }

        // ADR 0013 §2 & ADR 0015 §2.4: on routine refresh, skip vision & LLM calls when total sample delta
        // < refresh_min_new_turns AND latest_owner_msg_id is unchanged, EXCEPT when backfilling a V9 row
        // where reactions_json IS NULL.
        int totalSampleMsgs = rawContext.sampleSizeStickerMsgs() + rawContext.sampleSizeReactionMsgs();
        boolean missingReactionsBackfill = existingBefore != null && existingBefore.reactionsJson() == null;
        if (!run.forceBypassMinTurns().get() && !wasOnFallback && !missingReactionsBackfill) {
            int deltaMsgs = totalSampleMsgs - existingBefore.sourceSampleMsgs();
            boolean sameLatest = Objects.equals(
                    rawContext.latestOwnerMsgId(), existingBefore.sourceLatestMsgId());
            if (deltaMsgs < config.refreshMinNewTurns() && sameLatest) {
                pragmaticsRepository.restoreReadyIfCurated(chatId, clock.instant());
                return new PragmaticsCurationResult(
                        chatId, CurationOutcome.SKIPPED, false, 0, "below refresh_min_new_turns");
            }
        }

        pragmaticsRepository.markRefreshing(chatId, clock.instant());

        VisionPopulationResult visionResult =
                visionSummarizer.populateForChat(chatId, policy, rawContext.stickers());

        String userPayload;
        try {
            userPayload = buildPragmaticsUserPayload(rawContext, visionResult.summariesByStickerId(), config);
        } catch (JacksonException ex) {
            pragmaticsRepository.markFailed(chatId, clock.instant());
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.FAILED, false, visionResult.addedCount(), ex.getMessage());
        }

        LlmRequest request = new LlmRequest(
                chatId,
                "pragmatics-curator-" + chatId,
                targetModel,
                null,
                config.reasoningEffort(),
                List.of(),
                List.of(new PromptBlock(contractPrompt, false)),
                List.of(LlmMessage.userText(userPayload)),
                maxOutputTokens,
                requestTimeout);

        String rawLlmText;
        try {
            rawLlmText = StyleProfileCuratorService.invokeLlmWithTimeout(
                    llmRouter, "envoy-pragmatics-curator-llm-" + chatId, request, requestTimeout.toMillis());
        } catch (Exception ex) {
            log.warn("Pragmatics curator LLM call failed for chat_id={} model={}: {}",
                    chatId, targetModel, ex.getMessage());
            pragmaticsRepository.markFailed(chatId, clock.instant());
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.FAILED, false, visionResult.addedCount(), ex.getMessage());
        }

        PriorDisabledFlags priorDisabled = extractPriorDisabledFlags(existingBefore);
        Optional<CuratedPragmaticsProfile> validated = validateAndBuild(
                rawLlmText,
                rawContext,
                priorDisabled,
                config.maxStickersPerChat(),
                config.maxEmojisPerChat(),
                config.maxReactionsPerChat(),
                jsonMapper);
        if (validated.isEmpty()) {
            log.warn("Pragmatics curator produced zero valid entries for chat_id={}, failing open", chatId);
            pragmaticsRepository.markFailed(chatId, clock.instant());
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.FAILED, false, visionResult.addedCount(), "zero valid entries");
        }

        // Prevent a background refresh from overwriting a profile that was pinned while the LLM call ran.
        if (!run.forceBypassMinTurns().get()
                && pragmaticsRepository.findByChatId(chatId).map(ChatPragmaticsProfile::pinned).orElse(false)) {
            pragmaticsRepository.restoreReadyIfCurated(chatId, clock.instant());
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.SKIPPED, false, visionResult.addedCount(), "pinned while in flight");
        }

        String stickersJson;
        String emojisJson;
        String reactionsJson;
        try {
            stickersJson = jsonMapper.writeValueAsString(validated.get().stickers());
            emojisJson = jsonMapper.writeValueAsString(validated.get().emojis());
            reactionsJson = jsonMapper.writeValueAsString(validated.get().reactions());
        } catch (JacksonException ex) {
            pragmaticsRepository.markFailed(chatId, clock.instant());
            return new PragmaticsCurationResult(
                    chatId, CurationOutcome.FAILED, false, visionResult.addedCount(), ex.getMessage());
        }

        Instant now = clock.instant();
        pragmaticsRepository.saveReady(
                chatId,
                stickersJson,
                emojisJson,
                reactionsJson,
                totalSampleMsgs,
                rawContext.latestOwnerMsgId(),
                targetModel,
                now,
                now);

        // ADR 0013 §2: evict active CacheSession immediately on first-ever pragmatics population
        // or explicit manual refresh; routine staleness refreshes take effect on next cold wake.
        boolean shouldEvict = run.evictOnSuccess().get() || wasEffectivelyEmpty;
        if (shouldEvict) {
            sessionStore.evict(chatId);
        }
        log.info(
                "Saved curated pragmatics profile for chat_id={} model={} stickers={} emojis={} reactions={} visionAdded={} sessionEvicted={}",
                chatId,
                targetModel,
                validated.get().stickers().size(),
                validated.get().emojis().size(),
                validated.get().reactions().size(),
                visionResult.addedCount(),
                shouldEvict);
        return new PragmaticsCurationResult(
                chatId, CurationOutcome.READY, shouldEvict, visionResult.addedCount(), null);
    }

    private StickerEmojiContextResponse fetchContext(long chatId, PolicyCatalog.Defaults.StyleCurator config) {
        if (config.maxStickersPerChat() > RO_DEFAULT_MAX_STICKERS
                || config.maxEmojisPerChat() > RO_DEFAULT_MAX_EMOJIS
                || config.maxReactionsPerChat() > RO_DEFAULT_MAX_REACTIONS) {
            // ADR 0015 §1: transmit max_reactions only when > 10 for rolling-deploy safety against v1.8 connectors.
            Integer maxReactionsArg = config.maxReactionsPerChat() > RO_DEFAULT_MAX_REACTIONS
                    ? Math.min(30, config.maxReactionsPerChat())
                    : null;
            return tgCadenceReadOnly.getStickerEmojiContext(
                    chatId,
                    null,
                    Math.min(50, Math.max(RO_DEFAULT_MAX_STICKERS, config.maxStickersPerChat())),
                    Math.min(30, Math.max(RO_DEFAULT_MAX_EMOJIS, config.maxEmojisPerChat())),
                    maxReactionsArg,
                    null,
                    null);
        }
        return tgCadenceReadOnly.getStickerEmojiContext(chatId);
    }

    /**
     * Populates missing {@code sticker_visual_cache} rows across pooled multi-chat sticker candidates
     * for {@link StyleProfileExtractorService} (ADR 0017 §4).
     */
    Map<String, String> populateMissingStickerVisionSummariesForPool(
            List<StickerVisionCandidate> candidates,
            Function<Long, String> visionModelByChatId) {
        return visionSummarizer.populateMissing(candidates, visionModelByChatId).summariesByStickerId();
    }

    String buildPragmaticsUserPayload(
            StickerEmojiContextResponse rawContext,
            Map<String, String> visualSummaries,
            PolicyCatalog.Defaults.StyleCurator config) throws JacksonException {
        List<Map<String, Object>> stickerPayloads = new ArrayList<>(rawContext.stickers().size());
        for (StickerContextEntry entry : rawContext.stickers()) {
            if (entry == null || entry.stickerId() == null || entry.stickerId().isBlank()) {
                continue;
            }
            String stickerId = entry.stickerId().strip();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sticker_id", stickerId);
            item.put("sticker_set_name", entry.stickerSetName());
            item.put("sticker_emoji", entry.stickerEmoji());
            item.put("animated", entry.animated());
            item.put("owner_send_count", entry.ownerSendCount());
            item.put("visual_summary", visualSummaries.get(stickerId));
            item.put("samples", entry.samples());
            stickerPayloads.add(item);
        }

        List<Map<String, Object>> emojiPayloads = new ArrayList<>(rawContext.emojis().size());
        for (EmojiContextEntry entry : rawContext.emojis()) {
            if (entry == null || entry.emoji() == null || entry.emoji().isBlank()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("emoji", entry.emoji().strip());
            item.put("owner_send_count", entry.ownerSendCount());
            item.put("samples", entry.samples());
            emojiPayloads.add(item);
        }

        List<Map<String, Object>> reactionPayloads = new ArrayList<>(rawContext.reactions().size());
        for (ReactionContextEntry entry : rawContext.reactions()) {
            if (entry == null || entry.emoji() == null || entry.emoji().isBlank()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("emoji", entry.emoji().strip());
            item.put("owner_reaction_count", entry.ownerReactionCount());
            item.put("samples", entry.samples());
            reactionPayloads.add(item);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("max_stickers", config.maxStickersPerChat());
        payload.put("max_emojis", config.maxEmojisPerChat());
        payload.put("max_reactions", config.maxReactionsPerChat());
        payload.put("sample_size_sticker_msgs", rawContext.sampleSizeStickerMsgs());
        payload.put("sample_size_reaction_msgs", rawContext.sampleSizeReactionMsgs());
        payload.put("stickers", stickerPayloads);
        payload.put("emojis", emojiPayloads);
        payload.put("reactions", reactionPayloads);
        return jsonMapper.writeValueAsString(payload);
    }

    /**
     * Strict anti-hallucination validator (ADR 0013 §2, ADR 0015 §2): accepts ONLY {@code sticker_id}s
     * present in {@code get_sticker_emoji_context.stickers[]} and {@code emoji} strings present in
     * {@code get_sticker_emoji_context.emojis[]} / {@code reactions[]}, caps to {@code maxStickers} /
     * {@code maxEmojis} / {@code maxReactions}, and preserves prior {@code disabled} flags across refreshes.
     */
    static Optional<CuratedPragmaticsProfile> validateAndBuild(
            String rawLlmText,
            StickerEmojiContextResponse rawContext,
            PriorDisabledFlags priorDisabled,
            int maxStickers,
            int maxEmojis,
            int maxReactions,
            JsonMapper jsonMapper) {
        if (rawLlmText == null || rawLlmText.isBlank() || rawContext == null) {
            return Optional.empty();
        }
        String extractedJson = StyleProfileCuratorService.extractJsonObject(rawLlmText);
        if (extractedJson == null) {
            return Optional.empty();
        }

        PragmaticsLlmOutput parsed;
        try {
            parsed = jsonMapper.readValue(extractedJson, PragmaticsLlmOutput.class);
        } catch (JacksonException ex) {
            return Optional.empty();
        }
        if (parsed == null) {
            return Optional.empty();
        }

        Map<String, StickerContextEntry> rawStickersById = new LinkedHashMap<>();
        for (StickerContextEntry entry : rawContext.stickers()) {
            if (entry != null && entry.stickerId() != null && !entry.stickerId().isBlank()) {
                rawStickersById.putIfAbsent(entry.stickerId().strip(), entry);
            }
        }
        Map<String, EmojiContextEntry> rawEmojisBySymbol = new LinkedHashMap<>();
        for (EmojiContextEntry entry : rawContext.emojis()) {
            if (entry != null && entry.emoji() != null && !entry.emoji().isBlank()) {
                rawEmojisBySymbol.putIfAbsent(entry.emoji().strip(), entry);
            }
        }
        Map<String, ReactionContextEntry> rawReactionsBySymbol = new LinkedHashMap<>();
        for (ReactionContextEntry entry : rawContext.reactions()) {
            if (entry != null && entry.emoji() != null && !entry.emoji().isBlank()) {
                rawReactionsBySymbol.putIfAbsent(entry.emoji().strip(), entry);
            }
        }

        PriorDisabledFlags resolvedPrior = priorDisabled == null ? PriorDisabledFlags.EMPTY : priorDisabled;

        int stickerCap = Math.max(1, maxStickers);
        List<CuratedStickerEntry> curatedStickers = new ArrayList<>();
        Set<String> seenStickerIds = new HashSet<>();
        if (parsed.stickers() != null) {
            for (PragmaticsLlmSticker candidate : parsed.stickers()) {
                if (curatedStickers.size() >= stickerCap) {
                    break;
                }
                if (candidate == null
                        || candidate.stickerId() == null
                        || candidate.stickerId().isBlank()
                        || candidate.whenToUse() == null
                        || candidate.whenToUse().isBlank()) {
                    continue;
                }
                String stickerId = candidate.stickerId().strip();
                StickerContextEntry rawSticker = rawStickersById.get(stickerId);
                if (rawSticker == null || !seenStickerIds.add(stickerId)) {
                    continue;
                }
                String tone = (candidate.tone() == null || candidate.tone().isBlank())
                        ? null
                        : candidate.tone().strip();
                boolean disabled = resolvedPrior.disabledStickerIds().contains(stickerId);
                curatedStickers.add(new CuratedStickerEntry(
                        stickerId,
                        rawSticker.stickerSetName(),
                        rawSticker.stickerEmoji(),
                        rawSticker.animated(),
                        rawSticker.ownerSendCount(),
                        candidate.whenToUse().strip(),
                        tone,
                        disabled));
            }
        }

        int emojiCap = Math.max(1, maxEmojis);
        List<CuratedEmojiEntry> curatedEmojis = new ArrayList<>();
        Set<String> seenEmojis = new HashSet<>();
        if (parsed.emojis() != null) {
            for (PragmaticsLlmEmoji candidate : parsed.emojis()) {
                if (curatedEmojis.size() >= emojiCap) {
                    break;
                }
                if (candidate == null
                        || candidate.emoji() == null
                        || candidate.emoji().isBlank()
                        || candidate.meaningAndRegister() == null
                        || candidate.meaningAndRegister().isBlank()) {
                    continue;
                }
                String emoji = candidate.emoji().strip();
                EmojiContextEntry rawEmoji = rawEmojisBySymbol.get(emoji);
                if (rawEmoji == null || !seenEmojis.add(emoji)) {
                    continue;
                }
                boolean disabled = resolvedPrior.disabledEmojiSymbols().contains(emoji);
                curatedEmojis.add(new CuratedEmojiEntry(
                        emoji,
                        rawEmoji.ownerSendCount(),
                        candidate.meaningAndRegister().strip(),
                        disabled));
            }
        }

        int reactionCap = Math.max(1, maxReactions);
        List<CuratedReactionEntry> curatedReactions = new ArrayList<>();
        Set<String> seenReactions = new HashSet<>();
        if (parsed.reactions() != null) {
            for (PragmaticsLlmReaction candidate : parsed.reactions()) {
                if (curatedReactions.size() >= reactionCap) {
                    break;
                }
                if (candidate == null
                        || candidate.emoji() == null
                        || candidate.emoji().isBlank()
                        || candidate.whenToUse() == null
                        || candidate.whenToUse().isBlank()) {
                    continue;
                }
                String emoji = candidate.emoji().strip();
                ReactionContextEntry rawReaction = rawReactionsBySymbol.get(emoji);
                if (rawReaction == null || !seenReactions.add(emoji)) {
                    continue;
                }
                boolean disabled = resolvedPrior.disabledReactionEmojis().contains(emoji);
                curatedReactions.add(new CuratedReactionEntry(
                        emoji,
                        rawReaction.ownerReactionCount(),
                        candidate.whenToUse().strip(),
                        disabled));
            }
        }

        if (curatedStickers.isEmpty() && curatedEmojis.isEmpty() && curatedReactions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new CuratedPragmaticsProfile(curatedStickers, curatedEmojis, curatedReactions));
    }

    private PriorDisabledFlags extractPriorDisabledFlags(ChatPragmaticsProfile existingBefore) {
        if (existingBefore == null) {
            return PriorDisabledFlags.EMPTY;
        }
        Set<String> disabledStickers = extractDisabledKeys(
                existingBefore.stickersJson(),
                STICKER_LIST_TYPE,
                entry -> entry.disabled() ? entry.stickerId() : null);
        Set<String> disabledEmojis = extractDisabledKeys(
                existingBefore.emojisJson(),
                EMOJI_LIST_TYPE,
                entry -> entry.disabled() ? entry.emoji() : null);
        Set<String> disabledReactions = extractDisabledKeys(
                existingBefore.reactionsJson(),
                REACTION_LIST_TYPE,
                entry -> entry.disabled() ? entry.emoji() : null);
        return new PriorDisabledFlags(disabledStickers, disabledEmojis, disabledReactions);
    }

    private <T> Set<String> extractDisabledKeys(
            String rawJson,
            TypeReference<List<T>> typeRef,
            Function<T, String> disabledKeyExtractor) {
        if (rawJson == null || rawJson.isBlank()) {
            return Set.of();
        }
        try {
            List<T> prior = jsonMapper.readValue(rawJson, typeRef);
            if (prior == null || prior.isEmpty()) {
                return Set.of();
            }
            Set<String> keys = new HashSet<>(prior.size());
            for (T entry : prior) {
                if (entry == null) {
                    continue;
                }
                String key = disabledKeyExtractor.apply(entry);
                if (key != null && !key.isBlank()) {
                    keys.add(key.strip());
                }
            }
            return keys;
        } catch (JacksonException ex) {
            return Set.of();
        }
    }

    private boolean isEffectivelyEmpty(ChatPragmaticsProfile profile) {
        Optional<CuratedPragmaticsProfile> parsed = parsePersistedProfile(profile);
        return parsed.map(p -> p.stickers().isEmpty()
                && p.emojis().isEmpty()
                && p.reactions().isEmpty()).orElse(true);
    }

    private static boolean isCuratorModelDisabled(PolicyCatalog.Defaults.StyleCurator config) {
        return config.model() == null
                || config.model().isBlank()
                || "none".equalsIgnoreCase(config.model().trim());
    }

    private record HintMergeResult(String json, boolean changed, boolean textEdited) {}

    private record HintEntryUpdate<E>(E entry, boolean textChanged, boolean disabledChanged) {}

    private record HintMergeSpec<E, U>(
            String itemLabel,
            String fieldLabel,
            Function<U, String> updateKey,
            BiConsumer<String, U> updateValidator,
            Function<E, String> entryKey,
            BiFunction<E, U, HintEntryUpdate<E>> entryMerger) {}

    public record PriorDisabledFlags(
            Set<String> disabledStickerIds,
            Set<String> disabledEmojiSymbols,
            Set<String> disabledReactionEmojis) {
        public static final PriorDisabledFlags EMPTY = new PriorDisabledFlags(Set.of(), Set.of(), Set.of());
    }

    public record StickerHintUpdate(
            @JsonProperty("sticker_id") String stickerId,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("tone") String tone,
            @JsonProperty("disabled") Boolean disabled) {}

    public record EmojiHintUpdate(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("meaning_and_register") String meaningAndRegister,
            @JsonProperty("disabled") Boolean disabled) {}

    public record ReactionHintUpdate(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("disabled") Boolean disabled) {}

    public record PragmaticsCurationResult(
            long chatId,
            CurationOutcome outcome,
            boolean sessionEvicted,
            int visionSummariesAdded,
            String detail) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PragmaticsLlmOutput(
            @JsonProperty("stickers") List<PragmaticsLlmSticker> stickers,
            @JsonProperty("emojis") List<PragmaticsLlmEmoji> emojis,
            @JsonProperty("reactions") List<PragmaticsLlmReaction> reactions) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PragmaticsLlmSticker(
            @JsonProperty("sticker_id") String stickerId,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("tone") String tone) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PragmaticsLlmEmoji(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("meaning_and_register") String meaningAndRegister) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PragmaticsLlmReaction(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("when_to_use") String whenToUse) {}
}
