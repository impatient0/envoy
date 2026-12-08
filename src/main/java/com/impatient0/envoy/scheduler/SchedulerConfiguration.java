package com.impatient0.envoy.scheduler;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.observability.EnvoyMetrics;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyChangeListener;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.CacheSessionStore;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import com.impatient0.envoy.state.ScheduledWakeRepository;
import com.impatient0.envoy.state.TakeoverBlackoutRegistry;
import com.impatient0.envoy.webhook.ConnectorActivityCache;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for Envoy's persistent macro-availability scheduler, exponential-decay burst pressure,
 * async LLM urgency classifier, and due-wake poller (ADR 0004 §3).
 */
@Configuration
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerConfiguration {

    @Bean
    @ConditionalOnMissingBean(FocusPacingEngine.class)
    public FocusPacingEngine focusPacingEngine(PolicyCatalogProvider policyCatalogProvider) {
        return new FocusPacingEngine(policyCatalogProvider);
    }

    @Bean
    @ConditionalOnMissingBean(LlmUrgencyClassifier.class)
    public LlmUrgencyClassifier llmUrgencyClassifier(
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            ObjectProvider<EnvoyMetrics> envoyMetricsProvider) {
        return new LlmUrgencyClassifier(
                llmRouter, policyCatalogProvider, envoyMetricsProvider.getIfAvailable(EnvoyMetrics::noop));
    }

    @Bean
    @ConditionalOnMissingBean(TurnPacingClassifier.class)
    public TurnPacingClassifier turnPacingClassifier(
            LlmRouter llmRouter,
            PolicyCatalogProvider policyCatalogProvider,
            JsonMapper jsonMapper,
            ObjectProvider<EnvoyMetrics> envoyMetricsProvider) {
        return new TurnPacingClassifier(
                llmRouter, policyCatalogProvider, jsonMapper, envoyMetricsProvider.getIfAvailable(EnvoyMetrics::noop));
    }

    @Bean
    @ConditionalOnMissingBean(MacroAvailabilityPlanner.class)
    public MacroAvailabilityPlanner macroAvailabilityPlanner(
            PolicyCatalogProvider policyCatalogProvider, RunnerProperties runnerProperties) {
        return new MacroAvailabilityPlanner(policyCatalogProvider, runnerProperties);
    }

    @Bean
    @ConditionalOnMissingBean(ScheduledWakeService.class)
    public ScheduledWakeService scheduledWakeService(
            SchedulerProperties properties,
            PolicyResolver policyResolver,
            CacheSessionStore sessionStore,
            ScheduledWakeRepository wakeRepository,
            DialogActorCoordinator coordinator,
            FocusPacingEngine focusPacingEngine,
            MacroAvailabilityPlanner availabilityPlanner,
            LlmUrgencyClassifier urgencyClassifier,
            TgCadenceMcpProperties mcpProperties,
            ObjectProvider<ContactSettingsService> contactSettingsServiceProvider,
            ObjectProvider<EnvoyMetrics> envoyMetricsProvider,
            ObjectProvider<LiveMonitorEventBus> liveMonitorEventBusProvider,
            ObjectProvider<ComposingHoldRegistry> composingHoldRegistryProvider,
            ObjectProvider<TakeoverBlackoutRegistry> takeoverBlackoutRegistryProvider,
            ObjectProvider<ConnectorActivityCache> connectorActivityCacheProvider,
            JsonMapper jsonMapper,
            Clock clock) {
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
                contactSettingsServiceProvider.getIfAvailable(),
                envoyMetricsProvider.getIfAvailable(EnvoyMetrics::noop),
                liveMonitorEventBusProvider.getIfAvailable(),
                composingHoldRegistryProvider.getIfAvailable(),
                takeoverBlackoutRegistryProvider.getIfAvailable(),
                connectorActivityCacheProvider.getIfAvailable());
    }

    /**
     * Registers lazy {@link PolicyChangeListener} wiring to re-clamp pending wakes on policy
     * overrides or YAML reloads without introducing a bean creation cycle (ADR 0007 §3).
     */
    @Bean
    public PolicyChangeListener wakeReclampPolicyChangeListener(
            ObjectProvider<ScheduledWakeService> wakeServiceProvider) {
        return event -> {
            ScheduledWakeService wakeService = wakeServiceProvider.getIfAvailable();
            if (wakeService != null) {
                wakeService.onPolicyChanged(event);
            }
        };
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(prefix = "envoy.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class ActiveSchedulerPollerConfiguration {

        @Bean
        public ScheduledWakePoller scheduledWakePoller(ScheduledWakeService wakeService) {
            return new ScheduledWakePoller(wakeService);
        }
    }

    public static class ScheduledWakePoller {
        private final ScheduledWakeService wakeService;

        public ScheduledWakePoller(ScheduledWakeService wakeService) {
            this.wakeService = wakeService;
        }

        @Scheduled(fixedDelayString = "${envoy.scheduler.poll-interval:5s}")
        public void pollDueWakes() {
            wakeService.pollDueWakes();
        }
    }
}
