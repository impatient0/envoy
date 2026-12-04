package com.impatient0.envoy.mcp;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for Envoy's outbound MCP clients against {@code tg-cadence}.
 * Envoy never holds {@code MCP_SECRET}; it uses scoped Bearer tokens only (ADR 0002 §2, ADR 0006 §1).
 */
@ConfigurationProperties(prefix = "envoy.tg-cadence")
public record TgCadenceMcpProperties(
        String baseUrl,
        String controlToken,
        String roToken,
        Duration connectTimeout,
        Duration requestTimeout) {

    public TgCadenceMcpProperties {
        baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://127.0.0.1:8765" : baseUrl.strip();
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(15) : requestTimeout;
    }

    @Override
    public String toString() {
        return "TgCadenceMcpProperties["
                + "baseUrl=" + baseUrl
                + ", controlToken=" + (hasControlToken() ? "[REDACTED]" : "<unset>")
                + ", roToken=" + (hasRoToken() ? "[REDACTED]" : "<unset>")
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + "]";
    }

    public boolean hasControlToken() {
        return controlToken != null && !controlToken.isBlank();
    }

    public boolean hasRoToken() {
        return roToken != null && !roToken.isBlank();
    }
}
