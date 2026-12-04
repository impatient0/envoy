package com.impatient0.envoy.honcho;

import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.ContactMemoryProvider;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.state.HonchoWatermarkRepository;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring configuration for Honcho {@code v3.6.2} memory recall and passive synchronization (ADR 0003 §3–5).
 * Active only when {@code envoy.honcho.enabled=true}; otherwise {@link ContactMemoryProvider#noop()} stays active.
 */
@Configuration
@EnableConfigurationProperties(HonchoProperties.class)
public class HonchoConfiguration {

    @Bean
    public HonchoPeerIdResolver honchoPeerIdResolver() {
        return new HonchoPeerIdResolver();
    }

    @Bean
    public HonchoScopeFirewall honchoScopeFirewall(HonchoPeerIdResolver peerIdResolver) {
        return new HonchoScopeFirewall(peerIdResolver);
    }

    @Bean
    public HonchoMessageMapper honchoMessageMapper(
            HonchoProperties properties, HonchoPeerIdResolver peerIdResolver) {
        return new HonchoMessageMapper(properties, peerIdResolver);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(prefix = "envoy.honcho", name = "enabled", havingValue = "true")
    static class ActiveHonchoConfiguration {

        @Bean
        public HonchoClient honchoClient(HonchoProperties properties, JsonMapper jsonMapper) {
            HttpClient httpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(properties.getConnectTimeout())
                    .build();
            return new HttpHonchoClient(
                    httpClient,
                    jsonMapper,
                    properties.getBaseUrl(),
                    properties.getApiKey(),
                    properties.getRequestTimeout(),
                    properties.getChatTimeout());
        }

        @Bean
        public ContactMemoryProvider honchoContactMemoryProvider(
                HonchoClient honchoClient,
                HonchoProperties properties,
                HonchoPeerIdResolver peerIdResolver,
                HonchoScopeFirewall scopeFirewall) {
            return new HonchoContactMemoryProvider(honchoClient, properties, peerIdResolver, scopeFirewall);
        }

        @Bean
        public PassiveHonchoSyncService passiveHonchoSyncService(
                TgCadenceReadOnlyOperations tgCadenceReadOnly,
                PolicyResolver policyResolver,
                HonchoWatermarkRepository watermarkRepository,
                MediaArtifactRepository mediaArtifactRepository,
                HonchoClient honchoClient,
                HonchoPeerIdResolver peerIdResolver,
                HonchoMessageMapper messageMapper,
                HonchoProperties properties,
                ContactSettingsService contactSettingsService,
                Clock clock) {
            return new PassiveHonchoSyncService(
                    tgCadenceReadOnly,
                    policyResolver,
                    watermarkRepository,
                    mediaArtifactRepository,
                    honchoClient,
                    peerIdResolver,
                    messageMapper,
                    properties,
                    contactSettingsService,
                    clock);
        }
    }
}
