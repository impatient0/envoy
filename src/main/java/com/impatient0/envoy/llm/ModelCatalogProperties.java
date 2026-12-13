package com.impatient0.envoy.llm;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for Envoy's lazy SQLite-cached LLM provider model catalog under
 * {@code envoy.llm.model-catalog.*} (ADR 0019 §3).
 */
@ConfigurationProperties(prefix = "envoy.llm.model-catalog")
public record ModelCatalogProperties(
        Duration refreshTtl,
        Duration fetchTimeout,
        int maxPages,
        Duration coldStartWait) {

    public static final Duration DEFAULT_REFRESH_TTL = Duration.ofHours(24);
    public static final Duration DEFAULT_FETCH_TIMEOUT = Duration.ofSeconds(10);
    public static final int DEFAULT_MAX_PAGES = 10;
    public static final Duration DEFAULT_COLD_START_WAIT = Duration.ofSeconds(2);

    @ConstructorBinding
    public ModelCatalogProperties(
            @DefaultValue("24h") Duration refreshTtl,
            @DefaultValue("10s") Duration fetchTimeout,
            @DefaultValue("10") int maxPages,
            @DefaultValue("2s") Duration coldStartWait) {
        this.refreshTtl = refreshTtl == null ? DEFAULT_REFRESH_TTL : refreshTtl;
        this.fetchTimeout = fetchTimeout == null ? DEFAULT_FETCH_TIMEOUT : fetchTimeout;
        this.maxPages = maxPages;
        this.coldStartWait = coldStartWait == null ? DEFAULT_COLD_START_WAIT : coldStartWait;
        if (this.refreshTtl.isZero() || this.refreshTtl.isNegative()) {
            throw new IllegalArgumentException("envoy.llm.model-catalog.refresh-ttl must be positive");
        }
        if (this.fetchTimeout.isZero() || this.fetchTimeout.isNegative()) {
            throw new IllegalArgumentException("envoy.llm.model-catalog.fetch-timeout must be positive");
        }
        if (this.maxPages <= 0) {
            throw new IllegalArgumentException("envoy.llm.model-catalog.max-pages must be positive");
        }
        if (this.coldStartWait.isNegative()) {
            throw new IllegalArgumentException("envoy.llm.model-catalog.cold-start-wait must not be negative");
        }
    }
}
