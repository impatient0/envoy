package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.honcho.HonchoPeerIdResolver;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;
import com.impatient0.envoy.state.AdminContactFavoriteRepository;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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

/**
 * Contact listing, detail provenance inspection, settings patching, and pause/resume REST endpoints
 * under {@code /admin/api/contacts} (ADR 0007 §5).
 */
@RestController
@RequestMapping("/admin/api/contacts")
public class AdminContactsController {

    private static final String ADMIN_ACTOR = "admin";
    private static final int CONTACTS_VOLUME_WINDOW_DAYS = 7;

    private final ContactControlService contactControlService;
    private final ContactSettingsService contactSettingsService;
    private final PolicyOverrideService policyOverrideService;
    private final HonchoPeerIdResolver honchoPeerIdResolver;
    private final LastPromptSnapshotStore promptSnapshotStore;
    private final AdminContactFavoriteRepository favoriteRepository;
    private final LiveContactService liveContactService;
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

    @Autowired
    public AdminContactsController(
            ContactControlService contactControlService,
            ContactSettingsService contactSettingsService,
            PolicyOverrideService policyOverrideService,
            ObjectProvider<HonchoPeerIdResolver> honchoPeerIdResolverProvider,
            ObjectProvider<LastPromptSnapshotStore> promptSnapshotStoreProvider,
            ObjectProvider<AdminContactFavoriteRepository> favoriteRepositoryProvider,
            ObjectProvider<LiveContactService> liveContactServiceProvider,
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
        this.liveContactService = liveContactServiceProvider == null
                ? null
                : liveContactServiceProvider.getIfAvailable();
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
    public LiveContactService.ClearTakeoverBlackoutResult clearTakeoverBlackout(
            @PathVariable("chatId") long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        if (liveContactService == null) {
            throw new IllegalStateException("LiveContactService is not configured");
        }
        return liveContactService.clearTakeoverBlackout(chatId);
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
}
