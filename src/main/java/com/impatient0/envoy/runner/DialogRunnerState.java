package com.impatient0.envoy.runner;

import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.SurfacedAbortRepository;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import java.util.Objects;

/**
 * Persistence repositories, contact/mission mode resolvers, escalation handler, and shadow-draft
 * notifier for {@link DialogTurnRunner}.
 */
public record DialogRunnerState(
        DirectiveRepository directiveRepository,
        DirectiveOutcomeRecorder directiveOutcomeRecorder,
        SurfacedAbortRepository surfacedAbortRepository,
        ShadowDraftRepository shadowDraftRepository,
        TurnTelemetryRepository turnTelemetryRepository,
        MediaArtifactRepository mediaArtifactRepository,
        ContactSettingsService contactSettingsService,
        EffectiveModeResolver effectiveModeResolver,
        EscalationHandler escalationHandler,
        ShadowDraftNotifier shadowDraftNotifier) {

    public DialogRunnerState {
        Objects.requireNonNull(directiveRepository, "directiveRepository must not be null");
        Objects.requireNonNull(directiveOutcomeRecorder, "directiveOutcomeRecorder must not be null");
        Objects.requireNonNull(surfacedAbortRepository, "surfacedAbortRepository must not be null");
        Objects.requireNonNull(shadowDraftRepository, "shadowDraftRepository must not be null");
        Objects.requireNonNull(turnTelemetryRepository, "turnTelemetryRepository must not be null");
        Objects.requireNonNull(mediaArtifactRepository, "mediaArtifactRepository must not be null");
        Objects.requireNonNull(contactSettingsService, "contactSettingsService must not be null");
        Objects.requireNonNull(effectiveModeResolver, "effectiveModeResolver must not be null");
        Objects.requireNonNull(escalationHandler, "escalationHandler must not be null");
        Objects.requireNonNull(shadowDraftNotifier, "shadowDraftNotifier must not be null");
    }
}
