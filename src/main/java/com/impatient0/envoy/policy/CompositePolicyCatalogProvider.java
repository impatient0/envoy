package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StyleLibraryRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * {@link PolicyCatalogProvider} composing the YAML baseline ({@link ReloadingPolicyCatalogProvider}
 * or static baseline) with sparse SQLite {@code policy_overrides} rows (ADR 0007 §2).
 *
 * <p>Preserves lock-free {@link AtomicReference} reads on {@link #current()}, hot-reloads on YAML
 * {@code mtime} changes while retaining valid SQLite overrides, and quarantines individual
 * invalid override rows on upstream YAML drift so Envoy stays bootable.
 */
public final class CompositePolicyCatalogProvider implements PolicyCatalogProvider {

    private static final Logger log = LoggerFactory.getLogger(CompositePolicyCatalogProvider.class);

    private final PolicyCatalogProvider baseProvider;
    private final PolicyOverrideRepository overrideRepository;
    private final StyleLibraryRepository styleLibraryRepository;
    private final PolicyLoader policyLoader;
    private final PolicyYamlSerializer yamlSerializer;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final AtomicReference<ComposedSnapshot> snapshotRef;
    private final Object composeLock = new Object();
    private final CopyOnWriteArrayList<PolicyChangeListener> listeners = new CopyOnWriteArrayList<>();

    public CompositePolicyCatalogProvider(
            PolicyCatalogProvider baseProvider,
            PolicyOverrideRepository overrideRepository,
            StyleLibraryRepository styleLibraryRepository,
            PolicyLoader policyLoader,
            JsonMapper jsonMapper,
            Clock clock) {
        this.baseProvider = Objects.requireNonNull(baseProvider, "baseProvider must not be null");
        this.overrideRepository = Objects.requireNonNull(overrideRepository, "overrideRepository must not be null");
        this.styleLibraryRepository =
                Objects.requireNonNull(styleLibraryRepository, "styleLibraryRepository must not be null");
        this.policyLoader = Objects.requireNonNull(policyLoader, "policyLoader must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.yamlSerializer = new PolicyYamlSerializer();

        PolicyCatalog initialBaseline = baseProvider.current();
        ObjectNode initialBaselineTree = parseBaselineTree(initialBaseline);
        CompositionResult initial = composeCatalog(
                initialBaseline,
                initialBaselineTree,
                overrideRepository.findAll(),
                loadKnownLibrarySlugs(),
                policyLoader,
                jsonMapper);
        this.snapshotRef = new AtomicReference<>(new ComposedSnapshot(
                initialBaseline,
                initialBaselineTree,
                initial.catalog(),
                initial.mergedTree(),
                initial.activeOverrides(),
                initial.quarantineWarnings(),
                clock.instant()));
    }

    public void addListener(PolicyChangeListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(PolicyChangeListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    @Override
    public PolicyCatalog current() {
        PolicyCatalog latestBaseline = baseProvider.current();
        ComposedSnapshot currentSnapshot = snapshotRef.get();
        if (latestBaseline == currentSnapshot.baselineCatalog()) {
            return currentSnapshot.composedCatalog();
        }
        ComposedSnapshot updated;
        synchronized (composeLock) {
            latestBaseline = baseProvider.current();
            currentSnapshot = snapshotRef.get();
            if (latestBaseline == currentSnapshot.baselineCatalog()) {
                return currentSnapshot.composedCatalog();
            }
            updated = recomposeLocked(latestBaseline);
        }
        notifyListeners(new PolicyChangeListener.PolicyChangeEvent(
                PolicyChangeListener.PolicyChangeEvent.Kind.CATALOG_RELOADED,
                null,
                null,
                null,
                Set.of(),
                updated.composedCatalog()));
        return updated.composedCatalog();
    }

    @Override
    public ReloadResult reload() {
        ComposedSnapshot updated;
        PolicyCatalog previousComposed;
        ReloadResult baseResult;
        synchronized (composeLock) {
            previousComposed = snapshotRef.get().composedCatalog();
            baseResult = baseProvider.reload();
            if (!baseResult.reloaded()) {
                return ReloadResult.failure(previousComposed, baseResult.reloadedAt(), baseResult.error());
            }
            PolicyCatalog latestBaseline = baseProvider.current();
            updated = recomposeLocked(latestBaseline);
        }
        boolean changed = !previousComposed.equals(updated.composedCatalog()) || baseResult.changed();
        notifyListeners(new PolicyChangeListener.PolicyChangeEvent(
                PolicyChangeListener.PolicyChangeEvent.Kind.CATALOG_RELOADED,
                null,
                null,
                null,
                Set.of(),
                updated.composedCatalog()));
        return ReloadResult.success(changed, updated.composedCatalog(), updated.composedAt());
    }

    public PolicyCatalog baselineCatalog() {
        current();
        return snapshotRef.get().baselineCatalog();
    }

    public List<QuarantineWarning> quarantineWarnings() {
        current();
        return snapshotRef.get().quarantineWarnings();
    }

    public int activeOverridesCount() {
        current();
        return snapshotRef.get().activeOverrides().size();
    }

    public String exportEffectiveYaml() {
        return yamlSerializer.toYaml(current());
    }

    public boolean styleLibraryExists(String slug) {
        return slug != null && !slug.isBlank() && styleLibraryRepository.existsBySlug(slug.trim());
    }

    /**
     * Recomposes the active {@link PolicyCatalog} snapshot after {@code style_library_profiles}
     * changes so newly created profiles automatically un-quarantine matching overrides (ADR 0017 §2).
     */
    public void recompose() {
        runWithRecompose(() -> null);
    }

    /**
     * Runs {@code mutation} under the composition lock and immediately recomposes the active
     * {@link PolicyCatalog} snapshot before releasing the lock, then notifies listeners outside the lock
     * (ADR 0017 §1–§2).
     */
    public <T> T runWithRecompose(java.util.function.Supplier<T> mutation) {
        Objects.requireNonNull(mutation, "mutation must not be null");
        T result;
        ComposedSnapshot updated;
        synchronized (composeLock) {
            result = mutation.get();
            PolicyCatalog latestBaseline = baseProvider.current();
            updated = recomposeLocked(latestBaseline);
        }
        notifyListeners(new PolicyChangeListener.PolicyChangeEvent(
                PolicyChangeListener.PolicyChangeEvent.Kind.CATALOG_RELOADED,
                null,
                null,
                null,
                Set.of(),
                updated.composedCatalog()));
        return result;
    }

    /**
     * Composes an in-memory preview {@link PolicyCatalog} by applying candidate overrides/clears for
     * {@code (scopeType, scopeKey)} atop the live snapshot without mutating {@code policy_overrides} or
     * the active catalog reference (ADR 0008 §4).
     */
    public PolicyCatalog previewWithCandidateOverrides(
            PolicyOverrideSchema.ScopeType scopeType,
            String scopeKey,
            Map<String, JsonNode> setFields,
            Set<String> clearFields) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        ComposedSnapshot snapshot = currentSnapshot();
        String canonicalKey = PolicyOverrideSchema.validateScopeKey(
                scopeType, scopeKey, snapshot.baselineCatalog());

        Map<String, JsonNode> normalizedSet = setFields == null ? Map.of() : setFields;
        Set<String> normalizedClear = clearFields == null ? Set.of() : clearFields;
        if (normalizedSet.isEmpty() && normalizedClear.isEmpty()) {
            return snapshot.composedCatalog();
        }

        Map<String, JsonNode> validatedSets = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : normalizedSet.entrySet()) {
            PolicyOverrideSchema.FieldSpec spec =
                    PolicyOverrideSchema.validateFieldPath(scopeType, entry.getKey());
            JsonNode normalizedValue = PolicyOverrideSchema.validateAndNormalizeValue(
                    spec, entry.getValue(), jsonMapper);
            validatedSets.put(spec.fieldPath(), normalizedValue);
        }

        Set<String> validatedClears = new java.util.LinkedHashSet<>();
        for (String rawClearPath : normalizedClear) {
            PolicyOverrideSchema.FieldSpec spec =
                    PolicyOverrideSchema.validateFieldPath(scopeType, rawClearPath);
            if (validatedSets.containsKey(spec.fieldPath())) {
                throw new IllegalArgumentException(
                        "Field '" + spec.fieldPath() + "' cannot be both set and cleared in the same request");
            }
            validatedClears.add(spec.fieldPath());
        }

        ObjectNode tree = snapshot.baselineTree().deepCopy();
        for (Map.Entry<OverrideKey, ActiveOverride> entry : snapshot.activeOverrides().entrySet()) {
            OverrideKey key = entry.getKey();
            if (key.scopeType() == scopeType
                    && key.scopeKey().equals(canonicalKey)
                    && (validatedClears.contains(key.fieldPath()) || validatedSets.containsKey(key.fieldPath()))) {
                continue;
            }
            PolicyOverrideSchema.setNestedLeaf(
                    tree, key.scopeType(), key.scopeKey(), key.fieldPath(), entry.getValue().normalizedValue());
        }
        for (Map.Entry<String, JsonNode> entry : validatedSets.entrySet()) {
            PolicyOverrideSchema.setNestedLeaf(
                    tree, scopeType, canonicalKey, entry.getKey(), entry.getValue());
        }
        return policyLoader.loadTree(tree);
    }

    ComposedSnapshot currentSnapshot() {
        current();
        return snapshotRef.get();
    }

    <T> T underComposeLock(Function<ComposedSnapshot, LockOutcome<T>> action) {
        Objects.requireNonNull(action, "action must not be null");
        LockOutcome<T> outcome;
        synchronized (composeLock) {
            // Ensure baseline is up-to-date before computing candidate overrides.
            PolicyCatalog latestBaseline = baseProvider.current();
            if (latestBaseline != snapshotRef.get().baselineCatalog()) {
                recomposeLocked(latestBaseline);
            }
            ComposedSnapshot snapshot = snapshotRef.get();
            outcome = action.apply(snapshot);
            if (outcome.updatedSnapshot() != null) {
                snapshotRef.set(outcome.updatedSnapshot());
            }
        }
        if (outcome.event() != null) {
            notifyListeners(outcome.event());
        }
        return outcome.result();
    }

    ComposedSnapshot buildSnapshotFromOverrides(
            ComposedSnapshot baseSnapshot, List<PolicyOverride> overrides) {
        CompositionResult composed = composeCatalog(
                baseSnapshot.baselineCatalog(),
                baseSnapshot.baselineTree(),
                overrides,
                loadKnownLibrarySlugs(),
                policyLoader,
                jsonMapper);
        return new ComposedSnapshot(
                baseSnapshot.baselineCatalog(),
                baseSnapshot.baselineTree(),
                composed.catalog(),
                composed.mergedTree(),
                composed.activeOverrides(),
                composed.quarantineWarnings(),
                clock.instant());
    }

    private ComposedSnapshot recomposeLocked(PolicyCatalog latestBaseline) {
        ObjectNode baselineTree = parseBaselineTree(latestBaseline);
        CompositionResult composed = composeCatalog(
                latestBaseline,
                baselineTree,
                overrideRepository.findAll(),
                loadKnownLibrarySlugs(),
                policyLoader,
                jsonMapper);
        ComposedSnapshot next = new ComposedSnapshot(
                latestBaseline,
                baselineTree,
                composed.catalog(),
                composed.mergedTree(),
                composed.activeOverrides(),
                composed.quarantineWarnings(),
                clock.instant());
        snapshotRef.set(next);
        return next;
    }

    private Set<String> loadKnownLibrarySlugs() {
        return Set.copyOf(styleLibraryRepository.findAllSlugs());
    }

    private ObjectNode parseBaselineTree(PolicyCatalog baselineCatalog) {
        if (baseProvider instanceof ReloadingPolicyCatalogProvider reloading) {
            String rawYaml = reloading.currentRawYaml();
            if (rawYaml != null && !rawYaml.isBlank()) {
                return policyLoader.parseYamlTree(rawYaml);
            }
        }
        return policyLoader.parseYamlTree(yamlSerializer.toYaml(baselineCatalog));
    }

    private void notifyListeners(PolicyChangeListener.PolicyChangeEvent event) {
        for (PolicyChangeListener listener : listeners) {
            try {
                listener.onPolicyChanged(event);
            } catch (RuntimeException ex) {
                log.warn("PolicyChangeListener {} failed on {}: {}", listener, event.kind(), ex.getMessage(), ex);
            }
        }
    }

    /**
     * Composes a baseline {@link PolicyCatalog} with offline {@code policy_overrides} rows (and any
     * legacy pre-V6 {@code chat_settings.mode_override} fallback map) for CLI/simulator tools (ADR 0007 §1, ADR 0017 §2).
     */
    public static PolicyCatalog composeOffline(
            PolicyCatalog baselineCatalog,
            ObjectNode baselineTree,
            List<PolicyOverride> overrides,
            Map<Long, PolicyMode> legacyChatModes,
            Set<String> knownStyleLibrarySlugs,
            PolicyLoader policyLoader,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(baselineCatalog, "baselineCatalog must not be null");
        Objects.requireNonNull(policyLoader, "policyLoader must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");

        List<PolicyOverride> combined = new ArrayList<>();
        Set<String> chatsWithModeOverride = new java.util.HashSet<>();
        if (overrides != null) {
            for (PolicyOverride row : overrides) {
                if (row != null) {
                    combined.add(row);
                    if (PolicyOverrideSchema.ScopeType.CHAT.dbValue().equals(row.scopeType())
                            && "mode".equals(row.fieldPath())) {
                        chatsWithModeOverride.add(row.scopeKey());
                    }
                }
            }
        }
        if (legacyChatModes != null) {
            for (Map.Entry<Long, PolicyMode> entry : legacyChatModes.entrySet()) {
                Long chatId = entry.getKey();
                PolicyMode mode = entry.getValue();
                if (chatId != null && chatId > 0 && mode != null) {
                    String chatKey = Long.toString(chatId);
                    if (!chatsWithModeOverride.contains(chatKey)) {
                        combined.add(new PolicyOverride(
                                PolicyOverrideSchema.ScopeType.CHAT.dbValue(),
                                chatKey,
                                "mode",
                                "\"" + mode.yamlValue() + "\"",
                                Instant.EPOCH,
                                "legacy_chat_settings"));
                    }
                }
            }
        }
        ObjectNode tree = baselineTree != null
                ? baselineTree
                : policyLoader.parseYamlTree(new PolicyYamlSerializer().toYaml(baselineCatalog));
        return composeCatalog(
                        baselineCatalog, tree, combined, knownStyleLibrarySlugs, policyLoader, jsonMapper)
                .catalog();
    }

    /**
     * Pure deterministic composition of a YAML baseline tree with sparse {@code policy_overrides} rows
     * and {@code style_library_profiles} slug validation, isolating and skipping invalid rows on
     * upstream YAML drift or deleted style library profiles (ADR 0007 §2, ADR 0017 §2).
     */
    public static CompositionResult composeCatalog(
            PolicyCatalog baselineCatalog,
            ObjectNode baselineTree,
            List<PolicyOverride> overrides,
            Set<String> knownStyleLibrarySlugs,
            PolicyLoader policyLoader,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(baselineCatalog, "baselineCatalog must not be null");
        Objects.requireNonNull(baselineTree, "baselineTree must not be null");
        Objects.requireNonNull(policyLoader, "policyLoader must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");

        Set<String> knownSlugs = knownStyleLibrarySlugs == null ? Set.of() : knownStyleLibrarySlugs;
        List<QuarantineWarning> warnings = new ArrayList<>();
        List<ParsedOverride> candidates = new ArrayList<>(overrides == null ? 0 : overrides.size());
        boolean forceDefaultsOff = false;
        Set<ScopeGroupKey> validSqliteStyleProfileScopes = new HashSet<>();

        if (overrides != null) {
            for (PolicyOverride row : overrides) {
                if (row == null) {
                    continue;
                }
                try {
                    PolicyOverrideSchema.ScopeType scopeType =
                            PolicyOverrideSchema.ScopeType.fromWire(row.scopeType());
                    String scopeKey = PolicyOverrideSchema.validateScopeKey(
                            scopeType, row.scopeKey(), baselineCatalog);
                    PolicyOverrideSchema.FieldSpec spec =
                            PolicyOverrideSchema.validateFieldPath(scopeType, row.fieldPath());
                    JsonNode rawJson = parseJsonValue(row.valueJson(), jsonMapper);
                    JsonNode normalized = PolicyOverrideSchema.validateAndNormalizeValue(spec, rawJson, jsonMapper);
                    if ("style_profile".equals(spec.fieldPath())) {
                        String librarySlug = PolicyCatalog.extractStyleLibrarySlug(normalized.asString());
                        if (librarySlug != null && !knownSlugs.contains(librarySlug)) {
                            String reason = "Referenced style library profile '" + librarySlug + "' does not exist";
                            warnings.add(new QuarantineWarning(
                                    row.scopeType(),
                                    row.scopeKey(),
                                    row.fieldPath(),
                                    row.valueJson(),
                                    reason,
                                    row.updatedAt(),
                                    row.updatedBy()));
                            log.error(
                                    "Quarantined missing style library override ({}, {}, {}): {}",
                                    row.scopeType(),
                                    row.scopeKey(),
                                    row.fieldPath(),
                                    reason);
                            if (scopeType == PolicyOverrideSchema.ScopeType.DEFAULTS) {
                                // ADR 0017 §2: invalid defaults.style_profile forces effective defaults to "off".
                                forceDefaultsOff = true;
                            }
                            continue;
                        }
                        validSqliteStyleProfileScopes.add(new ScopeGroupKey(scopeType, scopeKey));
                    }
                    candidates.add(new ParsedOverride(
                            new OverrideKey(scopeType, scopeKey, spec.fieldPath()),
                            row,
                            normalized));
                } catch (RuntimeException ex) {
                    String reason = safeMessage(ex);
                    QuarantineWarning warning = new QuarantineWarning(
                            row.scopeType(),
                            row.scopeKey(),
                            row.fieldPath(),
                            row.valueJson(),
                            reason,
                            row.updatedAt(),
                            row.updatedBy());
                    warnings.add(warning);
                    log.error(
                            "Quarantined invalid policy_overrides row ({}, {}, {}): {}",
                            row.scopeType(),
                            row.scopeKey(),
                            row.fieldPath(),
                            reason);
                }
            }
        }

        ObjectNode effectiveBaselineTree = baselineTree.deepCopy();
        boolean baselineMutated = false;

        ScopeGroupKey defaultsKey = new ScopeGroupKey(
                PolicyOverrideSchema.ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY);
        if (!forceDefaultsOff && !validSqliteStyleProfileScopes.contains(defaultsKey)) {
            JsonNode defStyleNode = PolicyOverrideSchema.readNestedLeaf(
                    effectiveBaselineTree,
                    PolicyOverrideSchema.ScopeType.DEFAULTS,
                    PolicyOverrideSchema.DEFAULTS_SCOPE_KEY,
                    "style_profile");
            if (defStyleNode != null && defStyleNode.isString()) {
                String normalizedDef = PolicyCatalog.validateAndNormalizeStyleProfile(
                        defStyleNode.asString(), "defaults.style_profile");
                String slug = PolicyCatalog.extractStyleLibrarySlug(normalizedDef);
                if (slug != null && !knownSlugs.contains(slug)) {
                    String reason = "Referenced style library profile '" + slug
                            + "' in baseline YAML does not exist; forced defaults.style_profile to 'off'";
                    warnings.add(new QuarantineWarning(
                            PolicyOverrideSchema.ScopeType.DEFAULTS.dbValue(),
                            PolicyOverrideSchema.DEFAULTS_SCOPE_KEY,
                            "style_profile",
                            serializeJsonNode(defStyleNode, jsonMapper),
                            reason,
                            null,
                            "policies.yaml"));
                    log.error("Quarantined baseline YAML defaults.style_profile={}: {}", normalizedDef, reason);
                    forceDefaultsOff = true;
                }
            }
        }
        if (forceDefaultsOff) {
            PolicyOverrideSchema.setNestedLeaf(
                    effectiveBaselineTree,
                    PolicyOverrideSchema.ScopeType.DEFAULTS,
                    PolicyOverrideSchema.DEFAULTS_SCOPE_KEY,
                    "style_profile",
                    StringNode.valueOf(PolicyCatalog.STYLE_PROFILE_OFF));
            baselineMutated = true;
        }

        baselineMutated |= quarantineBaselineNonDefaultsStyleProfiles(
                effectiveBaselineTree,
                PolicyOverrideSchema.ScopeType.PRIMARY_PROFILE,
                knownSlugs,
                validSqliteStyleProfileScopes,
                warnings,
                jsonMapper);
        baselineMutated |= quarantineBaselineNonDefaultsStyleProfiles(
                effectiveBaselineTree,
                PolicyOverrideSchema.ScopeType.MODIFIER,
                knownSlugs,
                validSqliteStyleProfileScopes,
                warnings,
                jsonMapper);
        baselineMutated |= quarantineBaselineNonDefaultsStyleProfiles(
                effectiveBaselineTree,
                PolicyOverrideSchema.ScopeType.CHAT,
                knownSlugs,
                validSqliteStyleProfileScopes,
                warnings,
                jsonMapper);

        if (candidates.isEmpty()) {
            PolicyCatalog effectiveCatalog = baselineMutated
                    ? policyLoader.loadTree(effectiveBaselineTree)
                    : baselineCatalog;
            return new CompositionResult(
                    effectiveCatalog, effectiveBaselineTree, Map.of(), List.copyOf(warnings));
        }

        // Happy path: apply all pre-validated overrides and validate once via PolicyLoader.
        try {
            ObjectNode mergedTree = applyAll(effectiveBaselineTree, candidates);
            PolicyCatalog composed = policyLoader.loadTree(mergedTree);
            return new CompositionResult(
                    composed,
                    mergedTree,
                    toActiveMap(candidates),
                    List.copyOf(warnings));
        } catch (PolicyValidationException ex) {
            log.warn(
                    "Policy override composition failed ({}); isolating offending override row(s)",
                    ex.getMessage());
        }

        // Drift quarantine path: validate by scope group, isolating individual offending leaf rows.
        Map<ScopeGroupKey, List<ParsedOverride>> byScope = new LinkedHashMap<>();
        for (ParsedOverride candidate : candidates) {
            ScopeGroupKey groupKey = new ScopeGroupKey(
                    candidate.key().scopeType(), candidate.key().scopeKey());
            byScope.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(candidate);
        }

        ObjectNode acceptedTree = effectiveBaselineTree.deepCopy();
        PolicyCatalog acceptedCatalog = baselineMutated
                ? policyLoader.loadTree(effectiveBaselineTree)
                : baselineCatalog;
        List<ParsedOverride> accepted = new ArrayList<>();

        for (List<ParsedOverride> group : byScope.values()) {
            try {
                ObjectNode trialTree = applyAll(acceptedTree, group);
                acceptedCatalog = policyLoader.loadTree(trialTree);
                acceptedTree = trialTree;
                accepted.addAll(group);
                continue;
            } catch (PolicyValidationException ignored) {
                // Fall through to single-row exclusion within this scope group.
            }

            boolean resolvedBySingleExclusion = false;
            if (group.size() > 1) {
                for (int skipIdx = 0; skipIdx < group.size(); skipIdx++) {
                    List<ParsedOverride> subset = new ArrayList<>(group.size() - 1);
                    for (int j = 0; j < group.size(); j++) {
                        if (j != skipIdx) {
                            subset.add(group.get(j));
                        }
                    }
                    try {
                        ObjectNode trialTree = applyAll(acceptedTree, subset);
                        PolicyCatalog trialCatalog = policyLoader.loadTree(trialTree);
                        ParsedOverride skipped = group.get(skipIdx);
                        String reason = diagnoseSingleFailure(acceptedTree, skipped, policyLoader);
                        quarantine(warnings, skipped, reason);
                        acceptedTree = trialTree;
                        acceptedCatalog = trialCatalog;
                        accepted.addAll(subset);
                        resolvedBySingleExclusion = true;
                        break;
                    } catch (PolicyValidationException ignored) {
                        // Try next candidate exclusion.
                    }
                }
            }

            if (!resolvedBySingleExclusion) {
                for (ParsedOverride candidate : group) {
                    try {
                        ObjectNode trialTree = applyAll(acceptedTree, List.of(candidate));
                        acceptedCatalog = policyLoader.loadTree(trialTree);
                        acceptedTree = trialTree;
                        accepted.add(candidate);
                    } catch (PolicyValidationException ex) {
                        quarantine(warnings, candidate, safeMessage(ex));
                    }
                }
            }
        }

        return new CompositionResult(
                acceptedCatalog,
                acceptedTree,
                toActiveMap(accepted),
                List.copyOf(warnings));
    }

    private static boolean quarantineBaselineNonDefaultsStyleProfiles(
            ObjectNode effectiveBaselineTree,
            PolicyOverrideSchema.ScopeType scopeType,
            Set<String> knownSlugs,
            Set<ScopeGroupKey> validSqliteStyleProfileScopes,
            List<QuarantineWarning> warnings,
            JsonMapper jsonMapper) {
        JsonNode section = effectiveBaselineTree.get(scopeType.yamlRootSection());
        if (!(section instanceof ObjectNode sectionObj)) {
            return false;
        }
        boolean mutated = false;
        for (var entry : sectionObj.properties()) {
            String scopeKey = entry.getKey();
            if (validSqliteStyleProfileScopes.contains(new ScopeGroupKey(scopeType, scopeKey))) {
                continue;
            }
            if (!(entry.getValue() instanceof ObjectNode scopeObj)) {
                continue;
            }
            JsonNode styleNode = scopeObj.get("style_profile");
            if (styleNode == null || !styleNode.isString()) {
                continue;
            }
            String normalized = PolicyCatalog.validateAndNormalizeStyleProfile(
                    styleNode.asString(), scopeType.yamlRootSection() + "." + scopeKey + ".style_profile");
            String slug = PolicyCatalog.extractStyleLibrarySlug(normalized);
            if (slug != null && !knownSlugs.contains(slug)) {
                String reason = "Referenced style library profile '" + slug
                        + "' in baseline YAML does not exist; resolved as inherited";
                warnings.add(new QuarantineWarning(
                        scopeType.dbValue(),
                        scopeKey,
                        "style_profile",
                        serializeJsonNode(styleNode, jsonMapper),
                        reason,
                        null,
                        "policies.yaml"));
                log.error(
                        "Quarantined baseline YAML {}.{}.style_profile={}: {}",
                        scopeType.yamlRootSection(),
                        scopeKey,
                        normalized,
                        reason);
                scopeObj.remove("style_profile");
                mutated = true;
            }
        }
        return mutated;
    }

    private static String serializeJsonNode(JsonNode node, JsonMapper jsonMapper) {
        try {
            return jsonMapper.writeValueAsString(node);
        } catch (JacksonException ex) {
            return String.valueOf(node);
        }
    }

    private static String diagnoseSingleFailure(
            ObjectNode baseTree, ParsedOverride skipped, PolicyLoader policyLoader) {
        try {
            ObjectNode trial = applyAll(baseTree, List.of(skipped));
            policyLoader.loadTree(trial);
            return "Conflicts with baseline or co-occurring policy constraints";
        } catch (PolicyValidationException ex) {
            return safeMessage(ex);
        }
    }

    private static void quarantine(
            List<QuarantineWarning> warnings, ParsedOverride candidate, String reason) {
        PolicyOverride row = candidate.row();
        warnings.add(new QuarantineWarning(
                row.scopeType(),
                row.scopeKey(),
                row.fieldPath(),
                row.valueJson(),
                reason,
                row.updatedAt(),
                row.updatedBy()));
        log.error(
                "Quarantined invalid policy_overrides row ({}, {}, {}): {}",
                row.scopeType(),
                row.scopeKey(),
                row.fieldPath(),
                reason);
    }

    private static ObjectNode applyAll(ObjectNode baseTree, List<ParsedOverride> overrides) {
        ObjectNode copy = baseTree.deepCopy();
        for (ParsedOverride ov : overrides) {
            PolicyOverrideSchema.setNestedLeaf(
                    copy,
                    ov.key().scopeType(),
                    ov.key().scopeKey(),
                    ov.key().fieldPath(),
                    ov.normalizedValue());
        }
        return copy;
    }

    private static Map<OverrideKey, ActiveOverride> toActiveMap(List<ParsedOverride> list) {
        Map<OverrideKey, ActiveOverride> map = new LinkedHashMap<>();
        for (ParsedOverride item : list) {
            map.put(item.key(), new ActiveOverride(item.row(), item.normalizedValue()));
        }
        return Collections.unmodifiableMap(map);
    }

    private static JsonNode parseJsonValue(String valueJson, JsonMapper jsonMapper) {
        if (valueJson == null || valueJson.isBlank()) {
            throw new PolicyValidationException("value_json must not be blank");
        }
        try {
            return jsonMapper.readTree(valueJson);
        } catch (JacksonException ex) {
            throw new PolicyValidationException("Malformed value_json: " + ex.getOriginalMessage(), ex);
        }
    }

    private static String safeMessage(Throwable ex) {
        return (ex.getMessage() == null || ex.getMessage().isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getMessage();
    }

    public record OverrideKey(
            PolicyOverrideSchema.ScopeType scopeType,
            String scopeKey,
            String fieldPath) {}

    public record ActiveOverride(PolicyOverride row, JsonNode normalizedValue) {}

    public record QuarantineWarning(
            @JsonProperty("scope_type") String scopeType,
            @JsonProperty("scope_key") String scopeKey,
            @JsonProperty("field_path") String fieldPath,
            @JsonProperty("value_json") String valueJson,
            @JsonProperty("reason") String reason,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("updated_by") String updatedBy) {}

    public record CompositionResult(
            PolicyCatalog catalog,
            ObjectNode mergedTree,
            Map<OverrideKey, ActiveOverride> activeOverrides,
            List<QuarantineWarning> quarantineWarnings) {}

    record ComposedSnapshot(
            PolicyCatalog baselineCatalog,
            ObjectNode baselineTree,
            PolicyCatalog composedCatalog,
            ObjectNode composedTree,
            Map<OverrideKey, ActiveOverride> activeOverrides,
            List<QuarantineWarning> quarantineWarnings,
            Instant composedAt) {}

    record LockOutcome<T>(
            T result,
            ComposedSnapshot updatedSnapshot,
            PolicyChangeListener.PolicyChangeEvent event) {}

    private record ScopeGroupKey(PolicyOverrideSchema.ScopeType scopeType, String scopeKey) {}

    private record ParsedOverride(OverrideKey key, PolicyOverride row, JsonNode normalizedValue) {}
}
