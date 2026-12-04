package com.impatient0.envoy.mission;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Envoy's Hermes-facing stateless Streamable HTTP {@code /mcp} server (ADR 0002 §3).
 * Redacts {@code token} in {@link #toString()}.
 */
@ConfigurationProperties(prefix = "envoy.mcp-server")
public record EnvoyMcpServerProperties(
        String endpoint,
        String token) {

    public EnvoyMcpServerProperties {
        endpoint = normalizeEndpoint(endpoint);
        token = token == null ? "" : token.strip();
    }

    public boolean hasToken() {
        return token != null && !token.isBlank();
    }

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/mcp";
        }
        String trimmed = raw.strip();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    @Override
    public String toString() {
        return "EnvoyMcpServerProperties["
                + "endpoint=" + endpoint
                + ", token=" + (hasToken() ? "[REDACTED]" : "<unset>")
                + "]";
    }
}
