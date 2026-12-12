package com.impatient0.envoy.pacing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.PacingHistoryQuery;
import com.impatient0.envoy.mcp.PacingHistoryResponse;
import com.impatient0.envoy.mcp.PacingHistoryResponse.ChatPacingHistory;
import com.impatient0.envoy.mcp.PacingHistoryResponse.PacingMessage;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.pacing.PacingAutoFitService.AutoFitResult;
import com.impatient0.envoy.pacing.PacingAutoFitService.MacroState;
import com.impatient0.envoy.pacing.PacingAutoFitService.PacingMetrics;
import com.impatient0.envoy.pacing.PacingEcdfMath.EcdfPoint;
import com.impatient0.envoy.pacing.PacingEcdfMath.EcdfSeries;
import com.impatient0.envoy.pacing.PacingEcdfMath.QuantileSummary;
import com.impatient0.envoy.pacing.PacingMacroMapper.MacroProjection;
import com.impatient0.envoy.pacing.PacingSessionCleaner.CleanedPacingDataset;
import com.impatient0.envoy.pacing.PacingSufficiencyEvaluator.SufficiencyReport;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalog.Defaults.Focus;
import com.impatient0.envoy.policy.PolicyCatalog.PrimaryProfile;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideSchema.FieldSpec;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.PolicyYamlSerializer;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.ContactTrace;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceMessage;
import com.impatient0.envoy.simulator.OfflinePacingSimulator;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.PooledSimulationResult;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import com.impatient0.envoy.simulator.SimulationTrace;
import com.impatient0.envoy.simulator.SimulationTrace.ChatTrace;
import com.impatient0.envoy.simulator.SimulationTrace.ContactInfo;
import com.impatient0.envoy.simulator.SimulationTrace.ScenarioTrace;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Orchestrates privacy-safe {@code /mcp/ro} {@code get_pacing_history} sampling with a bounded
 * 5-minute TTL LRU in-memory cache, session-level {@code origin == "daemon"} exclusion,
 * non-persistent candidate override overlays, pooled multi-seed simulation, and preview-only
 * Auto-Fit (ADR 0008 §2–§4).
 */
public class PacingWorkbenchService {

    public static final int DEFAULT_LOOKBACK_DAYS = 90;
    public static final int DEFAULT_SIMULATE_POOL_SEEDS = 5;
    public static final int DEFAULT_AUTOFIT_POOL_SEEDS = PacingAutoFitService.DEFAULT_POOL_SEEDS;
    public static final int MAX_POOL_SEEDS = 16;
    public static final long DEFAULT_SEED = 42L;
    public static final double DEFAULT_LLM_LATENCY_SEC = 3.0;
    public static final int MAX_SAMPLED_CHATS = 25;
    public static final int MAX_MESSAGES_PER_CHAT_SINGLE = 2000;
    public static final int MAX_MESSAGES_PER_CHAT_POOLED = 1000;
    public static final int MAX_TOTAL_MESSAGES_POOLED = 25000;
    public static final int MAX_HISTORY_CACHE_ENTRIES = 16;
    public static final Duration HISTORY_CACHE_TTL = Duration.ofMinutes(5);
    private static final int MIN_CONFIGURED_GLOBAL_CHATS = 3;

    private final TgCadenceReadOnlyOperations readOnlyOps;
    private final TgCadenceMcpProperties cadenceProperties;
    private final PolicyCatalogProvider catalogProvider;
    private final PolicyLoader policyLoader;
    private final ContactSettingsService contactSettingsService;
    private final OfflinePacingSimulator simulator;
    private final PacingSessionCleaner sessionCleaner;
    private final PacingSufficiencyEvaluator sufficiencyEvaluator;
    private final PacingAutoFitService autoFitService;
    private final RunnerProperties runnerProperties;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Object cacheLock = new Object();
    private final Map<HistoryCacheKey, CachedHistorySnapshot> historyCache =
            new LinkedHashMap<>(MAX_HISTORY_CACHE_ENTRIES + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<HistoryCacheKey, CachedHistorySnapshot> eldest) {
                    return size() > MAX_HISTORY_CACHE_ENTRIES;
                }
            };

    public PacingWorkbenchService(
            TgCadenceReadOnlyOperations readOnlyOps,
            TgCadenceMcpProperties cadenceProperties,
            PolicyCatalogProvider catalogProvider,
            PolicyLoader policyLoader,
            ContactSettingsService contactSettingsService,
            OfflinePacingSimulator simulator,
            PacingSessionCleaner sessionCleaner,
            PacingSufficiencyEvaluator sufficiencyEvaluator,
            PacingAutoFitService autoFitService,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        this.readOnlyOps = readOnlyOps;
        this.cadenceProperties = cadenceProperties;
        this.catalogProvider = catalogProvider;
        this.policyLoader = policyLoader != null ? policyLoader : new PolicyLoader();
        this.contactSettingsService = contactSettingsService;
        this.simulator = simulator != null ? simulator : new OfflinePacingSimulator();
        this.sessionCleaner = sessionCleaner != null ? sessionCleaner : new PacingSessionCleaner();
        this.sufficiencyEvaluator = sufficiencyEvaluator != null
                ? sufficiencyEvaluator
                : new PacingSufficiencyEvaluator();
        this.autoFitService = autoFitService != null ? autoFitService : new PacingAutoFitService(this.simulator);
        this.runnerProperties = runnerProperties != null ? runnerProperties : new RunnerProperties();
        this.jsonMapper = jsonMapper != null ? jsonMapper : JsonMapper.builder().build();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public SimulateResult simulate(SimulateCommand cmd) {
        Objects.requireNonNull(cmd, "cmd must not be null");
        PreparedScope prepared = prepareScope(
                cmd.scopeType(),
                cmd.scopeKey(),
                cmd.lookbackDays(),
                cmd.candidateOverrides(),
                cmd.refreshHistory());

        long seed = cmd.seed() != null ? cmd.seed() : DEFAULT_SEED;
        int poolSeeds = normalizePoolSeeds(cmd.poolSeeds(), DEFAULT_SIMULATE_POOL_SEEDS);
        double llmLatencySec = normalizeLlmLatency(cmd.llmLatencySec());
        if (cmd.traceChatId() != null && cmd.traceChatId() <= 0) {
            throw new IllegalArgumentException("trace_chat_id must be a positive integer");
        }

        ZoneId zone = runnerProperties.resolvedZoneId();
        SimulationConfig simConfig = new SimulationConfig(
                llmLatencySec,
                seed,
                zone,
                null,
                OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                true,
                true,
                prepared.cleaned().interiorExcludedSpanMs(),
                PacingSessionCleaner.SESSION_IDLE_GAP_SEC);

        PooledSimulationResult pooled = simulator.simulatePooled(
                prepared.cleaned().cleanedDataset(),
                prepared.effectiveCatalog(),
                simConfig,
                poolSeeds);

        double[] humanDelays = prepared.cleaned().humanReplyDelaysSec();
        double[] simDelays = pooled.replyDelaysSec();
        double ks = PacingEcdfMath.ksDistance(simDelays, humanDelays);
        double w1 = PacingEcdfMath.log10Wasserstein1(simDelays, humanDelays);
        double loss = PacingEcdfMath.computeLoss(ks, w1, 0.0);

        SimulationTrace trace = null;
        if (cmd.includeTrace()) {
            SimulationTrace rawTrace = simulator.simulateWithTrace(
                    prepared.cleaned().cleanedDataset(),
                    prepared.effectiveCatalog(),
                    simConfig,
                    "mcp/ro",
                    "policies.yaml")
                    .trace();
            trace = filterTraceIfNeeded(rawTrace, cmd.traceChatId());
        }

        EcdfSeries ecdf = new EcdfSeries(
                PacingEcdfMath.ecdfPoints(humanDelays, PacingEcdfMath.DEFAULT_MAX_ECDF_POINTS),
                PacingEcdfMath.ecdfPoints(simDelays, PacingEcdfMath.DEFAULT_MAX_ECDF_POINTS));

        return new SimulateResult(
                prepared.scopeType(),
                prepared.canonicalKey(),
                prepared.lookbackDays(),
                seed,
                poolSeeds,
                prepared.sufficiency(),
                prepared.sampleSummary(),
                prepared.currentMacros(),
                PacingEcdfMath.quantiles(humanDelays),
                PacingEcdfMath.quantiles(simDelays),
                ks,
                w1,
                loss,
                pooled.simulatedTurns(),
                pooled.onlineDutyCycle(),
                new RegimeBreakdown(
                        pooled.inChatTurns(),
                        pooled.warmTurns(),
                        pooled.coldTurns(),
                        pooled.quietClampedTurns()),
                ecdf,
                trace);
    }

    public AutoFitOutcome autoFit(AutoFitCommand cmd) {
        Objects.requireNonNull(cmd, "cmd must not be null");
        PreparedScope prepared = prepareScope(
                cmd.scopeType(),
                cmd.scopeKey(),
                cmd.lookbackDays(),
                cmd.candidateOverrides(),
                cmd.refreshHistory());

        long seed = cmd.seed() != null ? cmd.seed() : DEFAULT_SEED;
        int poolSeeds = normalizePoolSeeds(cmd.poolSeeds(), DEFAULT_AUTOFIT_POOL_SEEDS);
        double llmLatencySec = normalizeLlmLatency(cmd.llmLatencySec());
        boolean fitFocus = Boolean.TRUE.equals(cmd.fitFocus());

        ZoneId zone = runnerProperties.resolvedZoneId();
        SimulationConfig simConfig = new SimulationConfig(
                llmLatencySec,
                seed,
                zone,
                null,
                OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                true,
                true,
                prepared.cleaned().interiorExcludedSpanMs(),
                PacingSessionCleaner.SESSION_IDLE_GAP_SEC);

        AutoFitResult fit = autoFitService.autoFit(
                prepared.scopeType(),
                prepared.canonicalKey(),
                prepared.effectiveCatalog(),
                prepared.targetChatTags(),
                prepared.cleaned().cleanedDataset(),
                prepared.cleaned().humanReplyDelaysSec(),
                simConfig,
                poolSeeds,
                fitFocus);

        double[] humanDelays = prepared.cleaned().humanReplyDelaysSec();
        EcdfSeries ecdfBefore = new EcdfSeries(
                PacingEcdfMath.ecdfPoints(humanDelays, PacingEcdfMath.DEFAULT_MAX_ECDF_POINTS),
                fit.beforeMetrics() != null
                        ? PacingEcdfMath.ecdfPoints(
                                simulator.simulatePooled(
                                                prepared.cleaned().cleanedDataset(),
                                                prepared.effectiveCatalog(),
                                                simConfig,
                                                poolSeeds)
                                        .replyDelaysSec(),
                                PacingEcdfMath.DEFAULT_MAX_ECDF_POINTS)
                        : List.of());

        return new AutoFitOutcome(
                prepared.scopeType(),
                prepared.canonicalKey(),
                prepared.lookbackDays(),
                seed,
                poolSeeds,
                prepared.scopeType() == ScopeType.CHAT ? fitFocus : true,
                prepared.sufficiency(),
                prepared.sampleSummary(),
                prepared.currentMacros(),
                fit.proposedOverrides(),
                fit.proposedMacros(),
                fit.baselineLoss(),
                fit.fittedLoss(),
                fit.evaluations(),
                fit.durationMs(),
                fit.converged(),
                toMetricsSummary(fit.beforeMetrics()),
                toMetricsSummary(fit.afterMetrics()),
                ecdfBefore,
                fit.ecdfAfter());
    }

    public int cacheSize() {
        synchronized (cacheLock) {
            return historyCache.size();
        }
    }

    public void clearCache() {
        synchronized (cacheLock) {
            historyCache.clear();
        }
    }

    private PreparedScope prepareScope(
            ScopeType scopeType,
            String rawScopeKey,
            Integer rawLookbackDays,
            Map<String, JsonNode> candidateOverrides,
            boolean refreshHistory) {
        if (catalogProvider == null || contactSettingsService == null) {
            throw new IllegalStateException("Pacing workbench dependencies are not available");
        }
        if (scopeType == null) {
            throw new IllegalArgumentException("scope_type is required");
        }
        if (scopeType == ScopeType.MODIFIER) {
            throw new IllegalArgumentException("Pacing workbench does not support scope_type 'modifier'");
        }
        ensureReadOnlyAvailable();

        Integer lookbackDays = normalizeLookbackDays(rawLookbackDays);
        PolicyCatalog liveCatalog = catalogProvider.current();
        String canonicalKey = PolicyOverrideSchema.validateScopeKey(scopeType, rawScopeKey, liveCatalog);

        PolicyCatalog effectiveCatalog = composeCandidateCatalog(
                scopeType, canonicalKey, candidateOverrides);

        CachedHistorySnapshot history = loadOrFetchHistory(
                scopeType, canonicalKey, lookbackDays, refreshHistory);

        CleanedPacingDataset cleaned = history.cleaned();
        int evalChats = scopeType == ScopeType.CHAT
                ? (cleaned.humanReplyDelaysSec().length > 0 ? 1 : 0)
                : cleaned.chatsWithCleanReplyPairs();
        SufficiencyReport sufficiency = sufficiencyEvaluator.evaluate(
                scopeType, evalChats, cleaned.humanReplyDelaysSec().length);

        SampleSummary sampleSummary = new SampleSummary(
                cleaned.cleanedDataset().contacts().size(),
                cleaned.chatsWithCleanHistory(),
                cleaned.chatsWithCleanReplyPairs(),
                cleaned.totalRawMessages(),
                cleaned.totalRetainedMessages(),
                cleaned.cleanHumanSessions(),
                cleaned.excludedDaemonSessions(),
                cleaned.excludedSpanMs(),
                cleaned.humanReplyDelaysSec().length,
                history.usedUntaggedFallback(),
                history.fallbackMessage(),
                history.truncated(),
                history.fetchedAt());

        List<String> targetChatTags = scopeType == ScopeType.CHAT
                ? contactSettingsService.getOrDefault(Long.parseLong(canonicalKey)).tags()
                : List.of();
        MacroState currentMacros = extractCurrentMacros(
                scopeType, canonicalKey, effectiveCatalog, targetChatTags);

        return new PreparedScope(
                scopeType,
                canonicalKey,
                lookbackDays,
                effectiveCatalog,
                cleaned,
                sufficiency,
                sampleSummary,
                currentMacros,
                targetChatTags);
    }

    private void ensureReadOnlyAvailable() {
        if (readOnlyOps == null) {
            throw new IllegalStateException(
                    "tg-cadence /mcp/ro client is not available");
        }
        if (readOnlyOps instanceof TgCadenceReadOnlyClient
                && cadenceProperties != null
                && !cadenceProperties.hasRoToken()) {
            throw new IllegalStateException(
                    "envoy.tg-cadence.ro-token (TG_CADENCE_RO_TOKEN) is not configured");
        }
    }

    private CachedHistorySnapshot loadOrFetchHistory(
            ScopeType scopeType, String canonicalKey, Integer lookbackDays, boolean refreshHistory) {
        HistoryCacheKey key = new HistoryCacheKey(scopeType, canonicalKey, lookbackDays);
        Instant now = clock.instant();
        if (!refreshHistory) {
            synchronized (cacheLock) {
                CachedHistorySnapshot existing = historyCache.get(key);
                if (existing != null) {
                    if (now.isBefore(existing.expiresAt())) {
                        return existing;
                    }
                    historyCache.remove(key);
                }
            }
        }

        CachedHistorySnapshot fetched = fetchAndCleanHistory(scopeType, canonicalKey, lookbackDays, now);
        synchronized (cacheLock) {
            historyCache.put(key, fetched);
        }
        return fetched;
    }

    private CachedHistorySnapshot fetchAndCleanHistory(
            ScopeType scopeType, String canonicalKey, Integer lookbackDays, Instant now) {
        Long since = lookbackDays == null
                ? null
                : Math.max(0L, now.minus(Duration.ofDays(lookbackDays)).getEpochSecond());

        PolicyCatalog liveCatalog = catalogProvider.current();
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(liveCatalog);

        return switch (scopeType) {
            case CHAT -> {
                long chatId = Long.parseLong(canonicalKey);
                ContactSettings settings = contactSettingsService.getOrDefault(chatId);
                PacingHistoryResponse response = readOnlyOps.getPacingHistory(
                        PacingHistoryQuery.forChat(chatId, since, null, MAX_MESSAGES_PER_CHAT_SINGLE));
                Map<Long, List<String>> tagsByChat = Map.of(chatId, settings.tags());
                TraceDataset raw = toTraceDataset(response, tagsByChat, List.of());
                CleanedPacingDataset cleaned = sessionCleaner.clean(raw);
                yield new CachedHistorySnapshot(
                        cleaned, false, null, response.truncated(), now, now.plus(HISTORY_CACHE_TTL));
            }
            case PRIMARY_PROFILE -> {
                List<ContactSettings> allSettings = contactSettingsService.listAll();
                Map<Long, ContactSettings> byId = indexSettings(allSettings);
                List<Long> matchingIds = allSettings.stream()
                        .filter(cs -> resolver.resolve(cs.chatId(), cs.tags()).primaryTag().equals(canonicalKey))
                        .sorted(Comparator.comparing(
                                        ContactSettings::updatedAt,
                                        Comparator.nullsLast(Comparator.reverseOrder()))
                                .thenComparingLong(ContactSettings::chatId))
                        .limit(PacingHistoryQuery.MAX_CHAT_IDS)
                        .map(ContactSettings::chatId)
                        .toList();
                if (matchingIds.isEmpty()) {
                    CleanedPacingDataset empty = sessionCleaner.clean(new TraceDataset(List.of(), 0, List.of()));
                    yield new CachedHistorySnapshot(
                            empty, false, null, false, now, now.plus(HISTORY_CACHE_TTL));
                }
                PacingHistoryResponse response = readOnlyOps.getPacingHistory(new PacingHistoryQuery(
                        matchingIds, since, null, MAX_SAMPLED_CHATS, MAX_MESSAGES_PER_CHAT_POOLED, MAX_TOTAL_MESSAGES_POOLED));
                Map<Long, List<String>> tagsByChat = new LinkedHashMap<>();
                for (ChatPacingHistory chat : response.chats()) {
                    ContactSettings cs = byId.get(chat.chatId());
                    tagsByChat.put(chat.chatId(), cs != null ? cs.tags() : List.of(canonicalKey));
                }
                TraceDataset raw = toTraceDataset(response, tagsByChat, List.of());
                CleanedPacingDataset cleaned = sessionCleaner.clean(raw);
                yield new CachedHistorySnapshot(
                        cleaned, false, null, response.truncated(), now, now.plus(HISTORY_CACHE_TTL));
            }
            case DEFAULTS -> {
                List<ContactSettings> allSettings = contactSettingsService.listAll();
                Map<Long, ContactSettings> byId = indexSettings(allSettings);
                List<Long> configuredIds = allSettings.stream()
                        .filter(cs -> !PolicyCatalog.UNTAGGED_PROFILE.equals(
                                resolver.resolve(cs.chatId(), cs.tags()).primaryTag()))
                        .sorted(Comparator.comparing(
                                        ContactSettings::updatedAt,
                                        Comparator.nullsLast(Comparator.reverseOrder()))
                                .thenComparingLong(ContactSettings::chatId))
                        .limit(PacingHistoryQuery.MAX_CHAT_IDS)
                        .map(ContactSettings::chatId)
                        .toList();

                if (!configuredIds.isEmpty()) {
                    PacingHistoryResponse configuredResp = readOnlyOps.getPacingHistory(new PacingHistoryQuery(
                            configuredIds,
                            since,
                            null,
                            MAX_SAMPLED_CHATS,
                            MAX_MESSAGES_PER_CHAT_POOLED,
                            MAX_TOTAL_MESSAGES_POOLED));
                    Map<Long, List<String>> tagsByChat = new LinkedHashMap<>();
                    for (ChatPacingHistory chat : configuredResp.chats()) {
                        ContactSettings cs = byId.get(chat.chatId());
                        tagsByChat.put(chat.chatId(), cs != null ? cs.tags() : List.of("friend"));
                    }
                    CleanedPacingDataset cleaned = sessionCleaner.clean(
                            toTraceDataset(configuredResp, tagsByChat, List.of()));
                    if (cleaned.chatsWithCleanReplyPairs() >= MIN_CONFIGURED_GLOBAL_CHATS) {
                        yield new CachedHistorySnapshot(
                                cleaned, false, null, configuredResp.truncated(), now, now.plus(HISTORY_CACHE_TTL));
                    }
                }

                // ADR 0008 §2: Fewer than 3 configured chats with clean history -> fall back to connector-wide
                // get_pacing_history(chat_ids=null, max_chats=25) with 'friend' pickup_curve for untagged chats.
                PacingHistoryResponse fallbackResp = readOnlyOps.getPacingHistory(PacingHistoryQuery.recentChats(
                        since, null, MAX_SAMPLED_CHATS, MAX_MESSAGES_PER_CHAT_POOLED, MAX_TOTAL_MESSAGES_POOLED));
                Map<Long, List<String>> fallbackTags = new LinkedHashMap<>();
                for (ChatPacingHistory chat : fallbackResp.chats()) {
                    ContactSettings cs = byId.get(chat.chatId());
                    if (cs != null && !PolicyCatalog.UNTAGGED_PROFILE.equals(
                            resolver.resolve(cs.chatId(), cs.tags()).primaryTag())) {
                        fallbackTags.put(chat.chatId(), cs.tags());
                    } else {
                        fallbackTags.put(chat.chatId(), List.of("friend"));
                    }
                }
                CleanedPacingDataset fallbackCleaned = sessionCleaner.clean(
                        toTraceDataset(fallbackResp, fallbackTags, List.of()));
                String fallbackMsg = "Fewer than 3 configured chats had clean human history; "
                        + "sampled up to 25 recent chats using 'friend' baseline pickup curve for untagged chats.";
                yield new CachedHistorySnapshot(
                        fallbackCleaned,
                        true,
                        fallbackMsg,
                        fallbackResp.truncated(),
                        now,
                        now.plus(HISTORY_CACHE_TTL));
            }
            case MODIFIER -> throw new IllegalArgumentException(
                    "Pacing workbench does not support scope_type 'modifier'");
        };
    }

    private PolicyCatalog composeCandidateCatalog(
            ScopeType scopeType, String canonicalKey, Map<String, JsonNode> candidateOverrides) {
        if (candidateOverrides == null || candidateOverrides.isEmpty()) {
            return catalogProvider.current();
        }
        Map<String, JsonNode> setFields = new LinkedHashMap<>();
        Set<String> clearFields = new LinkedHashSet<>();
        for (Map.Entry<String, JsonNode> entry : candidateOverrides.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isNull()) {
                clearFields.add(entry.getKey());
            } else {
                setFields.put(entry.getKey(), entry.getValue());
            }
        }
        if (catalogProvider instanceof CompositePolicyCatalogProvider composite) {
            return composite.previewWithCandidateOverrides(scopeType, canonicalKey, setFields, clearFields);
        }

        // StaticPolicyCatalogProvider fallback (used in standalone unit tests without SQLite).
        PolicyCatalog current = catalogProvider.current();
        PolicyYamlSerializer serializer = new PolicyYamlSerializer();
        ObjectNode tree = policyLoader.parseYamlTree(serializer.toYaml(current));
        for (String clearPath : clearFields) {
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(scopeType, clearPath);
            removeNestedLeaf(tree, scopeType, canonicalKey, spec.fieldPath());
        }
        for (Map.Entry<String, JsonNode> entry : setFields.entrySet()) {
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(scopeType, entry.getKey());
            JsonNode normalized = PolicyOverrideSchema.validateAndNormalizeValue(spec, entry.getValue(), jsonMapper);
            PolicyOverrideSchema.setNestedLeaf(tree, scopeType, canonicalKey, spec.fieldPath(), normalized);
        }
        return policyLoader.loadTree(tree);
    }

    private static void removeNestedLeaf(
            ObjectNode root, ScopeType scopeType, String scopeKey, String fieldPath) {
        JsonNode scopeNode = switch (scopeType) {
            case DEFAULTS -> root.get(ScopeType.DEFAULTS.yamlRootSection());
            case PRIMARY_PROFILE, MODIFIER, CHAT -> {
                JsonNode section = root.get(scopeType.yamlRootSection());
                yield (section == null || !section.isObject()) ? null : section.get(scopeKey);
            }
        };
        if (!(scopeNode instanceof ObjectNode cursor)) {
            return;
        }
        String[] segments = fieldPath.split("\\.");
        for (int i = 0; i < segments.length - 1; i++) {
            JsonNode child = cursor.get(segments[i]);
            if (!(child instanceof ObjectNode childObj)) {
                return;
            }
            cursor = childObj;
        }
        cursor.remove(segments[segments.length - 1]);
    }

    private static TraceDataset toTraceDataset(
            PacingHistoryResponse response,
            Map<Long, List<String>> tagsByChat,
            List<String> defaultTags) {
        List<ContactTrace> contacts = new ArrayList<>(response.chats().size());
        int totalMessages = 0;
        for (ChatPacingHistory chat : response.chats()) {
            List<TraceMessage> messages = new ArrayList<>(chat.messages().size());
            for (PacingMessage msg : chat.messages()) {
                messages.add(TraceMessage.metadataOnly(
                        chat.chatId(),
                        msg.msgId(),
                        msg.isOutgoing(),
                        msg.origin(),
                        msg.timestamp(),
                        msg.charLen(),
                        msg.endsWithQuestion()));
            }
            totalMessages += messages.size();
            List<String> tags = tagsByChat.getOrDefault(chat.chatId(), defaultTags);
            String displayName = (chat.displayName() == null || chat.displayName().isBlank())
                    ? String.valueOf(chat.chatId())
                    : chat.displayName();
            contacts.add(new ContactTrace(chat.chatId(), displayName, tags, null, messages));
        }
        return new TraceDataset(contacts, totalMessages, List.of());
    }

    private static Map<Long, ContactSettings> indexSettings(List<ContactSettings> list) {
        Map<Long, ContactSettings> map = new LinkedHashMap<>();
        for (ContactSettings cs : list) {
            map.put(cs.chatId(), cs);
        }
        return map;
    }

    private static MacroState extractCurrentMacros(
            ScopeType scopeType, String canonicalKey, PolicyCatalog catalog, List<String> contactTags) {
        return switch (scopeType) {
            case DEFAULTS -> {
                MacroProjection proj = PacingMacroMapper.fromFocus(catalog.defaults().focus());
                yield new MacroState(proj.engagement(), proj.eagerness(), proj.customRawMix(), null, null);
            }
            case PRIMARY_PROFILE -> {
                PrimaryProfile profile = catalog.primaryProfiles().get(canonicalKey);
                Focus effectiveFocus = catalog.defaults().focus().applyPatch(profile.focus());
                MacroProjection proj = PacingMacroMapper.fromFocus(effectiveFocus);
                yield new MacroState(
                        proj.engagement(),
                        proj.eagerness(),
                        proj.customRawMix(),
                        profile.pickupCurve().minDelay().toMillis() / 1000.0,
                        profile.pickupCurve().maxDelay().toMillis() / 1000.0);
            }
            case CHAT -> {
                long chatId = Long.parseLong(canonicalKey);
                ResolvedPolicy resolved = PolicyResolver.forStaticCatalog(catalog).resolve(chatId, contactTags);
                MacroProjection proj = PacingMacroMapper.fromFocus(resolved.focus());
                yield new MacroState(
                        proj.engagement(),
                        proj.eagerness(),
                        proj.customRawMix(),
                        resolved.pickupCurve().minDelay().toMillis() / 1000.0,
                        resolved.pickupCurve().maxDelay().toMillis() / 1000.0);
            }
            case MODIFIER -> throw new IllegalArgumentException(
                    "Pacing workbench does not support scope_type 'modifier'");
        };
    }

    private static SimulationTrace filterTraceIfNeeded(SimulationTrace trace, Long traceChatId) {
        if (trace == null || traceChatId == null) {
            return trace;
        }
        long target = traceChatId;
        List<ContactInfo> filteredContacts = trace.contacts().stream()
                .filter(c -> c.chatId() == target)
                .toList();
        List<ScenarioTrace> filteredScenarios = trace.scenarios().stream()
                .map(sc -> {
                    List<ChatTrace> filteredChats = sc.chats().stream()
                            .filter(ch -> ch.chatId() == target)
                            .toList();
                    return new ScenarioTrace(sc.label(), sc.simulatedTurns(), sc.onlineDutyCycle(), filteredChats);
                })
                .toList();
        return new SimulationTrace(
                trace.dbPath(),
                trace.policiesPath(),
                trace.timezone(),
                trace.seed(),
                trace.llmLatencySec(),
                trace.focusHalfLifeSec(),
                trace.defaultPatience(),
                trace.observationStartMs(),
                trace.observationEndMs(),
                filteredContacts,
                filteredScenarios);
    }

    private static Integer normalizeLookbackDays(Integer raw) {
        if (raw == null || raw == 0) {
            return null;
        }
        if (raw < 0) {
            throw new IllegalArgumentException("lookback_days must be >= 0");
        }
        return raw;
    }

    private static int normalizePoolSeeds(Integer raw, int defaultVal) {
        if (raw == null) {
            return defaultVal;
        }
        if (raw < 1 || raw > MAX_POOL_SEEDS) {
            throw new IllegalArgumentException("pool_seeds must be in [1, " + MAX_POOL_SEEDS + "]");
        }
        return raw;
    }

    private static double normalizeLlmLatency(Double raw) {
        if (raw == null) {
            return DEFAULT_LLM_LATENCY_SEC;
        }
        if (!Double.isFinite(raw) || raw < 0.0) {
            throw new IllegalArgumentException("llm_latency_sec must be finite and >= 0");
        }
        return raw;
    }

    private static MetricsSummary toMetricsSummary(PacingMetrics metrics) {
        return new MetricsSummary(
                metrics.simulatedTurns(),
                metrics.simulatedQuantiles(),
                metrics.ksDistance(),
                metrics.log10Wasserstein1(),
                metrics.loss(),
                metrics.onlineDutyCycle(),
                new RegimeBreakdown(
                        metrics.inChatTurns(),
                        metrics.warmTurns(),
                        metrics.coldTurns(),
                        metrics.quietClampedTurns()));
    }

    private record HistoryCacheKey(ScopeType scopeType, String scopeKey, Integer lookbackDays) {}

    private record CachedHistorySnapshot(
            CleanedPacingDataset cleaned,
            boolean usedUntaggedFallback,
            String fallbackMessage,
            boolean truncated,
            Instant fetchedAt,
            Instant expiresAt) {}

    private record PreparedScope(
            ScopeType scopeType,
            String canonicalKey,
            Integer lookbackDays,
            PolicyCatalog effectiveCatalog,
            CleanedPacingDataset cleaned,
            SufficiencyReport sufficiency,
            SampleSummary sampleSummary,
            MacroState currentMacros,
            List<String> targetChatTags) {}

    public record SimulateCommand(
            ScopeType scopeType,
            String scopeKey,
            Integer lookbackDays,
            Long seed,
            Integer poolSeeds,
            Double llmLatencySec,
            Map<String, JsonNode> candidateOverrides,
            boolean includeTrace,
            Long traceChatId,
            boolean refreshHistory) {}

    public record AutoFitCommand(
            ScopeType scopeType,
            String scopeKey,
            Integer lookbackDays,
            Long seed,
            Integer poolSeeds,
            Double llmLatencySec,
            Map<String, JsonNode> candidateOverrides,
            Boolean fitFocus,
            boolean refreshHistory) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SampleSummary(
            @JsonProperty("sampled_chats") int sampledChats,
            @JsonProperty("chats_with_clean_history") int chatsWithCleanHistory,
            @JsonProperty("chats_with_clean_pairs") int chatsWithCleanPairs,
            @JsonProperty("raw_messages") int rawMessages,
            @JsonProperty("retained_messages") int retainedMessages,
            @JsonProperty("clean_human_sessions") int cleanHumanSessions,
            @JsonProperty("excluded_daemon_sessions") int excludedDaemonSessions,
            @JsonProperty("excluded_span_ms") long excludedSpanMs,
            @JsonProperty("clean_reply_pairs") int cleanReplyPairs,
            @JsonProperty("used_untagged_fallback") boolean usedUntaggedFallback,
            @JsonProperty("fallback_message") String fallbackMessage,
            @JsonProperty("truncated") boolean truncated,
            @JsonProperty("fetched_at") Instant fetchedAt) {}

    public record RegimeBreakdown(
            @JsonProperty("in_chat") int inChat,
            @JsonProperty("warm") int warm,
            @JsonProperty("cold") int cold,
            @JsonProperty("quiet_clamped") int quietClamped) {}

    public record MetricsSummary(
            @JsonProperty("simulated_turns") int simulatedTurns,
            @JsonProperty("simulated_quantiles") QuantileSummary simulatedQuantiles,
            @JsonProperty("ks_distance") double ksDistance,
            @JsonProperty("log10_wasserstein1") double log10Wasserstein1,
            @JsonProperty("loss") double loss,
            @JsonProperty("online_duty_cycle") double onlineDutyCycle,
            @JsonProperty("regime_breakdown") RegimeBreakdown regimeBreakdown) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SimulateResult(
            @JsonProperty("scope_type") ScopeType scopeType,
            @JsonProperty("scope_key") String scopeKey,
            @JsonProperty("lookback_days") Integer lookbackDays,
            @JsonProperty("seed") long seed,
            @JsonProperty("pool_seeds") int poolSeeds,
            @JsonProperty("sufficiency") SufficiencyReport sufficiency,
            @JsonProperty("sample_summary") SampleSummary sampleSummary,
            @JsonProperty("current_macros") MacroState currentMacros,
            @JsonProperty("human_quantiles") QuantileSummary humanQuantiles,
            @JsonProperty("simulated_quantiles") QuantileSummary simulatedQuantiles,
            @JsonProperty("ks_distance") double ksDistance,
            @JsonProperty("log10_wasserstein1") double log10Wasserstein1,
            @JsonProperty("loss") double loss,
            @JsonProperty("simulated_turns") int simulatedTurns,
            @JsonProperty("online_duty_cycle") double onlineDutyCycle,
            @JsonProperty("regime_breakdown") RegimeBreakdown regimeBreakdown,
            @JsonProperty("ecdf") EcdfSeries ecdf,
            @JsonProperty("trace") SimulationTrace trace) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AutoFitOutcome(
            @JsonProperty("scope_type") ScopeType scopeType,
            @JsonProperty("scope_key") String scopeKey,
            @JsonProperty("lookback_days") Integer lookbackDays,
            @JsonProperty("seed") long seed,
            @JsonProperty("pool_seeds") int poolSeeds,
            @JsonProperty("fit_focus") boolean fitFocus,
            @JsonProperty("sufficiency") SufficiencyReport sufficiency,
            @JsonProperty("sample_summary") SampleSummary sampleSummary,
            @JsonProperty("current_macros") MacroState currentMacros,
            @JsonProperty("proposed_overrides") Map<String, Object> proposedOverrides,
            @JsonProperty("proposed_macros") MacroState proposedMacros,
            @JsonProperty("baseline_loss") double baselineLoss,
            @JsonProperty("fitted_loss") double fittedLoss,
            @JsonProperty("evaluations") int evaluations,
            @JsonProperty("duration_ms") long durationMs,
            @JsonProperty("converged") boolean converged,
            @JsonProperty("before_metrics") MetricsSummary beforeMetrics,
            @JsonProperty("after_metrics") MetricsSummary afterMetrics,
            @JsonProperty("ecdf_before") EcdfSeries ecdfBefore,
            @JsonProperty("ecdf_after") List<EcdfPoint> ecdfAfter) {}
}
