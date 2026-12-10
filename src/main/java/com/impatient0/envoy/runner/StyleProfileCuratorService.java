package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Async SQLite-cached LLM Style Curator (ADR 0012 §3).
 *
 * <p>Runs off the dialog hot path on virtual threads, coalesces concurrent curation requests per
 * {@code chat_id}, validates every {@code (snippet_id, msg_ids)} strictly against raw
 * {@code tg-cadence} candidates, deterministically reconstructs verbatim excerpts from raw
 * connector rows, fails open without overwriting prior {@code ready} profiles, and performs
 * targeted {@link CacheSession} eviction only on fallback upgrades or manual refreshes.
 */
public class StyleProfileCuratorService {

    private static final Logger log = LoggerFactory.getLogger(StyleProfileCuratorService.class);
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = StyleCuratorProperties.DEFAULT_MAX_OUTPUT_TOKENS;
    private static final int MAX_PRAGMATIC_NOTES = 5;
    static final int MAX_MANUAL_PRAGMATIC_NOTES = 8;
    private static final String CONTRACT_RESOURCE = "prompts/style-curator-contract.md";
    private static final String DEFAULT_INSTRUCTIONS_RESOURCE = "prompts/style-curator-instructions.md";
    private static final Set<String> KNOWN_SLOTS = Set.of(
            "multi_bubble_reply",
            "owner_opener",
            "quote_reply",
            "reaction",
            "concise_or_reaction");

    private static final List<CapabilitySpec> OUTBOUND_CAPABILITIES = List.of(
            new CapabilitySpec(
                    "send_message",
                    "Text replies, multi-bubble splitting, and quote-replies (`reply_to_msg_id`)",
                    "Do not advise text replies, multi-bubble splitting, or quote-reply habits."),
            new CapabilitySpec(
                    "send_reaction",
                    "Single-emoji reactions to messages",
                    "Do not mention emoji reaction habits in `pragmatic_notes` or select reaction-only examples."),
            new CapabilitySpec(
                    "send_sticker",
                    "Sending Telegram stickers",
                    "Do not mention sticker habits in `pragmatic_notes` or select sticker-only owner turns."),
            new CapabilitySpec(
                    "edit_message",
                    "Editing Envoy's own recent sent messages",
                    null),
            new CapabilitySpec(
                    "delete_message",
                    "Deleting Envoy's own recent sent messages",
                    null),
            new CapabilitySpec(
                    "mark_as_read",
                    "Explicitly marking peer messages as read without replying",
                    null));

    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final ChatStyleProfileRepository repository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final LlmRouter llmRouter;
    private final PolicyCatalogProvider policyCatalogProvider;
    private final CacheSessionStore sessionStore;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Duration requestTimeout;
    private final int maxOutputTokens;
    private final String contractPrompt;
    private final String defaultInstructionsPrompt;
    private final ConcurrentHashMap<Long, InFlightRun> inFlightByChat = new ConcurrentHashMap<>();

    public StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                DEFAULT_REQUEST_TIMEOUT);
    }

    public StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout) {
        this(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                DEFAULT_MAX_OUTPUT_TOKENS);
    }

    public StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens) {
        this(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                maxOutputTokens,
                loadClasspathResource(CONTRACT_RESOURCE),
                loadClasspathResource(DEFAULT_INSTRUCTIONS_RESOURCE));
    }

    StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            String contractPrompt,
            String defaultInstructionsPrompt) {
        this(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                DEFAULT_REQUEST_TIMEOUT,
                DEFAULT_MAX_OUTPUT_TOKENS,
                contractPrompt,
                defaultInstructionsPrompt);
    }

    StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            String contractPrompt,
            String defaultInstructionsPrompt) {
        this(
                repository,
                tgCadenceReadOnly,
                llmRouter,
                policyCatalogProvider,
                sessionStore,
                jsonMapper,
                clock,
                requestTimeout,
                DEFAULT_MAX_OUTPUT_TOKENS,
                contractPrompt,
                defaultInstructionsPrompt);
    }

    StyleProfileCuratorService(
            ChatStyleProfileRepository repository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            CacheSessionStore sessionStore,
            JsonMapper jsonMapper,
            Clock clock,
            Duration requestTimeout,
            int maxOutputTokens,
            String contractPrompt,
            String defaultInstructionsPrompt) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tgCadenceReadOnly = tgCadenceReadOnly;
        this.llmRouter = llmRouter;
        this.policyCatalogProvider =
                Objects.requireNonNull(policyCatalogProvider, "policyCatalogProvider must not be null");
        this.sessionStore = sessionStore;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Duration resolvedTimeout = requestTimeout == null ? DEFAULT_REQUEST_TIMEOUT : requestTimeout;
        if (resolvedTimeout.isNegative() || resolvedTimeout.isZero()) {
            throw new IllegalArgumentException("envoy.style-curator.timeout must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("envoy.style-curator.max-output-tokens must be positive");
        }
        this.requestTimeout = resolvedTimeout;
        this.maxOutputTokens = maxOutputTokens;
        this.contractPrompt = Objects.requireNonNull(contractPrompt, "contractPrompt must not be null").trim();
        this.defaultInstructionsPrompt = Objects.requireNonNull(
                defaultInstructionsPrompt, "defaultInstructionsPrompt must not be null").trim();
    }

    public boolean isEnabledFor(ResolvedPolicy policy) {
        return resolveTargetModel(currentConfig(), policy) != null;
    }

    public PolicyCatalog.Defaults.StyleCurator currentConfig() {
        return policyCatalogProvider.current().defaults().styleCurator();
    }

    /**
     * Resolves a ready curated Block 2 style view from SQLite without blocking on network or LLM I/O.
     * Returns empty when curation is disabled ({@code defaults.style_curator.model} blank) or when
     * no usable curated profile exists yet (ADR 0012 §3.4).
     */
    public Optional<ResolvedStyleProfile> resolveCuratedForBlock2(long chatId) {
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        if (config.model() == null || config.model().isBlank()) {
            return Optional.empty();
        }
        Optional<ChatStyleProfile> rowOpt = repository.findByChatId(chatId);
        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        ChatStyleProfile row = rowOpt.get();
        return parsePersistedResolvedProfile(row, jsonMapper);
    }

    /**
     * Parses a persisted {@link ChatStyleProfile} row into a {@link ResolvedStyleProfile} if
     * {@code curated_json} is valid and contains at least one reconstructed excerpt.
     */
    public static Optional<ResolvedStyleProfile> parsePersistedResolvedProfile(
            ChatStyleProfile row, JsonMapper jsonMapper) {
        if (row == null || row.curatedJson() == null || row.curatedJson().isBlank()) {
            return Optional.empty();
        }
        try {
            CuratedStyleProfile curated = jsonMapper.readValue(row.curatedJson(), CuratedStyleProfile.class);
            if (curated == null || curated.excerpts().isEmpty()) {
                return Optional.empty();
            }
            StyleMetrics metrics = null;
            if (row.metricsJson() != null && !row.metricsJson().isBlank()) {
                metrics = jsonMapper.readValue(row.metricsJson(), StyleMetrics.class);
            }
            return Optional.ofNullable(
                    ResolvedStyleProfile.fromCurated(row.sourceSampleTurns(), metrics, curated));
        } catch (JacksonException ex) {
            return Optional.empty();
        }
    }

    /**
     * Non-blocking cold-wake hook (ADR 0012 §3.5): triggers async curation when enabled and
     * {@code !pinned} if either no usable curated row exists yet or {@code now - curated_at >= refresh_interval}.
     */
    public Optional<CompletableFuture<CurationResult>> maybeTriggerBackgroundCurationOnColdWake(
            long chatId, ResolvedPolicy policy, StyleProfile initialProfileOrNull) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        String targetModel = resolveTargetModel(config, policy);
        if (targetModel == null || llmRouter == null) {
            return Optional.empty();
        }
        if (initialProfileOrNull == null && tgCadenceReadOnly == null) {
            return Optional.empty();
        }
        Optional<ChatStyleProfile> existingOpt = repository.findByChatId(chatId);
        if (existingOpt.isPresent() && existingOpt.get().pinned()) {
            return Optional.empty();
        }
        boolean hasUsableCurated = existingOpt.isPresent()
                && existingOpt.get().curatedJson() != null
                && !existingOpt.get().curatedJson().isBlank();
        if (hasUsableCurated) {
            Instant curatedAt = existingOpt.get().curatedAt();
            Instant now = clock.instant();
            if (curatedAt != null && now.isBefore(curatedAt.plus(config.refreshInterval()))) {
                return Optional.empty();
            }
        }
        return Optional.of(launchCoalesced(chatId, policy, initialProfileOrNull, false));
    }

    /**
     * Triggers an immediate async manual style refresh (ADR 0012 §3.5–§3.6), bypassing
     * {@code refresh_min_new_turns} / {@code pinned} checks and evicting {@link CacheSession}
     * immediately upon successful completion.
     */
    public CompletableFuture<CurationResult> triggerManualRefresh(long chatId, ResolvedPolicy policy) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        String targetModel = resolveTargetModel(config, policy);
        if (targetModel == null) {
            throw new IllegalStateException(
                    "Style curator is disabled (defaults.style_curator.model is blank or contact model is none)");
        }
        if (tgCadenceReadOnly == null) {
            throw new IllegalStateException("tg-cadence /mcp/ro client is not configured");
        }
        if (llmRouter == null) {
            throw new IllegalStateException("LlmRouter is not configured");
        }
        repository.markRefreshing(chatId, clock.instant());
        return launchCoalesced(chatId, policy, null, true);
    }

    private CompletableFuture<CurationResult> launchCoalesced(
            long chatId, ResolvedPolicy policy, StyleProfile initialProfileOrNull, boolean manual) {
        while (true) {
            InFlightRun existing = inFlightByChat.get(chatId);
            if (existing != null) {
                if (manual) {
                    existing.evictOnSuccess().set(true);
                    existing.forceBypassMinTurns().set(true);
                    // Existing background run may have already passed the skip or eviction check;
                    // enforce both invariants once it completes (after it has been removed from inFlightByChat).
                    return existing.future().thenCompose(res -> {
                        if (res.outcome() == CurationOutcome.SKIPPED) {
                            return launchCoalesced(chatId, policy, null, true);
                        }
                        if (res.outcome() == CurationOutcome.READY && !res.sessionEvicted()) {
                            if (sessionStore != null) {
                                sessionStore.evict(chatId);
                            }
                            return CompletableFuture.completedFuture(
                                    new CurationResult(res.chatId(), res.outcome(), true, res.detail()));
                        }
                        return CompletableFuture.completedFuture(res);
                    });
                }
                return existing.future();
            }

            CompletableFuture<CurationResult> future = new CompletableFuture<>();
            InFlightRun created = new InFlightRun(
                    future,
                    new AtomicBoolean(manual),
                    new AtomicBoolean(manual));
            if (inFlightByChat.putIfAbsent(chatId, created) == null) {
                Thread.ofVirtual()
                        .name("envoy-style-curator-" + chatId)
                        .start(() -> executeAndComplete(chatId, policy, initialProfileOrNull, created));
                return future;
            }
        }
    }

    private void executeAndComplete(
            long chatId,
            ResolvedPolicy policy,
            StyleProfile initialProfileOrNull,
            InFlightRun run) {
        CurationResult result = null;
        try {
            result = executeCuration(chatId, policy, initialProfileOrNull, run);
        } catch (Throwable ex) {
            log.warn("Unexpected error during style curation for chat_id={}: {}", chatId, ex.getMessage(), ex);
            try {
                repository.markFailed(chatId, clock.instant());
            } catch (RuntimeException dbEx) {
                log.debug("Failed to record style curation failure for chat_id={}: {}", chatId, dbEx.getMessage());
            }
            result = new CurationResult(chatId, CurationOutcome.FAILED, false, ex.getMessage());
        } finally {
            // Remove from inFlightByChat strictly before completing the future so waiters and
            // synchronous thenCompose follow-ups never coalesce onto an already-finished run.
            inFlightByChat.remove(chatId, run);
            run.future().complete(
                    result != null
                            ? result
                            : new CurationResult(chatId, CurationOutcome.FAILED, false, "unexpected termination"));
        }
    }

    private CurationResult executeCuration(
            long chatId,
            ResolvedPolicy policy,
            StyleProfile initialProfileOrNull,
            InFlightRun run) {
        PolicyCatalog.Defaults.StyleCurator config = currentConfig();
        String targetModel = resolveTargetModel(config, policy);
        if (targetModel == null || llmRouter == null) {
            return new CurationResult(chatId, CurationOutcome.FAILED, false, "style_curator disabled");
        }

        ChatStyleProfile existingBefore = repository.findByChatId(chatId).orElse(null);
        boolean wasOnFallback = existingBefore == null
                || existingBefore.curatedJson() == null
                || existingBefore.curatedJson().isBlank();

        StyleProfile rawProfile;
        try {
            if (initialProfileOrNull != null) {
                rawProfile = initialProfileOrNull;
            } else if (tgCadenceReadOnly != null) {
                // ADR 0013 §1–§2 / Cadence Protocol v1.8: request multi-turn exchange windows up to max_exchange_turns.
                rawProfile = tgCadenceReadOnly
                        .getStyleProfile(
                                chatId,
                                null,
                                config.maxCandidateSnippets(),
                                config.maxPromptGapSec(),
                                config.maxExchangeTurns())
                        .orElse(null);
            } else {
                rawProfile = null;
            }
        } catch (RuntimeException ex) {
            log.warn("Style curator failed to fetch get_style_profile for chat_id={}: {}", chatId, ex.getMessage());
            repository.markFailed(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.FAILED, false, ex.getMessage());
        }

        if (rawProfile == null || rawProfile.candidates().isEmpty()) {
            log.debug("Style curator found no candidate snippets for chat_id={}", chatId);
            if (existingBefore != null || run.forceBypassMinTurns().get()) {
                repository.markFailed(chatId, clock.instant());
            }
            return new CurationResult(chatId, CurationOutcome.FAILED, false, "no candidates available");
        }

        // ADR 0012 §3.5: On routine refresh, skip LLM call if turn count delta < refresh_min_new_turns
        // AND latest_owner_msg_id == source_latest_msg_id.
        if (!run.forceBypassMinTurns().get() && !wasOnFallback) {
            int newTurnsDelta = rawProfile.sampleSizeTurns() - existingBefore.sourceSampleTurns();
            boolean sameLatest = Objects.equals(
                    rawProfile.latestOwnerMsgId(), existingBefore.sourceLatestMsgId());
            if (newTurnsDelta < config.refreshMinNewTurns() && sameLatest) {
                repository.restoreReadyIfCurated(chatId, clock.instant());
                log.debug(
                        "Skipping routine style curation for chat_id={}: deltaTurns={} < {} and latest_owner_msg_id unchanged ({})",
                        chatId,
                        newTurnsDelta,
                        config.refreshMinNewTurns(),
                        rawProfile.latestOwnerMsgId());
                return new CurationResult(chatId, CurationOutcome.SKIPPED, false, "below refresh_min_new_turns");
            }
        }

        repository.markRefreshing(chatId, clock.instant());

        String userPayload;
        try {
            userPayload = buildCuratorUserPayload(rawProfile, config.targetExcerpts());
        } catch (JacksonException ex) {
            repository.markFailed(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.FAILED, false, ex.getMessage());
        }

        String systemPrompt = buildSystemPrompt(config, policy);
        Set<String> availableTools = policy == null ? null : resolveToolpackTools(policy);

        LlmRequest request = new LlmRequest(
                chatId,
                "style-curator-" + chatId,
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
            rawLlmText = invokeLlmWithTimeout(
                    llmRouter, "envoy-style-curator-llm-" + chatId, request, requestTimeout.toMillis());
        } catch (Exception ex) {
            log.warn("Style curator LLM call failed for chat_id={} model={}: {}", chatId, targetModel, ex.getMessage());
            repository.markFailed(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.FAILED, false, ex.getMessage());
        }

        Optional<CuratedStyleProfile> validated = validateAndReconstruct(
                rawLlmText, rawProfile, config.targetExcerpts(), availableTools, jsonMapper);
        if (validated.isEmpty()) {
            log.warn("Style curator produced zero valid excerpts for chat_id={}, failing open", chatId);
            repository.markFailed(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.FAILED, false, "zero valid excerpts");
        }

        // Prevent a background refresh from overwriting a profile that was pinned while the LLM call ran.
        if (!run.forceBypassMinTurns().get()
                && repository.findByChatId(chatId).map(ChatStyleProfile::pinned).orElse(false)) {
            repository.restoreReadyIfCurated(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.SKIPPED, false, "pinned while in flight");
        }

        String curatedJson;
        String metricsJson;
        try {
            curatedJson = jsonMapper.writeValueAsString(validated.get());
            metricsJson = rawProfile.metrics() == null
                    ? null
                    : jsonMapper.writeValueAsString(rawProfile.metrics());
        } catch (JacksonException ex) {
            repository.markFailed(chatId, clock.instant());
            return new CurationResult(chatId, CurationOutcome.FAILED, false, ex.getMessage());
        }

        Instant now = clock.instant();
        repository.saveReady(
                chatId,
                curatedJson,
                metricsJson,
                rawProfile.sampleSizeTurns(),
                rawProfile.latestOwnerMsgId(),
                targetModel,
                now,
                now);

        // ADR 0012 §3.5: Evict active CacheSession immediately only on fallback -> first curated upgrade
        // or explicit manual refresh; routine staleness refreshes (curated_v1 -> curated_v2) take effect on next cold wake.
        boolean shouldEvict = run.evictOnSuccess().get() || wasOnFallback;
        if (shouldEvict && sessionStore != null) {
            sessionStore.evict(chatId);
        }
        log.info(
                "Saved curated style profile for chat_id={} model={} excerpts={} sessionEvicted={}",
                chatId,
                targetModel,
                validated.get().excerpts().size(),
                shouldEvict);
        return new CurationResult(chatId, CurationOutcome.READY, shouldEvict, null);
    }

    static String invokeLlmWithTimeout(
            LlmRouter llmRouter, String threadName, LlmRequest request, long timeoutMs) throws Exception {
        AtomicReference<Thread> workerRef = new AtomicReference<>();
        CompletableFuture<LlmResponse> llmFuture = CompletableFuture.supplyAsync(
                () -> {
                    workerRef.set(Thread.currentThread());
                    try {
                        return llmRouter.complete(request);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Curator LLM call interrupted", ex);
                    }
                },
                runnable -> Thread.ofVirtual().name(threadName).start(runnable));
        try {
            LlmResponse response = llmFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            return response == null ? null : response.textContent();
        } catch (Exception ex) {
            llmFuture.cancel(true);
            Thread worker = workerRef.get();
            if (worker != null) {
                worker.interrupt();
            }
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw ex;
        }
    }

    private String buildCuratorUserPayload(StyleProfile rawProfile, int targetExcerpts) throws JacksonException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("target_excerpts", targetExcerpts);
        payload.put("sample_size_turns", rawProfile.sampleSizeTurns());
        payload.put("top_emojis", rawProfile.topEmojis());
        payload.put("top_reactions", rawProfile.topReactions());
        payload.put("metrics", rawProfile.metrics());
        payload.put("candidates", rawProfile.candidates());
        return jsonMapper.writeValueAsString(payload);
    }

    /**
     * Applies an operator partial update to a persisted curated style profile (Slice S4a).
     *
     * <p>Validates excerpt removals, reordering, and bubble-level {@code msg_id} trimming strictly
     * against the existing persisted rows, preserves {@code slot} and {@code why} read-only,
     * auto-pins when {@code pinned} is omitted and content changed, and immediately evicts
     * {@link CacheSession} only when {@code pragmatic_notes} or {@code excerpts} actually changed.
     */
    public ChatStyleProfile updatePersistedProfile(
            long chatId,
            List<String> pragmaticNotes,
            List<ExcerptSelection> excerpts,
            Boolean pinned) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (pragmaticNotes == null && excerpts == null && pinned == null) {
            throw new IllegalArgumentException(
                    "At least one of pragmatic_notes, excerpts, or pinned must be provided");
        }
        ChatStyleProfile existing = repository.findByChatId(chatId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No curated style profile exists for chat_id=" + chatId));
        if (existing.curatedJson() == null || existing.curatedJson().isBlank()) {
            throw new IllegalArgumentException("No curated style profile exists for chat_id=" + chatId);
        }
        CuratedStyleProfile existingCurated;
        try {
            existingCurated = jsonMapper.readValue(existing.curatedJson(), CuratedStyleProfile.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Persisted curated style profile is invalid for chat_id=" + chatId, ex);
        }
        if (existingCurated == null || existingCurated.excerpts().isEmpty()) {
            throw new IllegalArgumentException(
                    "Persisted curated style profile has no excerpts for chat_id=" + chatId);
        }

        List<String> nextNotes = pragmaticNotes == null
                ? existingCurated.pragmaticNotes()
                : sanitizePragmaticNotes(pragmaticNotes, MAX_MANUAL_PRAGMATIC_NOTES);
        boolean notesChanged = pragmaticNotes != null && !nextNotes.equals(existingCurated.pragmaticNotes());

        List<CuratedStyleExcerpt> nextExcerpts = excerpts == null
                ? existingCurated.excerpts()
                : validateAndReconstructManualExcerpts(excerpts, existingCurated.excerpts());
        boolean excerptsChanged = excerpts != null && !nextExcerpts.equals(existingCurated.excerpts());

        boolean contentChanged = notesChanged || excerptsChanged;
        boolean nextPinned = pinned != null
                ? pinned
                : (contentChanged || existing.pinned());

        if (!contentChanged && nextPinned == existing.pinned()) {
            return existing;
        }

        String nextCuratedJson;
        if (contentChanged) {
            CuratedStyleProfile nextCurated = new CuratedStyleProfile(
                    nextNotes,
                    nextExcerpts,
                    existingCurated.topEmojis(),
                    existingCurated.topReactions());
            try {
                nextCuratedJson = jsonMapper.writeValueAsString(nextCurated);
            } catch (JacksonException ex) {
                throw new IllegalStateException("Failed to serialize updated curated style profile", ex);
            }
        } else {
            nextCuratedJson = existing.curatedJson();
        }

        String nextStatus = (existing.status() == null || existing.status().isBlank())
                ? ChatStyleProfileRepository.STATUS_READY
                : existing.status();
        Instant now = clock.instant();
        ChatStyleProfile updated = new ChatStyleProfile(
                chatId,
                nextCuratedJson,
                existing.metricsJson(),
                nextStatus,
                existing.sourceSampleTurns(),
                existing.sourceLatestMsgId(),
                existing.curatedModel(),
                existing.curatedAt(),
                nextPinned,
                now);
        repository.upsert(updated);
        if (contentChanged && sessionStore != null) {
            sessionStore.evict(chatId);
        }
        return updated;
    }

    /**
     * Deletes any persisted curated style profile for {@code chatId} (clearing {@code pinned})
     * and immediately evicts any active {@link CacheSession} if a row existed.
     */
    public boolean deletePersistedProfile(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        int deleted = repository.deleteByChatId(chatId);
        if (deleted > 0 && sessionStore != null) {
            sessionStore.evict(chatId);
        }
        return deleted > 0;
    }

    String buildSystemPrompt(PolicyCatalog.Defaults.StyleCurator config, ResolvedPolicy policy) {
        StringBuilder sb = new StringBuilder();
        sb.append(contractPrompt).append("\n\n");

        String configuredInstructions = config == null ? "" : config.instructions();
        String instructionsBody = (configuredInstructions != null && !configuredInstructions.isBlank())
                ? configuredInstructions.strip()
                : defaultInstructionsPrompt;
        sb.append("## Curation Instructions\n\n").append(instructionsBody).append("\n\n");

        sb.append(buildCapabilitiesSection(policy));
        return sb.toString().trim();
    }

    private String buildCapabilitiesSection(ResolvedPolicy policy) {
        String toolpackName = (policy != null && policy.toolpack() != null && !policy.toolpack().isBlank())
                ? policy.toolpack()
                : "none";
        Set<String> availableTools = resolveToolpackTools(policy);

        StringBuilder sb = new StringBuilder();
        sb.append("## Outbound Capabilities for This Chat\n");
        sb.append("Toolpack: `").append(toolpackName).append("`\n\n");

        List<String> availableLines = new ArrayList<>();
        List<String> unavailableLines = new ArrayList<>();
        for (CapabilitySpec spec : OUTBOUND_CAPABILITIES) {
            if (availableTools.contains(spec.toolName())) {
                availableLines.add("- `" + spec.toolName() + "`: " + spec.description());
            } else if (spec.unavailableGuidance() != null) {
                unavailableLines.add("- `" + spec.toolName() + "`: " + spec.description()
                        + " — " + spec.unavailableGuidance());
            }
        }

        sb.append("Available outbound capabilities:\n");
        if (availableLines.isEmpty()) {
            sb.append("- (none)\n");
        } else {
            for (String line : availableLines) {
                sb.append(line).append('\n');
            }
        }
        sb.append("\nUnavailable outbound capabilities (do NOT teach or rely on these):\n");
        if (unavailableLines.isEmpty()) {
            sb.append("- (none)\n");
        } else {
            for (String line : unavailableLines) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private Set<String> resolveToolpackTools(ResolvedPolicy policy) {
        if (policy == null || policy.toolpack() == null || policy.toolpack().isBlank()) {
            return Set.of();
        }
        List<String> configured = policyCatalogProvider.current().toolpacks()
                .getOrDefault(policy.toolpack(), List.of());
        Set<String> set = new LinkedHashSet<>(configured);
        set.removeAll(ToolpackShaper.FORBIDDEN_LLM_TOOLS);
        return Set.copyOf(set);
    }

    /**
     * Strict anti-hallucination validator and deterministic raw-row reconstructor (ADR 0012 §3.3):
     * validates every {@code (snippet_id, msg_ids)} against raw {@code tg-cadence} candidates,
     * rejects any unknown or out-of-snippet {@code msg_id}, ignores LLM-emitted preview strings,
     * and reconstructs excerpt messages verbatim from raw connector rows.
     */
    static Optional<CuratedStyleProfile> validateAndReconstruct(
            String rawLlmText,
            StyleProfile rawProfile,
            int targetExcerpts,
            JsonMapper jsonMapper) {
        return validateAndReconstruct(rawLlmText, rawProfile, targetExcerpts, null, jsonMapper);
    }

    static Optional<CuratedStyleProfile> validateAndReconstruct(
            String rawLlmText,
            StyleProfile rawProfile,
            int targetExcerpts,
            Set<String> availableTools,
            JsonMapper jsonMapper) {
        if (rawLlmText == null || rawLlmText.isBlank() || rawProfile == null) {
            return Optional.empty();
        }
        String extractedJson = extractJsonObject(rawLlmText);
        if (extractedJson == null) {
            return Optional.empty();
        }

        CuratorLlmOutput parsed;
        try {
            parsed = jsonMapper.readValue(extractedJson, CuratorLlmOutput.class);
        } catch (JacksonException ex) {
            return Optional.empty();
        }
        if (parsed == null || parsed.excerpts() == null || parsed.excerpts().isEmpty()) {
            return Optional.empty();
        }

        Map<String, StyleCandidateSnippet> rawBySnippetId = new HashMap<>();
        for (StyleCandidateSnippet snippet : rawProfile.candidates()) {
            if (snippet != null && snippet.snippetId() != null && !snippet.snippetId().isBlank()) {
                rawBySnippetId.put(snippet.snippetId().strip(), snippet);
            }
        }

        int cap = Math.max(1, targetExcerpts);
        List<CuratedStyleExcerpt> reconstructed = reconstructExcerpts(
                parsed.excerpts(), rawBySnippetId, availableTools, cap, false);
        if (reconstructed.isEmpty()) {
            // Fail-open fallback: if every valid candidate was a dangling quote_reply, retain them
            // rather than failing curation to empty.
            reconstructed = reconstructExcerpts(
                    parsed.excerpts(), rawBySnippetId, availableTools, cap, true);
        }

        if (reconstructed.isEmpty()) {
            return Optional.empty();
        }

        List<String> notes = sanitizePragmaticNotes(parsed.pragmaticNotes(), MAX_PRAGMATIC_NOTES);
        return Optional.of(new CuratedStyleProfile(
                notes,
                reconstructed,
                rawProfile.topEmojis(),
                rawProfile.topReactions()));
    }

    private static List<CuratedStyleExcerpt> reconstructExcerpts(
            List<CuratorLlmExcerpt> candidates,
            Map<String, StyleCandidateSnippet> rawBySnippetId,
            Set<String> availableTools,
            int cap,
            boolean allowDanglingQuoteReply) {
        List<CuratedStyleExcerpt> reconstructed = new ArrayList<>();
        Set<String> seenSnippets = new HashSet<>();
        // ADR 0013 §2: deduplicate selected owner msg_ids across excerpts so overlapping multi-turn
        // candidates never emit duplicate owner turns in Block 2.
        Set<Long> seenOwnerMsgIds = new HashSet<>();
        // ADR 0015 §3.2: deduplicate pure reaction-only excerpts by reacted target msg_id.
        Set<Long> seenReactedTargetMsgIds = new HashSet<>();
        boolean reactionToolAllowed = availableTools == null || availableTools.contains("send_reaction");

        for (CuratorLlmExcerpt candidate : candidates) {
            if (reconstructed.size() >= cap) {
                break;
            }
            if (candidate == null
                    || candidate.snippetId() == null
                    || candidate.snippetId().isBlank()
                    || candidate.msgIds() == null
                    || candidate.msgIds().isEmpty()) {
                continue;
            }
            String snippetId = candidate.snippetId().strip();
            if (seenSnippets.contains(snippetId)) {
                continue;
            }
            StyleCandidateSnippet rawSnippet = rawBySnippetId.get(snippetId);
            if (rawSnippet == null || rawSnippet.messages().isEmpty()) {
                continue;
            }

            // Build per-snippet msg_id index strictly from rawSnippet.messages() to reject out-of-snippet IDs.
            Set<Long> snippetMsgIds = new HashSet<>();
            for (StyleCandidateMessage m : rawSnippet.messages()) {
                if (m != null) {
                    snippetMsgIds.add(m.msgId());
                }
            }
            Set<Long> acceptedIds = new HashSet<>();
            for (Long msgId : candidate.msgIds()) {
                if (msgId != null && snippetMsgIds.contains(msgId)) {
                    acceptedIds.add(msgId);
                }
            }
            if (acceptedIds.isEmpty()) {
                continue;
            }

            // Reconstruct strictly in chronological rawSnippet order directly from raw connector rows.
            List<StyleCandidateMessage> verbatimMessages = new ArrayList<>();
            Set<Long> excerptOwnerMsgIds = new HashSet<>();
            List<Long> excerptChosenReactionMsgIds = new ArrayList<>();
            boolean hasOwnerMessage = false;
            boolean hasActionableOwnerMessage = false;
            for (StyleCandidateMessage rawMsg : rawSnippet.messages()) {
                if (rawMsg != null && acceptedIds.contains(rawMsg.msgId())) {
                    boolean isOwner = "owner".equalsIgnoreCase(rawMsg.role());
                    if (isOwner && (seenOwnerMsgIds.contains(rawMsg.msgId())
                            || !excerptOwnerMsgIds.add(rawMsg.msgId()))) {
                        continue;
                    }
                    verbatimMessages.add(rawMsg);
                    if (isOwner) {
                        hasOwnerMessage = true;
                        if (isActionableOwnerMessage(rawMsg, availableTools)) {
                            hasActionableOwnerMessage = true;
                        }
                    }
                    if (hasOwnerChosenReaction(rawMsg)) {
                        excerptChosenReactionMsgIds.add(rawMsg.msgId());
                    }
                }
            }
            boolean validOwnerTurn = hasOwnerMessage && hasActionableOwnerMessage;
            boolean hasFreshReactionTarget = reactionToolAllowed
                    && excerptChosenReactionMsgIds.stream().anyMatch(id -> !seenReactedTargetMsgIds.contains(id));
            boolean validReactionOnlyTurn = !hasOwnerMessage && hasFreshReactionTarget;
            if (verbatimMessages.isEmpty() || (!validOwnerTurn && !validReactionOnlyTurn)) {
                continue;
            }

            String slot = normalizeSlot(candidate.slot(), rawSnippet.kind());
            if (!allowDanglingQuoteReply && isDanglingQuoteReply(slot, verbatimMessages)) {
                continue;
            }

            seenSnippets.add(snippetId);
            seenOwnerMsgIds.addAll(excerptOwnerMsgIds);
            seenReactedTargetMsgIds.addAll(excerptChosenReactionMsgIds);
            String why = (candidate.why() == null || candidate.why().isBlank()) ? null : candidate.why().strip();
            reconstructed.add(new CuratedStyleExcerpt(snippetId, slot, why, verbatimMessages));
        }
        return reconstructed;
    }

    private static boolean isDanglingQuoteReply(String slot, List<StyleCandidateMessage> verbatimMessages) {
        if (!"quote_reply".equals(slot)) {
            return false;
        }
        boolean hasPeer = false;
        Set<Long> excerptMsgIds = new HashSet<>(verbatimMessages.size());
        for (StyleCandidateMessage msg : verbatimMessages) {
            excerptMsgIds.add(msg.msgId());
            if ("peer".equalsIgnoreCase(msg.role())) {
                hasPeer = true;
            }
        }
        if (!hasPeer) {
            return true;
        }
        for (StyleCandidateMessage msg : verbatimMessages) {
            if ("owner".equalsIgnoreCase(msg.role())
                    && msg.replyToMsgId() != null
                    && excerptMsgIds.contains(msg.replyToMsgId())) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasOwnerChosenReaction(StyleCandidateMessage msg) {
        if (msg == null || msg.reactions() == null || msg.reactions().isEmpty()) {
            return false;
        }
        for (MessageReaction reaction : msg.reactions()) {
            if (reaction != null && reaction.chosen()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isActionableOwnerMessage(StyleCandidateMessage msg, Set<String> availableTools) {
        if (availableTools == null) {
            return true;
        }
        boolean isStickerOnly = "sticker".equalsIgnoreCase(msg.mediaType())
                && (msg.text() == null || msg.text().isBlank());
        if (isStickerOnly) {
            return availableTools.contains("send_sticker");
        }
        return availableTools.contains("send_message");
    }

    private static List<CuratedStyleExcerpt> validateAndReconstructManualExcerpts(
            List<ExcerptSelection> requested,
            List<CuratedStyleExcerpt> existingExcerpts) {
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("excerpts must contain at least 1 excerpt");
        }
        Map<String, CuratedStyleExcerpt> bySnippetId = new LinkedHashMap<>();
        for (CuratedStyleExcerpt excerpt : existingExcerpts) {
            if (excerpt != null && excerpt.snippetId() != null) {
                bySnippetId.put(excerpt.snippetId(), excerpt);
            }
        }

        Set<String> seenSnippetIds = new HashSet<>();
        List<CuratedStyleExcerpt> reconstructed = new ArrayList<>(requested.size());
        for (ExcerptSelection selection : requested) {
            if (selection == null || selection.snippetId() == null || selection.snippetId().isBlank()) {
                throw new IllegalArgumentException("Each excerpt must specify a non-blank snippet_id");
            }
            String snippetId = selection.snippetId().strip();
            if (!seenSnippetIds.add(snippetId)) {
                throw new IllegalArgumentException("Duplicate snippet_id in excerpts: " + snippetId);
            }
            CuratedStyleExcerpt existing = bySnippetId.get(snippetId);
            if (existing == null) {
                throw new IllegalArgumentException("Unknown snippet_id in excerpts: " + snippetId);
            }
            if (selection.msgIds() == null || selection.msgIds().isEmpty()) {
                throw new IllegalArgumentException("Excerpt '" + snippetId + "' must include at least 1 msg_id");
            }

            Set<Long> validMsgIds = new HashSet<>();
            for (StyleCandidateMessage msg : existing.messages()) {
                if (msg != null) {
                    validMsgIds.add(msg.msgId());
                }
            }
            Set<Long> selectedMsgIds = new HashSet<>();
            for (Long msgId : selection.msgIds()) {
                if (msgId == null || !validMsgIds.contains(msgId)) {
                    throw new IllegalArgumentException(
                            "Unknown msg_id " + msgId + " for snippet_id '" + snippetId + "'");
                }
                selectedMsgIds.add(msgId);
            }

            List<StyleCandidateMessage> verbatim = new ArrayList<>();
            boolean hasOwner = false;
            boolean hasChosenReaction = false;
            for (StyleCandidateMessage persistedMsg : existing.messages()) {
                if (persistedMsg != null && selectedMsgIds.contains(persistedMsg.msgId())) {
                    verbatim.add(persistedMsg);
                    if ("owner".equalsIgnoreCase(persistedMsg.role())) {
                        hasOwner = true;
                    }
                    if (hasOwnerChosenReaction(persistedMsg)) {
                        hasChosenReaction = true;
                    }
                }
            }
            if (verbatim.isEmpty() || (!hasOwner && !hasChosenReaction)) {
                throw new IllegalArgumentException(
                        "Excerpt '" + snippetId + "' must retain at least 1 owner message or chosen reaction");
            }

            reconstructed.add(new CuratedStyleExcerpt(
                    existing.snippetId(),
                    existing.slot(),
                    existing.why(),
                    verbatim));
        }
        return reconstructed;
    }

    static String resolveTargetModel(
            PolicyCatalog.Defaults.StyleCurator config, ResolvedPolicy policy) {
        if (config == null || config.model() == null || config.model().isBlank()) {
            return null;
        }
        String configured = config.model().trim();
        if ("same".equalsIgnoreCase(configured)) {
            if (policy == null || policy.model() == null || policy.model().isBlank()) {
                return null;
            }
            String inherited = policy.model().trim();
            return "none".equalsIgnoreCase(inherited) ? null : inherited;
        }
        return "none".equalsIgnoreCase(configured) ? null : configured;
    }

    private static List<String> sanitizePragmaticNotes(List<String> rawNotes, int maxNotes) {
        if (rawNotes == null || rawNotes.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String raw : rawNotes) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String cleaned = raw.strip();
            if (cleaned.startsWith("- ") || cleaned.startsWith("* ")) {
                cleaned = cleaned.substring(2).strip();
            }
            if (!cleaned.isEmpty() && seen.add(cleaned.toLowerCase(Locale.ROOT))) {
                out.add(cleaned);
                if (out.size() >= maxNotes) {
                    break;
                }
            }
        }
        return out;
    }

    private static String loadClasspathResource(String location) {
        ClassPathResource resource = new ClassPathResource(location);
        if (!resource.exists()) {
            throw new IllegalStateException("Missing required classpath prompt resource: " + location);
        }
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read classpath prompt resource: " + location, ex);
        }
    }

    private static String normalizeSlot(String rawSlot, String rawSnippetKind) {
        if (rawSlot != null && !rawSlot.isBlank()) {
            String normalized = rawSlot.strip().toLowerCase(Locale.ROOT);
            if (KNOWN_SLOTS.contains(normalized)) {
                return normalized;
            }
        }
        String kind = rawSnippetKind == null ? "" : rawSnippetKind.strip().toLowerCase(Locale.ROOT);
        return switch (kind) {
            case "owner_initiated" -> "owner_opener";
            case "quote_reply" -> "quote_reply";
            case "reaction" -> "reaction";
            case "reaction_or_short" -> "concise_or_reaction";
            default -> "multi_bubble_reply";
        };
    }

    static String extractJsonObject(String raw) {
        String trimmed = raw.strip();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline >= 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            int lastFence = trimmed.lastIndexOf("```");
            if (lastFence >= 0) {
                trimmed = trimmed.substring(0, lastFence);
            }
            trimmed = trimmed.strip();
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return trimmed.substring(start, end + 1);
    }

    public record ExcerptSelection(
            @JsonProperty("snippet_id") String snippetId,
            @JsonProperty("msg_ids") List<Long> msgIds) {}

    private record CapabilitySpec(
            String toolName,
            String description,
            String unavailableGuidance) {}

    public enum CurationOutcome {
        READY,
        SKIPPED,
        FAILED
    }

    public record CurationResult(
            long chatId,
            CurationOutcome outcome,
            boolean sessionEvicted,
            String detail) {}

    private record InFlightRun(
            CompletableFuture<CurationResult> future,
            AtomicBoolean forceBypassMinTurns,
            AtomicBoolean evictOnSuccess) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CuratorLlmOutput(
            @JsonProperty("pragmatic_notes") List<String> pragmaticNotes,
            @JsonProperty("excerpts") List<CuratorLlmExcerpt> excerpts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CuratorLlmExcerpt(
            @JsonProperty("snippet_id") String snippetId,
            @JsonProperty("msg_ids") List<Long> msgIds,
            @JsonProperty("slot") String slot,
            @JsonProperty("why") String why,
            @JsonProperty("preview") String preview) {}
}
