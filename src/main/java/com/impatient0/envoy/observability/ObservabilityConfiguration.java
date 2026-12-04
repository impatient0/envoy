package com.impatient0.envoy.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for low-cardinality {@link EnvoyMetrics} backed by Actuator's {@link MeterRegistry} (ADR 0003 §2).
 */
@Configuration
public class ObservabilityConfiguration {

    @Bean
    @ConditionalOnMissingBean(EnvoyMetrics.class)
    public EnvoyMetrics envoyMetrics(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        MeterRegistry registry = meterRegistryProvider.getIfAvailable(SimpleMeterRegistry::new);
        return new EnvoyMetrics(registry);
    }
}
