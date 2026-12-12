package com.impatient0.envoy.testsupport;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.mission.MissionService;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.function.LongConsumer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only builders and defaults for {@code com.impatient0.envoy.mission} services and DTO
 * records, keeping test convenience out of {@code src/main} constructors.
 */
public final class MissionFixtures {

    private MissionFixtures() {}

    public static ContactControlService.ContactSummary contactSummary(
            long chatId,
            boolean configured,
            List<String> tags,
            String policyProfile,
            String policyMode,
            boolean autonomyPaused,
            String displayName,
            String username,
            String modeOverride,
            String externalPeerId,
            String autonomyPausedReason,
            Instant pausedAt,
            Integer unreadCount,
            Long lastMessageAt,
            List<String> availabilityWindows,
            boolean allowEmergencyQuietHoursBypass,
            List<String> instructionsOverride,
            List<String> overriddenFields) {
        return new ContactControlService.ContactSummary(
                chatId,
                configured,
                tags,
                policyProfile,
                policyMode,
                autonomyPaused,
                displayName,
                username,
                modeOverride,
                externalPeerId,
                autonomyPausedReason,
                pausedAt,
                unreadCount,
                lastMessageAt,
                availabilityWindows,
                allowEmergencyQuietHoursBypass,
                instructionsOverride,
                overriddenFields,
                null,
                null,
                null);
    }

    public static MissionService.OutreachTarget outreachTarget(
            long chatId, String objective, String definitionOfDone) {
        return new MissionService.OutreachTarget(chatId, objective, definitionOfDone, null);
    }

    public static MissionService.DispatchOutreachRequest dispatchOutreachRequest(
            List<MissionService.OutreachTarget> targets,
            String objective,
            String definitionOfDone,
            String completionMode,
            Integer quorumCount,
            String urgency,
            boolean allowShadowDrafts,
            boolean notifyOnProgress,
            String contextNotes,
            Instant deadlineAt) {
        return new MissionService.DispatchOutreachRequest(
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

    public static MissionService.ContinuationUpdate continuationUpdate(
            long chatId, String instruction, String definitionOfDone) {
        return new MissionService.ContinuationUpdate(chatId, instruction, definitionOfDone, null);
    }

    public static ContactControlServiceBuilder contactControlServiceBuilder() {
        return new ContactControlServiceBuilder();
    }

    public static final class ContactControlServiceBuilder {
        private ContactSettingsService contactSettingsService;
        private PolicyResolver policyResolver;
        private PolicyOverrideService policyOverrideService;
        private TgCadenceReadOnlyOperations tgCadenceReadOnly;
        private LongConsumer pendingTimerCanceller;
        private LongConsumer inFlightTurnCanceller;
        private TgCadenceControlClient controlClient;
        private MediaArtifactRepository mediaArtifactRepository;
        private Clock clock;

        public ContactControlServiceBuilder contactSettingsService(ContactSettingsService v) {
            this.contactSettingsService = v;
            return this;
        }

        public ContactControlServiceBuilder policyResolver(PolicyResolver v) {
            this.policyResolver = v;
            return this;
        }

        public ContactControlServiceBuilder policyOverrideService(PolicyOverrideService v) {
            this.policyOverrideService = v;
            return this;
        }

        public ContactControlServiceBuilder tgCadenceReadOnly(TgCadenceReadOnlyOperations v) {
            this.tgCadenceReadOnly = v;
            return this;
        }

        public ContactControlServiceBuilder pendingTimerCanceller(LongConsumer v) {
            this.pendingTimerCanceller = v;
            return this;
        }

        public ContactControlServiceBuilder inFlightTurnCanceller(LongConsumer v) {
            this.inFlightTurnCanceller = v;
            return this;
        }

        public ContactControlServiceBuilder controlClient(TgCadenceControlClient v) {
            this.controlClient = v;
            return this;
        }

        public ContactControlServiceBuilder mediaArtifactRepository(MediaArtifactRepository v) {
            this.mediaArtifactRepository = v;
            return this;
        }

        public ContactControlServiceBuilder clock(Clock v) {
            this.clock = v;
            return this;
        }

        public ContactControlService build() {
            PolicyOverrideService effectiveOverrideService = policyOverrideService;
            if (effectiveOverrideService == null) {
                effectiveOverrideService = mock(PolicyOverrideService.class);
                when(effectiveOverrideService.inspectMcpChatOverrides(anyLong()))
                        .thenReturn(new PolicyOverrideService.McpChatOverrideSummary(null, null));
            }
            TgCadenceReadOnlyOperations effectiveRo = tgCadenceReadOnly != null
                    ? tgCadenceReadOnly
                    : LiveContactFixtures.unsupportedReadOnly();
            LongConsumer effectiveTimerCanceller = pendingTimerCanceller != null
                    ? pendingTimerCanceller
                    : chatId -> {};
            LongConsumer effectiveTurnCanceller = inFlightTurnCanceller != null
                    ? inFlightTurnCanceller
                    : chatId -> {};
            TgCadenceControlClient effectiveControl = controlClient != null
                    ? controlClient
                    : LiveContactFixtures.unconfiguredControlClient(JsonMapper.builder().build());
            MediaArtifactRepository effectiveMediaRepo = mediaArtifactRepository != null
                    ? mediaArtifactRepository
                    : mock(MediaArtifactRepository.class);
            Clock effectiveClock = clock != null ? clock : Clock.systemUTC();

            return new ContactControlService(
                    contactSettingsService,
                    policyResolver,
                    effectiveOverrideService,
                    effectiveRo,
                    effectiveTimerCanceller,
                    effectiveTurnCanceller,
                    effectiveControl,
                    effectiveMediaRepo,
                    effectiveClock);
        }
    }
}
