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
 * Orchestrates Owner Control Protocol v1.3 contact-management operations over
 * {@link ContactSettingsService}, {@link PolicyOverrideService}, {@link PolicyResolver},
 * Envoy burst/wake timers, and {@code tg-cadence} read-only/control clients
 * (ADR 0006 §5, ADR 0007 §4, Owner Control Protocol v1.3 §4.1).
 */
public class ContactControlService {

    private static final Logger log = LoggerFactory.getLogger(ContactControlService.class);
    private static final int INBOX_PAGE_LIMIT = 100;

    private final ContactSettingsService contactSettingsService;
    private final PolicyResolver policyResolver;
    private final PolicyOverrideService policyOverrideService;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final LongConsumer pendingTimerCanceller;
    private final LongConsumer inFlightTurnCanceller;
    private final TgCadenceControlClient controlClient;

    public ContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LongConsumer pendingTimerCanceller,
            TgCadenceControlClient controlClient) {
        this(
                contactSettingsService,
                policyResolver,
                null,
                tgCadenceReadOnly,
                pendingTimerCanceller,
                null,
                controlClient);
    }

    public ContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LongConsumer pendingTimerCanceller,
            TgCadenceControlClient controlClient) {
        this(
                contactSettingsService,
                policyResolver,
                policyOverrideService,
                tgCadenceReadOnly,
                pendingTimerCanceller,
                null,
                controlClient);
    }

    public ContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            PolicyOverrideService policyOverrideService,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            LongConsumer pendingTimerCanceller,
            LongConsumer inFlightTurnCanceller,
            TgCadenceControlClient controlClient) {
        this.contactSettingsService = Objects.requireNonNull(
                contactSettingsService, "contactSettingsService must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.policyOverrideService = policyOverrideService;
        this.tgCadenceReadOnly = tgCadenceReadOnly;
        this.pendingTimerCanceller = pendingTimerCanceller;
        this.inFlightTurnCanceller = inFlightTurnCanceller;
        this.controlClient = controlClient;
    }

    public List<ContactSummary> listContacts(
            Collection<String> tags, String mode, boolean pausedOnly, boolean includeUnconfigured) {
        return listContacts(tags, mode, pausedOnly, includeUnconfigured, false);
    }

    public List<ContactSummary> listContacts(
            Collection<String> tags,
            String mode,
            boolean pausedOnly,
            boolean includeUnconfigured,
            boolean enrichMetadata) {
        List<String> filterTags = normalizeFilterTags(tags);
        PolicyMode filterMode = (mode == null || mode.isBlank()) ? null : PolicyMode.fromYaml(mode);

        Map<Long, InboxDialogSummary> dialogsByChatId = Map.of();
        if (enrichMetadata) {
            dialogsByChatId = fetchVisibleDialogsBestEffort();
        } else if (includeUnconfigured) {
            dialogsByChatId = fetchVisibleDialogsAndReconcile();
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
        List<ContactSummary> summaries = new ArrayList<>(sortedChatIds.size());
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
            InboxDialogSummary dialog = dialogsByChatId.get(chatId);
            summaries.add(toSummary(
                    settings,
                    resolved,
                    activeModeOverride,
                    dialog == null
                            ? null
                            : new DialogMetadata(
                                    dialog.displayName(),
                                    dialog.username(),
                                    dialog.unreadCount(),
                                    dialog.lastMessageAt())));
        }
        return List.copyOf(summaries);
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

    public ContactSummary pauseChat(long chatId, String reason) {
        return pauseChat(chatId, reason, false);
    }

    public ContactSummary pauseChat(long chatId, String reason, boolean enrichMetadata) {
        // Persist Envoy's pause latch and cancel Envoy timers + in-flight turns before signalling tg-cadence (ADR 0006 §4-§5, ADR 0009 §3).
        ContactSettings paused = contactSettingsService.pauseChat(chatId, reason);
        if (pendingTimerCanceller != null) {
            pendingTimerCanceller.accept(chatId);
        }
        if (inFlightTurnCanceller != null) {
            // ADR 0009 §3: Interrupt any active DialogActorCoordinator turn so pausing mid-inference cannot queue a late send_message.
            inFlightTurnCanceller.accept(chatId);
        }
        if (controlClient != null) {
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

    private Map<Long, InboxDialogSummary> fetchVisibleDialogsBestEffort() {
        if (tgCadenceReadOnly == null) {
            return Map.of();
        }
        try {
            return fetchVisibleDialogsAndReconcile();
        } catch (RuntimeException ex) {
            log.warn("Best-effort /mcp/ro get_inbox_status metadata enrichment failed: {}", ex.getMessage());
            return Map.of();
        }
    }

    private DialogMetadata fetchDialogMetadataBestEffort(long chatId, boolean reconcileHumanMessage) {
        if (tgCadenceReadOnly == null) {
            return null;
        }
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

    private Map<Long, InboxDialogSummary> fetchVisibleDialogsAndReconcile() {
        if (tgCadenceReadOnly == null) {
            throw new IllegalStateException("tg-cadence /mcp/ro client is not available");
        }
        Map<Long, InboxDialogSummary> dialogsByChatId = new LinkedHashMap<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;

        while (true) {
            InboxStatusResponse page = tgCadenceReadOnly.getInboxStatus(new InboxStatusQuery(
                    INBOX_PAGE_LIMIT, cursor, null, null, null, false, null));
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

    private ContactSummary toSummary(
            ContactSettings settings,
            ResolvedPolicy resolved,
            PolicyMode activeModeOverride,
            DialogMetadata dialog) {
        List<String> resolvedWindows = resolved.availabilityWindows().stream()
                .map(AvailabilityWindow::toString)
                .toList();
        PolicyOverrideService.McpChatOverrideSummary mcpOverrides = policyOverrideService == null
                ? new PolicyOverrideService.McpChatOverrideSummary(null, null)
                : policyOverrideService.inspectMcpChatOverrides(settings.chatId());
        return new ContactSummary(
                settings.chatId(),
                settings.configured(),
                settings.tags(),
                resolved.primaryTag(),
                resolved.mode().yamlValue(),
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
                mcpOverrides.overriddenFields());
    }

    private record DialogMetadata(String displayName, String username, Integer unreadCount, Long lastMessageAt) {}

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
     * Contact summary payload returned by Owner Control Protocol v1.3 {@code /mcp} contact tools.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactSummary(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("configured") boolean configured,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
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
            @JsonProperty("overridden_fields") List<String> overriddenFields) {}
}
