package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.ActiveOverride;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.ComposedSnapshot;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.LockOutcome;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.OverrideKey;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider.QuarantineWarning;
import com.impatient0.envoy.policy.PolicyOverrideSchema.FieldSpec;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.state.PolicyOverride;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Transactional service for validating, persisting, resetting, and inspecting provenance of sparse
 * SQLite {@code policy_overrides} layered atop {@code config/policies.yaml} (ADR 0007 §1–§2).
 */
public class PolicyOverrideService {

    private final CompositePolicyCatalogProvider catalogProvider;
    private final PolicyOverrideRepository repository;
    private final PolicyLoader policyLoader;
    private final PolicyYamlSerializer yamlSerializer;
    private final Jdbi jdbi;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public PolicyOverrideService(
            CompositePolicyCatalogProvider catalogProvider,
            PolicyOverrideRepository repository,
            PolicyLoader policyLoader,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.policyLoader = Objects.requireNonNull(policyLoader, "policyLoader must not be null");
        this.jdbi = Objects.requireNonNull(jdbi, "jdbi must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.yamlSerializer = new PolicyYamlSerializer();
    }

    public ScopeProvenance patchScope(
            ScopeType scopeType,
            String scopeKey,
            Map<String, JsonNode> fieldValues,
            String updatedBy) {
        return patchAndClearScope(scopeType, scopeKey, fieldValues, Set.of(), updatedBy);
    }

    public ScopeProvenance patchAndClearScope(
            ScopeType scopeType,
            String scopeKey,
            Map<String, JsonNode> setFields,
            Set<String> clearFields,
            String updatedBy) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        String actor = normalizeUpdatedBy(updatedBy);
        Map<String, JsonNode> normalizedSet = setFields == null ? Map.of() : setFields;
        Set<String> normalizedClear = clearFields == null ? Set.of() : clearFields;
        if (normalizedSet.isEmpty() && normalizedClear.isEmpty()) {
            throw new IllegalArgumentException("At least one field update or reset must be provided");
        }

        return catalogProvider.underComposeLock(snapshot -> {
            String canonicalKey = PolicyOverrideSchema.validateScopeKey(
                    scopeType, scopeKey, snapshot.baselineCatalog());

            Map<String, JsonNode> validatedSets = validateAndNormalizeSetFields(scopeType, normalizedSet);

            Set<String> validatedClears = new LinkedHashSet<>();
            for (String rawClearPath : normalizedClear) {
                FieldSpec spec = PolicyOverrideSchema.validateFieldPath(scopeType, rawClearPath);
                if (validatedSets.containsKey(spec.fieldPath())) {
                    throw new IllegalArgumentException(
                            "Field '" + spec.fieldPath() + "' cannot be both set and cleared in the same request");
                }
                validatedClears.add(spec.fieldPath());
            }

            Instant now = clock.instant();
            List<PolicyOverride> upserts = new ArrayList<>(validatedSets.size());
            for (Map.Entry<String, JsonNode> entry : validatedSets.entrySet()) {
                upserts.add(new PolicyOverride(
                        scopeType.dbValue(),
                        canonicalKey,
                        entry.getKey(),
                        serializeJson(entry.getValue()),
                        now,
                        actor));
            }

            List<PolicyOverride> candidateActiveOverrides = buildCandidateOverrides(
                    snapshot, scopeType, canonicalKey, upserts, validatedClears);
            ComposedSnapshot candidateSnapshot = validateAndBuildSnapshot(
                    snapshot, candidateActiveOverrides, scopeType, canonicalKey, upserts, validatedClears);

            jdbi.useTransaction(handle -> {
                PolicyOverrideRepository txRepo = handle.attach(PolicyOverrideRepository.class);
                for (PolicyOverride row : upserts) {
                    txRepo.upsert(row);
                }
                for (String clearPath : validatedClears) {
                    txRepo.deleteField(scopeType.dbValue(), canonicalKey, clearPath);
                }
            });

            Set<String> changedPaths = new LinkedHashSet<>(validatedSets.keySet());
            changedPaths.addAll(validatedClears);
            Long eventChatId = scopeType == ScopeType.CHAT ? Long.parseLong(canonicalKey) : null;
            PolicyChangeListener.PolicyChangeEvent event = new PolicyChangeListener.PolicyChangeEvent(
                    PolicyChangeListener.PolicyChangeEvent.Kind.OVERRIDE_UPDATED,
                    scopeType,
                    canonicalKey,
                    eventChatId,
                    Set.copyOf(changedPaths),
                    candidateSnapshot.composedCatalog());
            ScopeProvenance view = buildScopeProvenance(candidateSnapshot, scopeType, canonicalKey);
            return new LockOutcome<>(view, candidateSnapshot, event);
        });
    }

    public ScopeProvenance patchAndClearAllowlistedChatScope(
            long chatId,
            Map<String, JsonNode> setFields,
            Set<String> clearFields,
            Set<String> allowedFields,
            String updatedBy) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        Objects.requireNonNull(allowedFields, "allowedFields must not be null");
        if (setFields != null) {
            for (String path : setFields.keySet()) {
                String normalized = path == null ? "" : path.trim();
                if (!allowedFields.contains(normalized)) {
                    throw new PolicyValidationException(
                            "Field '" + path + "' is not writable through this allowlisted interface");
                }
            }
        }
        if (clearFields != null) {
            for (String path : clearFields) {
                String normalized = path == null ? "" : path.trim();
                if (!allowedFields.contains(normalized)) {
                    throw new PolicyValidationException(
                            "Field '" + path + "' cannot be cleared through this allowlisted interface");
                }
            }
        }
        return patchAndClearScope(
                ScopeType.CHAT, Long.toString(chatId), setFields, clearFields, updatedBy);
    }

    public void resetScope(ScopeType scopeType, String scopeKey) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        catalogProvider.underComposeLock(snapshot -> {
            String canonicalKey = resolveResetScopeKey(snapshot, scopeType, scopeKey);

            Set<String> removedPaths = new LinkedHashSet<>();
            for (OverrideKey key : snapshot.activeOverrides().keySet()) {
                if (key.scopeType() == scopeType && key.scopeKey().equals(canonicalKey)) {
                    removedPaths.add(key.fieldPath());
                }
            }
            for (QuarantineWarning warning : snapshot.quarantineWarnings()) {
                if (scopeType.dbValue().equals(warning.scopeType())
                        && canonicalKey.equals(warning.scopeKey())) {
                    removedPaths.add(warning.fieldPath());
                }
            }

            List<PolicyOverride> remaining = new ArrayList<>();
            for (ActiveOverride active : snapshot.activeOverrides().values()) {
                PolicyOverride row = active.row();
                if (!(scopeType.dbValue().equals(row.scopeType()) && canonicalKey.equals(row.scopeKey()))) {
                    remaining.add(row);
                }
            }
            ComposedSnapshot candidateSnapshot = validateAndBuildSnapshotAfterScopeReset(
                    snapshot, remaining, scopeType, canonicalKey);

            int deleted = jdbi.inTransaction(handle ->
                    handle.attach(PolicyOverrideRepository.class).deleteScope(scopeType.dbValue(), canonicalKey));

            if (deleted == 0 && removedPaths.isEmpty()) {
                return new LockOutcome<>(null, null, null);
            }
            Long eventChatId = scopeType == ScopeType.CHAT ? Long.parseLong(canonicalKey) : null;
            PolicyChangeListener.PolicyChangeEvent event = new PolicyChangeListener.PolicyChangeEvent(
                    PolicyChangeListener.PolicyChangeEvent.Kind.SCOPE_RESET,
                    scopeType,
                    canonicalKey,
                    eventChatId,
                    Set.copyOf(removedPaths),
                    candidateSnapshot.composedCatalog());
            return new LockOutcome<>(null, candidateSnapshot, event);
        });
    }

    public ScopeProvenance resetField(ScopeType scopeType, String scopeKey, String fieldPath) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        return catalogProvider.underComposeLock(snapshot -> {
            String canonicalKey = resolveResetScopeKey(snapshot, scopeType, scopeKey);
            String normalizedPath = resolveResetFieldPath(snapshot, scopeType, canonicalKey, fieldPath);

            List<PolicyOverride> candidateOverrides = buildCandidateOverrides(
                    snapshot, scopeType, canonicalKey, List.of(), Set.of(normalizedPath));
            ComposedSnapshot candidateSnapshot = validateAndBuildSnapshot(
                    snapshot, candidateOverrides, scopeType, canonicalKey, List.of(), Set.of(normalizedPath));

            int deleted = jdbi.inTransaction(handle -> handle.attach(PolicyOverrideRepository.class)
                    .deleteField(scopeType.dbValue(), canonicalKey, normalizedPath));

            PolicyChangeListener.PolicyChangeEvent event = null;
            if (deleted > 0) {
                Long eventChatId = scopeType == ScopeType.CHAT ? Long.parseLong(canonicalKey) : null;
                event = new PolicyChangeListener.PolicyChangeEvent(
                        PolicyChangeListener.PolicyChangeEvent.Kind.FIELD_RESET,
                        scopeType,
                        canonicalKey,
                        eventChatId,
                        Set.of(normalizedPath),
                        candidateSnapshot.composedCatalog());
            }
            ScopeProvenance view = buildScopeProvenance(candidateSnapshot, scopeType, canonicalKey);
            return new LockOutcome<>(view, candidateSnapshot, event);
        });
    }

    private String resolveResetScopeKey(
            ComposedSnapshot snapshot, ScopeType scopeType, String rawScopeKey) {
        try {
            return PolicyOverrideSchema.validateScopeKey(scopeType, rawScopeKey, snapshot.baselineCatalog());
        } catch (PolicyValidationException ex) {
            if (rawScopeKey != null && !rawScopeKey.isBlank()) {
                String trimmed = rawScopeKey.trim();
                if (!repository.findByScope(scopeType.dbValue(), trimmed).isEmpty()) {
                    return trimmed;
                }
            }
            throw ex;
        }
    }

    private String resolveResetFieldPath(
            ComposedSnapshot snapshot, ScopeType scopeType, String canonicalKey, String rawFieldPath) {
        try {
            return PolicyOverrideSchema.validateFieldPath(scopeType, rawFieldPath).fieldPath();
        } catch (PolicyValidationException ex) {
            if (rawFieldPath != null && !rawFieldPath.isBlank()) {
                String trimmed = rawFieldPath.trim();
                if (repository.findOne(scopeType.dbValue(), canonicalKey, trimmed).isPresent()) {
                    return trimmed;
                }
            }
            throw ex;
        }
    }

    /**
     * Atomically validates and commits a {@code chat_settings} update alongside optional {@code chat.<id>.mode}
     * updates in {@code policy_overrides} inside a single SQLite transaction while holding the composition lock
     * (ADR 0007 §1).
     */
    public <T> T executeChatSettingsMutation(
            long chatId,
            PolicyMode modeOverride,
            boolean clearModeOverride,
            String updatedBy,
            Consumer<PolicyCatalog> candidateValidator,
            java.util.function.Function<Handle, T> txWork) {
        return executeChatSettingsMutation(
                chatId,
                modeOverride,
                clearModeOverride,
                Map.of(),
                Set.of(),
                null,
                updatedBy,
                candidateValidator,
                txWork);
    }

    /**
     * Atomically validates and commits a {@code chat_settings} update alongside optional chat-scoped
     * {@code policy_overrides} updates/resets (optionally restricted to an allowlist such as
     * {@link PolicyOverrideSchema#MCP_WRITABLE_CHAT_FIELDS}) inside a single SQLite transaction while
     * holding the composition lock (ADR 0007 §1, §4).
     */
    public <T> T executeChatSettingsMutation(
            long chatId,
            PolicyMode modeOverride,
            boolean clearModeOverride,
            Map<String, JsonNode> additionalSetFields,
            Set<String> additionalClearFields,
            Set<String> allowedAdditionalFields,
            String updatedBy,
            Consumer<PolicyCatalog> candidateValidator,
            java.util.function.Function<Handle, T> txWork) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (modeOverride != null && clearModeOverride) {
            throw new IllegalArgumentException("mode_override and clear_mode_override cannot both be set");
        }
        Objects.requireNonNull(candidateValidator, "candidateValidator must not be null");
        Objects.requireNonNull(txWork, "txWork must not be null");
        String actor = normalizeUpdatedBy(updatedBy);
        String chatKey = Long.toString(chatId);
        Map<String, JsonNode> extraSets = additionalSetFields == null ? Map.of() : additionalSetFields;
        Set<String> extraClears = additionalClearFields == null ? Set.of() : additionalClearFields;

        if (allowedAdditionalFields != null) {
            for (String path : extraSets.keySet()) {
                String normalized = path == null ? "" : path.trim();
                if (!allowedAdditionalFields.contains(normalized)) {
                    throw new PolicyValidationException(
                            "Field '" + path + "' is not writable through this allowlisted interface");
                }
            }
            for (String path : extraClears) {
                String normalized = path == null ? "" : path.trim();
                if (!allowedAdditionalFields.contains(normalized)) {
                    throw new PolicyValidationException(
                            "Field '" + path + "' cannot be cleared through this allowlisted interface");
                }
            }
        }

        return catalogProvider.underComposeLock(snapshot -> {
            Map<String, JsonNode> validatedSets = validateAndNormalizeSetFields(ScopeType.CHAT, extraSets);

            Set<String> validatedClears = new LinkedHashSet<>();
            for (String rawClearPath : extraClears) {
                FieldSpec spec = PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, rawClearPath);
                if (validatedSets.containsKey(spec.fieldPath())) {
                    throw new IllegalArgumentException(
                            "Field '" + spec.fieldPath() + "' cannot be both set and cleared in the same request");
                }
                validatedClears.add(spec.fieldPath());
            }

            if (modeOverride != null) {
                if (validatedClears.contains("mode")) {
                    throw new IllegalArgumentException(
                            "Field 'mode' cannot be both set and cleared in the same request");
                }
                validatedSets.put("mode", StringNode.valueOf(modeOverride.yamlValue()));
            } else if (clearModeOverride) {
                if (validatedSets.containsKey("mode")) {
                    throw new IllegalArgumentException(
                            "Field 'mode' cannot be both set and cleared in the same request");
                }
                validatedClears.add("mode");
            }

            boolean overridesMutated = !validatedSets.isEmpty() || !validatedClears.isEmpty();
            ComposedSnapshot nextSnapshot = snapshot;
            List<PolicyOverride> upserts = List.of();
            if (overridesMutated) {
                Instant now = clock.instant();
                List<PolicyOverride> upsertRows = new ArrayList<>(validatedSets.size());
                for (Map.Entry<String, JsonNode> entry : validatedSets.entrySet()) {
                    upsertRows.add(new PolicyOverride(
                            ScopeType.CHAT.dbValue(),
                            chatKey,
                            entry.getKey(),
                            serializeJson(entry.getValue()),
                            now,
                            actor));
                }
                upserts = List.copyOf(upsertRows);
                List<PolicyOverride> candidateOverrides = buildCandidateOverrides(
                        snapshot, ScopeType.CHAT, chatKey, upserts, validatedClears);
                nextSnapshot = validateAndBuildSnapshot(
                        snapshot,
                        candidateOverrides,
                        ScopeType.CHAT,
                        chatKey,
                        upserts,
                        validatedClears);
            }

            candidateValidator.accept(nextSnapshot.composedCatalog());

            final List<PolicyOverride> rowsToUpsert = upserts;
            T result = jdbi.inTransaction(handle -> {
                T inner = txWork.apply(handle);
                if (overridesMutated) {
                    PolicyOverrideRepository txRepo = handle.attach(PolicyOverrideRepository.class);
                    for (PolicyOverride row : rowsToUpsert) {
                        txRepo.upsert(row);
                    }
                    for (String clearPath : validatedClears) {
                        txRepo.deleteField(ScopeType.CHAT.dbValue(), chatKey, clearPath);
                    }
                }
                return inner;
            });

            if (!overridesMutated) {
                return new LockOutcome<>(result, null, null);
            }
            Set<String> changedPaths = new LinkedHashSet<>(validatedSets.keySet());
            changedPaths.addAll(validatedClears);
            PolicyChangeListener.PolicyChangeEvent.Kind eventKind = (validatedSets.isEmpty()
                    && validatedClears.size() == 1)
                    ? PolicyChangeListener.PolicyChangeEvent.Kind.FIELD_RESET
                    : PolicyChangeListener.PolicyChangeEvent.Kind.OVERRIDE_UPDATED;
            PolicyChangeListener.PolicyChangeEvent event = new PolicyChangeListener.PolicyChangeEvent(
                    eventKind,
                    ScopeType.CHAT,
                    chatKey,
                    chatId,
                    Set.copyOf(changedPaths),
                    nextSnapshot.composedCatalog());
            return new LockOutcome<>(result, nextSnapshot, event);
        });
    }

    public McpChatOverrideSummary inspectMcpChatOverrides(long chatId) {
        if (chatId <= 0) {
            return new McpChatOverrideSummary(null, null);
        }
        ComposedSnapshot snapshot = catalogProvider.currentSnapshot();
        String chatKey = Long.toString(chatId);
        List<String> instructionsOverride = null;
        List<String> overriddenFields = new ArrayList<>();
        for (String fieldPath : PolicyOverrideSchema.allowedFieldPaths(ScopeType.CHAT)) {
            if (!PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS.contains(fieldPath)) {
                continue;
            }
            ActiveOverride active = snapshot.activeOverrides().get(
                    new OverrideKey(ScopeType.CHAT, chatKey, fieldPath));
            if (active != null) {
                overriddenFields.add(fieldPath);
                if ("instructions".equals(fieldPath) && active.normalizedValue().isArray()) {
                    List<String> list = new ArrayList<>(active.normalizedValue().size());
                    for (JsonNode item : active.normalizedValue()) {
                        if (item != null && item.isString()) {
                            list.add(item.asString());
                        }
                    }
                    instructionsOverride = List.copyOf(list);
                }
            }
        }
        return new McpChatOverrideSummary(
                instructionsOverride,
                overriddenFields.isEmpty() ? null : List.copyOf(overriddenFields));
    }

    public Optional<PolicyMode> findActiveChatModeOverride(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        PolicyCatalog.PolicyPatch patch = catalogProvider.current().chatOverrides().get(chatId);
        return patch == null ? Optional.empty() : Optional.ofNullable(patch.mode());
    }

    public ScopeProvenance inspectScope(ScopeType scopeType, String scopeKey) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        ComposedSnapshot snapshot = catalogProvider.currentSnapshot();
        String canonicalKey = PolicyOverrideSchema.validateScopeKey(
                scopeType, scopeKey, snapshot.baselineCatalog());
        return buildScopeProvenance(snapshot, scopeType, canonicalKey);
    }

    public PromptPolicyOrigins resolvePromptPolicyOrigins(long chatId, Collection<String> contactTags) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        ComposedSnapshot snapshot = catalogProvider.currentSnapshot();
        List<String> normalizedTags = normalizeTagsList(contactTags);
        ResolvedPolicy effective = PolicyResolver.forStaticCatalog(snapshot.composedCatalog()).resolve(chatId, normalizedTags);
        return buildPromptPolicyOrigins(snapshot, chatId, effective);
    }

    private PromptPolicyOrigins buildPromptPolicyOrigins(
            ComposedSnapshot snapshot, long chatId, ResolvedPolicy effective) {
        String chatKey = Long.toString(chatId);
        Map<OverrideKey, ActiveOverride> active = snapshot.activeOverrides();
        PolicyCatalog composedCatalog = snapshot.composedCatalog();

        Map<String, PolicyOrigin> fieldOrigins = new LinkedHashMap<>();
        for (String fieldPath : List.of(
                "model",
                "mode",
                "cache_ttl",
                "reasoning_effort",
                "toolpack",
                "cold_start_voice_notes",
                "style_profile")) {
            fieldOrigins.put(
                    fieldPath,
                    resolveSingleFieldOrigin(snapshot, chatKey, fieldPath, effective, active));
        }

        // ADR 0007 §7: Trace additive instructions per contributing tier (profile -> modifiers -> chat)
        // mirroring PolicyResolver's deduplication order so adjacent lines from the same source group together.
        List<InstructionOriginGroup> instructionGroups = new ArrayList<>();
        Set<String> seenInstructions = new LinkedHashSet<>();

        PolicyCatalog.PrimaryProfile primary = composedCatalog.primaryProfiles().get(effective.primaryTag());
        if (primary != null && !primary.instructions().isEmpty()) {
            List<String> added = collectUnseen(primary.instructions(), seenInstructions);
            if (!added.isEmpty()) {
                ActiveOverride priSqlite = active.get(
                        new OverrideKey(ScopeType.PRIMARY_PROFILE, primary.name(), "instructions"));
                instructionGroups.add(new InstructionOriginGroup(
                        toOrigin(ScopeType.PRIMARY_PROFILE, primary.name(), priSqlite), added));
            }
        }

        for (String modName : effective.appliedModifiers()) {
            PolicyCatalog.ModifierOverlay modifier = composedCatalog.modifiers().get(modName);
            if (modifier != null && modifier.patch().instructions() != null && !modifier.patch().instructions().isEmpty()) {
                List<String> added = collectUnseen(modifier.patch().instructions(), seenInstructions);
                if (!added.isEmpty()) {
                    ActiveOverride modSqlite = active.get(new OverrideKey(ScopeType.MODIFIER, modName, "instructions"));
                    instructionGroups.add(new InstructionOriginGroup(
                            toOrigin(ScopeType.MODIFIER, modName, modSqlite), added));
                }
            }
        }

        PolicyCatalog.PolicyPatch chatPatch = composedCatalog.chatOverrides().get(chatId);
        if (chatPatch != null && chatPatch.instructions() != null && !chatPatch.instructions().isEmpty()) {
            List<String> added = collectUnseen(chatPatch.instructions(), seenInstructions);
            if (!added.isEmpty()) {
                ActiveOverride chatSqlite = active.get(new OverrideKey(ScopeType.CHAT, chatKey, "instructions"));
                instructionGroups.add(new InstructionOriginGroup(
                        toOrigin(ScopeType.CHAT, chatKey, chatSqlite), added));
            }
        }

        return new PromptPolicyOrigins(
                Collections.unmodifiableMap(fieldOrigins),
                List.copyOf(instructionGroups));
    }

    private PolicyOrigin resolveSingleFieldOrigin(
            ComposedSnapshot snapshot,
            String chatKey,
            String fieldPath,
            ResolvedPolicy effective,
            Map<OverrideKey, ActiveOverride> active) {
        ActiveOverride chatSqlite = active.get(new OverrideKey(ScopeType.CHAT, chatKey, fieldPath));
        if (chatSqlite != null) {
            return toOrigin(ScopeType.CHAT, chatKey, chatSqlite);
        }
        if (PolicyOverrideSchema.readNestedLeaf(snapshot.baselineTree(), ScopeType.CHAT, chatKey, fieldPath) != null) {
            return toOrigin(ScopeType.CHAT, chatKey, null);
        }

        List<String> mods = effective.appliedModifiers();
        for (int i = mods.size() - 1; i >= 0; i--) {
            String modName = mods.get(i);
            ActiveOverride modSqlite = active.get(new OverrideKey(ScopeType.MODIFIER, modName, fieldPath));
            if (modSqlite != null) {
                return toOrigin(ScopeType.MODIFIER, modName, modSqlite);
            }
            if (PolicyOverrideSchema.readNestedLeaf(
                    snapshot.baselineTree(), ScopeType.MODIFIER, modName, fieldPath) != null) {
                return toOrigin(ScopeType.MODIFIER, modName, null);
            }
        }

        String primaryName = effective.primaryTag();
        ActiveOverride priSqlite = active.get(new OverrideKey(ScopeType.PRIMARY_PROFILE, primaryName, fieldPath));
        if (priSqlite != null) {
            return toOrigin(ScopeType.PRIMARY_PROFILE, primaryName, priSqlite);
        }
        return toOrigin(ScopeType.PRIMARY_PROFILE, primaryName, null);
    }

    private static PolicyOrigin toOrigin(ScopeType scopeType, String scopeKey, ActiveOverride active) {
        if (active != null) {
            return new PolicyOrigin(scopeType, scopeKey, true, active.row().updatedBy());
        }
        return new PolicyOrigin(scopeType, scopeKey, false, null);
    }

    private static List<String> collectUnseen(List<String> lines, Set<String> seen) {
        List<String> added = new ArrayList<>();
        for (String line : lines) {
            if (line != null && seen.add(line)) {
                added.add(line);
            }
        }
        return List.copyOf(added);
    }

    public record PolicyOrigin(
            ScopeType scopeType,
            String scopeKey,
            boolean sqliteOverride,
            String updatedBy) {

        public String sourceId() {
            String storage = sqliteOverride
                    ? ("db:" + (updatedBy == null || updatedBy.isBlank() ? "admin" : updatedBy.trim()))
                    : "yaml";
            return "policy:" + scopeType.dbValue() + ":" + scopeKey + ":" + storage;
        }

        public String label() {
            String tierPrefix = switch (scopeType) {
                case DEFAULTS -> "defaults";
                case PRIMARY_PROFILE -> "profile: " + scopeKey;
                case MODIFIER -> "modifier: " + scopeKey;
                case CHAT -> "chat: " + scopeKey;
            };
            String storage = sqliteOverride
                    ? ("DB (" + (updatedBy == null || updatedBy.isBlank() ? "admin" : updatedBy.trim()) + ")")
                    : "YAML";
            return tierPrefix + " · " + storage;
        }

        public String kind() {
            return sqliteOverride ? "db" : "yaml";
        }
    }

    public record InstructionOriginGroup(PolicyOrigin origin, List<String> lines) {
        public InstructionOriginGroup {
            Objects.requireNonNull(origin, "origin must not be null");
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    public record PromptPolicyOrigins(
            Map<String, PolicyOrigin> fieldOrigins,
            List<InstructionOriginGroup> instructionGroups) {

        public PromptPolicyOrigins {
            fieldOrigins = fieldOrigins == null ? Map.of() : Map.copyOf(fieldOrigins);
            instructionGroups = instructionGroups == null ? List.of() : List.copyOf(instructionGroups);
        }

        public static PromptPolicyOrigins fromBaseline(ResolvedPolicy policy) {
            Objects.requireNonNull(policy, "policy must not be null");
            PolicyOrigin primaryYaml = new PolicyOrigin(ScopeType.PRIMARY_PROFILE, policy.primaryTag(), false, null);
            Map<String, PolicyOrigin> fields = new LinkedHashMap<>();
            for (String fieldPath : List.of(
                    "model",
                    "mode",
                    "cache_ttl",
                    "reasoning_effort",
                    "toolpack",
                    "cold_start_voice_notes",
                    "style_profile")) {
                fields.put(fieldPath, primaryYaml);
            }
            List<InstructionOriginGroup> groups = policy.instructions().isEmpty()
                    ? List.of()
                    : List.of(new InstructionOriginGroup(primaryYaml, policy.instructions()));
            return new PromptPolicyOrigins(Collections.unmodifiableMap(fields), groups);
        }
    }

    public ResolvedChatProvenance inspectResolvedChat(long chatId, Collection<String> contactTags) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        ComposedSnapshot snapshot = catalogProvider.currentSnapshot();
        List<String> normalizedTags = normalizeTagsList(contactTags);

        ResolvedPolicy effective = PolicyResolver.forStaticCatalog(snapshot.composedCatalog()).resolve(chatId, normalizedTags);
        ResolvedPolicy baseline = PolicyResolver.forStaticCatalog(snapshot.baselineCatalog()).resolve(chatId, normalizedTags);

        ObjectNode effectiveNode = toResolvedObjectNode(effective);
        ObjectNode baselineNode = toResolvedObjectNode(baseline);

        PolicyCatalog composedCatalog = snapshot.composedCatalog();
        PolicyCatalog baselineCatalog = snapshot.baselineCatalog();
        List<PolicyCatalog.PrimaryProfile> matchedPrimaries = normalizedTags.stream()
                .map(composedCatalog.primaryProfiles()::get)
                .filter(Objects::nonNull)
                .toList();
        List<PolicyCatalog.PrimaryProfile> matchedBaselinePrimaries = normalizedTags.stream()
                .map(baselineCatalog.primaryProfiles()::get)
                .filter(Objects::nonNull)
                .toList();

        Map<OverrideKey, ActiveOverride> active = snapshot.activeOverrides();
        Map<OverrideKey, QuarantineWarning> quarantined = indexQuarantine(snapshot.quarantineWarnings());
        String chatKey = Long.toString(chatId);

        List<FieldProvenance> fields = new ArrayList<>();
        for (String fieldPath : PolicyOverrideSchema.allowedFieldPaths(ScopeType.CHAT)) {
            JsonNode effVal = readNodePath(effectiveNode, fieldPath);
            JsonNode baseVal = readNodePath(baselineNode, fieldPath);
            OverrideKey chatOverrideKey = new OverrideKey(ScopeType.CHAT, chatKey, fieldPath);
            QuarantineWarning chatWarning = quarantined.get(chatOverrideKey);

            WinningSource source = resolveWinningSource(
                    snapshot,
                    chatId,
                    chatKey,
                    fieldPath,
                    effective,
                    matchedPrimaries,
                    matchedBaselinePrimaries,
                    active);

            fields.add(new FieldProvenance(
                    fieldPath,
                    effVal,
                    baseVal,
                    source.tier(),
                    source.overridden(),
                    source.updatedAt(),
                    source.updatedBy(),
                    chatWarning != null,
                    chatWarning == null ? null : chatWarning.reason()));
        }

        return new ResolvedChatProvenance(
                chatId,
                normalizedTags,
                effective.primaryTag(),
                effective.appliedModifiers(),
                List.copyOf(fields));
    }

    public PolicySnapshotView inspectAll() {
        ComposedSnapshot snapshot = catalogProvider.currentSnapshot();
        ScopeProvenance defaults = buildScopeProvenance(
                snapshot, ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY);

        Map<String, ScopeProvenance> primaries = new LinkedHashMap<>();
        for (String name : snapshot.baselineCatalog().primaryProfiles().keySet()) {
            primaries.put(name, buildScopeProvenance(snapshot, ScopeType.PRIMARY_PROFILE, name));
        }

        Map<String, ScopeProvenance> modifiers = new LinkedHashMap<>();
        for (String name : snapshot.baselineCatalog().modifiers().keySet()) {
            modifiers.put(name, buildScopeProvenance(snapshot, ScopeType.MODIFIER, name));
        }

        TreeSet<Long> chatIds = new TreeSet<>(snapshot.composedCatalog().chatOverrides().keySet());
        for (OverrideKey key : snapshot.activeOverrides().keySet()) {
            if (key.scopeType() == ScopeType.CHAT) {
                chatIds.add(Long.parseLong(key.scopeKey()));
            }
        }
        Map<String, ScopeProvenance> chats = new LinkedHashMap<>();
        for (Long chatId : chatIds) {
            String key = Long.toString(chatId);
            chats.put(key, buildScopeProvenance(snapshot, ScopeType.CHAT, key));
        }

        return new PolicySnapshotView(
                snapshot.quarantineWarnings(),
                defaults,
                Collections.unmodifiableMap(primaries),
                Collections.unmodifiableMap(modifiers),
                Collections.unmodifiableMap(chats),
                snapshot.composedCatalog().toolpacks());
    }

    public String exportEffectiveYaml() {
        return catalogProvider.exportEffectiveYaml();
    }

    public List<QuarantineWarning> quarantineWarnings() {
        return catalogProvider.quarantineWarnings();
    }

    public int activeOverridesCount() {
        return catalogProvider.activeOverridesCount();
    }

    private List<PolicyOverride> buildCandidateOverrides(
            ComposedSnapshot snapshot,
            ScopeType scopeType,
            String canonicalKey,
            List<PolicyOverride> upserts,
            Set<String> clears) {
        Map<OverrideKey, PolicyOverride> merged = new LinkedHashMap<>();
        for (Map.Entry<OverrideKey, ActiveOverride> entry : snapshot.activeOverrides().entrySet()) {
            merged.put(entry.getKey(), entry.getValue().row());
        }
        for (String clearPath : clears) {
            merged.remove(new OverrideKey(scopeType, canonicalKey, clearPath));
        }
        for (PolicyOverride row : upserts) {
            merged.put(new OverrideKey(scopeType, canonicalKey, row.fieldPath()), row);
        }
        return List.copyOf(merged.values());
    }

    private ComposedSnapshot validateAndBuildSnapshot(
            ComposedSnapshot snapshot,
            List<PolicyOverride> candidateActiveOverrides,
            ScopeType targetScopeType,
            String targetScopeKey,
            List<PolicyOverride> upserts,
            Set<String> clears) {
        ObjectNode tree = snapshot.baselineTree().deepCopy();
        for (PolicyOverride row : candidateActiveOverrides) {
            ScopeType st = ScopeType.fromWire(row.scopeType());
            JsonNode rawJson = readJsonValue(row.valueJson());
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(st, row.fieldPath());
            JsonNode normalized = PolicyOverrideSchema.validateAndNormalizeValue(spec, rawJson, jsonMapper);
            PolicyOverrideSchema.setNestedLeaf(tree, st, row.scopeKey(), spec.fieldPath(), normalized);
        }
        // Fail fast if any newly mutated field fails PolicyLoader validation (do NOT silently quarantine a write).
        policyLoader.loadTree(tree);

        List<PolicyOverride> fullCandidateRows = mergeWithPersistedQuarantines(
                targetScopeType, targetScopeKey, upserts, clears);
        ComposedSnapshot candidate = catalogProvider.buildSnapshotFromOverrides(snapshot, fullCandidateRows);
        for (PolicyOverride upsert : upserts) {
            OverrideKey key = new OverrideKey(targetScopeType, targetScopeKey, upsert.fieldPath());
            if (!candidate.activeOverrides().containsKey(key)) {
                throw new PolicyValidationException(
                        "Policy override rejected for (" + targetScopeType.dbValue()
                                + ", " + targetScopeKey + ", " + upsert.fieldPath() + ")");
            }
        }
        return candidate;
    }

    private ComposedSnapshot validateAndBuildSnapshotAfterScopeReset(
            ComposedSnapshot snapshot,
            List<PolicyOverride> remainingActive,
            ScopeType resetScopeType,
            String resetScopeKey) {
        ObjectNode tree = snapshot.baselineTree().deepCopy();
        for (PolicyOverride row : remainingActive) {
            ScopeType st = ScopeType.fromWire(row.scopeType());
            JsonNode rawJson = readJsonValue(row.valueJson());
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(st, row.fieldPath());
            JsonNode normalized = PolicyOverrideSchema.validateAndNormalizeValue(spec, rawJson, jsonMapper);
            PolicyOverrideSchema.setNestedLeaf(tree, st, row.scopeKey(), spec.fieldPath(), normalized);
        }
        policyLoader.loadTree(tree);

        List<PolicyOverride> persisted = repository.findAll();
        List<PolicyOverride> fullRemaining = new ArrayList<>(persisted.size());
        for (PolicyOverride row : persisted) {
            if (!(resetScopeType.dbValue().equals(row.scopeType())
                    && resetScopeKey.equals(row.scopeKey()))) {
                fullRemaining.add(row);
            }
        }
        return catalogProvider.buildSnapshotFromOverrides(snapshot, fullRemaining);
    }

    private List<PolicyOverride> mergeWithPersistedQuarantines(
            ScopeType targetScopeType,
            String targetScopeKey,
            List<PolicyOverride> upserts,
            Set<String> clears) {
        List<PolicyOverride> persisted = repository.findAll();
        Map<String, PolicyOverride> upsertByPath = new LinkedHashMap<>();
        for (PolicyOverride u : upserts) {
            upsertByPath.put(u.fieldPath(), u);
        }
        List<PolicyOverride> result = new ArrayList<>(persisted.size() + upserts.size());
        for (PolicyOverride row : persisted) {
            boolean sameScope = targetScopeType.dbValue().equals(row.scopeType())
                    && targetScopeKey.equals(row.scopeKey());
            if (sameScope && (clears.contains(row.fieldPath()) || upsertByPath.containsKey(row.fieldPath()))) {
                continue;
            }
            result.add(row);
        }
        result.addAll(upserts);
        return result;
    }

    private ScopeProvenance buildScopeProvenance(
            ComposedSnapshot snapshot, ScopeType scopeType, String canonicalKey) {
        ObjectNode effectiveRoot = jsonMapper.valueToTree(yamlSerializer.toYamlRoot(snapshot.composedCatalog()));
        ObjectNode baselineRoot = jsonMapper.valueToTree(yamlSerializer.toYamlRoot(snapshot.baselineCatalog()));
        Map<OverrideKey, QuarantineWarning> quarantined = indexQuarantine(snapshot.quarantineWarnings());

        List<FieldProvenance> fields = new ArrayList<>();
        for (String fieldPath : PolicyOverrideSchema.allowedFieldPaths(scopeType)) {
            JsonNode effVal = PolicyOverrideSchema.readNestedLeaf(effectiveRoot, scopeType, canonicalKey, fieldPath);
            JsonNode baseVal = PolicyOverrideSchema.readNestedLeaf(baselineRoot, scopeType, canonicalKey, fieldPath);
            if (scopeType == ScopeType.PRIMARY_PROFILE
                    && PolicyOverrideSchema.fieldsFor(ScopeType.DEFAULTS).containsKey(fieldPath)) {
                // ADR 0008 §1: Sparse primary-profile focus.* inherits defaults when unset in YAML/SQLite.
                if (effVal == null) {
                    effVal = PolicyOverrideSchema.readNestedLeaf(
                            effectiveRoot, ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY, fieldPath);
                }
                if (baseVal == null) {
                    baseVal = PolicyOverrideSchema.readNestedLeaf(
                            baselineRoot, ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY, fieldPath);
                }
            }
            OverrideKey overrideKey = new OverrideKey(scopeType, canonicalKey, fieldPath);
            ActiveOverride active = snapshot.activeOverrides().get(overrideKey);
            QuarantineWarning warning = quarantined.get(overrideKey);

            SourceTier sourceTier;
            boolean overridden;
            Instant updatedAt;
            String updatedBy;
            if (active != null) {
                sourceTier = SourceTier.SQLITE_OVERRIDE;
                overridden = true;
                updatedAt = active.row().updatedAt();
                updatedBy = active.row().updatedBy();
            } else {
                overridden = false;
                updatedAt = null;
                updatedBy = null;
                sourceTier = switch (scopeType) {
                    case DEFAULTS -> SourceTier.DEFAULT;
                    case PRIMARY_PROFILE -> {
                        if (effVal == null) {
                            yield null;
                        }
                        boolean explicitInYaml = PolicyOverrideSchema.readNestedLeaf(
                                snapshot.baselineTree(), ScopeType.PRIMARY_PROFILE, canonicalKey, fieldPath) != null;
                        yield (explicitInYaml && warning == null) ? SourceTier.PROFILE : SourceTier.DEFAULT;
                    }
                    case MODIFIER -> effVal != null ? SourceTier.MODIFIER : null;
                    case CHAT -> effVal != null ? SourceTier.YAML_CHAT_OVERRIDE : null;
                };
            }

            fields.add(new FieldProvenance(
                    fieldPath,
                    effVal,
                    baseVal,
                    sourceTier,
                    overridden,
                    updatedAt,
                    updatedBy,
                    warning != null,
                    warning == null ? null : warning.reason()));
        }

        String description = resolveScopeDescription(snapshot.composedCatalog(), scopeType, canonicalKey);
        return new ScopeProvenance(scopeType, canonicalKey, List.copyOf(fields), description);
    }

    private static String resolveScopeDescription(
            PolicyCatalog catalog, ScopeType scopeType, String canonicalKey) {
        return switch (scopeType) {
            case PRIMARY_PROFILE -> {
                PolicyCatalog.PrimaryProfile profile = catalog.primaryProfiles().get(canonicalKey);
                yield profile == null ? null : profile.description();
            }
            case MODIFIER -> {
                PolicyCatalog.ModifierOverlay modifier = catalog.modifiers().get(canonicalKey);
                yield modifier == null ? null : modifier.description();
            }
            default -> null;
        };
    }

    private WinningSource resolveWinningSource(
            ComposedSnapshot snapshot,
            long chatId,
            String chatKey,
            String fieldPath,
            ResolvedPolicy effective,
            List<PolicyCatalog.PrimaryProfile> matchedPrimaries,
            List<PolicyCatalog.PrimaryProfile> matchedBaselinePrimaries,
            Map<OverrideKey, ActiveOverride> active) {
        ActiveOverride chatSqlite = active.get(new OverrideKey(ScopeType.CHAT, chatKey, fieldPath));
        if (chatSqlite != null) {
            return WinningSource.sqlite(chatSqlite.row());
        }
        boolean chatYamlExplicit = PolicyOverrideSchema.readNestedLeaf(
                snapshot.baselineTree(), ScopeType.CHAT, chatKey, fieldPath) != null;

        if ("instructions".equals(fieldPath)) {
            List<String> mods = effective.appliedModifiers();
            for (int i = mods.size() - 1; i >= 0; i--) {
                ActiveOverride modSqlite = active.get(new OverrideKey(ScopeType.MODIFIER, mods.get(i), fieldPath));
                if (modSqlite != null) {
                    return WinningSource.sqlite(modSqlite.row());
                }
            }
            ActiveOverride priSqlite = active.get(
                    new OverrideKey(ScopeType.PRIMARY_PROFILE, effective.primaryTag(), fieldPath));
            if (priSqlite != null) {
                return WinningSource.sqlite(priSqlite.row());
            }
            PolicyCatalog.PolicyPatch baseChat = snapshot.baselineCatalog().chatOverrides().get(chatId);
            if (baseChat != null && baseChat.instructions() != null && !baseChat.instructions().isEmpty()) {
                return new WinningSource(SourceTier.YAML_CHAT_OVERRIDE, false, null, null);
            }
            for (String mod : mods) {
                PolicyCatalog.ModifierOverlay baseMod = snapshot.baselineCatalog().modifiers().get(mod);
                if (baseMod != null
                        && baseMod.patch().instructions() != null
                        && !baseMod.patch().instructions().isEmpty()) {
                    return new WinningSource(SourceTier.MODIFIER, false, null, null);
                }
            }
            return new WinningSource(SourceTier.PROFILE, false, null, null);
        }

        if (chatYamlExplicit) {
            return new WinningSource(SourceTier.YAML_CHAT_OVERRIDE, false, null, null);
        }

        if ("pickup_curve.availability_windows".equals(fieldPath)
                || "pickup_curve.allow_emergency_quiet_hours_bypass".equals(fieldPath)) {
            boolean isWindows = "pickup_curve.availability_windows".equals(fieldPath);
            List<String> mods = effective.appliedModifiers();
            for (int i = mods.size() - 1; i >= 0; i--) {
                ActiveOverride modSqlite = active.get(new OverrideKey(ScopeType.MODIFIER, mods.get(i), fieldPath));
                if (modSqlite != null) {
                    return WinningSource.sqlite(modSqlite.row());
                }
            }
            for (int i = matchedPrimaries.size() - 1; i >= 0; i--) {
                ActiveOverride priSqlite = active.get(new OverrideKey(
                        ScopeType.PRIMARY_PROFILE, matchedPrimaries.get(i).name(), fieldPath));
                if (priSqlite != null) {
                    return WinningSource.sqlite(priSqlite.row());
                }
            }
            for (String mod : mods) {
                PolicyCatalog.ModifierOverlay baseMod = snapshot.baselineCatalog().modifiers().get(mod);
                if (baseMod != null && baseMod.patch().pickupCurve() != null) {
                    boolean set = isWindows
                            ? baseMod.patch().pickupCurve().availabilityWindows() != null
                            : baseMod.patch().pickupCurve().allowEmergencyQuietHoursBypass() != null;
                    if (set) {
                        return new WinningSource(SourceTier.MODIFIER, false, null, null);
                    }
                }
            }
            for (PolicyCatalog.PrimaryProfile basePri : matchedBaselinePrimaries) {
                boolean explicit = isWindows
                        ? basePri.explicitAvailabilityWindows()
                        : basePri.explicitAllowEmergencyQuietHoursBypass();
                if (explicit) {
                    return new WinningSource(SourceTier.PROFILE, false, null, null);
                }
            }
            String defaultField = isWindows
                    ? "availability_windows"
                    : "allow_emergency_quiet_hours_bypass";
            ActiveOverride defSqlite = active.get(
                    new OverrideKey(ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY, defaultField));
            if (defSqlite != null) {
                return WinningSource.sqlite(defSqlite.row());
            }
            return new WinningSource(SourceTier.DEFAULT, false, null, null);
        }

        List<String> mods = effective.appliedModifiers();
        for (int i = mods.size() - 1; i >= 0; i--) {
            String modName = mods.get(i);
            ActiveOverride modSqlite = active.get(new OverrideKey(ScopeType.MODIFIER, modName, fieldPath));
            if (modSqlite != null) {
                return WinningSource.sqlite(modSqlite.row());
            }
            if (PolicyOverrideSchema.readNestedLeaf(
                    snapshot.baselineTree(), ScopeType.MODIFIER, modName, fieldPath) != null) {
                return new WinningSource(SourceTier.MODIFIER, false, null, null);
            }
        }

        String primaryName = effective.primaryTag();
        ActiveOverride priSqlite = active.get(new OverrideKey(ScopeType.PRIMARY_PROFILE, primaryName, fieldPath));
        if (priSqlite != null) {
            return WinningSource.sqlite(priSqlite.row());
        }

        boolean explicitInProfileYaml = PolicyOverrideSchema.readNestedLeaf(
                snapshot.baselineTree(), ScopeType.PRIMARY_PROFILE, primaryName, fieldPath) != null;
        if (!explicitInProfileYaml && PolicyOverrideSchema.fieldsFor(ScopeType.DEFAULTS).containsKey(fieldPath)) {
            ActiveOverride defSqlite = active.get(
                    new OverrideKey(ScopeType.DEFAULTS, PolicyOverrideSchema.DEFAULTS_SCOPE_KEY, fieldPath));
            if (defSqlite != null) {
                return WinningSource.sqlite(defSqlite.row());
            }
            return new WinningSource(SourceTier.DEFAULT, false, null, null);
        }
        return new WinningSource(SourceTier.PROFILE, false, null, null);
    }

    private ObjectNode toResolvedObjectNode(ResolvedPolicy policy) {
        PolicyCatalog.PolicyPatch asPatch = new PolicyCatalog.PolicyPatch(
                policy.mode(),
                policy.honchoSync(),
                policy.allowedHonchoScopes(),
                policy.toolpack(),
                policy.model(),
                policy.reasoningEffort(),
                policy.cacheTtl(),
                policy.sessionIdleTtl(),
                policy.coldStartVoiceNotes(),
                policy.instructions(),
                new PickupCurve.Patch(
                        policy.pickupCurve().minDelay(),
                        policy.pickupCurve().maxDelay(),
                        policy.pickupCurve().urgencyMultiplier(),
                        policy.pickupCurve().availabilityWindows(),
                        policy.pickupCurve().allowEmergencyQuietHoursBypass()),
                new MediaRules.Patch(
                        policy.mediaRules().unknownMediaAction(),
                        toMediaRulePatch(policy.mediaRules().photo()),
                        toMediaRulePatch(policy.mediaRules().voice()),
                        toMediaRulePatch(policy.mediaRules().audio()),
                        toMediaRulePatch(policy.mediaRules().videoNote()),
                        toMediaRulePatch(policy.mediaRules().video()),
                        toMediaRulePatch(policy.mediaRules().gif()),
                        new MediaRules.StickerRulePatch(
                                policy.mediaRules().sticker().staticAction(),
                                policy.mediaRules().sticker().animatedAction(),
                                policy.mediaRules().sticker().maxSizeBytes(),
                                policy.mediaRules().sticker().exceedAction()),
                        new MediaRules.DocumentRulePatch(
                                policy.mediaRules().document().action(),
                                policy.mediaRules().document().maxSizeBytes(),
                                policy.mediaRules().document().allowedExtensions(),
                                policy.mediaRules().document().allowedMimeTypes(),
                                policy.mediaRules().document().exceedAction(),
                                policy.mediaRules().document().disallowedAction())),
                policy.earlyReadBeforeLlm(),
                policy.styleSampleTurns(),
                policy.sttModel(),
                policy.sttExtractTone(),
                policy.visionSummaryModel(),
                policy.initialHistoryBudgetTokens(),
                policy.dynamicContextBudgetTokens(),
                policy.typingPatience(),
                new PolicyCatalog.FocusPatch(
                        policy.focus().halfLife(),
                        policy.focus().peerMessageBoost(),
                        policy.focus().pickupExponent(),
                        policy.focus().warmMinDelay(),
                        policy.focus().warmMaxDelay(),
                        policy.focus().highFocusMeanHold(),
                        policy.focus().lowFocusMeanHold()),
                new TakeoverCooldown.Patch(
                        policy.takeoverCooldown().outgoingMessage(),
                        policy.takeoverCooldown().readReceipt(),
                        policy.takeoverCooldown().draft()),
                policy.styleProfile());

        PolicyCatalog singleChatCatalog = new PolicyCatalog(
                catalogProvider.baselineCatalog().defaults(),
                catalogProvider.baselineCatalog().toolpacks(),
                catalogProvider.baselineCatalog().primaryProfiles(),
                Map.of(),
                Map.of(policy.chatId(), asPatch));
        ObjectNode root = jsonMapper.valueToTree(yamlSerializer.toYamlRoot(singleChatCatalog));
        JsonNode chatNode = root.path("chat_overrides").path(Long.toString(policy.chatId()));
        return chatNode instanceof ObjectNode obj ? obj : jsonMapper.createObjectNode();
    }

    private static MediaRules.MediaRulePatch toMediaRulePatch(MediaRules.MediaRule rule) {
        return new MediaRules.MediaRulePatch(
                rule.action(), rule.maxDurationSec(), rule.maxSizeBytes(), rule.exceedAction());
    }

    private static JsonNode readNodePath(ObjectNode node, String fieldPath) {
        JsonNode cursor = node;
        for (String segment : fieldPath.split("\\.")) {
            if (cursor == null || !cursor.isObject()) {
                return null;
            }
            cursor = cursor.get(segment);
        }
        return (cursor == null || cursor.isMissingNode() || cursor.isNull()) ? null : cursor;
    }

    private static Map<OverrideKey, QuarantineWarning> indexQuarantine(List<QuarantineWarning> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return Map.of();
        }
        Map<OverrideKey, QuarantineWarning> map = new LinkedHashMap<>();
        for (QuarantineWarning warning : warnings) {
            try {
                ScopeType st = ScopeType.fromWire(warning.scopeType());
                map.put(new OverrideKey(st, warning.scopeKey(), warning.fieldPath()), warning);
            } catch (RuntimeException ignored) {
                // Ignore malformed scope_type in quarantine indexing.
            }
        }
        return map;
    }

    private JsonNode readJsonValue(String valueJson) {
        try {
            return jsonMapper.readTree(valueJson);
        } catch (JacksonException ex) {
            throw new PolicyValidationException("Invalid stored value_json: " + ex.getOriginalMessage(), ex);
        }
    }

    private String serializeJson(JsonNode node) {
        try {
            return jsonMapper.writeValueAsString(node);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize override value_json", ex);
        }
    }

    private Map<String, JsonNode> validateAndNormalizeSetFields(
            ScopeType scopeType, Map<String, JsonNode> setFields) {
        Map<String, JsonNode> validatedSets = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : setFields.entrySet()) {
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(scopeType, entry.getKey());
            JsonNode normalizedValue = PolicyOverrideSchema.validateAndNormalizeValue(
                    spec, entry.getValue(), jsonMapper);
            if ("style_profile".equals(spec.fieldPath())) {
                String librarySlug = PolicyCatalog.extractStyleLibrarySlug(normalizedValue.asString());
                if (librarySlug != null && !catalogProvider.styleLibraryExists(librarySlug)) {
                    throw new PolicyValidationException(
                            "Unknown style library profile '" + librarySlug + "'");
                }
            }
            validatedSets.put(spec.fieldPath(), normalizedValue);
        }
        return validatedSets;
    }

    private static String normalizeUpdatedBy(String updatedBy) {
        if (updatedBy == null || updatedBy.isBlank()) {
            throw new IllegalArgumentException("updated_by must not be blank");
        }
        return updatedBy.strip();
    }

    private static List<String> normalizeTagsList(Collection<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag != null) {
                String trimmed = tag.strip();
                if (!trimmed.isEmpty()) {
                    deduped.add(trimmed);
                }
            }
        }
        return List.copyOf(deduped);
    }

    private record WinningSource(
            SourceTier tier, boolean overridden, Instant updatedAt, String updatedBy) {
        static WinningSource sqlite(PolicyOverride row) {
            return new WinningSource(
                    SourceTier.SQLITE_OVERRIDE, true, row.updatedAt(), row.updatedBy());
        }
    }

    public enum SourceTier {
        DEFAULT("default"),
        PROFILE("profile"),
        MODIFIER("modifier"),
        YAML_CHAT_OVERRIDE("yaml_chat_override"),
        SQLITE_OVERRIDE("sqlite_override");

        private final String wireValue;

        SourceTier(String wireValue) {
            this.wireValue = wireValue;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FieldProvenance(
            @JsonProperty("field_path") String fieldPath,
            @JsonProperty("effective_value") JsonNode effectiveValue,
            @JsonProperty("baseline_value") JsonNode baselineValue,
            @JsonProperty("source_tier") SourceTier sourceTier,
            @JsonProperty("overridden") boolean overridden,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("updated_by") String updatedBy,
            @JsonProperty("quarantined") boolean quarantined,
            @JsonProperty("quarantine_reason") String quarantineReason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScopeProvenance(
            @JsonProperty("scope_type") ScopeType scopeType,
            @JsonProperty("scope_key") String scopeKey,
            @JsonProperty("fields") List<FieldProvenance> fields,
            @JsonProperty("description") String description) {}

    public record ResolvedChatProvenance(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("primary_profile") String primaryProfile,
            @JsonProperty("applied_modifiers") List<String> appliedModifiers,
            @JsonProperty("fields") List<FieldProvenance> fields) {}

    public record McpChatOverrideSummary(
            List<String> instructionsOverride,
            List<String> overriddenFields) {}

    public record PolicySnapshotView(
            @JsonProperty("quarantine_warnings") List<QuarantineWarning> quarantineWarnings,
            @JsonProperty("defaults") ScopeProvenance defaults,
            @JsonProperty("primary_profiles") Map<String, ScopeProvenance> primaryProfiles,
            @JsonProperty("modifiers") Map<String, ScopeProvenance> modifiers,
            @JsonProperty("chat_overrides") Map<String, ScopeProvenance> chatOverrides,
            @JsonProperty("toolpacks") Map<String, List<String>> toolpacks) {}
}
