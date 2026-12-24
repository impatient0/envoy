package com.impatient0.envoy.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

class HermesWebhookSpringTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(WebhookConfiguration.class, SupportConfig.class);

    @Test
    void failsStartupWhenWebhookUrlSetWithoutSecret() {
        contextRunner
                .withPropertyValues(
                        "envoy.hermes.webhook-url=http://127.0.0.1:8644/webhooks/envoy",
                        "envoy.hermes.webhook-secret=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class);
                });
    }

    @Test
    void bindsPropertiesWhenUrlAndSecretAreConfigured() {
        contextRunner
                .withPropertyValues(
                        "envoy.hermes.webhook-url=http://hermes:8644/webhooks/envoy",
                        "envoy.hermes.webhook-secret=secret-123",
                        "envoy.hermes.connect-timeout=4s",
                        "envoy.hermes.request-timeout=12s",
                        "envoy.hermes.max-attempts=4",
                        "envoy.hermes.retry-base-delay=2s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    HermesWebhookProperties props = context.getBean(HermesWebhookProperties.class);
                    assertThat(props.webhookUrl()).isEqualTo("http://hermes:8644/webhooks/envoy");
                    assertThat(props.connectTimeout()).isEqualTo(Duration.ofSeconds(4));
                    assertThat(props.requestTimeout()).isEqualTo(Duration.ofSeconds(12));
                    assertThat(props.maxAttempts()).isEqualTo(4);
                    assertThat(props.retryBaseDelay()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(props.toString()).doesNotContain("secret-123").contains("[REDACTED]");
                    assertThat(context).hasSingleBean(HermesWebhookClient.class);
                    assertThat(context).hasSingleBean(HermesEventSink.class);
                    assertThat(context.getBean(HermesEventSink.class))
                            .isSameAs(context.getBean(HermesWebhookClient.class));
                });
    }

    @Configuration
    static class SupportConfig {
        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }
    }
}
