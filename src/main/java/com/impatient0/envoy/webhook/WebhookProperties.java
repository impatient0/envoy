package com.impatient0.envoy.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration for inbound {@code tg-cadence} V2 HMAC webhook verification and Envoy-owned
 * typing-aware burst settling (ADR 0002 §3, ADR 0005 §1).
 */
@ConfigurationProperties(prefix = "envoy.webhook")
public record WebhookProperties(
        String secret,
        Duration replayWindow,
        BurstSettleConfig burstSettle) {

    @ConstructorBinding
    public WebhookProperties {
        replayWindow = (replayWindow == null || replayWindow.isNegative())
                ? Duration.ofSeconds(300)
                : replayWindow;
    }

    public WebhookProperties(String secret, Duration replayWindow) {
        this(secret, replayWindow, null);
    }

    public boolean hasBurstSettleOverride() {
        return burstSettle != null;
    }

    public BurstSettleConfig effectiveBurstSettle() {
        return burstSettle != null ? burstSettle : BurstSettleConfig.defaults();
    }

    public boolean hasSecret() {
        return secret != null && !secret.isBlank();
    }

    @Override
    public String toString() {
        return "WebhookProperties["
                + "secret=" + (hasSecret() ? "[REDACTED]" : "<unset>")
                + ", replayWindow=" + replayWindow
                + ", burstSettle=" + burstSettle
                + "]";
    }

    /**
     * Envoy-owned burst settling bounds under {@code envoy.webhook.burst-settle} (ADR 0005 §1).
     */
    public record BurstSettleConfig(
            Duration baseMin,
            Duration baseMax,
            Duration typingExtend,
            Duration maxWait,
            Duration mediaGrace) {

        public static final Duration DEFAULT_BASE_MIN = Duration.ofSeconds(2);
        public static final Duration DEFAULT_BASE_MAX = Duration.ofSeconds(4);
        public static final Duration DEFAULT_TYPING_EXTEND = Duration.ofSeconds(4);
        public static final Duration DEFAULT_MAX_WAIT = Duration.ofSeconds(20);
        public static final Duration DEFAULT_MEDIA_GRACE = Duration.ofMillis(2500);

        @ConstructorBinding
        public BurstSettleConfig {
            baseMin = baseMin == null ? DEFAULT_BASE_MIN : baseMin;
            baseMax = baseMax == null ? DEFAULT_BASE_MAX : baseMax;
            typingExtend = typingExtend == null ? DEFAULT_TYPING_EXTEND : typingExtend;
            maxWait = maxWait == null ? DEFAULT_MAX_WAIT : maxWait;
            mediaGrace = mediaGrace == null ? DEFAULT_MEDIA_GRACE : mediaGrace;
            if (baseMin.isNegative()
                    || baseMax.isNegative()
                    || typingExtend.isNegative()
                    || maxWait.isNegative()
                    || mediaGrace.isNegative()) {
                throw new IllegalArgumentException("envoy.webhook.burst-settle durations must be non-negative");
            }
            if (baseMax.compareTo(baseMin) < 0) {
                throw new IllegalArgumentException("envoy.webhook.burst-settle.base-max must be >= base-min");
            }
            if (maxWait.compareTo(baseMax) < 0) {
                throw new IllegalArgumentException("envoy.webhook.burst-settle.max-wait must be >= base-max");
            }
        }

        public BurstSettleConfig(
                Duration baseMin,
                Duration baseMax,
                Duration typingExtend,
                Duration maxWait) {
            this(baseMin, baseMax, typingExtend, maxWait, DEFAULT_MEDIA_GRACE);
        }

        public static BurstSettleConfig defaults() {
            return new BurstSettleConfig(
                    DEFAULT_BASE_MIN,
                    DEFAULT_BASE_MAX,
                    DEFAULT_TYPING_EXTEND,
                    DEFAULT_MAX_WAIT,
                    DEFAULT_MEDIA_GRACE);
        }
    }
}
