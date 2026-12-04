package com.impatient0.envoy.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for outbound V2 HMAC webhook delivery to Hermes ({@code envoy.hermes.*}; ADR 0002 §3).
 * Redacts {@code webhookSecret} in {@link #toString()}.
 */
@ConfigurationProperties(prefix = "envoy.hermes")
public record HermesWebhookProperties(
        String webhookUrl,
        String webhookSecret,
        Duration connectTimeout,
        Duration requestTimeout,
        int maxAttempts,
        Duration retryBaseDelay) {

    public HermesWebhookProperties {
        webhookUrl = webhookUrl == null ? "" : webhookUrl.strip();
        webhookSecret = webhookSecret == null ? "" : webhookSecret.strip();
        connectTimeout = (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero())
                ? Duration.ofSeconds(3)
                : connectTimeout;
        requestTimeout = (requestTimeout == null || requestTimeout.isNegative() || requestTimeout.isZero())
                ? Duration.ofSeconds(10)
                : requestTimeout;
        maxAttempts = maxAttempts <= 0 ? 3 : maxAttempts;
        retryBaseDelay = (retryBaseDelay == null || retryBaseDelay.isNegative())
                ? Duration.ofSeconds(1)
                : retryBaseDelay;
    }

    public boolean hasWebhookUrl() {
        return webhookUrl != null && !webhookUrl.isBlank();
    }

    public boolean hasWebhookSecret() {
        return webhookSecret != null && !webhookSecret.isBlank();
    }

    @Override
    public String toString() {
        return "HermesWebhookProperties["
                + "webhookUrl=" + (hasWebhookUrl() ? webhookUrl : "<unset>")
                + ", webhookSecret=" + (hasWebhookSecret() ? "[REDACTED]" : "<unset>")
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + ", maxAttempts=" + maxAttempts
                + ", retryBaseDelay=" + retryBaseDelay
                + "]";
    }
}
