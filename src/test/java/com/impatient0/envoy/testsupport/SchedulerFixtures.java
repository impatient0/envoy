package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.llm.LlmRouter;
import static org.mockito.Mockito.mock;

import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.mission.EffectiveModeResolver;
import com.impatient0.envoy.state.DirectiveRepository;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.scheduler.FocusPacingEngine;
import com.impatient0.envoy.scheduler.LlmUrgencyClassifier;
import com.impatient0.envoy.scheduler.MacroAvailabilityPlanner;
import com.impatient0.envoy.scheduler.ScheduledWakeService;
import com.impatient0.envoy.scheduler.SchedulerProperties;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only factories and builders for {@code com.impatient0.envoy.scheduler} engines, classifiers,
 * and {@link ScheduledWakeService}, keeping test convenience out of {@code src/main} constructors.
 */
public final class SchedulerFixtures {

    private SchedulerFixtures() {}

    public static FocusPacingEngine focusPacingEngine(PolicyCatalogProvider catalogProvider) {
        return new FocusPacingEngine(catalogProvider, () -> ThreadLocalRandom.current().nextDouble());
    }

    public static FocusPacingEngine focusPacingEngine(PolicyCatalog catalog) {
        return focusPacingEngine(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")));
    }

    public static FocusPacingEngine focusPacingEngine(PolicyCatalog catalog, DoubleSupplier randomDouble) {
        return new FocusPacingEngine(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                randomDouble);
    }

    public static MacroAvailabilityPlanner macroAvailabilityPlanner(
            PolicyCatalogProvider catalogProvider, RunnerProperties runnerProperties) {
        return new MacroAvailabilityPlanner(
                catalogProvider, runnerProperties, () -> ThreadLocalRandom.current().nextDouble());
    }

    public static MacroAvailabilityPlanner macroAvailabilityPlanner(
            PolicyCatalog catalog, RunnerProperties runnerProperties) {
        return macroAvailabilityPlanner(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                runnerProperties);
    }

    public static MacroAvailabilityPlanner macroAvailabilityPlanner(
            PolicyCatalog catalog, RunnerProperties runnerProperties, DoubleSupplier randomDouble) {
        return new MacroAvailabilityPlanner(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                runnerProperties,
                randomDouble);
    }

    public static LlmUrgencyClassifier llmUrgencyClassifier(
            LlmRouter llmRouter, PolicyCatalogProvider catalogProvider) {
        return new LlmUrgencyClassifier(llmRouter, catalogProvider, EnvoyMetrics.noop());
    }

    public static LlmUrgencyClassifier llmUrgencyClassifier(LlmRouter llmRouter, PolicyCatalog catalog) {
        return new LlmUrgencyClassifier(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                EnvoyMetrics.noop());
    }

    public static LlmUrgencyClassifier llmUrgencyClassifier(
            LlmRouter llmRouter, PolicyCatalog catalog, EnvoyMetrics metrics) {
        return new LlmUrgencyClassifier(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                metrics);
    }

    public static TurnPacingClassifier turnPacingClassifier(
            LlmRouter llmRouter, PolicyCatalogProvider catalogProvider, JsonMapper jsonMapper) {
        return new TurnPacingClassifier(llmRouter, catalogProvider, jsonMapper, EnvoyMetrics.noop());
    }

    public static TurnPacingClassifier turnPacingClassifier(
            LlmRouter llmRouter, PolicyCatalog catalog, JsonMapper jsonMapper) {
        return new TurnPacingClassifier(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                jsonMapper,
                EnvoyMetrics.noop());
    }

    public static TurnPacingClassifier turnPacingClassifier(
            LlmRouter llmRouter, PolicyCatalog catalog, JsonMapper jsonMapper, EnvoyMetrics metrics) {
        return new TurnPacingClassifier(
                llmRouter,
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")),
                jsonMapper,
                metrics);
    }

    public static ScheduledWakeServiceBuilder scheduledWakeServiceBuilder(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            JsonMapper jsonMapper,
            Clock clock) {
        return new ScheduledWakeServiceBuilder(
                properties,
                policyResolver,
                sessionStore,
                wakeRepository,
                coordinator,
                focusPacingEngine,
                availabilityPlanner,
                urgencyClassifier,
                mcpProperties,
                jsonMapper,
                clock);
    }

    public static final class ScheduledWakeServiceBuilder {
        private final SchedulerProperties properties;
        private final PolicyResolver policyResolver;
        private final CacheSessionStore sessionStore;
        private final ScheduledWakeRepository wakeRepository;
        private final DialogActorCoordinator coordinator;
        private final FocusPacingEngine focusPacingEngine;
        private final MacroAvailabilityPlanner availabilityPlanner;
        private final LlmUrgencyClassifier urgencyClassifier;
        private final TgCadenceMcpProperties mcpProperties;
        private final JsonMapper jsonMapper;
        private final Clock clock;
        private ScheduledWakeService.WakeupScheduler wakeupScheduler;
        private ContactSettingsService contactSettingsService;
        private EffectiveModeResolver effectiveModeResolver;
        private EnvoyMetrics metrics = EnvoyMetrics.noop();
        private LiveMonitorEventBus liveMonitorEventBus;
        private ComposingHoldRegistry composingHoldRegistry;
        private TakeoverBlackoutRegistry takeoverBlackoutRegistry;
        private ConnectorActivityCache connectorActivityCache;

        private ScheduledWakeServiceBuilder(
                SchedulerProperties properties,
                PolicyResolver policyResolver,
                CacheSessionStore sessionStore,
                ScheduledWakeRepository wakeRepository,
                DialogActorCoordinator coordinator,
                FocusPacingEngine focusPacingEngine,
                MacroAvailabilityPlanner availabilityPlanner,
                LlmUrgencyClassifier urgencyClassifier,
                TgCadenceMcpProperties mcpProperties,
                JsonMapper jsonMapper,
                Clock clock) {
            this.properties = Objects.requireNonNull(properties, "properties must not be null");
            this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver must not be null");
            this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
            this.wakeRepository = Objects.requireNonNull(wakeRepository, "wakeRepository must not be null");
            this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
            this.focusPacingEngine = Objects.requireNonNull(focusPacingEngine, "focusPacingEngine must not be null");
            this.availabilityPlanner =
                    Objects.requireNonNull(availabilityPlanner, "availabilityPlanner must not be null");
            this.urgencyClassifier = Objects.requireNonNull(urgencyClassifier, "urgencyClassifier must not be null");
            this.mcpProperties = Objects.requireNonNull(mcpProperties, "mcpProperties must not be null");
            this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
            this.clock = Objects.requireNonNull(clock, "clock must not be null");
        }

        public ScheduledWakeServiceBuilder wakeupScheduler(ScheduledWakeService.WakeupScheduler wakeupScheduler) {
            this.wakeupScheduler = wakeupScheduler;
            return this;
        }

        public ScheduledWakeServiceBuilder contactSettingsService(ContactSettingsService contactSettingsService) {
            this.contactSettingsService = contactSettingsService;
            return this;
        }

        public ScheduledWakeServiceBuilder effectiveModeResolver(EffectiveModeResolver effectiveModeResolver) {
            this.effectiveModeResolver = effectiveModeResolver;
            return this;
        }

        public ScheduledWakeServiceBuilder metrics(EnvoyMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public ScheduledWakeServiceBuilder liveMonitorEventBus(LiveMonitorEventBus liveMonitorEventBus) {
            this.liveMonitorEventBus = liveMonitorEventBus;
            return this;
        }

        public ScheduledWakeServiceBuilder composingHoldRegistry(ComposingHoldRegistry composingHoldRegistry) {
            this.composingHoldRegistry = composingHoldRegistry;
            return this;
        }

        public ScheduledWakeServiceBuilder takeoverBlackoutRegistry(
                TakeoverBlackoutRegistry takeoverBlackoutRegistry) {
            this.takeoverBlackoutRegistry = takeoverBlackoutRegistry;
            return this;
        }

        public ScheduledWakeServiceBuilder connectorActivityCache(ConnectorActivityCache connectorActivityCache) {
            this.connectorActivityCache = connectorActivityCache;
            return this;
        }

        public ScheduledWakeService build() {
            LiveMonitorEventBus bus = liveMonitorEventBus != null
                    ? liveMonitorEventBus
                    : new LiveMonitorEventBus();
            ComposingHoldRegistry holdRegistry = composingHoldRegistry != null
                    ? composingHoldRegistry
                    : StateWebhookFixtures.composingHoldRegistry(ComposingHoldRegistry.DEFAULT_TTL, clock, bus);
            TakeoverBlackoutRegistry blackoutRegistry = takeoverBlackoutRegistry != null
                    ? takeoverBlackoutRegistry
                    : new TakeoverBlackoutRegistry(clock, bus);
            return new ScheduledWakeService(
                    properties,
                    policyResolver,
                    sessionStore,
                    wakeRepository,
                    coordinator,
                    focusPacingEngine,
                    availabilityPlanner,
                    urgencyClassifier,
                    mcpProperties,
                    jsonMapper,
                    clock,
                    wakeupScheduler != null ? wakeupScheduler : ScheduledWakeService.defaultWakeupScheduler(),
                    contactSettingsService != null
                            ? contactSettingsService
                            : StateWebhookFixtures.permissiveContactSettingsService(),
                    effectiveModeResolver != null
                            ? effectiveModeResolver
                            : new EffectiveModeResolver(
                                    mock(DirectiveRepository.class), clock, Duration.ofMinutes(30)),
                    metrics != null ? metrics : EnvoyMetrics.noop(),
                    bus,
                    holdRegistry,
                    blackoutRegistry,
                    connectorActivityCache != null
                            ? connectorActivityCache
                            : StateWebhookFixtures.connectorActivityCache(clock));
        }
    }
}
