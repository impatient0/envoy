package com.impatient0.envoy.llm;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.ModelCatalogFetcher.FetchedModel;
import com.impatient0.envoy.state.ModelCatalogEntryRecord;
import com.impatient0.envoy.state.ModelCatalogProviderRecord;
import com.impatient0.envoy.state.ModelCatalogRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lazy SQLite-cached, coalesced virtual-thread LLM provider model catalog service with dynamic
 * {@link LlmProperties} provider reconciliation, synthetic {@code model-routes} merging,
 * {@link LlmRouter}-compatible {@code policy_value} formatting, and soft capability filtering
 * (ADR 0019 §3–§4).
 */
public class ModelCatalogService {

    private static final Logger log = LoggerFactory.getLogger(ModelCatalogService.class);

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;
    private static final Duration ERROR_RETRY_COOLDOWN = Duration.ofSeconds(30);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final LlmProperties llmProperties;
    private final ModelCatalogProperties catalogProperties;
    private final ModelCatalogRepository repository;
    private final ModelCatalogFetcher fetcher;
    private final JsonMapper jsonMapper;
    private final Jdbi jdbi;
    private final Clock clock;

    private final Object refreshLock = new Object();
    private final Object dbWriteLock = new Object();
    private final Map<String, CompletableFuture<Void>> inFlightByProvider = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastSuccessAtByProvider = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastErrorAttemptByProvider = new ConcurrentHashMap<>();

    public ModelCatalogService(
            LlmProperties llmProperties,
            ModelCatalogProperties catalogProperties,
            ModelCatalogRepository repository,
            ModelCatalogFetcher fetcher,
            JsonMapper jsonMapper,
            Jdbi jdbi,
            Clock clock) {
        this.llmProperties = Objects.requireNonNull(llmProperties, "llmProperties must not be null");
        this.catalogProperties = Objects.requireNonNull(catalogProperties, "catalogProperties must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.fetcher = Objects.requireNonNull(fetcher, "fetcher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.jdbi = Objects.requireNonNull(jdbi, "jdbi must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ModelCatalogResponse queryModels(
            String query, String capability, String providerFilter, Integer limit) {
        ModelCapability parsedCapability = ModelCapability.parseOptional(capability);
        int effectiveLimit = limit == null ? DEFAULT_LIMIT : limit;
        if (effectiveLimit < 1 || effectiveLimit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }

        String normalizedQuery = normalizeFilter(query);
        String normalizedProvider = (providerFilter == null || providerFilter.isBlank())
                ? null
                : providerFilter.trim();

        Map<String, LlmProperties.ProviderConfig> liveProviders =
                new LinkedHashMap<>(llmProperties.getProviders());
        String defaultProvider = llmProperties.getDefaultProvider() == null
                ? ""
                : llmProperties.getDefaultProvider().trim();

        // Read pre-refresh snapshot first so warm-cache responses never mix stale and mid-flight rows.
        List<ModelCatalogProviderRecord> providerRecords = repository.findAllProviders();
        List<ModelCatalogEntryRecord> cachedEntries = repository.findAllEntries();

        Map<String, ModelCatalogProviderRecord> recordsByProvider = indexProviders(providerRecords);
        Instant now = clock.instant();
        List<String> staleEligibleProviders = findStaleEligibleProviders(liveProviders, recordsByProvider, now);
        boolean coldCache = isColdCache(cachedEntries, liveProviders);

        List<CompletableFuture<Void>> activeFutures =
                triggerOrJoinRefreshes(staleEligibleProviders, liveProviders.keySet(), false);

        boolean refreshing;
        if (coldCache && !activeFutures.isEmpty()) {
            awaitBounded(activeFutures, catalogProperties.coldStartWait());
            providerRecords = repository.findAllProviders();
            cachedEntries = repository.findAllEntries();
            recordsByProvider = indexProviders(providerRecords);
            refreshing = hasAnyInFlight(liveProviders.keySet());
        } else {
            refreshing = !activeFutures.isEmpty() || hasAnyInFlight(liveProviders.keySet());
        }

        List<ModelCatalogProviderStatus> providerStatuses =
                buildProviderStatuses(liveProviders, recordsByProvider);
        List<ModelCatalogEntryView> models = buildFilteredModels(
                liveProviders,
                defaultProvider,
                cachedEntries,
                normalizedQuery,
                parsedCapability,
                normalizedProvider,
                effectiveLimit);

        return new ModelCatalogResponse(defaultProvider, refreshing, providerStatuses, models);
    }

    public RefreshModelsResponse refresh(String requestedProvider) {
        Map<String, LlmProperties.ProviderConfig> liveProviders =
                new LinkedHashMap<>(llmProperties.getProviders());

        List<String> targets = new ArrayList<>();
        if (requestedProvider != null && !requestedProvider.isBlank()) {
            String target = requestedProvider.trim();
            LlmProperties.ProviderConfig config = liveProviders.get(target);
            if (config == null) {
                throw new IllegalArgumentException("Unknown LLM provider '" + target + "'");
            }
            if (ModelCatalogFetcher.isEligible(config)) {
                targets.add(target);
            }
        } else {
            for (Map.Entry<String, LlmProperties.ProviderConfig> entry : liveProviders.entrySet()) {
                if (ModelCatalogFetcher.isEligible(entry.getValue())) {
                    targets.add(entry.getKey());
                }
            }
        }

        pruneRemovedOrUnconfiguredProviders(liveProviders);

        if (!targets.isEmpty()) {
            List<CompletableFuture<Void>> futures = triggerOrJoinRefreshes(targets, Set.of(), true);
            awaitUnbounded(futures);
        }

        Map<String, ModelCatalogProviderRecord> recordsByProvider = indexProviders(repository.findAllProviders());
        return new RefreshModelsResponse(buildProviderStatuses(liveProviders, recordsByProvider));
    }

    private List<String> findStaleEligibleProviders(
            Map<String, LlmProperties.ProviderConfig> liveProviders,
            Map<String, ModelCatalogProviderRecord> recordsByProvider,
            Instant now) {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, LlmProperties.ProviderConfig> entry : liveProviders.entrySet()) {
            String name = entry.getKey();
            LlmProperties.ProviderConfig config = entry.getValue();
            if (!ModelCatalogFetcher.isEligible(config)) {
                continue;
            }
            ModelCatalogProviderRecord row = recordsByProvider.get(name);
            if (row != null && "error".equals(row.status())) {
                Instant lastErrorAttempt = lastErrorAttemptByProvider.get(name);
                if (lastErrorAttempt != null && now.isBefore(lastErrorAttempt.plus(ERROR_RETRY_COOLDOWN))) {
                    continue;
                }
            }
            if (row == null || row.fetchedAt() == null) {
                stale.add(name);
                continue;
            }
            Duration age = Duration.between(row.fetchedAt(), now);
            if (age.compareTo(catalogProperties.refreshTtl()) >= 0) {
                stale.add(name);
            }
        }
        return stale;
    }

    private static boolean isColdCache(
            List<ModelCatalogEntryRecord> cachedEntries,
            Map<String, LlmProperties.ProviderConfig> liveProviders) {
        for (ModelCatalogEntryRecord entry : cachedEntries) {
            LlmProperties.ProviderConfig config = liveProviders.get(entry.providerName());
            if (ModelCatalogFetcher.isEligible(config)) {
                return false;
            }
        }
        return true;
    }

    private List<CompletableFuture<Void>> triggerOrJoinRefreshes(
            List<String> providersToLaunch, Set<String> activeLookupScope, boolean force) {
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        Set<String> added = new LinkedHashSet<>();

        synchronized (refreshLock) {
            Instant now = clock.instant();
            for (String providerName : providersToLaunch) {
                LlmProperties.ProviderConfig config = llmProperties.getProviders().get(providerName);
                if (!ModelCatalogFetcher.isEligible(config)) {
                    continue;
                }
                CompletableFuture<Void> existing = inFlightByProvider.get(providerName);
                if (existing != null) {
                    if (added.add(providerName)) {
                        futures.add(existing);
                    }
                    continue;
                }
                if (!force && isRecentlyHandled(providerName, now)) {
                    continue;
                }
                CompletableFuture<Void> future = new CompletableFuture<>();
                inFlightByProvider.put(providerName, future);
                added.add(providerName);
                futures.add(future);
                Thread.startVirtualThread(() -> runProviderRefresh(providerName, config, future));
            }

            if (!force) {
                for (String liveName : activeLookupScope) {
                    CompletableFuture<Void> active = inFlightByProvider.get(liveName);
                    if (active != null && added.add(liveName)) {
                        futures.add(active);
                    }
                }
            }
        }
        return futures;
    }

    private boolean isRecentlyHandled(String providerName, Instant now) {
        Instant lastSuccess = lastSuccessAtByProvider.get(providerName);
        if (lastSuccess != null && Duration.between(lastSuccess, now).compareTo(catalogProperties.refreshTtl()) < 0) {
            return true;
        }
        Instant lastError = lastErrorAttemptByProvider.get(providerName);
        return lastError != null && now.isBefore(lastError.plus(ERROR_RETRY_COOLDOWN));
    }

    private boolean hasAnyInFlight(Set<String> liveProviderNames) {
        for (String name : liveProviderNames) {
            if (inFlightByProvider.containsKey(name)) {
                return true;
            }
        }
        return false;
    }

    private void runProviderRefresh(
            String providerName, LlmProperties.ProviderConfig config, CompletableFuture<Void> future) {
        try {
            String preset = config.getPreset() != null ? config.getPreset().configValue() : "unknown";
            try {
                List<FetchedModel> fetched = fetcher.fetch(providerName, config);
                Instant now = clock.instant();
                List<ModelCatalogEntryRecord> records = new ArrayList<>(fetched.size());
                for (FetchedModel model : fetched) {
                    records.add(new ModelCatalogEntryRecord(
                            providerName,
                            model.modelId(),
                            model.displayName(),
                            model.contextLength(),
                            toJsonOrNull(model.inputModalities()),
                            toJsonOrNull(model.outputModalities()),
                            model.promptPricePerMillion(),
                            model.completionPricePerMillion(),
                            now));
                }
                ModelCatalogProviderRecord providerRecord = new ModelCatalogProviderRecord(
                        providerName, preset, "ok", records.size(), now, null);
                synchronized (dbWriteLock) {
                    jdbi.useTransaction(handle -> {
                        ModelCatalogRepository txRepo = handle.attach(ModelCatalogRepository.class);
                        txRepo.deleteEntriesByProvider(providerName);
                        if (!records.isEmpty()) {
                            txRepo.insertEntries(records);
                        }
                        txRepo.upsertProvider(providerRecord);
                    });
                }
                lastSuccessAtByProvider.put(providerName, now);
                lastErrorAttemptByProvider.remove(providerName);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                recordProviderFailure(providerName, preset, "Model catalog refresh interrupted");
            } catch (RuntimeException ex) {
                log.warn("Failed to refresh model catalog for provider '{}': {}", providerName, ex.getMessage());
                recordProviderFailure(providerName, preset, ex.getMessage());
            }
        } finally {
            synchronized (refreshLock) {
                inFlightByProvider.remove(providerName, future);
                future.complete(null);
            }
        }
    }

    private void recordProviderFailure(String providerName, String preset, String rawError) {
        Instant attemptAt = clock.instant();
        lastErrorAttemptByProvider.put(providerName, attemptAt);
        String errorMessage = (rawError == null || rawError.isBlank())
                ? "Model catalog refresh failed"
                : rawError.strip();
        if (errorMessage.length() > 500) {
            errorMessage = errorMessage.substring(0, 500) + "...";
        }
        final String finalError = errorMessage;
        synchronized (dbWriteLock) {
            jdbi.useTransaction(handle -> {
                ModelCatalogRepository txRepo = handle.attach(ModelCatalogRepository.class);
                ModelCatalogProviderRecord existing = txRepo.findProvider(providerName).orElse(null);
                int retainedCount = existing != null
                        ? existing.modelCount()
                        : txRepo.findEntriesByProvider(providerName).size();
                Instant retainedFetchedAt = existing != null ? existing.fetchedAt() : null;
                txRepo.upsertProvider(new ModelCatalogProviderRecord(
                        providerName, preset, "error", retainedCount, retainedFetchedAt, finalError));
            });
        }
    }

    private void pruneRemovedOrUnconfiguredProviders(Map<String, LlmProperties.ProviderConfig> liveProviders) {
        Set<String> toPrune = new LinkedHashSet<>();
        for (ModelCatalogProviderRecord row : repository.findAllProviders()) {
            LlmProperties.ProviderConfig cfg = liveProviders.get(row.providerName());
            if (!ModelCatalogFetcher.isEligible(cfg)) {
                toPrune.add(row.providerName());
            }
        }
        for (ModelCatalogEntryRecord entry : repository.findAllEntries()) {
            LlmProperties.ProviderConfig cfg = liveProviders.get(entry.providerName());
            if (!ModelCatalogFetcher.isEligible(cfg)) {
                toPrune.add(entry.providerName());
            }
        }
        if (toPrune.isEmpty()) {
            return;
        }
        synchronized (dbWriteLock) {
            jdbi.useTransaction(handle -> {
                ModelCatalogRepository txRepo = handle.attach(ModelCatalogRepository.class);
                for (String removed : toPrune) {
                    txRepo.deleteEntriesByProvider(removed);
                    txRepo.deleteProvider(removed);
                    lastSuccessAtByProvider.remove(removed);
                    lastErrorAttemptByProvider.remove(removed);
                }
            });
        }
    }

    private static void awaitBounded(List<CompletableFuture<Void>> futures, Duration timeout) {
        if (futures.isEmpty() || timeout.isZero() || timeout.isNegative()) {
            return;
        }
        CompletableFuture<Void> combined =
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
        try {
            combined.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ignored) {
            // Bounded wait elapsed; return whatever rows are cached with refreshing=true.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // Per-provider exceptions are handled inside runProviderRefresh.
        }
    }

    private static void awaitUnbounded(List<CompletableFuture<Void>> futures) {
        if (futures.isEmpty()) {
            return;
        }
        CompletableFuture<Void> combined =
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
        try {
            combined.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // Per-provider exceptions are handled inside runProviderRefresh.
        }
    }

    private static Map<String, ModelCatalogProviderRecord> indexProviders(
            List<ModelCatalogProviderRecord> records) {
        Map<String, ModelCatalogProviderRecord> byName = new LinkedHashMap<>();
        for (ModelCatalogProviderRecord record : records) {
            byName.put(record.providerName(), record);
        }
        return byName;
    }

    private List<ModelCatalogProviderStatus> buildProviderStatuses(
            Map<String, LlmProperties.ProviderConfig> liveProviders,
            Map<String, ModelCatalogProviderRecord> recordsByProvider) {
        List<ModelCatalogProviderStatus> statuses = new ArrayList<>(liveProviders.size());
        for (Map.Entry<String, LlmProperties.ProviderConfig> entry : liveProviders.entrySet()) {
            String name = entry.getKey();
            LlmProperties.ProviderConfig cfg = entry.getValue();
            String preset = (cfg != null && cfg.getPreset() != null)
                    ? cfg.getPreset().configValue()
                    : "unknown";
            boolean configured = ModelCatalogFetcher.isEligible(cfg);
            if (!configured) {
                statuses.add(new ModelCatalogProviderStatus(
                        name, preset, false, "unconfigured", 0, null, null));
                continue;
            }
            ModelCatalogProviderRecord row = recordsByProvider.get(name);
            if (row == null) {
                statuses.add(new ModelCatalogProviderStatus(
                        name, preset, true, "pending", 0, null, null));
            } else {
                statuses.add(new ModelCatalogProviderStatus(
                        name,
                        preset,
                        true,
                        row.status(),
                        row.modelCount(),
                        row.fetchedAt(),
                        row.errorMessage()));
            }
        }
        return List.copyOf(statuses);
    }

    private List<ModelCatalogEntryView> buildFilteredModels(
            Map<String, LlmProperties.ProviderConfig> liveProviders,
            String defaultProvider,
            List<ModelCatalogEntryRecord> cachedEntries,
            String normalizedQuery,
            ModelCapability requestedCapability,
            String providerFilter,
            int limit) {
        Map<String, CatalogCandidate> byProviderAndModel = new LinkedHashMap<>();
        Map<String, CatalogCandidate> byPolicyValue = new LinkedHashMap<>();

        for (ModelCatalogEntryRecord entry : cachedEntries) {
            LlmProperties.ProviderConfig cfg = liveProviders.get(entry.providerName());
            if (!ModelCatalogFetcher.isEligible(cfg)) {
                continue;
            }
            // ADR 0019 §3: match LlmRouter's exact bare vs <provider>: prefix rule.
            String policyValue = entry.providerName().equals(defaultProvider)
                    ? entry.modelId()
                    : entry.providerName() + ":" + entry.modelId();

            CatalogCandidate candidate = new CatalogCandidate(
                    policyValue,
                    entry.providerName(),
                    entry.modelId(),
                    entry.displayName(),
                    false,
                    entry.contextLength(),
                    parseJsonListOrNull(entry.inputModalitiesJson()),
                    parseJsonListOrNull(entry.outputModalitiesJson()),
                    entry.promptPricePerMillion(),
                    entry.completionPricePerMillion(),
                    null);
            byProviderAndModel.put(providerModelKey(entry.providerName(), entry.modelId()), candidate);
            byPolicyValue.put(policyValue, candidate);
        }

        enrichMissingMetadataAcrossProviders(byProviderAndModel, byPolicyValue);

        for (Map.Entry<String, LlmProperties.ModelRouteConfig> routeEntry :
                llmProperties.getModelRoutes().entrySet()) {
            String rawKey = routeEntry.getKey();
            if (rawKey == null || rawKey.isBlank()) {
                continue;
            }
            String routeKey = rawKey.trim();
            LlmProperties.ModelRouteConfig routeConfig = routeEntry.getValue();
            String routeProvider = (routeConfig != null
                            && routeConfig.getProvider() != null
                            && !routeConfig.getProvider().isBlank())
                    ? routeConfig.getProvider().trim()
                    : defaultProvider;
            if (!liveProviders.containsKey(routeProvider)) {
                continue;
            }
            String targetModel = (routeConfig != null
                            && routeConfig.getTargetModel() != null
                            && !routeConfig.getTargetModel().isBlank())
                    ? routeConfig.getTargetModel().trim()
                    : routeKey;

            CatalogCandidate targetCached =
                    byProviderAndModel.get(providerModelKey(routeProvider, targetModel));
            List<String> inputModalities = targetCached != null ? targetCached.inputModalities() : null;
            Boolean explicitSupportsVision = routeConfig != null ? routeConfig.getSupportsVision() : null;
            if (Boolean.FALSE.equals(explicitSupportsVision) && inputModalities != null) {
                inputModalities = stripVisionModality(inputModalities);
            }

            CatalogCandidate aliasCandidate = new CatalogCandidate(
                    routeKey,
                    routeProvider,
                    targetModel,
                    targetCached != null ? targetCached.displayName() : null,
                    true,
                    targetCached != null ? targetCached.contextLength() : null,
                    inputModalities,
                    targetCached != null ? targetCached.outputModalities() : null,
                    targetCached != null ? targetCached.promptPricePerMillion() : null,
                    targetCached != null ? targetCached.completionPricePerMillion() : null,
                    explicitSupportsVision);
            byPolicyValue.put(routeKey, aliasCandidate);
        }

        String[] queryTokens = normalizedQuery == null ? new String[0] : normalizedQuery.split("\\s+");
        List<RankedCandidate> matched = new ArrayList<>();
        for (CatalogCandidate candidate : byPolicyValue.values()) {
            if (providerFilter != null && !candidate.provider().equals(providerFilter)) {
                continue;
            }
            CapabilityMatch capabilityMatch = evaluateCapability(candidate, requestedCapability);
            // ADR 0019 §4 (amended): when capability is requested, require confirmed support
            // (after cross-provider metadata enrichment); omitting capability returns all models.
            if (requestedCapability != null && capabilityMatch != CapabilityMatch.SUPPORTED) {
                continue;
            }
            int queryRank = computeQueryMatchRank(candidate, normalizedQuery, queryTokens);
            if (queryRank < 0) {
                continue;
            }
            int capabilityRank = (requestedCapability != null && capabilityMatch == CapabilityMatch.SUPPORTED) ? 0
                    : (requestedCapability != null ? 1 : 0);
            matched.add(new RankedCandidate(
                    new ModelCatalogEntryView(
                            candidate.policyValue(),
                            candidate.provider(),
                            candidate.modelId(),
                            candidate.displayName(),
                            candidate.isRouteAlias(),
                            candidate.contextLength(),
                            candidate.inputModalities(),
                            candidate.outputModalities(),
                            candidate.promptPricePerMillion(),
                            candidate.completionPricePerMillion(),
                            capabilityMatch.wireValue()),
                    capabilityRank,
                    queryRank,
                    candidate.isRouteAlias() ? 0 : 1,
                    candidate.provider().equals(defaultProvider) ? 0 : 1));
        }

        matched.sort(Comparator.comparingInt(RankedCandidate::capabilityRank)
                .thenComparingInt(RankedCandidate::queryRank)
                .thenComparingInt(RankedCandidate::aliasRank)
                .thenComparingInt(RankedCandidate::defaultProviderRank)
                .thenComparing(r -> r.view().policyValue(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(r -> r.view().policyValue()));

        int resultCount = Math.min(matched.size(), limit);
        List<ModelCatalogEntryView> results = new ArrayList<>(resultCount);
        for (int i = 0; i < resultCount; i++) {
            results.add(matched.get(i).view());
        }
        return List.copyOf(results);
    }

    private static CapabilityMatch evaluateCapability(
            CatalogCandidate candidate, ModelCapability requestedCapability) {
        if (requestedCapability == null) {
            if (candidate.inputModalities() != null
                    || Boolean.TRUE.equals(candidate.explicitSupportsVision())) {
                return CapabilityMatch.SUPPORTED;
            }
            return CapabilityMatch.UNKNOWN;
        }
        if (requestedCapability == ModelCapability.VISION && candidate.explicitSupportsVision() != null) {
            return candidate.explicitSupportsVision()
                    ? CapabilityMatch.SUPPORTED
                    : CapabilityMatch.UNSUPPORTED;
        }
        List<String> modalities = candidate.inputModalities();
        if (modalities == null || modalities.isEmpty()) {
            return CapabilityMatch.UNKNOWN;
        }
        return supportsModality(modalities, requestedCapability)
                ? CapabilityMatch.SUPPORTED
                : CapabilityMatch.UNSUPPORTED;
    }

    private static boolean supportsModality(List<String> modalities, ModelCapability capability) {
        return switch (capability) {
            case VISION -> modalities.contains("image") || modalities.contains("vision");
            case AUDIO -> modalities.contains("audio");
            case TEXT -> modalities.contains("text");
        };
    }

    private static int computeQueryMatchRank(
            CatalogCandidate candidate, String normalizedQuery, String[] tokens) {
        if (normalizedQuery == null) {
            return 0;
        }
        String policyLower = candidate.policyValue().toLowerCase(Locale.ROOT);
        String modelIdLower = candidate.modelId().toLowerCase(Locale.ROOT);
        String displayLower = candidate.displayName() == null
                ? ""
                : candidate.displayName().toLowerCase(Locale.ROOT);
        String providerLower = candidate.provider().toLowerCase(Locale.ROOT);

        if (policyLower.equals(normalizedQuery)
                || modelIdLower.equals(normalizedQuery)
                || displayLower.equals(normalizedQuery)) {
            return 0;
        }
        if (policyLower.startsWith(normalizedQuery)
                || modelIdLower.startsWith(normalizedQuery)
                || displayLower.startsWith(normalizedQuery)
                || slugLeafStartsWith(modelIdLower, normalizedQuery)) {
            return 1;
        }
        if (policyLower.contains(normalizedQuery)
                || modelIdLower.contains(normalizedQuery)
                || displayLower.contains(normalizedQuery)
                || providerLower.contains(normalizedQuery)) {
            return 2;
        }
        if (tokens.length > 1) {
            String combined = policyLower + " " + modelIdLower + " " + displayLower + " " + providerLower;
            for (String token : tokens) {
                if (!combined.contains(token)) {
                    return -1;
                }
            }
            return 3;
        }
        return -1;
    }

    /**
     * Enriches cached entries that lack non-pricing metadata ({@code displayName},
     * {@code contextLength}, {@code inputModalities}, {@code outputModalities}) by
     * cross-referencing other providers' cached entries (exact {@code model_id} first, then
     * strict {@code <vendor>/<leaf> <-> <leaf>} suffix match). Existing partial metadata on
     * an entry is never overwritten, and pricing remains strictly provider-specific (ADR 0019 §3).
     */
    private static void enrichMissingMetadataAcrossProviders(
            Map<String, CatalogCandidate> byProviderAndModel,
            Map<String, CatalogCandidate> byPolicyValue) {
        if (byProviderAndModel.size() < 2) {
            return;
        }
        Map<String, List<CatalogCandidate>> exactIndex = new LinkedHashMap<>();
        Map<String, List<CatalogCandidate>> vendorLeafIndex = new LinkedHashMap<>();
        Map<String, List<CatalogCandidate>> bareLeafIndex = new LinkedHashMap<>();

        for (CatalogCandidate c : byProviderAndModel.values()) {
            String lower = c.modelId().toLowerCase(Locale.ROOT);
            exactIndex.computeIfAbsent(lower, ignored -> new ArrayList<>()).add(c);
            String vendorLeaf = extractStrictVendorLeaf(lower);
            if (vendorLeaf != null) {
                vendorLeafIndex.computeIfAbsent(vendorLeaf, ignored -> new ArrayList<>()).add(c);
            } else if (lower.indexOf('/') < 0) {
                bareLeafIndex.computeIfAbsent(lower, ignored -> new ArrayList<>()).add(c);
            }
        }

        for (Map.Entry<String, CatalogCandidate> entry : byProviderAndModel.entrySet()) {
            CatalogCandidate c = entry.getValue();
            if (c.displayName() != null
                    && c.contextLength() != null
                    && c.inputModalities() != null
                    && c.outputModalities() != null) {
                continue;
            }
            String lower = c.modelId().toLowerCase(Locale.ROOT);
            List<CatalogCandidate> exactPeers = filterOtherProviders(exactIndex.get(lower), c.provider());
            String vendorLeaf = extractStrictVendorLeaf(lower);
            List<CatalogCandidate> suffixPeers = vendorLeaf != null
                    ? filterOtherProviders(bareLeafIndex.get(vendorLeaf), c.provider())
                    : (lower.indexOf('/') < 0
                            ? filterOtherProviders(vendorLeafIndex.get(lower), c.provider())
                            : List.of());

            if (exactPeers.isEmpty() && suffixPeers.isEmpty()) {
                continue;
            }

            String displayName = c.displayName();
            if (displayName == null) {
                displayName = pickUnanimous(exactPeers, CatalogCandidate::displayName);
                if (displayName == null) {
                    displayName = pickUnanimous(suffixPeers, CatalogCandidate::displayName);
                }
            }

            Integer contextLength = c.contextLength();
            if (contextLength == null) {
                contextLength = pickUnanimous(exactPeers, CatalogCandidate::contextLength);
                if (contextLength == null) {
                    contextLength = pickUnanimous(suffixPeers, CatalogCandidate::contextLength);
                }
            }

            List<String> inputModalities = c.inputModalities();
            if (inputModalities == null) {
                inputModalities = pickUnanimousModalities(exactPeers, CatalogCandidate::inputModalities);
                if (inputModalities == null) {
                    inputModalities = pickUnanimousModalities(suffixPeers, CatalogCandidate::inputModalities);
                }
            }

            List<String> outputModalities = c.outputModalities();
            if (outputModalities == null) {
                outputModalities = pickUnanimousModalities(exactPeers, CatalogCandidate::outputModalities);
                if (outputModalities == null) {
                    outputModalities = pickUnanimousModalities(suffixPeers, CatalogCandidate::outputModalities);
                }
            }

            if (Objects.equals(displayName, c.displayName())
                    && Objects.equals(contextLength, c.contextLength())
                    && Objects.equals(inputModalities, c.inputModalities())
                    && Objects.equals(outputModalities, c.outputModalities())) {
                continue;
            }

            CatalogCandidate enriched = new CatalogCandidate(
                    c.policyValue(),
                    c.provider(),
                    c.modelId(),
                    displayName,
                    c.isRouteAlias(),
                    contextLength,
                    inputModalities,
                    outputModalities,
                    c.promptPricePerMillion(),
                    c.completionPricePerMillion(),
                    c.explicitSupportsVision());
            entry.setValue(enriched);
            byPolicyValue.put(enriched.policyValue(), enriched);
        }
    }

    private static String extractStrictVendorLeaf(String modelIdLower) {
        int slash = modelIdLower.indexOf('/');
        if (slash <= 0 || slash >= modelIdLower.length() - 1) {
            return null;
        }
        if (modelIdLower.indexOf('/', slash + 1) >= 0) {
            return null;
        }
        return modelIdLower.substring(slash + 1);
    }

    private static List<CatalogCandidate> filterOtherProviders(
            List<CatalogCandidate> candidates, String selfProvider) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<CatalogCandidate> others = new ArrayList<>(candidates.size());
        for (CatalogCandidate candidate : candidates) {
            if (!candidate.provider().equals(selfProvider)) {
                others.add(candidate);
            }
        }
        return others;
    }

    private static <T> T pickUnanimous(
            List<CatalogCandidate> peers, java.util.function.Function<CatalogCandidate, T> extractor) {
        T found = null;
        for (CatalogCandidate peer : peers) {
            T val = extractor.apply(peer);
            if (val == null) {
                continue;
            }
            if (found == null) {
                found = val;
            } else if (!found.equals(val)) {
                return null;
            }
        }
        return found;
    }

    private static List<String> pickUnanimousModalities(
            List<CatalogCandidate> peers,
            java.util.function.Function<CatalogCandidate, List<String>> extractor) {
        List<String> found = null;
        Set<String> foundSet = null;
        for (CatalogCandidate peer : peers) {
            List<String> val = extractor.apply(peer);
            if (val == null || val.isEmpty()) {
                continue;
            }
            Set<String> valSet = Set.copyOf(val);
            if (found == null) {
                found = val;
                foundSet = valSet;
            } else if (!foundSet.equals(valSet)) {
                return null;
            }
        }
        return found;
    }

    private static boolean slugLeafStartsWith(String modelIdLower, String query) {
        int slash = modelIdLower.indexOf('/');
        return slash >= 0 && slash + 1 < modelIdLower.length()
                && modelIdLower.substring(slash + 1).startsWith(query);
    }

    private static List<String> stripVisionModality(List<String> modalities) {
        List<String> filtered = new ArrayList<>(modalities.size());
        for (String m : modalities) {
            if (!"image".equals(m) && !"vision".equals(m)) {
                filtered.add(m);
            }
        }
        return filtered.isEmpty() ? null : List.copyOf(filtered);
    }

    private static String normalizeFilter(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String providerModelKey(String providerName, String modelId) {
        return providerName + "\u0000" + modelId;
    }

    private String toJsonOrNull(List<String> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        try {
            return jsonMapper.writeValueAsString(list);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private List<String> parseJsonListOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            List<String> parsed = jsonMapper.readValue(json, STRING_LIST_TYPE);
            return (parsed == null || parsed.isEmpty()) ? null : List.copyOf(parsed);
        } catch (JacksonException ex) {
            return null;
        }
    }

    public enum ModelCapability {
        VISION("vision"),
        AUDIO("audio"),
        TEXT("text");

        private final String wireValue;

        ModelCapability(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }

        public static ModelCapability parseOptional(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (ModelCapability cap : values()) {
                if (cap.wireValue.equals(normalized)) {
                    return cap;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid capability '" + raw + "' (expected vision, audio, or text)");
        }
    }

    private enum CapabilityMatch {
        SUPPORTED("supported"),
        UNKNOWN("unknown"),
        UNSUPPORTED("unsupported");

        private final String wireValue;

        CapabilityMatch(String wireValue) {
            this.wireValue = wireValue;
        }

        String wireValue() {
            return wireValue;
        }
    }

    private record CatalogCandidate(
            String policyValue,
            String provider,
            String modelId,
            String displayName,
            boolean isRouteAlias,
            Integer contextLength,
            List<String> inputModalities,
            List<String> outputModalities,
            Double promptPricePerMillion,
            Double completionPricePerMillion,
            Boolean explicitSupportsVision) {}

    private record RankedCandidate(
            ModelCatalogEntryView view,
            int capabilityRank,
            int queryRank,
            int aliasRank,
            int defaultProviderRank) {}

    public record ModelCatalogResponse(
            @JsonProperty("default_provider") String defaultProvider,
            @JsonProperty("refreshing") boolean refreshing,
            @JsonProperty("providers") List<ModelCatalogProviderStatus> providers,
            @JsonProperty("models") List<ModelCatalogEntryView> models) {

        public ModelCatalogResponse {
            providers = providers == null ? List.of() : List.copyOf(providers);
            models = models == null ? List.of() : List.copyOf(models);
        }
    }

    public record ModelCatalogProviderStatus(
            @JsonProperty("provider") String provider,
            @JsonProperty("preset") String preset,
            @JsonProperty("configured") boolean configured,
            @JsonProperty("status") String status,
            @JsonProperty("model_count") int modelCount,
            @JsonProperty("fetched_at") Instant fetchedAt,
            @JsonProperty("error") String error) {}

    public record ModelCatalogEntryView(
            @JsonProperty("policy_value") String policyValue,
            @JsonProperty("provider") String provider,
            @JsonProperty("model_id") String modelId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("is_route_alias") boolean isRouteAlias,
            @JsonProperty("context_length") Integer contextLength,
            @JsonProperty("input_modalities") List<String> inputModalities,
            @JsonProperty("output_modalities") List<String> outputModalities,
            @JsonProperty("prompt_price_per_million") Double promptPricePerMillion,
            @JsonProperty("completion_price_per_million") Double completionPricePerMillion,
            @JsonProperty("capability_match") String capabilityMatch) {

        public ModelCatalogEntryView {
            inputModalities = inputModalities == null ? null : List.copyOf(inputModalities);
            outputModalities = outputModalities == null ? null : List.copyOf(outputModalities);
        }
    }

    public record RefreshModelsResponse(
            @JsonProperty("providers") List<ModelCatalogProviderStatus> providers) {

        public RefreshModelsResponse {
            providers = providers == null ? List.of() : List.copyOf(providers);
        }
    }
}
