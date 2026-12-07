package com.impatient0.envoy.webhook;

import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.runner.DialogActorCoordinator;
import com.impatient0.envoy.state.ComposingHoldRegistry;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for inbound {@code tg-cadence} V2 webhook signature verification and outbound
 * Hermes V2 webhook delivery.
 */
@Configuration
@EnableConfigurationProperties({WebhookProperties.class, HermesWebhookProperties.class})
public class WebhookConfiguration {

    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock envoyClock() {
        return Clock.systemUTC();
    }

    @Bean
    public WebhookSignatureVerifier webhookSignatureVerifier(
            WebhookProperties properties, Clock clock) {
        return new WebhookSignatureVerifier(properties, clock);
    }

    @Bean
    @ConditionalOnMissingBean(ConnectorActivityCache.class)
    public ConnectorActivityCache connectorActivityCache(Clock clock) {
        return new ConnectorActivityCache(clock);
    }

    @Bean
    @Lazy
    @ConditionalOnMissingBean(CadenceWebhookHandler.class)
    public IncomingBurstSettler cadenceWebhookHandler(
            IncomingBurstDispatcher burstDispatcher,
            WebhookProperties properties,
            ObjectProvider<PolicyCatalogProvider> policyCatalogProvider,
            ObjectProvider<ContactSettingsService> contactSettingsServiceProvider,
            ObjectProvider<DialogActorCoordinator> actorCoordinatorProvider,
            ObjectProvider<ConnectorActivityCache> connectorActivityCacheProvider,
            ObjectProvider<LiveMonitorEventBus> liveMonitorEventBusProvider,
            ObjectProvider<ComposingHoldRegistry> composingHoldRegistryProvider,
            Clock clock) {
        // ADR 0005 §1: Read hot-reloadable burst_settle bounds from config/policies.yaml unless
        // an explicit envoy.webhook.burst-settle override is configured (e.g., fast loopback tests).
        Supplier<WebhookProperties.BurstSettleConfig> configSupplier = () -> {
            if (properties.hasBurstSettleOverride()) {
                return properties.burstSettle();
            }
            PolicyCatalogProvider provider = policyCatalogProvider.getIfAvailable();
            if (provider != null) {
                PolicyCatalog.Defaults.BurstSettle bs = provider.current().defaults().burstSettle();
                return new WebhookProperties.BurstSettleConfig(
                        bs.baseMin(), bs.baseMax(), bs.typingExtend(), bs.maxWait(), bs.mediaGrace());
            }
            return properties.effectiveBurstSettle();
        };
        // Resolve DialogActorCoordinator lazily at webhook ingress to avoid Spring constructor cycles
        // (IncomingBurstSettler -> ScheduledWakeService -> DialogActorCoordinator -> DialogTurnRunner).
        return new IncomingBurstSettler(
                burstDispatcher,
                configSupplier,
                clock,
                contactSettingsServiceProvider.getIfAvailable(),
                chatId -> {
                    DialogActorCoordinator coordinator = actorCoordinatorProvider.getIfAvailable();
                    if (coordinator != null) {
                        coordinator.cancelIfPreemptible(chatId);
                    }
                },
                connectorActivityCacheProvider.getIfAvailable(),
                liveMonitorEventBusProvider.getIfAvailable(),
                composingHoldRegistryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(HermesWebhookClient.class)
    public HermesWebhookClient hermesWebhookClient(
            HermesWebhookProperties properties, JsonMapper jsonMapper, Clock clock) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
        return new HermesWebhookClient(properties, httpClient, jsonMapper, clock);
    }
}
