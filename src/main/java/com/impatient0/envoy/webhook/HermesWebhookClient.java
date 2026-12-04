package com.impatient0.envoy.webhook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outbound Hermes V2 HMAC webhook emitter ({@code POST /webhooks/envoy}; ADR 0002 §3, ADR 0004 §4).
 * Fails closed at construction when {@code webhook-url} is set without {@code webhook-secret}, pins
 * cleartext {@code http://} requests to {@link HttpClient.Version#HTTP_1_1}, and retries transient
 * 5xx/transport failures with bounded exponential backoff while never retrying 4xx responses.
 */
public class HermesWebhookClient {

    private static final Logger log = LoggerFactory.getLogger(HermesWebhookClient.class);

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final HermesWebhookProperties properties;
    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Sleeper sleeper;
    private final URI targetUri;

    public HermesWebhookClient(
            HermesWebhookProperties properties,
            HttpClient httpClient,
            JsonMapper jsonMapper,
            Clock clock) {
        this(properties, httpClient, jsonMapper, clock, Thread::sleep);
    }

    HermesWebhookClient(
            HermesWebhookProperties properties,
            HttpClient httpClient,
            JsonMapper jsonMapper,
            Clock clock,
            Sleeper sleeper) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");

        if (properties.hasWebhookUrl() && !properties.hasWebhookSecret()) {
            throw new IllegalStateException(
                    "envoy.hermes.webhook-secret must be configured when envoy.hermes.webhook-url is set");
        }
        if (!properties.hasWebhookUrl()) {
            this.targetUri = null;
            log.warn("envoy.hermes.webhook-url is blank; outbound Hermes webhook delivery is disabled");
        } else {
            URI parsed = URI.create(properties.webhookUrl());
            String scheme = parsed.getScheme();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || parsed.getHost() == null) {
                throw new IllegalArgumentException(
                        "envoy.hermes.webhook-url must be a valid http:// or https:// URI with a host");
            }
            this.targetUri = parsed;
        }
    }

    /**
     * Emits a signed V2 webhook event to Hermes.
     *
     * @return {@code true} if accepted with HTTP 2xx; {@code false} if unconfigured, rejected with 4xx, or retries exhausted.
     */
    public boolean emit(HermesWebhookEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        if (targetUri == null) {
            log.debug("Skipping Hermes webhook event={} because envoy.hermes.webhook-url is blank", event.event());
            return false;
        }

        byte[] rawBody;
        try {
            rawBody = jsonMapper.writeValueAsBytes(event);
        } catch (JacksonException ex) {
            log.error("Failed to serialize Hermes webhook event={}", event.event(), ex);
            return false;
        }

        int maxAttempts = properties.maxAttempts();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String timestamp = String.valueOf(clock.instant().getEpochSecond());
            String signature = WebhookSignatureVerifier.computeV2SignatureHex(
                    properties.webhookSecret(), timestamp, rawBody);

            HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                    .timeout(properties.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header(WebhookSignatureVerifier.TIMESTAMP_HEADER, timestamp)
                    .header(WebhookSignatureVerifier.SIGNATURE_V2_HEADER, signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody));
            if ("http".equalsIgnoreCase(targetUri.getScheme())) {
                // Avoid Java HttpClient h2c Upgrade headers over cleartext HTTP against Python Uvicorn/ASGI servers.
                builder.version(HttpClient.Version.HTTP_1_1);
            }

            try {
                HttpResponse<String> response = httpClient.send(
                        builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    log.debug("Delivered Hermes webhook event={} on attempt={}/{}", event.event(), attempt, maxAttempts);
                    return true;
                }
                if (status >= 400 && status < 500) {
                    log.error(
                            "Hermes webhook event={} rejected with non-retryable HTTP {} (body={})",
                            event.event(),
                            status,
                            truncateError(response.body()));
                    return false;
                }
                log.warn(
                        "Hermes webhook event={} returned transient HTTP {} on attempt={}/{}",
                        event.event(),
                        status,
                        attempt,
                        maxAttempts);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while sending Hermes webhook event={}", event.event());
                return false;
            } catch (IOException ex) {
                log.warn(
                        "Transport error sending Hermes webhook event={} on attempt={}/{}: {}",
                        event.event(),
                        attempt,
                        maxAttempts,
                        ex.getMessage());
            }

            if (attempt < maxAttempts) {
                long multiplier = 1L << Math.min(attempt - 1, 10);
                Duration delay = properties.retryBaseDelay().multipliedBy(multiplier);
                long delayMs = delay.toMillis();
                if (delayMs > 0) {
                    try {
                        sleeper.sleep(delayMs);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        log.warn("Interrupted during Hermes webhook retry backoff for event={}", event.event());
                        return false;
                    }
                }
            }
        }

        log.error("Hermes webhook event={} failed after {} attempts", event.event(), maxAttempts);
        return false;
    }

    private static String truncateError(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        return compact.length() <= 200 ? compact : compact.substring(0, 200) + "...";
    }
}
