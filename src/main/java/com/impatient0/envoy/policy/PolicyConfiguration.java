package com.impatient0.envoy.policy;

import com.impatient0.envoy.state.PolicyOverrideRepository;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.databind.json.JsonMapper;

/**
 * Startup-validated Spring configuration wiring Envoy's YAML policy catalog provider (wrapped in
 * {@link CompositePolicyCatalogProvider} when SQLite state is present), resolver, toolpack shaper,
 * and media gate (ADR 0004 §1, ADR 0007 §2).
 */
@Configuration
@EnableConfigurationProperties(PolicyProperties.class)
public class PolicyConfiguration {

    @Bean
    public PolicyLoader policyLoader() {
        return new PolicyLoader();
    }

    @Bean
    public PolicyCatalogProvider policyCatalogProvider(
            PolicyProperties properties,
            PolicyLoader loader,
            ResourceLoader resourceLoader,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<PolicyOverrideRepository> overrideRepositoryProvider,
            ObjectProvider<FlywayMigrationInitializer> flywayInitializerProvider,
            ObjectProvider<JsonMapper> jsonMapperProvider,
            ObjectProvider<List<PolicyChangeListener>> listenersProvider) {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        ReloadingPolicyCatalogProvider reloadingProvider = ReloadingPolicyCatalogProvider.fromConfigPath(
                properties.getConfigPath(), loader, resourceLoader, clock);

        PolicyOverrideRepository overrideRepository = overrideRepositoryProvider.getIfAvailable();
        if (overrideRepository == null) {
            return reloadingProvider;
        }
        // Ensure Flyway migrations (including V6 policy_overrides) have completed before initial composition.
        flywayInitializerProvider.getIfAvailable();
        JsonMapper jsonMapper = jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        CompositePolicyCatalogProvider composite = new CompositePolicyCatalogProvider(
                reloadingProvider, overrideRepository, loader, jsonMapper, clock);
        List<PolicyChangeListener> listeners = listenersProvider.getIfAvailable();
        if (listeners != null) {
            listeners.forEach(composite::addListener);
        }
        return composite;
    }

    @Bean
    public PolicyCatalog policyCatalog(PolicyCatalogProvider policyCatalogProvider) {
        return policyCatalogProvider.current();
    }

    @Bean
    public PolicyResolver policyResolver(PolicyCatalogProvider policyCatalogProvider) {
        return new PolicyResolver(policyCatalogProvider);
    }

    @Bean
    public ToolpackShaper toolpackShaper(PolicyCatalogProvider policyCatalogProvider) {
        return new ToolpackShaper(policyCatalogProvider);
    }

    @Bean
    public MediaPolicyEvaluator mediaPolicyEvaluator() {
        return new MediaPolicyEvaluator();
    }
}
