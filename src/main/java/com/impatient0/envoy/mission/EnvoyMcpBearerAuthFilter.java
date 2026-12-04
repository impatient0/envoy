package com.impatient0.envoy.mission;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * Constant-time Bearer token authentication filter protecting Envoy's {@code /mcp} endpoint (ADR 0002 §3, ADR 0004 §5).
 * Fails closed with {@code 503} when {@code envoy.mcp-server.token} is blank, and {@code 401} on missing/invalid tokens.
 */
public class EnvoyMcpBearerAuthFilter extends HttpFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final EnvoyMcpServerProperties properties;

    public EnvoyMcpBearerAuthFilter(EnvoyMcpServerProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!properties.hasToken()) {
            writeJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Envoy MCP server token is not configured");
            return;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            response.setHeader("WWW-Authenticate", "Bearer");
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing or malformed Bearer authorization header");
            return;
        }

        String providedToken = authHeader.substring(BEARER_PREFIX.length()).strip();
        if (providedToken.isEmpty() || !constantTimeEquals(providedToken, properties.token())) {
            response.setHeader("WWW-Authenticate", "Bearer");
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid Bearer token");
            return;
        }

        chain.doFilter(request, response);
    }

    private static boolean constantTimeEquals(String provided, String expected) {
        byte[] providedHash = sha256(provided);
        byte[] expectedHash = sha256(expected);
        return MessageDigest.isEqual(providedHash, expectedHash);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"" + message.replace("\"", "\\\"") + "\"}");
    }
}
