package com.impatient0.envoy.runner;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Infrastructure caps and timeouts for Envoy's async style curator and sticker/emoji pragmatics
 * services under {@code envoy.style-curator} (ADR 0012 §3.2, ADR 0013 §2–§3).
 */
@ConfigurationProperties(prefix = "envoy.style-curator")
public class StyleCuratorProperties {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 8192;
    public static final int DEFAULT_MAX_VISION_SUMMARIES_PER_RUN = 15;

    private Duration timeout = DEFAULT_TIMEOUT;
    private int maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS;
    private int maxVisionSummariesPerRun = DEFAULT_MAX_VISION_SUMMARIES_PER_RUN;

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("envoy.style-curator.timeout must be positive");
        }
        this.timeout = timeout;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(int maxOutputTokens) {
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("envoy.style-curator.max-output-tokens must be positive");
        }
        this.maxOutputTokens = maxOutputTokens;
    }

    public int getMaxVisionSummariesPerRun() {
        return maxVisionSummariesPerRun;
    }

    public void setMaxVisionSummariesPerRun(int maxVisionSummariesPerRun) {
        if (maxVisionSummariesPerRun < 0) {
            throw new IllegalArgumentException(
                    "envoy.style-curator.max-vision-summaries-per-run must not be negative");
        }
        this.maxVisionSummariesPerRun = maxVisionSummariesPerRun;
    }
}
