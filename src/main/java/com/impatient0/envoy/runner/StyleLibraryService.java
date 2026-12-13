package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ChatSettings;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.state.StyleLibraryProfile;
import com.impatient0.envoy.state.StyleLibraryRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Service managing reusable, person-neutral {@code style_library_profiles} CRUD,
 * reference-guarded deletion, policy recomposition, targeted {@link CacheSession} eviction,
 * and runtime Block 2 resolution (ADR 0017 §1–§3).
 */
public class StyleLibraryService {

    private static final Logger log = LoggerFactory.getLogger(StyleLibraryService.class);
    private static final TypeReference<List<String>> TAGS_LIST_TYPE = new TypeReference<>() {};
    public static final int MAX_NAME_CHARS = 128;
    public static final int MAX_DESCRIPTION_CHARS = 1024;
    public static final int MAX_PRAGMATIC_NOTES = 20;
    public static final int MAX_NOTE_CHARS = 500;
    public static final int MAX_EXCERPTS = 20;
    public static final int MAX_EXCERPT_MESSAGES = 30;
    public static final int MAX_MESSAGE_TEXT_CHARS = 4000;
    public static final int MAX_PRAGMATICS_STICKERS = 50;
    public static final int MAX_PRAGMATICS_EMOJIS = 30;
    public static final int MAX_PRAGMATICS_REACTIONS = 30;
    public static final int MAX_PRAGMATICS_HINT_CHARS = 500;

    private final StyleLibraryRepository repository;
    private final CompositePolicyCatalogProvider catalogProvider;
    private final PolicyOverrideRepository overrideRepository;
    private final ChatSettingsRepository chatSettingsRepository;
    private final StickerVisualCacheRepository visualCacheRepository;
    private final CacheSessionStore sessionStore;
    private final Jdbi jdbi;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public StyleLibraryService(
            StyleLibraryRepository repository,
            CompositePolicyCatalogProvider catalogProvider,
            PolicyOverrideRepository overrideRepository,
            ChatSettingsRepository chatSettingsRepository,
            StickerVisualCacheRepository visualCacheRepository,
            CacheSessionStore sessionStore,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.overrideRepository = Objects.requireNonNull(overrideRepository, "overrideRepository must not be null");
        this.chatSettingsRepository =
                Objects.requireNonNull(chatSettingsRepository, "chatSettingsRepository must not be null");
        this.visualCacheRepository =
                Objects.requireNonNull(visualCacheRepository, "visualCacheRepository must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.jdbi = Objects.requireNonNull(jdbi, "jdbi must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public List<StyleLibrarySummary> list() {
        List<StyleLibraryProfile> rows = repository.findAll();
        if (rows.isEmpty()) {
            return List.of();
        }
        List<PolicyOverride> allOverrides = overrideRepository.findAll();
        PolicyCatalog baselineCatalog = catalogProvider.baselineCatalog();
        List<StyleLibrarySummary> result = new ArrayList<>(rows.size());
        for (StyleLibraryProfile row : rows) {
            List<ScopeReference> refs = findReferencingScopes(row.slug(), allOverrides, baselineCatalog);
            result.add(toSummary(row, refs));
        }
        return List.copyOf(result);
    }

    public Optional<StyleLibraryDetail> findBySlug(String rawSlug) {
        String slug = validateSlug(rawSlug);
        Optional<StyleLibraryProfile> rowOpt = repository.findBySlug(slug);
        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        List<PolicyOverride> allOverrides = overrideRepository.findAll();
        PolicyCatalog baselineCatalog = catalogProvider.baselineCatalog();
        List<ScopeReference> refs = findReferencingScopes(slug, allOverrides, baselineCatalog);
        return Optional.of(toDetail(rowOpt.get(), refs));
    }

    public StyleLibraryDetail create(String rawSlug, SaveRequest request) {
        String slug = validateSlug(rawSlug);
        ValidatedPayload payload = validateAndSerializePayload(request);
        Instant now = clock.instant();
        StyleLibraryProfile row = new StyleLibraryProfile(
                slug,
                payload.name(),
                payload.description(),
                payload.curatedJson(),
                payload.metricsJson(),
                payload.pragmaticsJson(),
                payload.sourceMetaJson(),
                payload.curatedModel(),
                now,
                now);

        // ADR 0017 §2: create + recompose under composeLock so quarantined library:<slug> overrides recover immediately.
        catalogProvider.runWithRecompose(() -> {
            if (repository.existsBySlug(slug)) {
                throw new StyleLibraryConflictException(
                        "Style library profile '" + slug + "' already exists", List.of());
            }
            repository.insert(row);
            return null;
        });

        List<ScopeReference> refs = findReferencingScopes(
                slug, overrideRepository.findAll(), catalogProvider.baselineCatalog());
        return toDetail(row, refs);
    }

    public StyleLibraryDetail update(String rawSlug, SaveRequest request) {
        String slug = validateSlug(rawSlug);
        ValidatedPayload payload = validateAndSerializePayload(request);
        Instant now = clock.instant();

        StyleLibraryProfile updated = jdbi.inTransaction(handle -> {
            StyleLibraryRepository txRepo = handle.attach(StyleLibraryRepository.class);
            StyleLibraryProfile existing = txRepo.findBySlug(slug)
                    .orElseThrow(() -> new StyleLibraryNotFoundException(
                            "Style library profile '" + slug + "' not found"));
            StyleLibraryProfile next = new StyleLibraryProfile(
                    slug,
                    payload.name(),
                    payload.description(),
                    payload.curatedJson(),
                    payload.metricsJson(),
                    payload.pragmaticsJson(),
                    payload.sourceMetaJson(),
                    payload.curatedModel(),
                    existing.createdAt(),
                    now);
            txRepo.update(next);
            return next;
        });

        // ADR 0017 §2: evict active CacheSessions bound to library:<slug> immediately on edit.
        evictActiveSessionsForLibrarySlug(slug);

        List<ScopeReference> refs = findReferencingScopes(
                slug, overrideRepository.findAll(), catalogProvider.baselineCatalog());
        return toDetail(updated, refs);
    }

    public StyleLibraryDetail cloneProfile(String sourceRawSlug, String targetRawSlug, String targetName) {
        String sourceSlug = validateSlug(sourceRawSlug);
        String targetSlug = validateSlug(targetRawSlug);
        String normalizedName = validateName(targetName);
        Instant now = clock.instant();

        // ADR 0017 §2, §4: clone + recompose under composeLock so quarantined library:<targetSlug> overrides recover immediately.
        StyleLibraryProfile cloned = catalogProvider.runWithRecompose(() -> {
            StyleLibraryProfile source = repository.findBySlug(sourceSlug)
                    .orElseThrow(() -> new StyleLibraryNotFoundException(
                            "Style library profile '" + sourceSlug + "' not found"));
            if (repository.existsBySlug(targetSlug)) {
                throw new StyleLibraryConflictException(
                        "Style library profile '" + targetSlug + "' already exists", List.of());
            }
            StyleLibraryProfile copy = new StyleLibraryProfile(
                    targetSlug,
                    normalizedName,
                    source.description(),
                    source.curatedJson(),
                    source.metricsJson(),
                    source.pragmaticsJson(),
                    source.sourceMetaJson(),
                    source.curatedModel(),
                    now,
                    now);
            repository.insert(copy);
            return copy;
        });

        List<ScopeReference> refs = findReferencingScopes(
                targetSlug, overrideRepository.findAll(), catalogProvider.baselineCatalog());
        return toDetail(cloned, refs);
    }

    public StyleLibraryDetail saveImported(String rawSlug, SaveRequest request, boolean overwrite) {
        String slug = validateSlug(rawSlug);
        ValidatedPayload payload = validateAndSerializePayload(request);
        Instant now = clock.instant();

        record ImportOutcome(StyleLibraryProfile saved, boolean updated) {}

        ImportOutcome outcome = catalogProvider.runWithRecompose(() -> {
            Optional<StyleLibraryProfile> existingOpt = repository.findBySlug(slug);
            if (existingOpt.isPresent()) {
                if (!overwrite) {
                    throw new StyleLibraryConflictException(
                            "Style library profile '" + slug + "' already exists", List.of());
                }
                StyleLibraryProfile existing = existingOpt.get();
                StyleLibraryProfile updated = new StyleLibraryProfile(
                        slug,
                        payload.name(),
                        payload.description(),
                        payload.curatedJson(),
                        payload.metricsJson(),
                        payload.pragmaticsJson(),
                        payload.sourceMetaJson(),
                        payload.curatedModel(),
                        existing.createdAt(),
                        now);
                repository.update(updated);
                return new ImportOutcome(updated, true);
            }
            StyleLibraryProfile inserted = new StyleLibraryProfile(
                    slug,
                    payload.name(),
                    payload.description(),
                    payload.curatedJson(),
                    payload.metricsJson(),
                    payload.pragmaticsJson(),
                    payload.sourceMetaJson(),
                    payload.curatedModel(),
                    now,
                    now);
            repository.insert(inserted);
            return new ImportOutcome(inserted, false);
        });

        if (outcome.updated()) {
            evictActiveSessionsForLibrarySlug(slug);
        }
        List<ScopeReference> refs = findReferencingScopes(
                slug, overrideRepository.findAll(), catalogProvider.baselineCatalog());
        return toDetail(outcome.saved(), refs);
    }

    public boolean existsBySlug(String rawSlug) {
        String slug = validateSlug(rawSlug);
        return repository.existsBySlug(slug);
    }

    public DeleteResult delete(String rawSlug, boolean force) {
        String slug = validateSlug(rawSlug);

        DeleteResult outcome = catalogProvider.runWithRecompose(() -> {
            if (!repository.existsBySlug(slug)) {
                throw new StyleLibraryNotFoundException("Style library profile '" + slug + "' not found");
            }
            List<PolicyOverride> allOverrides = overrideRepository.findAll();
            PolicyCatalog baselineCatalog = catalogProvider.baselineCatalog();
            List<ScopeReference> refs = findReferencingScopes(slug, allOverrides, baselineCatalog);
            if (!force && !refs.isEmpty()) {
                String scopeList = refs.stream()
                        .map(ScopeReference::scopeLabel)
                        .collect(Collectors.joining(", "));
                throw new StyleLibraryConflictException(
                        "Style library profile '" + slug + "' is referenced by: " + scopeList,
                        refs);
            }

            List<ScopeReference> sqliteRefs = refs.stream()
                    .filter(r -> ScopeReference.SOURCE_SQLITE_OVERRIDE.equals(r.source()))
                    .toList();
            List<ScopeReference> yamlRefs = refs.stream()
                    .filter(r -> ScopeReference.SOURCE_POLICIES_YAML.equals(r.source()))
                    .toList();

            int clearedCount = jdbi.inTransaction(handle -> {
                PolicyOverrideRepository txOverrides = handle.attach(PolicyOverrideRepository.class);
                StyleLibraryRepository txLibrary = handle.attach(StyleLibraryRepository.class);
                int cleared = 0;
                for (ScopeReference ref : sqliteRefs) {
                    cleared += txOverrides.deleteField(
                            ref.scopeType().dbValue(), ref.scopeKey(), "style_profile");
                }
                txLibrary.deleteBySlug(slug);
                return cleared;
            });

            return new DeleteResult(slug, clearedCount, yamlRefs);
        });

        evictActiveSessionsForLibrarySlug(slug);
        return outcome;
    }

    public List<ScopeReference> findReferencingScopes(String rawSlug) {
        String slug = validateSlug(rawSlug);
        return findReferencingScopes(slug, overrideRepository.findAll(), catalogProvider.baselineCatalog());
    }

    /**
     * Resolves a {@code style_library_profiles} row into a Block 2 {@link ResolvedStyleProfile}
     * without blocking on network or LLM I/O (ADR 0017 §3).
     */
    public Optional<ResolvedStyleProfile> resolveStyleForBlock2(String rawSlug) {
        if (rawSlug == null || rawSlug.isBlank()) {
            return Optional.empty();
        }
        String slug = rawSlug.trim();
        Optional<StyleLibraryProfile> rowOpt = repository.findBySlug(slug);
        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        return toResolvedStyleProfile(rowOpt.get(), jsonMapper);
    }

    /**
     * Resolves a {@code style_library_profiles} row's optional {@code pragmatics_json} into a
     * {@link ResolvedPragmaticsProfile} honoring {@code disabled} flags and enriching enabled stickers
     * from {@code sticker_visual_cache} (ADR 0017 §3).
     */
    public Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(
            String rawSlug, PolicyCatalog.Defaults.StyleCurator config) {
        if (rawSlug == null || rawSlug.isBlank()) {
            return Optional.empty();
        }
        String slug = rawSlug.trim();
        Optional<StyleLibraryProfile> rowOpt = repository.findBySlug(slug);
        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        return toResolvedPragmaticsProfile(rowOpt.get(), config, this::findVisualSummaries, jsonMapper);
    }

    public static Optional<ResolvedStyleProfile> toResolvedStyleProfile(
            StyleLibraryProfile row, JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (row == null || row.curatedJson() == null || row.curatedJson().isBlank()) {
            return Optional.empty();
        }
        try {
            CuratedStyleProfile curated = jsonMapper.readValue(row.curatedJson(), CuratedStyleProfile.class);
            if (curated == null) {
                return Optional.empty();
            }
            StyleMetrics metrics = null;
            if (row.metricsJson() != null && !row.metricsJson().isBlank()) {
                metrics = jsonMapper.readValue(row.metricsJson(), StyleMetrics.class);
            }
            int sampleSizeTurns = extractSampleSizeTurns(row.sourceMetaJson(), jsonMapper);
            return Optional.ofNullable(ResolvedStyleProfile.fromLibrary(
                    row.slug(), row.name(), sampleSizeTurns, metrics, curated));
        } catch (JacksonException ex) {
            log.warn("Failed to parse style_library_profiles.curated_json for slug='{}': {}",
                    row.slug(), ex.getMessage());
            return Optional.empty();
        }
    }

    public static Optional<ResolvedPragmaticsProfile> toResolvedPragmaticsProfile(
            StyleLibraryProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Map<String, String> stickerVisualSummaries,
            JsonMapper jsonMapper) {
        Map<String, String> safeMap = stickerVisualSummaries == null ? Map.of() : stickerVisualSummaries;
        return toResolvedPragmaticsProfile(row, config, ignored -> safeMap, jsonMapper);
    }

    public static Optional<ResolvedPragmaticsProfile> toResolvedPragmaticsProfile(
            StyleLibraryProfile row,
            PolicyCatalog.Defaults.StyleCurator config,
            Function<List<String>, Map<String, String>> visualSummaryLookup,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (row == null || row.pragmaticsJson() == null || row.pragmaticsJson().isBlank()) {
            return Optional.empty();
        }
        try {
            CuratedPragmaticsProfile parsed =
                    jsonMapper.readValue(row.pragmaticsJson(), CuratedPragmaticsProfile.class);
            if (parsed == null) {
                return Optional.empty();
            }
            boolean reactionsCurated = !parsed.reactions().isEmpty();
            return StickerEmojiPragmaticsService.toResolvedPragmatics(
                    parsed, reactionsCurated, row.slug(), config, visualSummaryLookup);
        } catch (JacksonException ex) {
            log.warn("Failed to parse style_library_profiles.pragmatics_json for slug='{}': {}",
                    row.slug(), ex.getMessage());
            return Optional.empty();
        }
    }

    public static String validateSlug(String rawSlug) {
        if (rawSlug == null || rawSlug.isBlank()) {
            throw new IllegalArgumentException("slug must not be blank");
        }
        String trimmed = rawSlug.trim();
        if (!PolicyCatalog.STYLE_LIBRARY_SLUG_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "slug '" + trimmed + "' must match ^[a-z0-9][a-z0-9_-]{0,63}$");
        }
        return trimmed;
    }

    private void evictActiveSessionsForLibrarySlug(String slug) {
        Set<Long> activeChats = sessionStore.activeChatIds();
        if (activeChats.isEmpty()) {
            return;
        }
        String targetRef = PolicyCatalog.STYLE_PROFILE_LIBRARY_PREFIX + slug;
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(catalogProvider.current());
        for (Long chatId : activeChats) {
            if (chatId == null) {
                continue;
            }
            boolean boundByFingerprint = sessionStore.peek(chatId)
                    .map(s -> targetRef.equals(s.fingerprint().styleProfile()))
                    .orElse(false);
            if (boundByFingerprint) {
                sessionStore.evict(chatId);
                continue;
            }
            List<String> tags = loadContactTags(chatId);
            ResolvedPolicy resolved = resolver.resolve(chatId, tags);
            if (targetRef.equals(resolved.styleProfile())) {
                sessionStore.evict(chatId);
            }
        }
    }

    private List<String> loadContactTags(long chatId) {
        Optional<ChatSettings> settingsOpt = chatSettingsRepository.findByChatId(chatId);
        if (settingsOpt.isEmpty()) {
            return List.of();
        }
        String raw = settingsOpt.get().tagsJson();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = jsonMapper.readValue(raw, TAGS_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private Map<String, String> findVisualSummaries(Collection<String> stickerIds) {
        if (stickerIds == null || stickerIds.isEmpty()) {
            return Map.of();
        }
        List<StickerVisualEntry> entries = visualCacheRepository.findByStickerIds(stickerIds);
        if (entries.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(entries.size());
        for (StickerVisualEntry entry : entries) {
            if (entry != null
                    && entry.stickerId() != null
                    && entry.visualSummary() != null
                    && !entry.visualSummary().isBlank()) {
                out.put(entry.stickerId(), entry.visualSummary().strip());
            }
        }
        return out;
    }

    private List<ScopeReference> findReferencingScopes(
            String slug, List<PolicyOverride> allOverrides, PolicyCatalog baselineCatalog) {
        String target = PolicyCatalog.STYLE_PROFILE_LIBRARY_PREFIX + slug;
        List<ScopeReference> refs = new ArrayList<>();

        if (allOverrides != null) {
            for (PolicyOverride row : allOverrides) {
                if (row == null || !"style_profile".equals(row.fieldPath())) {
                    continue;
                }
                String value = parseStringJsonOrNull(row.valueJson());
                if (target.equals(value)) {
                    try {
                        ScopeType scopeType = ScopeType.fromWire(row.scopeType());
                        refs.add(new ScopeReference(
                                scopeType, row.scopeKey(), ScopeReference.SOURCE_SQLITE_OVERRIDE));
                    } catch (RuntimeException ignored) {
                        // Ignore malformed historical override rows.
                    }
                }
            }
        }

        if (baselineCatalog != null) {
            if (target.equals(baselineCatalog.defaults().styleProfile())) {
                refs.add(new ScopeReference(
                        ScopeType.DEFAULTS,
                        PolicyOverrideSchema.DEFAULTS_SCOPE_KEY,
                        ScopeReference.SOURCE_POLICIES_YAML));
            }
            for (PolicyCatalog.PrimaryProfile profile : baselineCatalog.primaryProfiles().values()) {
                if (profile.explicitStyleProfile() && target.equals(profile.styleProfile())) {
                    refs.add(new ScopeReference(
                            ScopeType.PRIMARY_PROFILE,
                            profile.name(),
                            ScopeReference.SOURCE_POLICIES_YAML));
                }
            }
            for (PolicyCatalog.ModifierOverlay modifier : baselineCatalog.modifiers().values()) {
                if (target.equals(modifier.patch().styleProfile())) {
                    refs.add(new ScopeReference(
                            ScopeType.MODIFIER,
                            modifier.name(),
                            ScopeReference.SOURCE_POLICIES_YAML));
                }
            }
            for (Map.Entry<Long, PolicyCatalog.PolicyPatch> entry : baselineCatalog.chatOverrides().entrySet()) {
                if (target.equals(entry.getValue().styleProfile())) {
                    refs.add(new ScopeReference(
                            ScopeType.CHAT,
                            Long.toString(entry.getKey()),
                            ScopeReference.SOURCE_POLICIES_YAML));
                }
            }
        }
        return List.copyOf(refs);
    }

    private String parseStringJsonOrNull(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = jsonMapper.readTree(rawJson);
            if (node != null && node.isString()) {
                return node.asString().trim();
            }
        } catch (JacksonException ignored) {
            return null;
        }
        return null;
    }

    private static String validateName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        String trimmed = rawName.trim();
        if (trimmed.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("name must be <= " + MAX_NAME_CHARS + " characters");
        }
        return trimmed;
    }

    public ValidatedSavePayload validateAndNormalizeSaveRequest(SaveRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be null");
        }
        String name = validateName(request.name());
        String description = request.description() == null ? "" : request.description().trim();
        if (description.length() > MAX_DESCRIPTION_CHARS) {
            throw new IllegalArgumentException(
                    "description must be <= " + MAX_DESCRIPTION_CHARS + " characters");
        }

        CuratedStyleProfile normalizedCurated = validateAndNormalizeCurated(request.curated());

        if (request.metrics() != null) {
            validateMetrics(request.metrics());
        }

        CuratedPragmaticsProfile normalizedPragmatics = request.pragmatics() == null
                ? null
                : validateAndNormalizePragmatics(request.pragmatics());

        if (request.sourceMeta() != null && !request.sourceMeta().isNull() && !request.sourceMeta().isObject()) {
            throw new IllegalArgumentException("source_meta must be a JSON object");
        }

        String curatedModel = (request.curatedModel() == null || request.curatedModel().isBlank())
                ? null
                : request.curatedModel().trim();
        if (curatedModel != null && curatedModel.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("curated_model must be <= " + MAX_NAME_CHARS + " characters");
        }

        return new ValidatedSavePayload(
                name,
                description,
                normalizedCurated,
                request.metrics(),
                normalizedPragmatics,
                request.sourceMeta() != null && !request.sourceMeta().isNull() ? request.sourceMeta() : null,
                curatedModel);
    }

    private ValidatedPayload validateAndSerializePayload(SaveRequest request) {
        ValidatedSavePayload normalized = validateAndNormalizeSaveRequest(request);
        String curatedJson = serializeJson(normalized.curated(), "curated");
        String metricsJson = normalized.metrics() == null
                ? null
                : serializeJson(normalized.metrics(), "metrics");
        String pragmaticsJson = normalized.pragmatics() == null
                ? null
                : serializeJson(normalized.pragmatics(), "pragmatics");
        String sourceMetaJson = normalized.sourceMeta() == null
                ? null
                : serializeJson(normalized.sourceMeta(), "source_meta");

        return new ValidatedPayload(
                normalized.name(),
                normalized.description(),
                curatedJson,
                metricsJson,
                pragmaticsJson,
                sourceMetaJson,
                normalized.curatedModel());
    }

    private static CuratedStyleProfile validateAndNormalizeCurated(CuratedStyleProfile curated) {
        if (curated == null) {
            throw new IllegalArgumentException("curated profile payload must not be null");
        }
        List<String> notes = curated.pragmaticNotes().stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        if (notes.size() > MAX_PRAGMATIC_NOTES) {
            throw new IllegalArgumentException(
                    "curated.pragmatic_notes must contain at most " + MAX_PRAGMATIC_NOTES + " entries");
        }
        for (int i = 0; i < notes.size(); i++) {
            if (notes.get(i).length() > MAX_NOTE_CHARS) {
                throw new IllegalArgumentException(
                        "curated.pragmatic_notes[" + i + "] must be <= " + MAX_NOTE_CHARS + " characters");
            }
        }

        // ADR 0017 §1: library profiles permit empty excerpts [] and freely editable synthetic msg_ids.
        if (curated.excerpts().size() > MAX_EXCERPTS) {
            throw new IllegalArgumentException(
                    "curated.excerpts must contain at most " + MAX_EXCERPTS + " entries");
        }
        List<CuratedStyleExcerpt> excerpts = new ArrayList<>(curated.excerpts().size());
        for (int i = 0; i < curated.excerpts().size(); i++) {
            CuratedStyleExcerpt ex = curated.excerpts().get(i);
            if (ex == null) {
                throw new IllegalArgumentException("excerpts[" + i + "] must not be null");
            }
            if (ex.messages().isEmpty()) {
                throw new IllegalArgumentException("excerpts[" + i + "].messages must not be empty");
            }
            if (ex.messages().size() > MAX_EXCERPT_MESSAGES) {
                throw new IllegalArgumentException(
                        "excerpts[" + i + "].messages must contain at most "
                                + MAX_EXCERPT_MESSAGES + " messages");
            }
            String snippetId = (ex.snippetId() == null || ex.snippetId().isBlank())
                    ? "excerpt_" + (i + 1)
                    : ex.snippetId().strip();
            String slot = (ex.slot() == null || ex.slot().isBlank())
                    ? "reply"
                    : ex.slot().strip();
            String why = (ex.why() == null || ex.why().isBlank()) ? null : ex.why().strip();

            List<StyleCandidateMessage> messages = new ArrayList<>(ex.messages().size());
            for (int mIdx = 0; mIdx < ex.messages().size(); mIdx++) {
                StyleCandidateMessage msg = ex.messages().get(mIdx);
                if (msg == null) {
                    throw new IllegalArgumentException(
                            "excerpts[" + i + "].messages[" + mIdx + "] must not be null");
                }
                String rawRole = msg.role() == null ? "" : msg.role().strip().toLowerCase(Locale.ROOT);
                if (!"owner".equals(rawRole) && !"peer".equals(rawRole)) {
                    throw new IllegalArgumentException(
                            "excerpts[" + i + "].messages[" + mIdx
                                    + "].role must be 'owner' or 'peer', got: '" + msg.role() + "'");
                }
                if (msg.msgId() < 0) {
                    throw new IllegalArgumentException(
                            "excerpts[" + i + "].messages[" + mIdx + "].msg_id must not be negative");
                }
                if (msg.text() != null && msg.text().length() > MAX_MESSAGE_TEXT_CHARS) {
                    throw new IllegalArgumentException(
                            "excerpts[" + i + "].messages[" + mIdx
                                    + "].text must be <= " + MAX_MESSAGE_TEXT_CHARS + " characters");
                }
                List<MessageReaction> reactions = msg.reactions().stream()
                        .filter(Objects::nonNull)
                        .toList();
                messages.add(new StyleCandidateMessage(
                        msg.msgId(),
                        rawRole,
                        msg.timestamp(),
                        msg.text(),
                        msg.replyToMsgId(),
                        msg.mediaType(),
                        msg.stickerEmoji(),
                        msg.stickerId(),
                        msg.stickerSetName(),
                        msg.stickerAnimated(),
                        reactions));
            }
            excerpts.add(new CuratedStyleExcerpt(snippetId, slot, why, messages));
        }

        List<String> topEmojis = curated.topEmojis().stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .distinct()
                .limit(MAX_PRAGMATICS_EMOJIS)
                .toList();
        List<String> topReactions = curated.topReactions().stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .distinct()
                .limit(MAX_PRAGMATICS_REACTIONS)
                .toList();

        return new CuratedStyleProfile(notes, excerpts, topEmojis, topReactions);
    }

    private static void validateMetrics(StyleMetrics m) {
        if (!Double.isFinite(m.meanBubbles()) || m.meanBubbles() < 0.0
                || !Double.isFinite(m.medianBubbleChars()) || m.medianBubbleChars() < 0.0
                || !Double.isFinite(m.lowercaseFrac()) || m.lowercaseFrac() < 0.0
                || !Double.isFinite(m.trailingPeriodFrac()) || m.trailingPeriodFrac() < 0.0
                || !Double.isFinite(m.emojiRate()) || m.emojiRate() < 0.0
                || !Double.isFinite(m.stickerShare()) || m.stickerShare() < 0.0
                || !Double.isFinite(m.reactionRate()) || m.reactionRate() < 0.0) {
            throw new IllegalArgumentException("metrics values must be finite and non-negative");
        }
    }

    private static CuratedPragmaticsProfile validateAndNormalizePragmatics(
            CuratedPragmaticsProfile pragmatics) {
        if (pragmatics.stickers().size() > MAX_PRAGMATICS_STICKERS) {
            throw new IllegalArgumentException(
                    "pragmatics.stickers must contain at most " + MAX_PRAGMATICS_STICKERS + " entries");
        }
        if (pragmatics.emojis().size() > MAX_PRAGMATICS_EMOJIS) {
            throw new IllegalArgumentException(
                    "pragmatics.emojis must contain at most " + MAX_PRAGMATICS_EMOJIS + " entries");
        }
        if (pragmatics.reactions().size() > MAX_PRAGMATICS_REACTIONS) {
            throw new IllegalArgumentException(
                    "pragmatics.reactions must contain at most " + MAX_PRAGMATICS_REACTIONS + " entries");
        }

        List<CuratedStickerEntry> stickers = new ArrayList<>(pragmatics.stickers().size());
        for (int i = 0; i < pragmatics.stickers().size(); i++) {
            CuratedStickerEntry s = pragmatics.stickers().get(i);
            if (s == null || s.stickerId() == null || s.stickerId().isBlank()) {
                throw new IllegalArgumentException(
                        "pragmatics.stickers[" + i + "].sticker_id must not be blank");
            }
            if (s.ownerSendCount() < 0) {
                throw new IllegalArgumentException(
                        "pragmatics.stickers[" + i + "].owner_send_count must not be negative");
            }
            String whenToUse = s.whenToUse() == null ? "" : s.whenToUse().strip();
            String tone = s.tone() == null ? "" : s.tone().strip();
            if (whenToUse.length() > MAX_PRAGMATICS_HINT_CHARS) {
                throw new IllegalArgumentException(
                        "pragmatics.stickers[" + i + "].when_to_use must be <= "
                                + MAX_PRAGMATICS_HINT_CHARS + " characters");
            }
            if (tone.length() > MAX_NAME_CHARS) {
                throw new IllegalArgumentException(
                        "pragmatics.stickers[" + i + "].tone must be <= " + MAX_NAME_CHARS + " characters");
            }
            stickers.add(new CuratedStickerEntry(
                    s.stickerId().strip(),
                    s.stickerSetName() == null ? null : s.stickerSetName().strip(),
                    s.stickerEmoji() == null ? null : s.stickerEmoji().strip(),
                    s.animated(),
                    s.ownerSendCount(),
                    whenToUse,
                    tone,
                    s.disabled()));
        }

        List<CuratedEmojiEntry> emojis = new ArrayList<>(pragmatics.emojis().size());
        for (int i = 0; i < pragmatics.emojis().size(); i++) {
            CuratedEmojiEntry e = pragmatics.emojis().get(i);
            if (e == null || e.emoji() == null || e.emoji().isBlank()) {
                throw new IllegalArgumentException(
                        "pragmatics.emojis[" + i + "].emoji must not be blank");
            }
            if (e.ownerSendCount() < 0) {
                throw new IllegalArgumentException(
                        "pragmatics.emojis[" + i + "].owner_send_count must not be negative");
            }
            String meaning = e.meaningAndRegister() == null ? "" : e.meaningAndRegister().strip();
            if (meaning.length() > MAX_PRAGMATICS_HINT_CHARS) {
                throw new IllegalArgumentException(
                        "pragmatics.emojis[" + i + "].meaning_and_register must be <= "
                                + MAX_PRAGMATICS_HINT_CHARS + " characters");
            }
            emojis.add(new CuratedEmojiEntry(
                    e.emoji().strip(),
                    e.ownerSendCount(),
                    meaning,
                    e.disabled()));
        }

        List<CuratedReactionEntry> reactions = new ArrayList<>(pragmatics.reactions().size());
        for (int i = 0; i < pragmatics.reactions().size(); i++) {
            CuratedReactionEntry r = pragmatics.reactions().get(i);
            if (r == null || r.emoji() == null || r.emoji().isBlank()) {
                throw new IllegalArgumentException(
                        "pragmatics.reactions[" + i + "].emoji must not be blank");
            }
            if (r.ownerReactionCount() < 0) {
                throw new IllegalArgumentException(
                        "pragmatics.reactions[" + i + "].owner_reaction_count must not be negative");
            }
            String whenToUse = r.whenToUse() == null ? "" : r.whenToUse().strip();
            if (whenToUse.length() > MAX_PRAGMATICS_HINT_CHARS) {
                throw new IllegalArgumentException(
                        "pragmatics.reactions[" + i + "].when_to_use must be <= "
                                + MAX_PRAGMATICS_HINT_CHARS + " characters");
            }
            reactions.add(new CuratedReactionEntry(
                    r.emoji().strip(),
                    r.ownerReactionCount(),
                    whenToUse,
                    r.disabled()));
        }

        return new CuratedPragmaticsProfile(stickers, emojis, reactions);
    }

    private StyleLibrarySummary toSummary(StyleLibraryProfile row, List<ScopeReference> refs) {
        CuratedStyleProfile curated = parseCuratedOrNull(row);
        CuratedPragmaticsProfile pragmatics = parsePragmaticsOrNull(row);
        int noteCount = curated == null ? 0 : curated.pragmaticNotes().size();
        int excerptCount = curated == null ? 0 : curated.excerpts().size();
        int stickerCount = pragmatics == null ? 0 : pragmatics.stickers().size();
        int emojiCount = pragmatics == null ? 0 : pragmatics.emojis().size();
        int reactionCount = pragmatics == null ? 0 : pragmatics.reactions().size();
        return new StyleLibrarySummary(
                row.slug(),
                row.name(),
                row.description(),
                row.curatedModel(),
                noteCount,
                excerptCount,
                stickerCount,
                emojiCount,
                reactionCount,
                refs,
                row.createdAt(),
                row.updatedAt());
    }

    private StyleLibraryDetail toDetail(StyleLibraryProfile row, List<ScopeReference> refs) {
        CuratedStyleProfile curated = parseCuratedOrNull(row);
        StyleMetrics metrics = parseMetricsOrNull(row);
        CuratedPragmaticsProfile pragmatics = parsePragmaticsOrNull(row);
        JsonNode sourceMeta = parseSourceMetaOrNull(row);
        return new StyleLibraryDetail(
                row.slug(),
                row.name(),
                row.description(),
                curated,
                metrics,
                pragmatics,
                sourceMeta,
                row.curatedModel(),
                refs,
                row.createdAt(),
                row.updatedAt());
    }

    private CuratedStyleProfile parseCuratedOrNull(StyleLibraryProfile row) {
        if (row.curatedJson() == null || row.curatedJson().isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(row.curatedJson(), CuratedStyleProfile.class);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private StyleMetrics parseMetricsOrNull(StyleLibraryProfile row) {
        if (row.metricsJson() == null || row.metricsJson().isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(row.metricsJson(), StyleMetrics.class);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private CuratedPragmaticsProfile parsePragmaticsOrNull(StyleLibraryProfile row) {
        if (row.pragmaticsJson() == null || row.pragmaticsJson().isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(row.pragmaticsJson(), CuratedPragmaticsProfile.class);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private JsonNode parseSourceMetaOrNull(StyleLibraryProfile row) {
        if (row.sourceMetaJson() == null || row.sourceMetaJson().isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(row.sourceMetaJson());
        } catch (JacksonException ex) {
            return null;
        }
    }

    private static int extractSampleSizeTurns(String sourceMetaJson, JsonMapper jsonMapper) {
        if (sourceMetaJson == null || sourceMetaJson.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = jsonMapper.readTree(sourceMetaJson);
            if (node == null || !node.isObject()) {
                return 0;
            }
            JsonNode sampleNode = node.get("sample_size_turns");
            if (sampleNode == null || !sampleNode.isNumber()) {
                sampleNode = node.get("total_sample_turns");
            }
            if (sampleNode != null && sampleNode.isNumber()) {
                return Math.max(0, sampleNode.asInt());
            }
        } catch (JacksonException ignored) {
            return 0;
        }
        return 0;
    }

    private String serializeJson(Object value, String fieldName) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Failed to serialize " + fieldName + ": " + ex.getOriginalMessage(), ex);
        }
    }

    private record ValidatedPayload(
            String name,
            String description,
            String curatedJson,
            String metricsJson,
            String pragmaticsJson,
            String sourceMetaJson,
            String curatedModel) {}

    public record ValidatedSavePayload(
            String name,
            String description,
            CuratedStyleProfile curated,
            StyleMetrics metrics,
            CuratedPragmaticsProfile pragmatics,
            JsonNode sourceMeta,
            String curatedModel) {}

    public record SaveRequest(
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
            @JsonProperty("source_meta") JsonNode sourceMeta,
            @JsonProperty("curated_model") String curatedModel) {}

    public record ScopeReference(
            @JsonProperty("scope_type") ScopeType scopeType,
            @JsonProperty("scope_key") String scopeKey,
            @JsonProperty("source") String source) {

        public static final String SOURCE_SQLITE_OVERRIDE = "sqlite_override";
        public static final String SOURCE_POLICIES_YAML = "policies_yaml";

        public String scopeLabel() {
            return scopeType.dbValue() + ":" + scopeKey;
        }
    }

    public record StyleLibrarySummary(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("curated_model") String curatedModel,
            @JsonProperty("note_count") int noteCount,
            @JsonProperty("excerpt_count") int excerptCount,
            @JsonProperty("sticker_count") int stickerCount,
            @JsonProperty("emoji_count") int emojiCount,
            @JsonProperty("reaction_count") int reactionCount,
            @JsonProperty("referencing_scopes") List<ScopeReference> referencingScopes,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        public StyleLibrarySummary {
            referencingScopes = referencingScopes == null ? List.of() : List.copyOf(referencingScopes);
        }
    }

    public record StyleLibraryDetail(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
            @JsonProperty("source_meta") JsonNode sourceMeta,
            @JsonProperty("curated_model") String curatedModel,
            @JsonProperty("referencing_scopes") List<ScopeReference> referencingScopes,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        public StyleLibraryDetail {
            referencingScopes = referencingScopes == null ? List.of() : List.copyOf(referencingScopes);
        }
    }

    public record DeleteResult(
            @JsonProperty("slug") String slug,
            @JsonProperty("cleared_override_count") int clearedOverrideCount,
            @JsonProperty("remaining_yaml_references") List<ScopeReference> remainingYamlReferences) {

        public DeleteResult {
            remainingYamlReferences =
                    remainingYamlReferences == null ? List.of() : List.copyOf(remainingYamlReferences);
        }
    }

    public static final class StyleLibraryNotFoundException extends RuntimeException {
        public StyleLibraryNotFoundException(String message) {
            super(message);
        }
    }

    public static final class StyleLibraryConflictException extends RuntimeException {
        private final List<ScopeReference> referencingScopes;

        public StyleLibraryConflictException(String message, List<ScopeReference> referencingScopes) {
            super(message);
            this.referencingScopes = referencingScopes == null ? List.of() : List.copyOf(referencingScopes);
        }

        public List<ScopeReference> referencingScopes() {
            return referencingScopes;
        }
    }
}
