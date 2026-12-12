package com.impatient0.envoy.mcp;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring wiring for {@code tg-cadence} programmatic {@code /mcp/dialog} factory and static {@code /mcp}, {@code /mcp/ro} clients.
 */
@Configuration
@EnableConfigurationProperties(TgCadenceMcpProperties.class)
public class TgCadenceMcpConfiguration {

    @Bean
    public DialogMcpClientFactory dialogMcpClientFactory(
            TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        return new DialogMcpClientFactory(properties, jsonMapper);
    }

    @Bean
    public TgCadenceControlClient tgCadenceControlClient(
            TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        return TgCadenceControlClient.fromProperties(properties, jsonMapper);
    }

    @Bean
    public TgCadenceReadOnlyClient tgCadenceReadOnlyClient(
            TgCadenceMcpProperties properties, JsonMapper jsonMapper) {
        return TgCadenceReadOnlyClient.fromProperties(properties, jsonMapper);
    }
}
