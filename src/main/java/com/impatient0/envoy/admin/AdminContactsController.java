package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.admin.livemonitor.LiveContactControlService;
import com.impatient0.envoy.admin.livemonitor.dto.ClearTakeoverBlackoutResult;
import com.impatient0.envoy.honcho.HonchoPeerIdResolver;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import com.impatient0.envoy.state.AdminContactFavoriteRepository;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Contact listing, detail provenance inspection, settings patching, and pause/resume REST endpoints
 * under {@code /admin/api/contacts} (ADR 0007 §5).
 */
@RestController
@RequestMapping("/admin/api/contacts")
public class AdminContactsController {

    private static final String ADMIN_ACTOR = "admin";
    private static final int CONTACTS_VOLUME_WINDOW_DAYS = 7;
    private static final TypeReference<List<CuratedStickerEntry>> STICKER_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedEmojiEntry>> EMOJI_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<CuratedReactionEntry>> REACTION_LIST_TYPE = new TypeReference<>() {};

    private final ContactControlService contactControlService;
    private final ContactSettingsService contactSettingsService;
    private final PolicyOverrideService policyOverrideService;
    private final HonchoPeerIdResolver honchoPeerIdResolver;
    private final LastPromptSnapshotStore promptSnapshotStore;
    private final AdminContactFavoriteRepository favoriteRepository;
    private final LiveContactControlService liveContactControlService;
    private final ChatStyleProfileRepository styleProfileRepository;
    private final StyleProfileCuratorService styleProfileCuratorService;
    private final ChatPragmaticsProfileRepository pragmaticsProfileRepository;
    private final StickerEmojiPragmaticsService pragmaticsService;
    private final PolicyResolver policyResolver;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public AdminContactsController(
            ContactControlService contactControlService,
            ContactSettingsService contactSettingsService,
            PolicyOverrideService policyOverrideService,
            ObjectProvider<HonchoPeerIdResolver> honchoPeerIdResolverProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<AdminContactFavoriteRepository> favoriteRepositoryProvider,
            ObjectProvider<Clock> clockProvider) {
        this(
                contactControlService,
                contactSettingsService,
                policyOverrideService,
                honchoPeerIdResolverProvider,
                promptSnapshotStoreProvider,
                favoriteRepositoryProvider,
                null,
                clockProvider);
    }

    public AdminContactsController(
            ContactControlService contactControlService,
            ContactSettingsService contactSettingsService,
            PolicyOverrideService policyOverrideService,
            ObjectProvider<HonchoPeerIdResolver> honchoPeerIdResolverProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<AdminContactFavoriteRepository> favoriteRepositoryProvider,
            ObjectProvider<LiveContactControlService> liveContactControlServiceProvider,
            ObjectProvider<Clock> clockProvider) {
        this(
                contactControlService,
                contactSettingsService,
                policyOverrideService,
                honchoPeerIdResolverProvider,
                promptSnapshotStoreProvider,
                favoriteRepositoryProvider,
                liveContactControlServiceProvider,
                null,
                null,
                null,
                null,
                clockProvider);
    }

    public AdminContactsController(
            ContactControlService contactControlService,
            ContactSettingsService contactSettingsService,
            PolicyOverrideService policyOverrideService,
            ObjectProvider<HonchoPeerIdResolver> honchoPeerIdResolverProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<AdminContactFavoriteRepository> favoriteRepositoryProvider,
            ObjectProvider<LiveContactControlService> liveContactControlServiceProvider,
            ObjectProvider<ChatStyleProfileRepository> styleProfileRepositoryProvider,
            ObjectProvider<StyleProfileCuratorService> styleProfileCuratorServiceProvider,
            ObjectProvider<PolicyResolver> policyResolverProvider,
            ObjectProvider<JsonMapper> jsonMapperProvider,
            ObjectProvider<Clock> clockProvider) {
        this(
                contactControlService,
                contactSettingsService,
                policyOverrideService,
                honchoPeerIdResolverProvider,
                promptSnapshotStoreProvider,
                favoriteRepositoryProvider,
                liveContactControlServiceProvider,
                styleProfileRepositoryProvider,
                styleProfileCuratorServiceProvider,
                null,
                null,
                policyResolverProvider,
                jsonMapperProvider,
                clockProvider);
    }

    @Autowired
    public AdminContactsController(
            ContactControlService contactControlService,
            ContactSettingsService contactSettingsService,
            PolicyOverrideService policyOverrideService,
            ObjectProvider<HonchoPeerIdResolver> honchoPeerIdResolverProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<AdminContactFavoriteRepository> favoriteRepositoryProvider,
            ObjectProvider<LiveContactControlService> liveContactControlServiceProvider,
            ObjectProvider<ChatStyleProfileRepository> styleProfileRepositoryProvider,
            ObjectProvider<StyleProfileCuratorService> styleProfileCuratorServiceProvider,
            ObjectProvider<ChatPragmaticsProfileRepository> pragmaticsProfileRepositoryProvider,
            ObjectProvider<StickerEmojiPragmaticsService> pragmaticsServiceProvider,
            ObjectProvider<PolicyResolver> policyResolverProvider,
            ObjectProvider<JsonMapper> jsonMapperProvider,
            ObjectProvider<Clock> clockProvider) {
        this.contactControlService = Objects.requireNonNull(
                contactControlService, "contactControlService must not be null");
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyOverrideService = Objects.requireNonNull(
                policyOverrideService, "policyOverrideService must not be null");
        this.honchoPeerIdResolver = honchoPeerIdResolverProvider == null
                ? new HonchoPeerIdResolver()
                : honchoPeerIdResolverProvider.getIfAvailable(HonchoPeerIdResolver::new);
        this.promptSnapshotStore = promptSnapshotStoreProvider == null
                ? null
                : promptSnapshotStoreProvider.getIfAvailable();
        this.favoriteRepository = favoriteRepositoryProvider == null
                ? null
                : favoriteRepositoryProvider.getIfAvailable();
        this.liveContactControlService = liveContactControlServiceProvider == null
                ? null
                : liveContactControlServiceProvider.getIfAvailable();
        this.styleProfileRepository = styleProfileRepositoryProvider == null
                ? null
                : styleProfileRepositoryProvider.getIfAvailable();
        this.styleProfileCuratorService = styleProfileCuratorServiceProvider == null
                ? null
                : styleProfileCuratorServiceProvider.getIfAvailable();
        this.pragmaticsProfileRepository = pragmaticsProfileRepositoryProvider == null
                ? null
                : pragmaticsProfileRepositoryProvider.getIfAvailable();
        this.pragmaticsService = pragmaticsServiceProvider == null
                ? null
                : pragmaticsServiceProvider.getIfAvailable();
        this.policyResolver = policyResolverProvider == null
                ? null
                : policyResolverProvider.getIfAvailable();
        this.jsonMapper = jsonMapperProvider == null
                ? JsonMapper.builder().build()
                : jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        this.clock = clockProvider == null
                ? Clock.systemUTC()
                : clockProvider.getIfAvailable(Clock::systemUTC);
    }

    @GetMapping
    public ContactListResponse listContacts(
            @RequestParam(value = "tags", required = false) List<String> tags,
            @RequestParam(value = "mode", required = false) String mode,
            @RequestParam(value = "paused_only", defaultValue = "false") boolean pausedOnly,
            @RequestParam(value = "include_unconfigured", defaultValue = "false") boolean includeUnconfigured) {
        List<Long> favoriteChatIds = favoriteRepository == null
                ? List.of()
                : favoriteRepository.findAllChatIdsOrdered();
        // ADR 0010 §5: Request 7-day rolling volume metadata for Dashboard sorting/badges (omitted on /mcp list_contacts).
        return new ContactListResponse(
                contactControlService.listContacts(
                        tags, mode, pausedOnly, includeUnconfigured, true, CONTACTS_VOLUME_WINDOW_DAYS),
                favoriteChatIds);
    }

    @GetMapping("/favorites")
    public FavoriteContactsResponse getFavorites() {
        List<Long> favoriteChatIds = favoriteRepository == null
                ? List.of()
                : favoriteRepository.findAllChatIdsOrdered();
        return new FavoriteContactsResponse(favoriteChatIds);
    }

    @PutMapping("/favorites")
    public FavoriteContactsResponse replaceFavorites(@RequestBody(required = false) FavoriteContactsRequest request) {
        if (request == null || request.chatIds() == null) {
            throw new IllegalArgumentException("chat_ids must be provided");
        }
        Set<Long> deduplicated = new LinkedHashSet<>();
        for (Long chatId : request.chatIds()) {
            if (chatId == null || chatId <= 0) {
                throw new IllegalArgumentException("All chat_ids entries must be positive integers");
            }
            deduplicated.add(chatId);
        }
        List<Long> ordered = List.copyOf(deduplicated);
        if (favoriteRepository != null) {
            favoriteRepository.replaceAll(ordered, clock.instant());
        }
        return new FavoriteContactsResponse(ordered);
    }

    @GetMapping("/{chatId}")
    public ContactDetailResponse getContact(@PathVariable("chatId") long chatId) {
        ContactControlService.ContactSummary summary = contactControlService.getContact(chatId);
        PolicyOverrideService.ResolvedChatProvenance provenance =
                policyOverrideService.inspectResolvedChat(chatId, summary.tags());
        return toDetailResponse(chatId, summary, provenance);
    }

    /**
     * Read-only inspection of the last live-assembled 4-block prompt for {@code chatId} (ADR 0007 §7).
     * Never triggers prompt assembly, MCP reads, or LLM calls.
     */
    @GetMapping("/{chatId}/prompt")
    public ContactPromptResponse getContactPrompt(@PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        Optional<LastPromptSnapshot> snapshot = promptSnapshotStore == null
                ? Optional.empty()
                : promptSnapshotStore.findByChatId(chatId);
        return snapshot.map(s -> new ContactPromptResponse(chatId, true, s))
                .orElseGet(() -> new ContactPromptResponse(chatId, false, null));
    }

    /**
     * Read-only inspection of the persisted curated style profile, status, timestamps, and metrics
     * for {@code chatId} (ADR 0012 §3.6). Never triggers LLM curation or MCP reads.
     */
    @GetMapping("/{chatId}/style-profile")
    public ContactStyleProfileResponse getContactStyleProfile(@PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        return buildStyleProfileResponse(chatId);
    }

    /**
     * Triggers an async manual style profile curation refresh for {@code chatId}, evicting any active
     * {@code CacheSession} immediately upon completion (ADR 0012 §3.5–§3.6).
     */
    @PostMapping("/{chatId}/style-profile/refresh")
    public ResponseEntity<ContactStyleProfileResponse> refreshContactStyleProfile(
            @PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (styleProfileCuratorService == null) {
            throw new IllegalStateException("StyleProfileCuratorService is not configured");
        }
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy resolvedPolicy = policyResolver == null
                ? null
                : policyResolver.resolve(chatId, settings.tags());
        styleProfileCuratorService.triggerManualRefresh(chatId, resolvedPolicy);
        return ResponseEntity.accepted().body(buildStyleProfileResponse(chatId));
    }

    /**
     * Applies an operator partial update (notes, excerpt selection/reordering/trimming, or pin state)
     * to a persisted curated style profile for {@code chatId} (Slice S4a).
     */
    @PutMapping("/{chatId}/style-profile")
    public ContactStyleProfileResponse updateContactStyleProfile(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) StyleProfileUpdateRequest request) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (styleProfileCuratorService == null) {
            throw new IllegalStateException("StyleProfileCuratorService is not configured");
        }
        if (request == null || (request.pragmaticNotes() == null
                && request.excerpts() == null
                && request.pinned() == null)) {
            throw new IllegalArgumentException(
                    "At least one of pragmatic_notes, excerpts, or pinned must be provided");
        }
        ChatStyleProfile updated = styleProfileCuratorService.updatePersistedProfile(
                chatId, request.pragmaticNotes(), request.excerpts(), request.pinned());
        return updated == null
                ? buildStyleProfileResponse(chatId)
                : toStyleProfileResponse(chatId, updated);
    }

    /**
     * Deletes the persisted curated style profile for {@code chatId} (clearing {@code pinned})
     * and immediately evicts any active {@code CacheSession} if a row existed (Slice S4a).
     */
    @DeleteMapping("/{chatId}/style-profile")
    public ContactStyleProfileResponse deleteContactStyleProfile(@PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (styleProfileCuratorService == null) {
            throw new IllegalStateException("StyleProfileCuratorService is not configured");
        }
        styleProfileCuratorService.deletePersistedProfile(chatId);
        return emptyStyleProfileResponse(chatId);
    }

    /**
     * Read-only inspection of persisted per-chat sticker, emoji, and reaction pragmatics enriched
     * with cached global {@code visual_summary} descriptions for {@code chatId} (ADR 0013 §3.4;
     * ADR 0015 §3.4). Never triggers MCP reads or LLM calls.
     */
    @GetMapping("/{chatId}/pragmatics")
    public ContactPragmaticsResponse getContactPragmatics(@PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        return buildPragmaticsResponse(chatId);
    }

    /**
     * Triggers an async manual sticker, emoji, and reaction pragmatics refresh for {@code chatId},
     * evicting any active {@code CacheSession} immediately upon completion (ADR 0013 §2, §3.4;
     * ADR 0015 §3.4).
     */
    @PostMapping("/{chatId}/pragmatics/refresh")
    public ResponseEntity<ContactPragmaticsResponse> refreshContactPragmatics(
            @PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (pragmaticsService == null) {
            throw new IllegalStateException("StickerEmojiPragmaticsService is not configured");
        }
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy resolvedPolicy = policyResolver == null
                ? null
                : policyResolver.resolve(chatId, settings.tags());
        pragmaticsService.triggerManualRefresh(chatId, resolvedPolicy);
        return ResponseEntity.accepted().body(buildPragmaticsResponse(chatId));
    }

    /**
     * Updates sticker usage hints, emoji register notes, reaction usage triggers, and/or
     * {@code pinned} state on a persisted per-chat pragmatics profile (ADR 0013 §3.4;
     * ADR 0015 §3.4).
     */
    @PutMapping("/{chatId}/pragmatics")
    public ContactPragmaticsResponse updateContactPragmatics(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) PragmaticsUpdateRequest request) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (pragmaticsService == null) {
            throw new IllegalStateException("StickerEmojiPragmaticsService is not configured");
        }
        if (request == null || (request.stickers() == null
                && request.emojis() == null
                && request.reactions() == null
                && request.pinned() == null)) {
            throw new IllegalArgumentException(
                    "At least one of stickers, emojis, reactions, or pinned must be provided");
        }
        ChatPragmaticsProfile updated = pragmaticsService.updatePersistedProfile(
                chatId,
                request.stickers(),
                request.emojis(),
                request.reactions(),
                request.pinned());
        return updated == null
                ? buildPragmaticsResponse(chatId)
                : toPragmaticsResponse(chatId, updated);
    }

    /**
     * Toggles the {@code disabled} flag for a single curated sticker on {@code chatId} and evicts
     * any active {@code CacheSession} when effective content changes (ADR 0013 §2, §3.4).
     */
    @PatchMapping("/{chatId}/pragmatics/stickers/{stickerId}")
    public ContactPragmaticsResponse setContactPragmaticsStickerDisabled(
            @PathVariable("chatId") long chatId,
            @PathVariable("stickerId") String stickerId,
            @RequestBody(required = false) StickerDisabledRequest request) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (pragmaticsService == null) {
            throw new IllegalStateException("StickerEmojiPragmaticsService is not configured");
        }
        if (request == null || request.disabled() == null) {
            throw new IllegalArgumentException("disabled must be provided");
        }
        ChatPragmaticsProfile updated =
                pragmaticsService.setStickerDisabled(chatId, stickerId, request.disabled());
        return updated == null
                ? buildPragmaticsResponse(chatId)
                : toPragmaticsResponse(chatId, updated);
    }

    /**
     * Deletes the persisted sticker &amp; emoji pragmatics profile for {@code chatId} (clearing
     * {@code pinned}) and immediately evicts any active {@code CacheSession} if a row existed
     * (ADR 0013 §2, §3.4).
     */
    @DeleteMapping("/{chatId}/pragmatics")
    public ContactPragmaticsResponse deleteContactPragmatics(@PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (pragmaticsService == null) {
            throw new IllegalStateException("StickerEmojiPragmaticsService is not configured");
        }
        pragmaticsService.deletePersistedProfile(chatId);
        return emptyPragmaticsResponse(chatId);
    }

    private ContactPragmaticsResponse buildPragmaticsResponse(long chatId) {
        if (pragmaticsProfileRepository == null) {
            return emptyPragmaticsResponse(chatId);
        }
        Optional<ChatPragmaticsProfile> rowOpt = pragmaticsProfileRepository.findByChatId(chatId);
        if (rowOpt.isEmpty()) {
            return emptyPragmaticsResponse(chatId);
        }
        return toPragmaticsResponse(chatId, rowOpt.get());
    }

    private ContactPragmaticsResponse toPragmaticsResponse(long chatId, ChatPragmaticsProfile row) {
        if (row == null) {
            return emptyPragmaticsResponse(chatId);
        }
        List<CuratedStickerEntry> rawStickers = parseJsonListSafely(row.stickersJson(), STICKER_LIST_TYPE);
        List<CuratedEmojiEntry> emojis = parseJsonListSafely(row.emojisJson(), EMOJI_LIST_TYPE);
        List<CuratedReactionEntry> reactions = parseJsonListSafely(row.reactionsJson(), REACTION_LIST_TYPE);
        Map<String, String> visualSummaries = (pragmaticsService == null || rawStickers.isEmpty())
                ? Map.of()
                : Optional.ofNullable(pragmaticsService.findVisualSummaries(
                                rawStickers.stream()
                                        .filter(Objects::nonNull)
                                        .map(CuratedStickerEntry::stickerId)
                                        .filter(Objects::nonNull)
                                        .toList()))
                        .orElse(Map.of());
        List<PragmaticsStickerView> stickers = rawStickers.stream()
                .filter(Objects::nonNull)
                .map(s -> new PragmaticsStickerView(
                        s.stickerId(),
                        s.stickerSetName(),
                        s.stickerEmoji(),
                        s.animated(),
                        s.ownerSendCount(),
                        visualSummaries.get(s.stickerId()),
                        s.whenToUse(),
                        s.tone(),
                        s.disabled()))
                .toList();
        boolean available = !stickers.isEmpty() || !emojis.isEmpty() || !reactions.isEmpty();
        return new ContactPragmaticsResponse(
                chatId,
                available,
                row.status(),
                stickers,
                emojis,
                reactions,
                row.sourceSampleMsgs(),
                row.sourceLatestMsgId(),
                row.curatedModel(),
                row.curatedAt(),
                row.pinned(),
                row.updatedAt());
    }

    private static ContactPragmaticsResponse emptyPragmaticsResponse(long chatId) {
        return new ContactPragmaticsResponse(
                chatId, false, "none", List.of(), List.of(), List.of(), 0, null, null, null, false, null);
    }

    private <T> List<T> parseJsonListSafely(String raw, TypeReference<List<T>> typeRef) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<T> parsed = jsonMapper.readValue(raw, typeRef);
            return parsed == null ? List.of() : parsed;
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private ContactStyleProfileResponse buildStyleProfileResponse(long chatId) {
        if (styleProfileRepository == null) {
            return emptyStyleProfileResponse(chatId);
        }
        Optional<ChatStyleProfile> rowOpt = styleProfileRepository.findByChatId(chatId);
        if (rowOpt.isEmpty()) {
            return emptyStyleProfileResponse(chatId);
        }
        return toStyleProfileResponse(chatId, rowOpt.get());
    }

    private ContactStyleProfileResponse toStyleProfileResponse(long chatId, ChatStyleProfile row) {
        if (row == null) {
            return emptyStyleProfileResponse(chatId);
        }
        CuratedStyleProfile curated = parseJsonSafely(row.curatedJson(), CuratedStyleProfile.class);
        StyleMetrics metrics = parseJsonSafely(row.metricsJson(), StyleMetrics.class);
        boolean available = curated != null && !curated.excerpts().isEmpty();
        return new ContactStyleProfileResponse(
                chatId,
                available,
                row.status(),
                curated,
                metrics,
                row.sourceSampleTurns(),
                row.sourceLatestMsgId(),
                row.curatedModel(),
                row.curatedAt(),
                row.pinned(),
                row.updatedAt());
    }

    private static ContactStyleProfileResponse emptyStyleProfileResponse(long chatId) {
        return new ContactStyleProfileResponse(
                chatId, false, "none", null, null, 0, null, null, null, false, null);
    }

    private <T> T parseJsonSafely(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(raw, type);
        } catch (JacksonException ex) {
            return null;
        }
    }

    @PatchMapping("/{chatId}")
    public ContactDetailResponse patchContact(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) ContactPatchRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body must not be empty");
        }
        PolicyMode parsedModeOverride = request.modeOverride() == null
                ? null
                : PolicyMode.fromYaml(request.modeOverride());
        ContactSettings updated = contactSettingsService.updateSettings(
                chatId,
                request.tags(),
                parsedModeOverride,
                Boolean.TRUE.equals(request.clearModeOverride()),
                request.externalPeerId(),
                Boolean.TRUE.equals(request.clearExternalPeerId()),
                ADMIN_ACTOR);
        ContactControlService.ContactSummary summary = contactControlService.getContact(chatId);
        PolicyOverrideService.ResolvedChatProvenance provenance =
                policyOverrideService.inspectResolvedChat(chatId, updated.tags());
        return toDetailResponse(chatId, summary, provenance);
    }

    @PostMapping("/{chatId}/pause")
    public ContactControlService.ContactSummary pauseContact(
            @PathVariable("chatId") long chatId,
            @RequestBody(required = false) PauseRequest request) {
        return contactControlService.pauseChat(chatId, request == null ? null : request.reason(), true);
    }

    @PostMapping("/{chatId}/resume")
    public ContactControlService.ContactSummary resumeContact(@PathVariable("chatId") long chatId) {
        return contactControlService.resumeChat(chatId, true);
    }

    /**
     * Clears any active behavioral takeover blackout for {@code chatId}, re-clamps pending wakes
     * against current recurring availability windows, and pushes an SSE snapshot update
     * (ADR 0011 §3, §5).
     */
    @DeleteMapping("/{chatId}/takeover-blackout")
    public ClearTakeoverBlackoutResult clearTakeoverBlackout(
            @PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (liveContactControlService == null) {
            throw new IllegalStateException("LiveContactControlService is not configured");
        }
        return liveContactControlService.clearTakeoverBlackout(chatId);
    }

    private ContactDetailResponse toDetailResponse(
            long chatId,
            ContactControlService.ContactSummary summary,
            PolicyOverrideService.ResolvedChatProvenance provenance) {
        // ADR 0003 §4: Resolve effective Honcho peer ID server-side so frontend never hardcodes channel prefixes.
        String defaultPeerId = honchoPeerIdResolver.resolveContactPeerId(chatId, null);
        String effectivePeerId = honchoPeerIdResolver.resolveContactPeerId(chatId, summary.externalPeerId());
        return new ContactDetailResponse(summary, provenance, effectivePeerId, defaultPeerId);
    }

    public record ContactListResponse(
            @JsonProperty("contacts") List<ContactControlService.ContactSummary> contacts,
            @JsonProperty("favorite_chat_ids") List<Long> favoriteChatIds) {

        public ContactListResponse(List<ContactControlService.ContactSummary> contacts) {
            this(contacts, List.of());
        }
    }

    public record FavoriteContactsRequest(@JsonProperty("chat_ids") List<Long> chatIds) {}

    public record FavoriteContactsResponse(@JsonProperty("chat_ids") List<Long> chatIds) {}

    public record ContactDetailResponse(
            @JsonProperty("contact") ContactControlService.ContactSummary contact,
            @JsonProperty("provenance") PolicyOverrideService.ResolvedChatProvenance provenance,
            @JsonProperty("effective_honcho_peer_id") String effectiveHonchoPeerId,
            @JsonProperty("default_honcho_peer_id") String defaultHonchoPeerId) {}

    public record ContactPatchRequest(
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("external_peer_id") String externalPeerId,
            @JsonProperty("clear_external_peer_id") Boolean clearExternalPeerId,
            @JsonProperty("mode_override") String modeOverride,
            @JsonProperty("clear_mode_override") Boolean clearModeOverride) {}

    public record PauseRequest(@JsonProperty("reason") String reason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactPromptResponse(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("available") boolean available,
            @JsonProperty("snapshot") LastPromptSnapshot snapshot) {}

    public record StyleProfileUpdateRequest(
            @JsonProperty("pragmatic_notes") List<String> pragmaticNotes,
            @JsonProperty("excerpts") List<StyleProfileCuratorService.ExcerptSelection> excerpts,
            @JsonProperty("pinned") Boolean pinned) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactStyleProfileResponse(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("available") boolean available,
            @JsonProperty("status") String status,
            @JsonProperty("curated") CuratedStyleProfile curated,
            @JsonProperty("metrics") StyleMetrics metrics,
            @JsonProperty("source_sample_turns") int sourceSampleTurns,
            @JsonProperty("source_latest_msg_id") Long sourceLatestMsgId,
            @JsonProperty("curated_model") String curatedModel,
            @JsonProperty("curated_at") Instant curatedAt,
            @JsonProperty("pinned") boolean pinned,
            @JsonProperty("updated_at") Instant updatedAt) {}

    public record PragmaticsUpdateRequest(
            @JsonProperty("stickers") List<StickerEmojiPragmaticsService.StickerHintUpdate> stickers,
            @JsonProperty("emojis") List<StickerEmojiPragmaticsService.EmojiHintUpdate> emojis,
            @JsonProperty("reactions") List<StickerEmojiPragmaticsService.ReactionHintUpdate> reactions,
            @JsonProperty("pinned") Boolean pinned) {}

    public record StickerDisabledRequest(@JsonProperty("disabled") Boolean disabled) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PragmaticsStickerView(
            @JsonProperty("sticker_id") String stickerId,
            @JsonProperty("sticker_set_name") String stickerSetName,
            @JsonProperty("sticker_emoji") String stickerEmoji,
            @JsonProperty("animated") boolean animated,
            @JsonProperty("owner_send_count") int ownerSendCount,
            @JsonProperty("visual_summary") String visualSummary,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("tone") String tone,
            @JsonProperty("disabled") boolean disabled) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactPragmaticsResponse(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("available") boolean available,
            @JsonProperty("status") String status,
            @JsonProperty("stickers") List<PragmaticsStickerView> stickers,
            @JsonProperty("emojis") List<CuratedEmojiEntry> emojis,
            @JsonProperty("reactions") List<CuratedReactionEntry> reactions,
            @JsonProperty("source_sample_msgs") int sourceSampleMsgs,
            @JsonProperty("source_latest_msg_id") Long sourceLatestMsgId,
            @JsonProperty("curated_model") String curatedModel,
            @JsonProperty("curated_at") Instant curatedAt,
            @JsonProperty("pinned") boolean pinned,
            @JsonProperty("updated_at") Instant updatedAt) {}
}
