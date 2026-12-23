package com.impatient0.envoy.mission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyOverrideSchema;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Orchestrates Owner Control Protocol v3.0 / Admin API contact-management operations over
 * {@link ContactSettingsService}, {@link PolicyOverrideService}, {@link PolicyResolver},
 * {@link EffectiveModeResolver}, Envoy burst/wake timers, and {@code tg-cadence} read-only/control
 * clients (ADR 0006 §5, ADR 0007 §4, ADR 0018 §1, ADR 0022 §1–§2, Owner Control Protocol v3.0 §4.1).
 */
public class ContactControlService {

    private static final Logger log = LoggerFactory.getLogger(ContactControlService.class);
    private static final int INBOX_PAGE_LIMIT = 100;
    private static final String SEND_MESSAGE_TOOL = "send_message";

    private final ContactSettingsService contactSettingsService;
    private final PolicyResolver policyResolver;
    private final PolicyOverrideService policyOverrideService;
    private final EffectiveModeResolver effectiveModeResolver;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final LongConsumer pendingTimerCanceller;
    private final LongConsumer inFlightTurnCanceller;
    private final TgCadenceControlClient controlClient;
    private final MediaArtifactRepository mediaArtifactRepository;
    private final Clock clock;

    public ContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            EffectiveModeResolver effectiveModeResolver,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LongConsumer pendingTimerCanceller,
            LongConsumer inFlightTurnCanceller,
            TgCadenceControlClient controlClient,
            MediaArtifactRepository mediaArtifactRepository,
            Clock clock) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.policyOverrideService = Objects.requireNonNull(
                policyOverrideService, "policyOverrideService must not be null");
        this.effectiveModeResolver = Objects.requireNonNull(
                effectiveModeResolver, "effectiveModeResolver must not be null");
        this.tgCadenceReadOnly = Objects.requireNonNull(
                tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.pendingTimerCanceller = Objects.requireNonNull(
                pendingTimerCanceller, "pendingTimerCanceller must not be null");
        this.inFlightTurnCanceller = Objects.requireNonNull(
                inFlightTurnCanceller, "inFlightTurnCanceller must not be null");
        this.controlClient = Objects.requireNonNull(controlClient, "controlClient must not be null");
        this.mediaArtifactRepository = Objects.requireNonNull(
                mediaArtifactRepository, "mediaArtifactRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public List<ContactSummary> listContacts(
            Collection<String> tags, String mode, boolean pausedOnly, boolean includeUnconfigured) {
        return listContacts(tags, mode, pausedOnly, includeUnconfigured, false, null);
    }

    public List<ContactSummary> listContacts(
            Collection<String> tags,
            String mode,
            boolean pausedOnly,
            boolean includeUnconfigured,
            boolean enrichMetadata) {
        return listContacts(tags, mode, pausedOnly, includeUnconfigured, enrichMetadata, null);
    }

    public List<ContactSummary> listContacts(
            Collection<String> tags,
            String mode,
            boolean pausedOnly,
            boolean includeUnconfigured,
            boolean enrichMetadata,
            Integer volumeWindowDays) {
        InboxStatusQuery.validateVolumeWindowDays(volumeWindowDays);
        List<MatchedContact> matched = findMatchedContacts(
                tags, mode, pausedOnly, includeUnconfigured, enrichMetadata, volumeWindowDays);

        Map<Long, Long> minMsgIdByChatId = new LinkedHashMap<>();
        for (MatchedContact entry : matched) {
            InboxDialogSummary dialog = entry.dialog();
            if (volumeWindowDays != null && dialog != null && dialog.volumeChars() != null) {
                // LinkedHashMap permits null values for voice-only chats falling back to created_at >= since (ADR 0010 §5).
                minMsgIdByChatId.put(entry.settings().chatId(), dialog.volumeMinMsgId());
            }
        }

        Map<Long, Long> transcriptCharsByChatId = Map.of();
        if (volumeWindowDays != null && !minMsgIdByChatId.isEmpty()) {
            // ADR 0010 §5: Single batch SQLite query aligning STT transcripts to connector volume_min_msg_id (or 7d created_at fallback).
            Instant since = clock.instant().minus(Duration.ofDays(volumeWindowDays));
            transcriptCharsByChatId = mediaArtifactRepository.sumTranscriptCharsByChatId(minMsgIdByChatId, since);
        }

        List<ContactSummary> summaries = new ArrayList<>(matched.size());
        for (MatchedContact entry : matched) {
            InboxDialogSummary dialog = entry.dialog();
            VolumeMetadata volumeMetadata = null;
            if (volumeWindowDays != null && dialog != null && dialog.volumeChars() != null) {
                long textChars = Math.max(0L, dialog.volumeChars());
                long transcriptChars = Math.max(0L, transcriptCharsByChatId.getOrDefault(entry.settings().chatId(), 0L));
                volumeMetadata = new VolumeMetadata(textChars + transcriptChars, textChars, transcriptChars);
            }
            summaries.add(toSummary(
                    entry.settings(),
                    entry.resolved(),
                    entry.activeModeOverride(),
                    toDialogMetadata(dialog),
                    volumeMetadata));
        }
        return List.copyOf(summaries);
    }

    /**
     * Owner Control Protocol v3.0 {@code list_contacts} handler (ADR 0018 §1, ADR 0022 §1).
     *
     * <p>Returns a dedicated {@link McpContactSummary} projection carrying eligibility fields
     * alongside additive {@code effective_mode}, {@code temporary_autonomy_active}, and
     * {@code temporary_autonomy_eligible}.
     */
    public List<McpContactSummary> listContactsForMcp(
            List<Long> chatIds,
            Collection<String> tags,
            String mode,
            boolean pausedOnly,
            boolean includeUnconfigured) {
        if (chatIds != null) {
            if (chatIds.isEmpty()) {
                throw new IllegalArgumentException("chat_ids must contain at least one chat_id");
            }
            // ADR 0018 §1: Reject combining chat_ids pre-flight lookups with filtered browsing flags.
            if ((tags != null && !tags.isEmpty())
                    || (mode != null && !mode.isBlank())
                    || pausedOnly
                    || includeUnconfigured) {
                throw new IllegalArgumentException(
                        "chat_ids cannot be combined with tags, mode, paused_only, or include_unconfigured");
            }
            return lookupContactsEligibilityForMcp(chatIds);
        }

        List<MatchedContact> matched = findMatchedContacts(tags, mode, pausedOnly, includeUnconfigured, false, null);
        List<McpContactSummary> results = new ArrayList<>(matched.size());
        for (MatchedContact entry : matched) {
            EligibilityStatus eligibility = evaluateEligibility(
                    entry.settings().autonomyPaused(),
                    entry.resolved(),
                    policyResolver);
            results.add(toMcpSummary(
                    entry.settings(),
                    entry.resolved(),
                    entry.activeModeOverride(),
                    toDialogMetadata(entry.dialog()),
                    true,
                    eligibility));
        }
        return List.copyOf(results);
    }

    private List<McpContactSummary> lookupContactsEligibilityForMcp(List<Long> chatIds) {
        List<Long> uniqueIds = new ArrayList<>(chatIds.size());
        Set<Long> seen = new LinkedHashSet<>();
        for (Long id : chatIds) {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException("Every chat_id must be a positive integer");
            }
            if (seen.add(id)) {
                uniqueIds.add(id);
            }
        }

        // ADR 0018 §1: Exact batch pre-flight lookup via tg-cadence /mcp/ro get_inbox_status.
        InboxStatusResponse inbox = tgCadenceReadOnly.getInboxStatus(new InboxStatusQuery(
                Math.max(uniqueIds.size(), INBOX_PAGE_LIMIT), null, null, uniqueIds, null, false, null, null));
        Map<Long, InboxDialogSummary> byChatId = new LinkedHashMap<>();
        if (inbox != null && inbox.dialogs() != null) {
            for (InboxDialogSummary dialog : inbox.dialogs()) {
                if (dialog != null && dialog.chatId() > 0) {
                    byChatId.put(dialog.chatId(), dialog);
                }
            }
        }

        List<McpContactSummary> results = new ArrayList<>(uniqueIds.size());
        for (long chatId : uniqueIds) {
            InboxDialogSummary dialog = byChatId.get(chatId);
            if (dialog == null) {
                ContactSettings settings = contactSettingsService.getOrDefault(chatId);
                PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
                results.add(new McpContactSummary(
                        chatId,
                        false,
                        settings.configured(),
                        settings.tags(),
                        null,
                        null,
                        null,
                        false,
                        settings.autonomyPaused(),
                        null,
                        null,
                        activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                        settings.externalPeerId(),
                        settings.autonomyPausedReason(),
                        settings.pausedAt(),
                        null,
                        null,
                        List.of(),
                        false,
                        null,
                        null,
                        false,
                        false,
                        false,
                        "not_found"));
                continue;
            }
            if (dialog.lastHumanMessageAt() != null) {
                // ADR 0006 §4 / ADR 0018 §1: Reconcile offline manual replies before computing eligibility.
                contactSettingsService.reconcileHumanMessage(
                        chatId, Instant.ofEpochSecond(dialog.lastHumanMessageAt()));
            }
            ContactSettings settings = contactSettingsService.getOrDefault(chatId);
            ResolvedPolicy resolved = policyResolver.resolve(chatId, settings.tags());
            PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
            EligibilityStatus eligibility = evaluateEligibility(
                    settings.autonomyPaused(), resolved, policyResolver);
            results.add(toMcpSummary(
                    settings,
                    resolved,
                    activeModeOverride,
                    toDialogMetadata(dialog),
                    true,
                    eligibility));
        }
        return List.copyOf(results);
    }

    private List<MatchedContact> findMatchedContacts(
            Collection<String> tags,
            String mode,
            boolean pausedOnly,
            boolean includeUnconfigured,
            boolean enrichMetadata,
            Integer volumeWindowDays) {
        List<String> filterTags = normalizeFilterTags(tags);
        PolicyMode filterMode = (mode == null || mode.isBlank()) ? null : PolicyMode.fromYaml(mode);

        Map<Long, InboxDialogSummary> dialogsByChatId = Map.of();
        if (enrichMetadata) {
            dialogsByChatId = fetchVisibleDialogsBestEffort(volumeWindowDays);
        } else if (includeUnconfigured) {
            dialogsByChatId = fetchVisibleDialogsAndReconcile(volumeWindowDays);
        }

        // Load chat_settings after reconciliation so any auto-unpaused chat is reflected immediately.
        Map<Long, ContactSettings> byChatId = new LinkedHashMap<>();
        for (ContactSettings settings : contactSettingsService.listAll()) {
            byChatId.put(settings.chatId(), settings);
        }
        if (includeUnconfigured) {
            for (Long chatId : dialogsByChatId.keySet()) {
                byChatId.putIfAbsent(chatId, ContactSettings.defaultFor(chatId));
            }
        }

        List<Long> sortedChatIds = byChatId.keySet().stream().sorted().toList();
        List<MatchedContact> matched = new ArrayList<>(sortedChatIds.size());
        for (long chatId : sortedChatIds) {
            ContactSettings settings = byChatId.get(chatId);
            ResolvedPolicy resolved = policyResolver.resolve(chatId, settings.tags());
            PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
            if (!filterTags.isEmpty() && !settings.tags().containsAll(filterTags)) {
                continue;
            }
            if (filterMode != null && resolved.mode() != filterMode) {
                continue;
            }
            if (pausedOnly && !settings.autonomyPaused()) {
                continue;
            }
            matched.add(new MatchedContact(settings, resolved, activeModeOverride, dialogsByChatId.get(chatId)));
        }
        return matched;
    }

    static boolean hasRunnableModel(ResolvedPolicy policy) {
        return policy.model() != null
                && !policy.model().isBlank()
                && !"none".equalsIgnoreCase(policy.model().strip());
    }

    static boolean hasSendTool(PolicyResolver policyResolver, ResolvedPolicy policy) {
        if (policy.toolpack() == null || policy.toolpack().isBlank()) {
            return false;
        }
        return policyResolver.catalogProvider().current().toolpacks()
                .getOrDefault(policy.toolpack(), List.of())
                .contains(SEND_MESSAGE_TOOL);
    }

    // ADR 0022 §1: Evaluate base-mode and temporary-autonomy eligibility without mutating policy_mode.
    static EligibilityStatus evaluateEligibility(
            boolean autonomyPaused, ResolvedPolicy resolved, PolicyResolver policyResolver) {
        if (autonomyPaused) {
            return new EligibilityStatus(false, false, false, "autonomy_paused", "autonomy_paused");
        }
        boolean runnableModel = hasRunnableModel(resolved);
        boolean sendTool = hasSendTool(policyResolver, resolved);
        boolean tempEligible = runnableModel && sendTool;
        String tempReason = !runnableModel ? "no_runnable_model" : (!sendTool ? "no_send_tool" : null);
        return switch (resolved.mode()) {
            case IGNORE -> new EligibilityStatus(false, false, false, "policy_mode_ignore", "policy_mode_ignore");
            case OBSERVE_ONLY -> new EligibilityStatus(
                    false, false, tempEligible, "policy_mode_observe_only", tempReason);
            case SHADOW_DRAFT -> new EligibilityStatus(
                    false, true, tempEligible, "shadow_draft_only", tempReason);
            case AUTONOMOUS -> new EligibilityStatus(true, true, tempEligible, null, tempReason);
        };
    }

    public ContactSummary getContact(long chatId) {
        DialogMetadata metadata = fetchDialogMetadataBestEffort(chatId, true);
        ContactSettings settings = contactSettingsService.getOrDefault(chatId);
        ResolvedPolicy resolved = policyResolver.resolve(chatId, settings.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
        return toSummary(settings, resolved, activeModeOverride, metadata);
    }

    public ContactSummary updateContactSettings(
            long chatId,
            Collection<String> tags,
            String modeOverride,
            boolean clearModeOverride,
            String externalPeerId,
            boolean clearExternalPeerId) {
        return updateContactSettings(
                chatId,
                tags,
                modeOverride,
                clearModeOverride,
                externalPeerId,
                clearExternalPeerId,
                null,
                null,
                null,
                null);
    }

    public ContactSummary updateContactSettings(
            long chatId,
            Collection<String> tags,
            String modeOverride,
            boolean clearModeOverride,
            String externalPeerId,
            boolean clearExternalPeerId,
            Collection<String> availabilityWindows,
            Boolean allowEmergencyQuietHoursBypass,
            Collection<String> instructions,
            Collection<String> clearPolicyFields) {
        PolicyMode parsedModeOverride = modeOverride == null ? null : PolicyMode.fromYaml(modeOverride);
        Set<String> policyClearPaths = new LinkedHashSet<>();
        if (clearPolicyFields != null) {
            for (String rawField : clearPolicyFields) {
                if (rawField == null || rawField.isBlank()) {
                    throw new IllegalArgumentException(
                            "clear_policy_fields entries must not be blank; allowed values: "
                                    + "availability_windows, allow_emergency_quiet_hours_bypass, instructions");
                }
                String mappedPath = switch (rawField.strip()) {
                    case "availability_windows" -> "pickup_curve.availability_windows";
                    case "allow_emergency_quiet_hours_bypass" ->
                        "pickup_curve.allow_emergency_quiet_hours_bypass";
                    case "instructions" -> "instructions";
                    default -> throw new IllegalArgumentException(
                            "Unsupported clear_policy_fields entry '" + rawField
                                    + "'; allowed values: availability_windows, "
                                    + "allow_emergency_quiet_hours_bypass, instructions");
                };
                policyClearPaths.add(mappedPath);
            }
        }

        if (availabilityWindows != null && policyClearPaths.contains("pickup_curve.availability_windows")) {
            throw new IllegalArgumentException(
                    "availability_windows and clear_policy_fields=['availability_windows'] cannot both be set");
        }
        if (allowEmergencyQuietHoursBypass != null
                && policyClearPaths.contains("pickup_curve.allow_emergency_quiet_hours_bypass")) {
            throw new IllegalArgumentException(
                    "allow_emergency_quiet_hours_bypass and "
                            + "clear_policy_fields=['allow_emergency_quiet_hours_bypass'] cannot both be set");
        }
        if (instructions != null && policyClearPaths.contains("instructions")) {
            throw new IllegalArgumentException(
                    "instructions and clear_policy_fields=['instructions'] cannot both be set");
        }

        Map<String, JsonNode> policySetFields = new LinkedHashMap<>();
        if (availabilityWindows != null) {
            ArrayNode windowsArray = JsonNodeFactory.instance.arrayNode();
            for (String window : availabilityWindows) {
                if (window == null) {
                    windowsArray.addNull();
                } else {
                    windowsArray.add(window);
                }
            }
            policySetFields.put("pickup_curve.availability_windows", windowsArray);
        }
        if (allowEmergencyQuietHoursBypass != null) {
            policySetFields.put(
                    "pickup_curve.allow_emergency_quiet_hours_bypass",
                    BooleanNode.valueOf(allowEmergencyQuietHoursBypass));
        }
        if (instructions != null) {
            ArrayNode instructionsArray = JsonNodeFactory.instance.arrayNode();
            for (String line : instructions) {
                if (line == null) {
                    instructionsArray.addNull();
                } else {
                    instructionsArray.add(line);
                }
            }
            policySetFields.put("instructions", instructionsArray);
        }

        // Physical /mcp blast-radius isolation: only MCP_WRITABLE_CHAT_FIELDS may be written or cleared (ADR 0007 §4).
        ContactSettings updated = contactSettingsService.updateSettings(
                chatId,
                tags,
                parsedModeOverride,
                clearModeOverride,
                externalPeerId,
                clearExternalPeerId,
                policySetFields,
                policyClearPaths,
                PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS,
                "mcp");
        ResolvedPolicy resolved = policyResolver.resolve(chatId, updated.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
        return toSummary(updated, resolved, activeModeOverride, null);
    }

    // ADR 0018 §1: Consolidated set_chat_pause(chat_id, paused, reason?) for Owner Control Protocol v2.0.
    public ContactSummary setChatPause(long chatId, boolean paused, String reason) {
        if (paused) {
            return pauseChat(chatId, reason);
        }
        if (reason != null && !reason.isBlank()) {
            throw new IllegalArgumentException("reason must not be provided when paused is false");
        }
        return resumeChat(chatId);
    }

    public ContactSummary pauseChat(long chatId, String reason) {
        return pauseChat(chatId, reason, false);
    }

    public ContactSummary pauseChat(long chatId, String reason, boolean enrichMetadata) {
        // Persist Envoy's pause latch and cancel Envoy timers + in-flight turns before signalling tg-cadence (ADR 0006 §4-§5, ADR 0009 §3).
        ContactSettings paused = contactSettingsService.pauseChat(chatId, reason);
        pendingTimerCanceller.accept(chatId);
        // ADR 0009 §3: Interrupt any active DialogActorCoordinator turn so pausing mid-inference cannot queue a late send_message.
        inFlightTurnCanceller.accept(chatId);
        try {
            controlClient.cancelOutboundJobs(chatId, paused.autonomyPausedReason());
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                log.info(
                        "cancel_outbound_jobs reported [{}] for chat_id={} during pause_chat; continuing cleanly",
                        ex.reason().code(),
                        chatId);
            } else {
                log.warn(
                        "pause_chat persisted for chat_id={}, but cancel_outbound_jobs failed: {}",
                        chatId,
                        ex.getMessage());
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "pause_chat persisted for chat_id={}, but cancel_outbound_jobs failed: {}",
                    chatId,
                    ex.getMessage());
        }
        ResolvedPolicy resolved = policyResolver.resolve(chatId, paused.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
        DialogMetadata metadata = enrichMetadata ? fetchDialogMetadataBestEffort(chatId, false) : null;
        return toSummary(paused, resolved, activeModeOverride, metadata);
    }

    public ContactSummary resumeChat(long chatId) {
        return resumeChat(chatId, false);
    }

    public ContactSummary resumeChat(long chatId, boolean enrichMetadata) {
        ContactSettings resumed = contactSettingsService.resumeChat(chatId);
        ResolvedPolicy resolved = policyResolver.resolve(chatId, resumed.tags());
        PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
        DialogMetadata metadata = enrichMetadata ? fetchDialogMetadataBestEffort(chatId, false) : null;
        return toSummary(resumed, resolved, activeModeOverride, metadata);
    }

    private Map<Long, InboxDialogSummary> fetchVisibleDialogsBestEffort(Integer volumeWindowDays) {
        try {
            return fetchVisibleDialogsAndReconcile(volumeWindowDays);
        } catch (RuntimeException ex) {
            log.warn("Best-effort /mcp/ro get_inbox_status metadata enrichment failed: {}", ex.getMessage());
            return Map.of();
        }
    }

    private DialogMetadata fetchDialogMetadataBestEffort(long chatId, boolean reconcileHumanMessage) {
        try {
            ReadChatResponse response = tgCadenceReadOnly.readChat(chatId, 1, null, null, null);
            if (response == null) {
                return null;
            }
            if (reconcileHumanMessage && response.lastHumanMessageAt() != null) {
                // ADR 0006 §4: Reconcile offline manual replies whenever /mcp/ro dialog truth is fetched.
                contactSettingsService.reconcileHumanMessage(
                        chatId, Instant.ofEpochSecond(response.lastHumanMessageAt()));
            }
            Long lastMessageAt = !response.messages().isEmpty()
                    ? response.messages().getLast().timestamp()
                    : response.lastHumanMessageAt();
            return new DialogMetadata(
                    response.displayName(), response.username(), response.unreadCount(), lastMessageAt);
        } catch (RuntimeException ex) {
            log.warn(
                    "Best-effort /mcp/ro read_chat metadata enrichment failed for chat_id={}: {}",
                    chatId,
                    ex.getMessage());
            return null;
        }
    }

    private Map<Long, InboxDialogSummary> fetchVisibleDialogsAndReconcile(Integer volumeWindowDays) {
        Map<Long, InboxDialogSummary> dialogsByChatId = new LinkedHashMap<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;

        while (true) {
            InboxStatusResponse page = tgCadenceReadOnly.getInboxStatus(new InboxStatusQuery(
                    INBOX_PAGE_LIMIT, cursor, null, null, null, false, null, volumeWindowDays));
            if (page == null) {
                break;
            }
            for (InboxDialogSummary dialog : page.dialogs()) {
                if (dialog == null || dialog.chatId() <= 0) {
                    continue;
                }
                dialogsByChatId.putIfAbsent(dialog.chatId(), dialog);
                if (dialog.lastHumanMessageAt() != null) {
                    // ADR 0006 §4: Reconcile offline manual replies whenever /mcp/ro dialog truth is fetched.
                    contactSettingsService.reconcileHumanMessage(
                            dialog.chatId(), Instant.ofEpochSecond(dialog.lastHumanMessageAt()));
                }
            }
            String nextCursor = page.nextCursor();
            if (nextCursor == null || nextCursor.isBlank() || !seenCursors.add(nextCursor)) {
                break;
            }
            cursor = nextCursor;
        }
        return dialogsByChatId;
    }

    private static DialogMetadata toDialogMetadata(InboxDialogSummary dialog) {
        return dialog == null
                ? null
                : new DialogMetadata(
                        dialog.displayName(),
                        dialog.username(),
                        dialog.unreadCount(),
                        dialog.lastMessageAt());
    }

    private McpContactSummary toMcpSummary(
            ContactSettings settings,
            ResolvedPolicy resolved,
            PolicyMode activeModeOverride,
            DialogMetadata dialog,
            boolean found,
            EligibilityStatus eligibility) {
        List<String> resolvedWindows = resolved.availabilityWindows().stream()
                .map(AvailabilityWindow::toString)
                .toList();
        PolicyOverrideService.McpChatOverrideSummary mcpOverrides =
                policyOverrideService.inspectMcpChatOverrides(settings.chatId());
        EffectiveModeResolver.Resolution modeResolution = effectiveModeResolver.resolve(
                settings.chatId(), resolved.mode(), settings.autonomyPaused());
        return new McpContactSummary(
                settings.chatId(),
                found,
                settings.configured(),
                settings.tags(),
                resolved.primaryTag(),
                resolved.mode().yamlValue(),
                modeResolution.effectiveMode().yamlValue(),
                modeResolution.temporaryAutonomyActive(),
                settings.autonomyPaused(),
                dialog == null ? null : dialog.displayName(),
                dialog == null ? null : dialog.username(),
                activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                settings.externalPeerId(),
                settings.autonomyPausedReason(),
                settings.pausedAt(),
                dialog == null ? null : dialog.unreadCount(),
                dialog == null ? null : dialog.lastMessageAt(),
                resolvedWindows,
                resolved.allowEmergencyQuietHoursBypass(),
                mcpOverrides.instructionsOverride(),
                mcpOverrides.overriddenFields(),
                eligibility.outreachEligible(),
                eligibility.shadowDraftEligible(),
                eligibility.temporaryAutonomyEligible(),
                eligibility.ineligibleReason());
    }

    private ContactSummary toSummary(
            ContactSettings settings,
            ResolvedPolicy resolved,
            PolicyMode activeModeOverride,
            DialogMetadata dialog) {
        return toSummary(settings, resolved, activeModeOverride, dialog, null);
    }

    private ContactSummary toSummary(
            ContactSettings settings,
            ResolvedPolicy resolved,
            PolicyMode activeModeOverride,
            DialogMetadata dialog,
            VolumeMetadata volume) {
        List<String> resolvedWindows = resolved.availabilityWindows().stream()
                .map(AvailabilityWindow::toString)
                .toList();
        PolicyOverrideService.McpChatOverrideSummary mcpOverrides =
                policyOverrideService.inspectMcpChatOverrides(settings.chatId());
        EffectiveModeResolver.Resolution modeResolution = effectiveModeResolver.resolve(
                settings.chatId(), resolved.mode(), settings.autonomyPaused());
        return new ContactSummary(
                settings.chatId(),
                settings.configured(),
                settings.tags(),
                resolved.primaryTag(),
                resolved.mode().yamlValue(),
                modeResolution.effectiveMode().yamlValue(),
                modeResolution.temporaryAutonomyActive(),
                settings.autonomyPaused(),
                dialog == null ? null : dialog.displayName(),
                dialog == null ? null : dialog.username(),
                activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                settings.externalPeerId(),
                settings.autonomyPausedReason(),
                settings.pausedAt(),
                dialog == null ? null : dialog.unreadCount(),
                dialog == null ? null : dialog.lastMessageAt(),
                resolvedWindows,
                resolved.allowEmergencyQuietHoursBypass(),
                mcpOverrides.instructionsOverride(),
                mcpOverrides.overriddenFields(),
                volume == null ? null : volume.totalChars(),
                volume == null ? null : volume.textChars(),
                volume == null ? null : volume.transcriptChars());
    }

    private record MatchedContact(
            ContactSettings settings,
            ResolvedPolicy resolved,
            PolicyMode activeModeOverride,
            InboxDialogSummary dialog) {}

    record EligibilityStatus(
            boolean outreachEligible,
            boolean shadowDraftEligible,
            boolean temporaryAutonomyEligible,
            String ineligibleReason,
            String temporaryAutonomyIneligibleReason) {}

    private record DialogMetadata(String displayName, String username, Integer unreadCount, Long lastMessageAt) {}

    private record VolumeMetadata(long totalChars, long textChars, long transcriptChars) {}

    private static List<String> normalizeFilterTags(Collection<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag != null) {
                String trimmed = tag.strip();
                if (!trimmed.isEmpty()) {
                    normalized.add(trimmed);
                }
            }
        }
        return List.copyOf(normalized);
    }

    /**
     * Contact summary payload returned by {@code update_contact_settings}, {@code set_chat_pause},
     * and the Dashboard Admin API (additive 7-day volume metrics per ADR 0010 §5; additive
     * {@code effective_mode} and {@code temporary_autonomy_active} preserving {@code policy_mode}
     * as base configured mode per ADR 0022 §1).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactSummary(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("configured") boolean configured,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
            @JsonProperty("effective_mode") String effectiveMode,
            @JsonProperty("temporary_autonomy_active") boolean temporaryAutonomyActive,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("mode_override") String modeOverride,
            @JsonProperty("external_peer_id") String externalPeerId,
            @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
            @JsonProperty("paused_at") Instant pausedAt,
            @JsonProperty("unread_count") Integer unreadCount,
            @JsonProperty("last_message_at") Long lastMessageAt,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("allow_emergency_quiet_hours_bypass") boolean allowEmergencyQuietHoursBypass,
            @JsonProperty("instructions_override") List<String> instructionsOverride,
            @JsonProperty("overridden_fields") List<String> overriddenFields,
            @JsonProperty("volume_7d_chars") Long volume7dChars,
            @JsonProperty("volume_7d_text_chars") Long volume7dTextChars,
            @JsonProperty("volume_7d_transcript_chars") Long volume7dTranscriptChars) {}

    /**
     * Dedicated MCP-only contact row returned by Owner Control Protocol v3.0 {@code list_contacts}
     * (ADR 0018 §1, ADR 0022 §1), preserving {@code policy_mode} strictly as base configured mode.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record McpContactSummary(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("found") boolean found,
            @JsonProperty("configured") boolean configured,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
            @JsonProperty("effective_mode") String effectiveMode,
            @JsonProperty("temporary_autonomy_active") boolean temporaryAutonomyActive,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("username") String username,
            @JsonProperty("mode_override") String modeOverride,
            @JsonProperty("external_peer_id") String externalPeerId,
            @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
            @JsonProperty("paused_at") Instant pausedAt,
            @JsonProperty("unread_count") Integer unreadCount,
            @JsonProperty("last_message_at") Long lastMessageAt,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("allow_emergency_quiet_hours_bypass") boolean allowEmergencyQuietHoursBypass,
            @JsonProperty("instructions_override") List<String> instructionsOverride,
            @JsonProperty("overridden_fields") List<String> overriddenFields,
            @JsonProperty("outreach_eligible") boolean outreachEligible,
            @JsonProperty("shadow_draft_eligible") boolean shadowDraftEligible,
            @JsonProperty("temporary_autonomy_eligible") boolean temporaryAutonomyEligible,
            @JsonProperty("ineligible_reason") String ineligibleReason) {}
}
