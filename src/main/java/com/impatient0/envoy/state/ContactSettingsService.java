package com.impatient0.envoy.state;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;
import org.jdbi.v3.core.Jdbi;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transport-agnostic service owning Envoy per-chat contact settings, Honcho external peer links,
 * and autonomy pause latches (ADR 0006 §2–§4), coordinating atomic per-chat {@code mode} override
 * commits in {@code policy_overrides} via {@link PolicyOverrideService} (ADR 0007 §1).
 */
public class ContactSettingsService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final String DEFAULT_UPDATED_BY = "mcp";

    private final ChatSettingsRepository repository;
    private final PolicyResolver policyResolver;
    private final PolicyOverrideService policyOverrideService;
    private final Jdbi jdbi;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Object> chatLocks = new ConcurrentHashMap<>();
    private volatile LongConsumer tagsChangedListener;

    public ContactSettingsService(
            ChatSettingsRepository repository,
            PolicyResolver policyResolver,
            JsonMapper jsonMapper,
            Clock clock) {
        this(repository, policyResolver, null, null, jsonMapper, clock, null);
    }

    public ContactSettingsService(
            ChatSettingsRepository repository,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock) {
        this(repository, policyResolver, policyOverrideService, jdbi, jsonMapper, clock, null);
    }

    public ContactSettingsService(
            ChatSettingsRepository repository,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            Jdbi jdbi,
            JsonMapper jsonMapper,
            Clock clock,
            LongConsumer tagsChangedListener) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.policyOverrideService = policyOverrideService;
        this.jdbi = jdbi;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tagsChangedListener = tagsChangedListener;
    }

    public void setTagsChangedListener(LongConsumer tagsChangedListener) {
        this.tagsChangedListener = tagsChangedListener;
    }

    public Optional<ContactSettings> findByChatId(long chatId) {
        requirePositiveChatId(chatId);
        return repository.findByChatId(chatId).map(this::toDomain);
    }

    public ContactSettings getOrDefault(long chatId) {
        requirePositiveChatId(chatId);
        return repository.findByChatId(chatId)
                .map(this::toDomain)
                .orElseGet(() -> ContactSettings.defaultFor(chatId));
    }

    public List<ContactSettings> listAll() {
        return repository.findAll().stream()
                .map(this::toDomain)
                .toList();
    }

    public ResolvedPolicy resolvePolicy(long chatId) {
        ContactSettings settings = getOrDefault(chatId);
        return policyResolver.resolve(chatId, settings.tags());
    }

    public PolicyMode activeModeOverride(long chatId) {
        requirePositiveChatId(chatId);
        return policyResolver.activeChatModeOverride(chatId);
    }

    public ContactSettings updateSettings(
            long chatId,
            Collection<String> tags,
            PolicyMode modeOverride,
            boolean clearModeOverride,
            String externalPeerId,
            boolean clearExternalPeerId) {
        return updateSettings(
                chatId,
                tags,
                modeOverride,
                clearModeOverride,
                externalPeerId,
                clearExternalPeerId,
                DEFAULT_UPDATED_BY);
    }

    public ContactSettings updateSettings(
            long chatId,
            Collection<String> tags,
            PolicyMode modeOverride,
            boolean clearModeOverride,
            String externalPeerId,
            boolean clearExternalPeerId,
            String updatedBy) {
        return updateSettings(
                chatId,
                tags,
                modeOverride,
                clearModeOverride,
                externalPeerId,
                clearExternalPeerId,
                Map.of(),
                Set.of(),
                null,
                updatedBy);
    }

    public ContactSettings updateSettings(
            long chatId,
            Collection<String> tags,
            PolicyMode modeOverride,
            boolean clearModeOverride,
            String externalPeerId,
            boolean clearExternalPeerId,
            Map<String, JsonNode> policySetFields,
            Set<String> policyClearFields,
            Set<String> allowedPolicyFields,
            String updatedBy) {
        requirePositiveChatId(chatId);
        if (modeOverride != null && clearModeOverride) {
            throw new IllegalArgumentException("mode_override and clear_mode_override cannot both be set");
        }
        if (externalPeerId != null && clearExternalPeerId) {
            throw new IllegalArgumentException("external_peer_id and clear_external_peer_id cannot both be set");
        }
        if (externalPeerId != null && externalPeerId.isBlank()) {
            throw new IllegalArgumentException(
                    "external_peer_id must not be blank (use clear_external_peer_id=true to clear)");
        }
        String actor = (updatedBy == null || updatedBy.isBlank()) ? DEFAULT_UPDATED_BY : updatedBy.strip();
        Map<String, JsonNode> extraSetFields = policySetFields == null ? Map.of() : policySetFields;
        Set<String> extraClearFields = policyClearFields == null ? Set.of() : policyClearFields;

        ContactSettings updated;
        boolean tagsChanged;
        synchronized (lockFor(chatId)) {
            ContactSettings current = getOrDefault(chatId);
            List<String> nextTags = tags == null ? current.tags() : normalizeTags(tags);
            tagsChanged = !current.tags().equals(nextTags);
            String nextExternalPeerId = clearExternalPeerId
                    ? null
                    : (externalPeerId != null ? externalPeerId.strip() : current.externalPeerId());

            if (policyOverrideService == null) {
                if (modeOverride != null || !extraSetFields.isEmpty() || !extraClearFields.isEmpty()) {
                    throw new IllegalStateException(
                            "PolicyOverrideService is required to mutate per-chat policy_overrides");
                }
                validateRunnableModel(policyResolver.catalogProvider().current(), chatId, nextTags);
                Instant now = clock.instant();
                repository.upsertConfiguration(
                        chatId,
                        serializeTags(nextTags),
                        nextExternalPeerId,
                        now);
                updated = repository.findByChatId(chatId)
                        .map(this::toDomain)
                        .orElseThrow(() -> new IllegalStateException(
                                "Missing persisted chat_settings for chat " + chatId));
            } else {
                updated = policyOverrideService.executeChatSettingsMutation(
                        chatId,
                        modeOverride,
                        clearModeOverride,
                        extraSetFields,
                        extraClearFields,
                        allowedPolicyFields,
                        actor,
                        candidateCatalog -> validateRunnableModel(candidateCatalog, chatId, nextTags),
                        handle -> {
                            Instant now = clock.instant();
                            ChatSettingsRepository txRepo = handle.attach(ChatSettingsRepository.class);
                            txRepo.upsertConfiguration(
                                    chatId,
                                    serializeTags(nextTags),
                                    nextExternalPeerId,
                                    now);
                            return txRepo.findByChatId(chatId)
                                    .map(this::toDomain)
                                    .orElseThrow(() -> new IllegalStateException(
                                            "Missing persisted chat_settings for chat " + chatId));
                        });
            }
        }
        if (tagsChanged) {
            LongConsumer listener = this.tagsChangedListener;
            if (listener != null) {
                listener.accept(chatId);
            }
        }
        return updated;
    }

    private static void validateRunnableModel(
            PolicyCatalog candidateCatalog, long chatId, List<String> nextTags) {
        // ADR 0006 §3, ADR 0007 §1: Reject active mode/tag combinations without a runnable model before persisting.
        ResolvedPolicy resolved = PolicyResolver.forStaticCatalog(candidateCatalog).resolve(chatId, nextTags);
        if ((resolved.mode() == PolicyMode.SHADOW_DRAFT || resolved.mode() == PolicyMode.AUTONOMOUS)
                && (resolved.model() == null
                        || resolved.model().isBlank()
                        || "none".equalsIgnoreCase(resolved.model().strip()))) {
            throw new IllegalArgumentException(
                    "Cannot set mode '" + resolved.mode().yamlValue()
                            + "' for chat " + chatId
                            + " because resolved policy '" + resolved.primaryTag()
                            + "' has no runnable model");
        }
    }

    public ContactSettings pauseChat(long chatId, String reason) {
        requirePositiveChatId(chatId);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason must not be blank");
        }
        String normalizedReason = reason.strip();

        synchronized (lockFor(chatId)) {
            Instant now = clock.instant();
            repository.pauseChat(chatId, normalizedReason, now, now);
            return repository.findByChatId(chatId)
                    .map(this::toDomain)
                    .orElseThrow(() -> new IllegalStateException("Missing paused chat_settings for chat " + chatId));
        }
    }

    public ContactSettings resumeChat(long chatId) {
        requirePositiveChatId(chatId);
        synchronized (lockFor(chatId)) {
            repository.clearPauseLatch(chatId, clock.instant());
            return getOrDefault(chatId);
        }
    }

    /**
     * Clears the Envoy-owned pause latch when {@code autonomy_paused} is true and the connector's
     * factual {@code last_human_message_at} strictly postdates {@code paused_at} (ADR 0006 §4).
     */
    public boolean reconcileHumanMessage(long chatId, Instant humanMessageAt) {
        requirePositiveChatId(chatId);
        if (humanMessageAt == null) {
            return false;
        }
        synchronized (lockFor(chatId)) {
            Optional<ChatSettings> existingOpt = repository.findByChatId(chatId);
            if (existingOpt.isEmpty()) {
                return false;
            }
            ChatSettings existing = existingOpt.get();
            if (!existing.autonomyPaused()) {
                return false;
            }
            Instant pausedAt = existing.pausedAt();
            if (pausedAt != null && !humanMessageAt.isAfter(pausedAt)) {
                return false;
            }
            return repository.clearPauseLatch(chatId, clock.instant()) > 0;
        }
    }

    private ContactSettings toDomain(ChatSettings row) {
        List<String> tags = parseTags(row.chatId(), row.tagsJson());
        return new ContactSettings(
                row.chatId(),
                true,
                tags,
                row.externalPeerId(),
                row.autonomyPaused(),
                row.autonomyPausedReason(),
                row.pausedAt(),
                row.createdAt(),
                row.updatedAt());
    }

    private List<String> parseTags(long chatId, String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = jsonMapper.readValue(tagsJson, STRING_LIST_TYPE);
            return normalizeTags(parsed);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to parse chat_settings.tags_json for chat " + chatId, e);
        }
    }

    private String serializeTags(List<String> tags) {
        try {
            return jsonMapper.writeValueAsString(tags);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize chat_settings tags", e);
        }
    }

    private static List<String> normalizeTags(Collection<String> rawTags) {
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

    private Object lockFor(long chatId) {
        return chatLocks.computeIfAbsent(chatId, ignored -> new Object());
    }

    private static void requirePositiveChatId(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
    }
}
