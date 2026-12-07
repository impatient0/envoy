package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Fail-closed dual-authentication (Bearer token or {@code HttpOnly; SameSite=Strict} signed session
 * cookie), CSRF custom-header guard, and security-header filter protecting {@code /admin/api/**}
 * (ADR 0007 §5).
 */
public class EnvoyAdminAuthFilter extends HttpFilter {

    public static final String AUTH_RESULT_ATTRIBUTE = EnvoyAdminAuthFilter.class.getName() + ".AUTH_RESULT";
    public static final String CSRF_HEADER_NAME = "X-Envoy-Admin-Request";
    public static final String CSRF_HEADER_VALUE = "1";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String LOGIN_PATH = "/admin/api/auth/login";
    private static final String SESSION_PATH = "/admin/api/auth/session";
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final EnvoyAdminProperties properties;
    private final AdminSessionSigner sessionSigner;

    public EnvoyAdminAuthFilter(EnvoyAdminProperties properties, AdminSessionSigner sessionSigner) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.sessionSigner = Objects.requireNonNull(sessionSigner, "sessionSigner must not be null");
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            // ADR 0010 §3: REQUEST already authenticated SSE stream initiation; ASYNC completion
            // dispatches pass through without re-writing headers or error bodies.
            chain.doFilter(request, response);
            return;
        }
        applySecurityHeaders(response);

        if (!properties.hasToken()) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "Envoy admin token is not configured");
            return;
        }

        String path = normalizedPath(request);
        String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(java.util.Locale.ROOT);

        if (LOGIN_PATH.equals(path) && "POST".equals(method)) {
            chain.doFilter(request, response);
            return;
        }

        if (SESSION_PATH.equals(path) && "GET".equals(method)) {
            tryAuthenticate(request).ifPresent(auth -> request.setAttribute(AUTH_RESULT_ATTRIBUTE, auth));
            chain.doFilter(request, response);
            return;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && !authHeader.isBlank()) {
            if (!authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                writeJsonError(
                        response,
                        HttpServletResponse.SC_UNAUTHORIZED,
                        "Missing or malformed Bearer authorization header");
                return;
            }
            String provided = authHeader.substring(BEARER_PREFIX.length()).strip();
            if (!sessionSigner.verifyToken(provided)) {
                writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid Bearer token");
                return;
            }
            request.setAttribute(AUTH_RESULT_ATTRIBUTE, new AuthResult(AuthMethod.BEARER, null, null));
            chain.doFilter(request, response);
            return;
        }

        Optional<AdminSessionSigner.VerifiedSession> verifiedCookie = verifyCookie(request);
        if (verifiedCookie.isEmpty()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Admin authentication required");
            return;
        }

        if (MUTATING_METHODS.contains(method) && !hasValidCsrfHeader(request)) {
            writeJsonError(
                    response,
                    HttpServletResponse.SC_FORBIDDEN,
                    "Missing or invalid " + CSRF_HEADER_NAME + " header");
            return;
        }

        AdminSessionSigner.VerifiedSession session = verifiedCookie.get();
        request.setAttribute(
                AUTH_RESULT_ATTRIBUTE,
                new AuthResult(AuthMethod.COOKIE, session.expiresAt(), session.tokenId()));
        chain.doFilter(request, response);
    }

    private Optional<AuthResult> tryAuthenticate(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && !authHeader.isBlank()) {
            if (!authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                return Optional.empty();
            }
            String provided = authHeader.substring(BEARER_PREFIX.length()).strip();
            return sessionSigner.verifyToken(provided)
                    ? Optional.of(new AuthResult(AuthMethod.BEARER, null, null))
                    : Optional.empty();
        }
        return verifyCookie(request)
                .map(session -> new AuthResult(AuthMethod.COOKIE, session.expiresAt(), session.tokenId()));
    }

    private Optional<AdminSessionSigner.VerifiedSession> verifyCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && AdminSessionSigner.COOKIE_NAME.equals(cookie.getName())) {
                return sessionSigner.verifySessionCookie(cookie.getValue());
            }
        }
        return Optional.empty();
    }

    private static boolean hasValidCsrfHeader(HttpServletRequest request) {
        String value = request.getHeader(CSRF_HEADER_NAME);
        return value != null && CSRF_HEADER_VALUE.equals(value.strip());
    }

    private static String normalizedPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
    }

    private static void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"" + escapeJson(message) + "\"}");
    }

    private static String escapeJson(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public enum AuthMethod {
        COOKIE("cookie"),
        BEARER("bearer");

        private final String wireValue;

        AuthMethod(String wireValue) {
            this.wireValue = wireValue;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }
    }

    public record AuthResult(AuthMethod method, Instant expiresAt, String tokenId) {}
}
