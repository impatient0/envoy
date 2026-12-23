package com.impatient0.envoy.admin.livemonitor;

import com.impatient0.envoy.mcp.TgCadenceControlClient;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.ChatActivityTracker;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.LastPromptSnapshotStore;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.ShadowDraftRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.state.TurnTelemetryRepository;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import com.impatient0.envoy.webhook.IncomingBurstSettler;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for the split Live Contact Monitor query, message-history, and control services
 * (ADR 0009 §1–§3, ADR 0010 §3–§4, ADR 0011 §2–§3).
 */
@Configuration
public class LiveMonitorConfiguration {

    @Bean
    @ConditionalOnMissingBean(LiveContactQueryService.class)
    public LiveContactQueryService liveContactQueryService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            EffectiveModeResolver effectiveModeResolver,
            DialogActorCoordinator coordinator,
            ChatActivityTracker activityTracker,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            LastPromptSnapshotStore promptSnapshotStore,
            FocusPacingEngine focusPacingEngine,
            ScheduledWakeRepository wakeRepository,
            ShadowDraftRepository shadowDraftRepository,
            DirectiveRepository directiveRepository,
            TurnTelemetryRepository turnTelemetryRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ConnectorActivityCache connectorActivityCache,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            MacroAvailabilityPlanner availabilityPlanner,
            RunnerProperties runnerProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new LiveContactQueryService(
                contactSettingsService,
                policyResolver,
                effectiveModeResolver,
                coordinator,
                activityTracker,
                burstSettler,
                sessionStore,
                promptSnapshotStore,
                focusPacingEngine,
                wakeRepository,
                shadowDraftRepository,
                directiveRepository,
                turnTelemetryRepository,
                tgCadenceReadOnly,
                connectorActivityCache,
                composingHoldRegistry,
                takeoverBlackoutRegistry,
                availabilityPlanner,
                runnerProperties,
                jsonMapper,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(LiveContactMessagesService.class)
    public LiveContactMessagesService liveContactMessagesService(
            ContactSettingsService contactSettingsService,
            MediaArtifactRepository mediaArtifactRepository,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            ConnectorActivityCache connectorActivityCache,
            Clock clock) {
        return new LiveContactMessagesService(
                contactSettingsService,
                mediaArtifactRepository,
                tgCadenceReadOnly,
                connectorActivityCache,
                clock);
    }

    @Bean
    @ConditionalOnMissingBean(LiveContactControlService.class)
    public LiveContactControlService liveContactControlService(
            ContactSettingsService contactSettingsService,
            PolicyResolver policyResolver,
            EffectiveModeResolver effectiveModeResolver,
            DialogActorCoordinator coordinator,
            IncomingBurstSettler burstSettler,
            CacheSessionStore sessionStore,
            ScheduledWakeService wakeService,
            TgCadenceReadOnlyOperations tgCadenceReadOnly,
            TgCadenceControlClient controlClient,
            ConnectorActivityCache connectorActivityCache,
            LiveMonitorEventBus liveMonitorEventBus,
            ComposingHoldRegistry composingHoldRegistry,
            TakeoverBlackoutRegistry takeoverBlackoutRegistry,
            JsonMapper jsonMapper,
            Clock clock) {
        return new LiveContactControlService(
                contactSettingsService,
                policyResolver,
                effectiveModeResolver,
                coordinator,
                burstSettler,
                sessionStore,
                wakeService,
                tgCadenceReadOnly,
                controlClient,
                connectorActivityCache,
                liveMonitorEventBus,
                composingHoldRegistry,
                takeoverBlackoutRegistry,
                jsonMapper,
                clock);
    }
}
