package com.impatient0.envoy.mission;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.InboxDialogSummary;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.DirectiveOutcomeRecorder;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.WakeUrgency;
import com.impatient0.envoy.state.ContactSettings;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.Directive;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.Mission;
import com.impatient0.envoy.state.MissionRepository;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Coordinates Hermes multi-contact outreach missions, standing directives, quorum policies,
 * pre-flight eligibility checks, and deadline sweeps (ADR 0004 §5).
 */
public class MissionService implements DirectiveOutcomeRecorder {

    public static final String WRAP_UP_INSTRUCTION =
            "No longer needed — already covered; if they reply, politely thank them and let them know it is already sorted.";
    public static final String WRAP_UP_DEFINITION_OF_DONE =
            "Politely wrap up if the peer replies; no further commitment needed.";

    private static final Logger log = LoggerFactory.getLogger(MissionService.class);
    private static final List<String> TALLY_STATUS_ORDER = List.of(
            "confirmed", "declined", "tentative", "needs_owner_input", "no_response", "cancelled");

    private final MissionRepository missionRepository;
    private final DirectiveRepository directiveRepository;
    private final TgCadenceReadOnlyOperations tgCadenceReadOnly;
    private final PolicyResolver policyResolver;
    private final MacroAvailabilityPlanner availabilityPlanner;
    private final ScheduledWakeService wakeService;
    private final HermesWebhookClient hermesWebhookClient;
    private final ContactSettingsService contactSettingsService;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final ConcurrentHashMap<String, Object> missionLocks = new ConcurrentHashMap<>();

    public MissionService(
            MissionRepository missionRepository,
            DirectiveRepository directiveRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            PolicyResolver policyResolver,
            MacroAvailabilityPlanner availabilityPlanner,
            ScheduledWakeService wakeService,
            HermesWebhookClient hermesWebhookClient,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                missionRepository,
                directiveRepository,
                tgCadenceReadOnly,
                policyResolver,
                availabilityPlanner,
                wakeService,
                hermesWebhookClient,
                null,
                jsonMapper,
                clock);
    }

    public MissionService(
            MissionRepository missionRepository,
            DirectiveRepository directiveRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            PolicyResolver policyResolver,
            MacroAvailabilityPlanner availabilityPlanner,
            ScheduledWakeService wakeService,
            HermesWebhookClient hermesWebhookClient,
            ContactSettingsService contactSettingsService,
            JsonMapper jsonMapper,
            Clock clock) {
        this.missionRepository = Objects.requireNonNull(missionRepository, "missionRepository must not be null");
        this.directiveRepository = Objects.requireNonNull(directiveRepository, "directiveRepository must not be null");
        this.tgCadenceReadOnly = Objects.requireNonNull(tgCadenceReadOnly, "tgCadenceReadOnly must not be null");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
        this.availabilityPlanner = Objects.requireNonNull(availabilityPlanner, "availabilityPlanner must not be null");
        this.wakeService = Objects.requireNonNull(wakeService, "wakeService must not be null");
        this.hermesWebhookClient = Objects.requireNonNull(hermesWebhookClient, "hermesWebhookClient must not be null");
        this.contactSettingsService = contactSettingsService;
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public List<ContactEligibility> checkContactsEligibility(List<Long> chatIds) {
        if (chatIds == null || chatIds.isEmpty()) {
            throw new IllegalArgumentException("chat_ids must contain at least one chat_id");
        }
        List<Long> uniqueIds = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (Long id : chatIds) {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException("Every chat_id must be a positive integer");
            }
            if (seen.add(id)) {
                uniqueIds.add(id);
            }
        }

        InboxStatusResponse inbox = tgCadenceReadOnly.getInboxStatus(new InboxStatusQuery(
                Math.max(uniqueIds.size(), 100), null, null, uniqueIds, null, false, null, null));
        Map<Long, InboxDialogSummary> byChatId = new LinkedHashMap<>();
        for (InboxDialogSummary dialog : inbox.dialogs()) {
            byChatId.put(dialog.chatId(), dialog);
        }

        List<ContactEligibility> results = new ArrayList<>(uniqueIds.size());
        for (long chatId : uniqueIds) {
            InboxDialogSummary dialog = byChatId.get(chatId);
            if (dialog == null) {
                ContactSettings settings = resolveSettings(chatId);
                PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
                results.add(new ContactEligibility(
                        chatId,
                        false,
                        null,
                        settings.tags(),
                        settings.autonomyPaused(),
                        settings.autonomyPausedReason(),
                        activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                        settings.externalPeerId(),
                        null,
                        null,
                        List.of(),
                        false,
                        false,
                        "not_found"));
                continue;
            }
            if (contactSettingsService != null && dialog.lastHumanMessageAt() != null) {
                // ADR 0006 §4: Reconcile offline manual replies before reporting eligibility.
                contactSettingsService.reconcileHumanMessage(
                        chatId, Instant.ofEpochSecond(dialog.lastHumanMessageAt()));
            }
            ContactSettings settings = resolveSettings(chatId);
            ResolvedPolicy policy = policyResolver.resolve(chatId, settings.tags());
            PolicyMode activeModeOverride = policyResolver.activeChatModeOverride(chatId);
            List<String> formattedWindows = policy.availabilityWindows().stream()
                    .map(MissionService::formatWindow)
                    .toList();

            String ineligibleReason = null;
            boolean outreachEligible = false;
            boolean shadowDraftEligible = false;
            if (settings.autonomyPaused()) {
                ineligibleReason = "autonomy_paused";
            } else if (policy.mode() == PolicyMode.IGNORE) {
                ineligibleReason = "policy_mode_ignore";
            } else if (policy.mode() == PolicyMode.OBSERVE_ONLY) {
                ineligibleReason = "policy_mode_observe_only";
            } else if (policy.mode() == PolicyMode.SHADOW_DRAFT) {
                shadowDraftEligible = true;
                ineligibleReason = "shadow_draft_only";
            } else {
                outreachEligible = true;
                shadowDraftEligible = true;
            }

            results.add(new ContactEligibility(
                    chatId,
                    true,
                    dialog.displayName(),
                    settings.tags(),
                    settings.autonomyPaused(),
                    settings.autonomyPausedReason(),
                    activeModeOverride == null ? null : activeModeOverride.yamlValue(),
                    settings.externalPeerId(),
                    policy.primaryTag(),
                    policy.mode().yamlValue(),
                    formattedWindows,
                    outreachEligible,
                    shadowDraftEligible,
                    ineligibleReason));
        }
        return List.copyOf(results);
    }

    private ContactSettings resolveSettings(long chatId) {
        return contactSettingsService != null
                ? contactSettingsService.getOrDefault(chatId)
                : ContactSettings.defaultFor(chatId);
    }

    public MissionDetails dispatchOutreach(DispatchOutreachRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        String objective = requireNonBlank(request.objective(), "objective");
        String defaultDod = requireNonBlank(request.definitionOfDone(), "definition_of_done");
        if (request.targets() == null || request.targets().isEmpty()) {
            throw new IllegalArgumentException("targets must contain at least one contact");
        }

        List<Long> targetChatIds = new ArrayList<>(request.targets().size());
        Set<Long> seenChatIds = new LinkedHashSet<>();
        for (OutreachTarget target : request.targets()) {
            if (target == null || target.chatId() <= 0) {
                throw new IllegalArgumentException("Every target chat_id must be positive");
            }
            if (!seenChatIds.add(target.chatId())) {
                throw new IllegalArgumentException("Duplicate target chat_id: " + target.chatId());
            }
            targetChatIds.add(target.chatId());
        }

        MissionCompletionMode completionMode = MissionCompletionMode.parse(request.completionMode());
        Integer quorumCount;
        if (MissionCompletionMode.isFirstConfirmedAlias(request.completionMode())) {
            quorumCount = 1;
        } else if (completionMode == MissionCompletionMode.QUORUM_CONFIRMED) {
            int q = request.quorumCount() == null ? 1 : request.quorumCount();
            if (q < 1 || q > request.targets().size()) {
                throw new IllegalArgumentException(
                        "quorum_count must be between 1 and targets.size() (" + request.targets().size() + ")");
            }
            quorumCount = q;
        } else {
            quorumCount = null;
        }

        String urgency = normalizeUrgency(request.urgency());
        List<ContactEligibility> eligibilities = checkContactsEligibility(targetChatIds);
        List<ContactEligibility> ineligible = eligibilities.stream()
                .filter(e -> !isEligibleForMission(e, request.allowShadowDrafts()))
                .toList();
        if (!ineligible.isEmpty()) {
            throw new MissionEligibilityException(ineligible);
        }

        Map<Long, ContactEligibility> eligibilityByChat = new LinkedHashMap<>();
        for (ContactEligibility e : eligibilities) {
            eligibilityByChat.put(e.chatId(), e);
        }

        Instant now = clock.instant();
        String missionId = "mission-" + UUID.randomUUID().toString().substring(0, 12);
        String contextNotes = blankToNull(request.contextNotes());

        Mission mission = new Mission(
                missionId,
                objective,
                defaultDod,
                completionMode.dbValue(),
                quorumCount,
                urgency,
                request.notifyOnProgress(),
                contextNotes,
                "active",
                request.deadlineAt(),
                null,
                now,
                now,
                null);
        missionRepository.insert(mission);

        List<Directive> createdDirectives = new ArrayList<>(request.targets().size());
        for (int i = 0; i < request.targets().size(); i++) {
            OutreachTarget target = request.targets().get(i);
            ContactEligibility eligibility = eligibilityByChat.get(target.chatId());
            String directiveId = "dir-" + UUID.randomUUID().toString().substring(0, 12);
            String instruction = nonBlankOr(target.objective(), objective);
            String dod = nonBlankOr(target.definitionOfDone(), defaultDod);
            boolean oneShot = target.oneShot() != null ? target.oneShot() : request.oneShot();

            Directive directive = new Directive(
                    directiveId,
                    missionId,
                    target.chatId(),
                    eligibility.displayName(),
                    instruction,
                    dod,
                    oneShot,
                    "active",
                    null,
                    null,
                    null,
                    false,
                    request.deadlineAt(),
                    now,
                    now,
                    null);
            directiveRepository.insert(directive);
            createdDirectives.add(directive);

            scheduleOutreachWake(
                    target.chatId(),
                    eligibility.tags(),
                    missionWakeReason(missionId),
                    urgency,
                    i,
                    now,
                    serializeMissionWakePayload(
                            missionId, directiveId, instruction, dod, oneShot, contextNotes, eligibility.tags()));
        }

        return toMissionDetails(mission, createdDirectives);
    }

    public MissionDetails continueMission(
            String missionId,
            List<ContinuationUpdate> updates,
            Instant deadlineAt,
            String urgency,
            boolean allowShadowDrafts) {
        String id = requireNonBlank(missionId, "mission_id");
        if (updates == null || updates.isEmpty()) {
            throw new IllegalArgumentException("updates must contain at least one target");
        }
        List<Long> targetChatIds = new ArrayList<>(updates.size());
        Set<Long> seenChatIds = new LinkedHashSet<>();
        for (ContinuationUpdate update : updates) {
            if (update == null || update.chatId() <= 0) {
                throw new IllegalArgumentException("Every update chat_id must be positive");
            }
            if (!seenChatIds.add(update.chatId())) {
                throw new IllegalArgumentException("Duplicate update chat_id: " + update.chatId());
            }
            targetChatIds.add(update.chatId());
        }

        Mission existing = missionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Mission not found: " + id));
        for (ContinuationUpdate update : updates) {
            String effectiveDod = nonBlankOr(update.definitionOfDone(), existing.definitionOfDone());
            if (effectiveDod == null || effectiveDod.isBlank()) {
                throw new IllegalArgumentException("definition_of_done is required");
            }
        }
        String effectiveUrgency = (urgency == null || urgency.isBlank())
                ? existing.urgency()
                : normalizeUrgency(urgency);

        List<ContactEligibility> eligibilities = checkContactsEligibility(targetChatIds);
        List<ContactEligibility> ineligible = eligibilities.stream()
                .filter(e -> !isEligibleForMission(e, allowShadowDrafts))
                .toList();
        if (!ineligible.isEmpty()) {
            throw new MissionEligibilityException(ineligible);
        }

        Map<Long, ContactEligibility> eligibilityByChat = new LinkedHashMap<>();
        for (ContactEligibility e : eligibilities) {
            eligibilityByChat.put(e.chatId(), e);
        }

        synchronized (lockForMission(id)) {
            Instant now = clock.instant();
            missionRepository.reopenForContinuation(id, deadlineAt, effectiveUrgency, now);
            Mission reopened = missionRepository.findById(id).orElseThrow();
            Instant effectiveDeadline = reopened.deadlineAt();

            for (int i = 0; i < updates.size(); i++) {
                ContinuationUpdate update = updates.get(i);
                ContactEligibility eligibility = eligibilityByChat.get(update.chatId());
                wakeService.cancelPendingByReason(update.chatId(), missionWakeReason(id));
                directiveRepository.resolveActiveByMissionAndChatId(
                        id, update.chatId(), "cancelled", "Superseded by continue_mission", now, now);

                String directiveId = "dir-" + UUID.randomUUID().toString().substring(0, 12);
                String instruction = nonBlankOr(update.instruction(), reopened.objective());
                String dod = requireNonBlank(
                        nonBlankOr(update.definitionOfDone(), reopened.definitionOfDone()),
                        "definition_of_done");
                boolean oneShot = Boolean.TRUE.equals(update.oneShot());
                Directive next = new Directive(
                        directiveId,
                        id,
                        update.chatId(),
                        eligibility.displayName(),
                        instruction,
                        dod,
                        oneShot,
                        "active",
                        null,
                        null,
                        null,
                        false,
                        effectiveDeadline,
                        now,
                        now,
                        null);
                directiveRepository.insert(next);

                scheduleOutreachWake(
                        update.chatId(),
                        eligibility.tags(),
                        missionWakeReason(id),
                        effectiveUrgency,
                        i,
                        now,
                        serializeMissionWakePayload(
                                id, directiveId, instruction, dod, oneShot, reopened.contextNotes(), eligibility.tags()));
            }

            return toMissionDetails(reopened, directiveRepository.findByMissionId(id));
        }
    }

    public MissionDetails cancelMission(String missionId, String reason) {
        String id = requireNonBlank(missionId, "mission_id");
        HermesWebhookEvent.MissionCompletedEvent eventToEmit = null;
        MissionDetails result;

        synchronized (lockForMission(id)) {
            Mission mission = missionRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Mission not found: " + id));
            if (!"active".equals(mission.status())) {
                return toMissionDetails(mission, directiveRepository.findByMissionId(id));
            }
            Instant now = clock.instant();
            String cleanReason = (reason == null || reason.isBlank()) ? "Cancelled by owner" : reason.strip();
            List<Directive> active = directiveRepository.findActiveByMissionId(id);
            for (Directive d : active) {
                wakeService.cancelPendingByReason(d.chatId(), missionWakeReason(id));
                directiveRepository.resolveWithEvidence(
                        d.directiveId(), "cancelled", cleanReason, null, null, now, now);
            }
            List<Directive> all = directiveRepository.findByMissionId(id);
            String summary = buildTallySummary(all);
            missionRepository.updateStatus(id, "cancelled", summary, now, now);
            Mission updated = missionRepository.findById(id).orElseThrow();
            eventToEmit = toMissionCompletedEvent(updated, all, "cancelled", summary, now);
            result = toMissionDetails(updated, all);
        }

        emitIfNonNull(eventToEmit);
        return result;
    }

    public MissionTargetOutcome setChatDirective(
            long chatId,
            String instruction,
            String definitionOfDone,
            Instant deadlineAt,
            boolean triggerProactiveWake,
            String urgency) {
        return setChatDirective(chatId, instruction, definitionOfDone, false, deadlineAt, triggerProactiveWake, urgency);
    }

    public MissionTargetOutcome setChatDirective(
            long chatId,
            String instruction,
            String definitionOfDone,
            boolean oneShot,
            Instant deadlineAt,
            boolean triggerProactiveWake,
            String urgency) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be positive");
        }
        String cleanInstruction = requireNonBlank(instruction, "instruction");
        String cleanDod = requireNonBlank(definitionOfDone, "definition_of_done");
        String effectiveUrgency = normalizeUrgency(urgency);

        ContactEligibility eligibility = null;
        if (triggerProactiveWake) {
            List<ContactEligibility> checks = checkContactsEligibility(List.of(chatId));
            eligibility = checks.getFirst();
            if (!isEligibleForMission(eligibility, false)) {
                throw new MissionEligibilityException(List.of(eligibility));
            }
        } else {
            eligibility = bestEffortLookupEligibility(chatId);
        }

        Instant now = clock.instant();
        String directiveId = "dir-" + UUID.randomUUID().toString().substring(0, 12);
        Directive directive = new Directive(
                directiveId,
                null,
                chatId,
                eligibility != null ? eligibility.displayName() : null,
                cleanInstruction,
                cleanDod,
                oneShot,
                "active",
                null,
                null,
                null,
                false,
                deadlineAt,
                now,
                now,
                null);
        directiveRepository.insert(directive);

        if (triggerProactiveWake) {
            scheduleOutreachWake(
                    chatId,
                    eligibility.tags(),
                    directiveWakeReason(directiveId),
                    effectiveUrgency,
                    0,
                    now,
                    serializeMissionWakePayload(
                            null, directiveId, cleanInstruction, cleanDod, oneShot, null, eligibility.tags()));
        }

        return toMissionTargetOutcome(directive);
    }

    public MissionTargetOutcome clearChatDirective(String directiveId) {
        String id = requireNonBlank(directiveId, "directive_id");
        Directive existing = directiveRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Directive not found: " + id));
        String wakeReason = existing.missionId() != null
                ? missionWakeReason(existing.missionId())
                : directiveWakeReason(existing.directiveId());
        wakeService.cancelPendingByReason(existing.chatId(), wakeReason);

        Instant now = clock.instant();
        if (existing.missionId() == null) {
            directiveRepository.resolveWithEvidence(
                    id, "cancelled", "Cleared by owner", null, null, now, now);
            return toMissionTargetOutcome(directiveRepository.findById(id).orElseThrow());
        }

        HermesWebhookEvent.MissionCompletedEvent completedEvent = null;
        MissionTargetOutcome outcome;
        synchronized (lockForMission(existing.missionId())) {
            directiveRepository.resolveWithEvidence(
                    id, "cancelled", "Cleared by owner", null, null, now, now);
            outcome = toMissionTargetOutcome(directiveRepository.findById(id).orElseThrow());
            Mission mission = missionRepository.findById(existing.missionId()).orElse(null);
            if (mission != null && "active".equals(mission.status())) {
                completedEvent = evaluateMissionLocked(mission, now).missionCompletedEvent();
            }
        }
        emitIfNonNull(completedEvent);
        return outcome;
    }

    public List<MissionSummary> listMissions(String status) {
        List<Mission> rows = (status == null || status.isBlank())
                ? missionRepository.findAll()
                : missionRepository.findByStatus(status.strip().toLowerCase(Locale.ROOT));
        List<MissionSummary> summaries = new ArrayList<>(rows.size());
        for (Mission mission : rows) {
            List<Directive> dirs = directiveRepository.findByMissionId(mission.missionId());
            long activeCount = dirs.stream().filter(d -> "active".equals(d.status())).count();
            long confirmedCount = dirs.stream().filter(d -> "confirmed".equals(d.status())).count();
            summaries.add(new MissionSummary(
                    mission.missionId(),
                    mission.objective(),
                    mission.definitionOfDone(),
                    mission.completionMode(),
                    mission.quorumCount(),
                    mission.urgency(),
                    mission.status(),
                    mission.reportSummary(),
                    mission.deadlineAt(),
                    mission.createdAt(),
                    mission.completedAt(),
                    dirs.size(),
                    activeCount,
                    confirmedCount));
        }
        return List.copyOf(summaries);
    }

    public MissionDetails getMissionStatus(String missionId) {
        String id = requireNonBlank(missionId, "mission_id");
        Mission mission = missionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Mission not found: " + id));
        return toMissionDetails(mission, directiveRepository.findByMissionId(id));
    }

    @Override
    public DirectiveOutcomeRecorder.Result recordOutcome(
            String directiveId,
            String status,
            String summary,
            Long evidenceMsgId,
            String evidenceQuote) {
        String id = requireNonBlank(directiveId, "directive_id");
        Directive existing = directiveRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Directive not found: " + id));
        Instant now = clock.instant();

        if (existing.missionId() == null) {
            int updated = directiveRepository.resolveWithEvidence(
                    id, status, summary, evidenceMsgId, evidenceQuote, now, now);
            Directive current = directiveRepository.findById(id).orElseThrow();
            if (updated > 0) {
                wakeService.cancelPendingByReason(current.chatId(), directiveWakeReason(id));
                hermesWebhookClient.emit(toDirectiveResolvedEvent(current, now));
            }
            return new DirectiveOutcomeRecorder.Result(id, null, current.status(), null, false);
        }

        HermesWebhookEvent.DirectiveResolvedEvent progressEvent = null;
        HermesWebhookEvent.MissionCompletedEvent completedEvent = null;
        DirectiveOutcomeRecorder.Result result;

        synchronized (lockForMission(existing.missionId())) {
            int updated = directiveRepository.resolveWithEvidence(
                    id, status, summary, evidenceMsgId, evidenceQuote, now, now);
            Directive current = directiveRepository.findById(id).orElseThrow();
            Mission mission = missionRepository.findById(existing.missionId()).orElseThrow();

            if (updated > 0) {
                wakeService.cancelPendingByReason(current.chatId(), missionWakeReason(existing.missionId()));
            }
            if (updated > 0 && mission.notifyOnProgress()) {
                progressEvent = toDirectiveResolvedEvent(current, now);
            }

            if (updated > 0 && "active".equals(mission.status())) {
                EvaluationOutcome eval = evaluateMissionLocked(mission, now);
                completedEvent = eval.missionCompletedEvent();
                mission = eval.mission();
            }

            result = new DirectiveOutcomeRecorder.Result(
                    id,
                    mission.missionId(),
                    current.status(),
                    mission.status(),
                    !"active".equals(mission.status()));
        }

        emitIfNonNull(progressEvent);
        emitIfNonNull(completedEvent);
        return result;
    }

    /**
     * Closes expired active missions past {@code deadline_at} as {@code deadline_exceeded} (ADR 0004 §5).
     *
     * @return number of missions transitioned to {@code deadline_exceeded}.
     */
    public int sweepExpiredMissions() {
        Instant now = clock.instant();
        List<Mission> expiredMissions = missionRepository.findActiveWithDeadlineBefore(now);
        int closedCount = 0;

        for (Mission candidate : expiredMissions) {
            HermesWebhookEvent.MissionCompletedEvent completedEvent = null;
            synchronized (lockForMission(candidate.missionId())) {
                Mission fresh = missionRepository.findById(candidate.missionId()).orElse(null);
                if (fresh == null || !"active".equals(fresh.status())
                        || fresh.deadlineAt() == null || fresh.deadlineAt().isAfter(now)) {
                    continue;
                }
                List<Directive> activeDirectives = directiveRepository.findActiveByMissionId(fresh.missionId());
                for (Directive d : activeDirectives) {
                    wakeService.cancelPendingByReason(d.chatId(), missionWakeReason(fresh.missionId()));
                    directiveRepository.resolveWithEvidence(
                            d.directiveId(),
                            "no_response",
                            "Mission deadline exceeded without peer response",
                            null,
                            null,
                            now,
                            now);
                }
                List<Directive> all = directiveRepository.findByMissionId(fresh.missionId());
                String summary = buildTallySummary(all);
                missionRepository.updateStatus(fresh.missionId(), "deadline_exceeded", summary, now, now);
                Mission updated = missionRepository.findById(fresh.missionId()).orElseThrow();
                completedEvent = toMissionCompletedEvent(updated, all, "deadline_exceeded", summary, now);
                closedCount++;
            }
            emitIfNonNull(completedEvent);
        }

        List<Directive> expiredStandalone = directiveRepository.findActiveStandaloneWithDeadlineBefore(now);
        for (Directive standalone : expiredStandalone) {
            wakeService.cancelPendingByReason(standalone.chatId(), directiveWakeReason(standalone.directiveId()));
            int updated = directiveRepository.resolveWithEvidence(
                    standalone.directiveId(),
                    "no_response",
                    "Directive deadline exceeded without peer response",
                    null,
                    null,
                    now,
                    now);
            if (updated > 0) {
                Directive resolved = directiveRepository.findById(standalone.directiveId()).orElseThrow();
                hermesWebhookClient.emit(toDirectiveResolvedEvent(resolved, now));
            }
        }

        return closedCount;
    }

    private EvaluationOutcome evaluateMissionLocked(Mission mission, Instant now) {
        List<Directive> all = directiveRepository.findByMissionId(mission.missionId());
        MissionCompletionMode mode = MissionCompletionMode.parse(mission.completionMode());
        long activeCount = all.stream().filter(d -> "active".equals(d.status())).count();

        switch (mode) {
            case COLLECT_ALL -> {
                if (activeCount == 0) {
                    return finalizeMissionLocked(mission, "completed", now);
                }
                return new EvaluationOutcome(mission, null);
            }
            case REQUIRE_ALL_CONFIRMED -> {
                boolean anyDeclined = all.stream().anyMatch(d -> "declined".equals(d.status()));
                if (anyDeclined) {
                    cancelOrWrapUpRemainingActive(mission.missionId(), all, "Cancelled: another target declined under require_all_confirmed", now);
                    return finalizeMissionLocked(mission, "failed", now);
                }
                if (activeCount == 0) {
                    return finalizeMissionLocked(mission, "completed", now);
                }
                return new EvaluationOutcome(mission, null);
            }
            case QUORUM_CONFIRMED -> {
                int quorum = mission.quorumCount() == null ? 1 : mission.quorumCount();
                long confirmedCount = all.stream().filter(d -> "confirmed".equals(d.status())).count();
                if (confirmedCount >= quorum) {
                    cancelOrWrapUpRemainingActive(mission.missionId(), all, "Cancelled: mission quorum met before outreach was sent", now);
                    return finalizeMissionLocked(mission, "completed", now);
                }
                if (activeCount == 0) {
                    return finalizeMissionLocked(mission, "failed", now);
                }
                return new EvaluationOutcome(mission, null);
            }
        }
        return new EvaluationOutcome(mission, null);
    }

    private void cancelOrWrapUpRemainingActive(
            String missionId, List<Directive> allDirectives, String cancelReason, Instant now) {
        String reasonKey = missionWakeReason(missionId);
        for (Directive d : allDirectives) {
            if (!"active".equals(d.status())) {
                continue;
            }
            int cancelledWakes = wakeService.cancelPendingByReason(d.chatId(), reasonKey);
            if (cancelledWakes > 0) {
                directiveRepository.resolveWithEvidence(
                        d.directiveId(), "cancelled", cancelReason, null, null, now, now);
            } else {
                // Already messaged / dispatched: flip to polite wrap-up mode instead of double-booking or ghosting.
                directiveRepository.convertToWrapUp(
                        d.directiveId(), WRAP_UP_INSTRUCTION, WRAP_UP_DEFINITION_OF_DONE, now);
            }
        }
    }

    private EvaluationOutcome finalizeMissionLocked(Mission mission, String outcome, Instant now) {
        List<Directive> finalDirectives = directiveRepository.findByMissionId(mission.missionId());
        String summary = buildTallySummary(finalDirectives);
        missionRepository.updateStatus(mission.missionId(), outcome, summary, now, now);
        Mission updated = missionRepository.findById(mission.missionId()).orElseThrow();
        HermesWebhookEvent.MissionCompletedEvent event =
                toMissionCompletedEvent(updated, finalDirectives, outcome, summary, now);
        return new EvaluationOutcome(updated, event);
    }

    private void scheduleOutreachWake(
            long chatId,
            List<String> tags,
            String wakeReason,
            String urgency,
            int staggerIndex,
            Instant now,
            String payloadJson) {
        ResolvedPolicy policy = contactSettingsService != null
                ? contactSettingsService.resolvePolicy(chatId)
                : policyResolver.resolve(chatId, tags);
        Instant rawWakeAt;
        Instant wakeAt;
        WakeUrgency wakeUrgency;
        switch (urgency) {
            case "immediate" -> {
                rawWakeAt = now.plusSeconds(staggerIndex * 5L);
                wakeAt = rawWakeAt;
                wakeUrgency = WakeUrgency.EMERGENCY;
            }
            case "urgent" -> {
                rawWakeAt = now.plusSeconds(10L + staggerIndex * 20L);
                wakeAt = availabilityPlanner.clampToAvailability(policy, chatId, rawWakeAt);
                wakeUrgency = WakeUrgency.URGENT;
            }
            default -> {
                rawWakeAt = now.plusSeconds(30L + staggerIndex * 120L);
                wakeAt = availabilityPlanner.clampToAvailability(policy, chatId, rawWakeAt);
                wakeUrgency = WakeUrgency.NORMAL;
            }
        }
        wakeService.scheduleProactiveWake(
                chatId, wakeReason, wakeAt, rawWakeAt, wakeUrgency.dbValue(), null, null, payloadJson);
    }

    private ContactEligibility bestEffortLookupEligibility(long chatId) {
        try {
            return checkContactsEligibility(List.of(chatId)).getFirst();
        } catch (RuntimeException ex) {
            log.debug("Skipping display_name lookup for passive set_chat_directive on chat_id={}: {}", chatId, ex.getMessage());
            return null;
        }
    }

    private void emitIfNonNull(HermesWebhookEvent event) {
        if (event != null) {
            hermesWebhookClient.emit(event);
        }
    }

    private Object lockForMission(String missionId) {
        return missionLocks.computeIfAbsent(missionId, id -> new Object());
    }

    private String serializeMissionWakePayload(
            String missionId,
            String directiveId,
            String instruction,
            String definitionOfDone,
            boolean oneShot,
            String contextNotes,
            List<String> tags) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (missionId != null) {
            payload.put("mission_id", missionId);
        }
        payload.put("directive_id", directiveId);
        payload.put("instruction", instruction);
        if (definitionOfDone != null) {
            payload.put("definition_of_done", definitionOfDone);
        }
        if (oneShot) {
            payload.put("one_shot", true);
        }
        if (contextNotes != null) {
            payload.put("context_notes", contextNotes);
        }
        if (tags != null) {
            payload.put("tags", List.copyOf(tags));
        }
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize proactive wake payload", ex);
        }
    }

    static String buildTallySummary(List<Directive> directives) {
        if (directives == null || directives.isEmpty()) {
            return "0 directives";
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String ordered : TALLY_STATUS_ORDER) {
            counts.put(ordered, 0L);
        }
        for (Directive d : directives) {
            String status = d.status() == null ? "unknown" : d.status();
            counts.merge(status, 1L, Long::sum);
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Long> entry : counts.entrySet()) {
            if (entry.getValue() > 0) {
                parts.add(entry.getValue() + " " + entry.getKey());
            }
        }
        return String.join(", ", parts);
    }

    private static HermesWebhookEvent.MissionCompletedEvent toMissionCompletedEvent(
            Mission mission, List<Directive> directives, String outcome, String summary, Instant now) {
        List<HermesWebhookEvent.MissionDirectiveResult> results = directives.stream()
                .map(d -> new HermesWebhookEvent.MissionDirectiveResult(
                        d.directiveId(),
                        d.chatId(),
                        d.displayName(),
                        d.status(),
                        d.outcomeSummary(),
                        d.evidenceMsgId(),
                        d.evidenceQuote(),
                        d.resolvedAt()))
                .toList();
        return HermesWebhookEvent.MissionCompletedEvent.of(
                now,
                mission.missionId(),
                mission.objective(),
                mission.definitionOfDone(),
                outcome,
                summary,
                mission.deadlineAt(),
                mission.completedAt() != null ? mission.completedAt() : now,
                results);
    }

    private static HermesWebhookEvent.DirectiveResolvedEvent toDirectiveResolvedEvent(Directive d, Instant now) {
        return HermesWebhookEvent.DirectiveResolvedEvent.of(
                now,
                d.directiveId(),
                d.missionId(),
                d.chatId(),
                d.displayName(),
                d.instruction(),
                d.definitionOfDone(),
                d.status(),
                d.outcomeSummary(),
                d.evidenceMsgId(),
                d.evidenceQuote(),
                d.resolvedAt() != null ? d.resolvedAt() : now);
    }

    private static MissionDetails toMissionDetails(Mission mission, List<Directive> directives) {
        return new MissionDetails(
                mission.missionId(),
                mission.objective(),
                mission.definitionOfDone(),
                mission.completionMode(),
                mission.quorumCount(),
                mission.urgency(),
                mission.notifyOnProgress(),
                mission.contextNotes(),
                mission.status(),
                mission.deadlineAt(),
                mission.reportSummary(),
                mission.createdAt(),
                mission.updatedAt(),
                mission.completedAt(),
                directives.stream().map(MissionService::toMissionTargetOutcome).toList());
    }

    private static MissionTargetOutcome toMissionTargetOutcome(Directive d) {
        return new MissionTargetOutcome(
                d.directiveId(),
                d.chatId(),
                d.displayName(),
                d.instruction(),
                d.definitionOfDone(),
                d.oneShot(),
                d.status(),
                d.outcomeSummary(),
                d.evidenceMsgId(),
                d.evidenceQuote(),
                d.wrapUpOnly(),
                d.deadlineAt(),
                d.createdAt(),
                d.resolvedAt());
    }

    private static boolean isEligibleForMission(ContactEligibility e, boolean allowShadowDrafts) {
        if (!e.found() || e.autonomyPaused()) {
            return false;
        }
        if ("ignore".equals(e.policyMode()) || "observe_only".equals(e.policyMode())) {
            return false;
        }
        return e.outreachEligible() || (allowShadowDrafts && e.shadowDraftEligible());
    }

    public static String missionWakeReason(String missionId) {
        return "mission:" + missionId;
    }

    public static String directiveWakeReason(String directiveId) {
        return "directive:" + directiveId;
    }

    private static String formatWindow(AvailabilityWindow window) {
        return String.format(
                Locale.ROOT,
                "%02d:%02d-%02d:%02d",
                window.startMinute() / 60,
                window.startMinute() % 60,
                window.endMinute() / 60,
                window.endMinute() % 60);
    }

    private static String normalizeUrgency(String raw) {
        if (raw == null || raw.isBlank()) {
            return "normal";
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "immediate" -> "immediate";
            case "urgent" -> "urgent";
            case "normal" -> "normal";
            default -> throw new IllegalArgumentException("Unsupported urgency: " + raw);
        };
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required");
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.strip();
    }

    private static String nonBlankOr(String primary, String fallback) {
        return (primary != null && !primary.isBlank()) ? primary.strip() : fallback;
    }

    private record EvaluationOutcome(Mission mission, HermesWebhookEvent.MissionCompletedEvent missionCompletedEvent) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContactEligibility(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("found") boolean found,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("tags") List<String> tags,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("autonomy_paused_reason") String autonomyPausedReason,
            @JsonProperty("mode_override") String modeOverride,
            @JsonProperty("external_peer_id") String externalPeerId,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("policy_mode") String policyMode,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("outreach_eligible") boolean outreachEligible,
            @JsonProperty("shadow_draft_eligible") boolean shadowDraftEligible,
            @JsonProperty("ineligible_reason") String ineligibleReason) {}

    public record OutreachTarget(
            long chatId,
            String objective,
            String definitionOfDone,
            Boolean oneShot) {

        public OutreachTarget(long chatId, String objective, String definitionOfDone) {
            this(chatId, objective, definitionOfDone, null);
        }
    }

    public record DispatchOutreachRequest(
            List<OutreachTarget> targets,
            String objective,
            String definitionOfDone,
            boolean oneShot,
            String completionMode,
            Integer quorumCount,
            String urgency,
            boolean allowShadowDrafts,
            boolean notifyOnProgress,
            String contextNotes,
            Instant deadlineAt) {

        public DispatchOutreachRequest(
                List<OutreachTarget> targets,
                String objective,
                String definitionOfDone,
                String completionMode,
                Integer quorumCount,
                String urgency,
                boolean allowShadowDrafts,
                boolean notifyOnProgress,
                String contextNotes,
                Instant deadlineAt) {
            this(
                    targets,
                    objective,
                    definitionOfDone,
                    false,
                    completionMode,
                    quorumCount,
                    urgency,
                    allowShadowDrafts,
                    notifyOnProgress,
                    contextNotes,
                    deadlineAt);
        }
    }

    public record ContinuationUpdate(
            long chatId,
            String instruction,
            String definitionOfDone,
            Boolean oneShot) {

        public ContinuationUpdate(long chatId, String instruction, String definitionOfDone) {
            this(chatId, instruction, definitionOfDone, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MissionTargetOutcome(
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("instruction") String instruction,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("one_shot") boolean oneShot,
            @JsonProperty("status") String status,
            @JsonProperty("outcome_summary") String outcomeSummary,
            @JsonProperty("evidence_msg_id") Long evidenceMsgId,
            @JsonProperty("evidence_quote") String evidenceQuote,
            @JsonProperty("wrap_up_only") boolean wrapUpOnly,
            @JsonProperty("deadline_at") Instant deadlineAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("resolved_at") Instant resolvedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MissionDetails(
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("objective") String objective,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("completion_mode") String completionMode,
            @JsonProperty("quorum_count") Integer quorumCount,
            @JsonProperty("urgency") String urgency,
            @JsonProperty("notify_on_progress") boolean notifyOnProgress,
            @JsonProperty("context_notes") String contextNotes,
            @JsonProperty("status") String status,
            @JsonProperty("deadline_at") Instant deadlineAt,
            @JsonProperty("report_summary") String reportSummary,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("completed_at") Instant completedAt,
            @JsonProperty("directives") List<MissionTargetOutcome> directives) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MissionSummary(
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("objective") String objective,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("completion_mode") String completionMode,
            @JsonProperty("quorum_count") Integer quorumCount,
            @JsonProperty("urgency") String urgency,
            @JsonProperty("status") String status,
            @JsonProperty("report_summary") String reportSummary,
            @JsonProperty("deadline_at") Instant deadlineAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("completed_at") Instant completedAt,
            @JsonProperty("directive_count") long directiveCount,
            @JsonProperty("active_count") long activeCount,
            @JsonProperty("confirmed_count") long confirmedCount) {}

    public static final class MissionEligibilityException extends RuntimeException {
        private final List<ContactEligibility> ineligibleTargets;

        public MissionEligibilityException(List<ContactEligibility> ineligibleTargets) {
            super("Ineligible outreach target(s): " + ineligibleTargets.stream()
                    .map(t -> t.chatId() + "(" + t.ineligibleReason() + ")")
                    .reduce((a, b) -> a + ", " + b)
                    .orElse(""));
            this.ineligibleTargets = List.copyOf(ineligibleTargets);
        }

        public List<ContactEligibility> ineligibleTargets() {
            return ineligibleTargets;
        }
    }
}
