package com.impatient0.envoy.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;

/**
 * Enforces {@code envoy.admin.ui-enabled} ({@code ENVOY_ADMIN_UI_ENABLED}) and strict browser
 * security headers on {@code /admin} and {@code /admin/**} UI routes while leaving
 * {@code /admin/api/**} untouched (ADR 0007 §5–§6).
 */
public class EnvoyAdminUiFilter extends HttpFilter {

    static final String UI_CSP =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' data:; connect-src 'self'; font-src 'self'; frame-ancestors 'none'";

    private final EnvoyAdminProperties properties;

    public EnvoyAdminUiFilter(EnvoyAdminProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = normalizedPath(request);
        if (isApiPath(path)) {
            chain.doFilter(request, response);
            return;
        }

        applyUiSecurityHeaders(response);

        if (!properties.uiEnabled()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        chain.doFilter(request, response);
    }

    private static boolean isApiPath(String path) {
        return "/admin/api".equals(path) || path.startsWith("/admin/api/");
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

    private static void applyUiSecurityHeaders(HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", UI_CSP);
    }
}
