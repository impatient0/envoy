package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator authentication endpoints ({@code /admin/api/auth/{login,logout,session}}) backed by
 * {@link AdminSessionSigner} and {@link AdminLoginRateLimiter} (ADR 0007 §5).
 */
@RestController
@RequestMapping("/admin/api/auth")
public class AdminAuthController {

    private final EnvoyAdminProperties properties;
    private final AdminSessionSigner sessionSigner;
    private final AdminLoginRateLimiter rateLimiter;

    public AdminAuthController(
            EnvoyAdminProperties properties,
            AdminSessionSigner sessionSigner,
            AdminLoginRateLimiter rateLimiter) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.sessionSigner = Objects.requireNonNull(sessionSigner, "sessionSigner must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(
            @RequestBody(required = false) LoginRequest body, HttpServletRequest request) {
        String clientIp = request.getRemoteAddr();
        if (rateLimiter.isBlocked(clientIp)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many failed login attempts; retry later"));
        }
        if (body == null || body.token() == null || body.token().isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "token must not be blank"));
        }
        if (!sessionSigner.verifyToken(body.token())) {
            rateLimiter.recordFailure(clientIp);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid admin token"));
        }

        rateLimiter.recordSuccess(clientIp);
        AdminSessionSigner.IssuedSession session = sessionSigner.issueSession();
        String setCookie = sessionSigner
                .buildSessionCookie(session.cookieValue(), properties.resolveCookieSecure(request))
                .toString();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, setCookie)
                .body(new SessionResponse(true, EnvoyAdminAuthFilter.AuthMethod.COOKIE, session.expiresAt()));
    }

    @PostMapping("/logout")
    public ResponseEntity<SessionResponse> logout(HttpServletRequest request) {
        Object attr = request.getAttribute(EnvoyAdminAuthFilter.AUTH_RESULT_ATTRIBUTE);
        if (attr instanceof EnvoyAdminAuthFilter.AuthResult auth
                && auth.method() == EnvoyAdminAuthFilter.AuthMethod.COOKIE
                && auth.tokenId() != null) {
            sessionSigner.revoke(auth.tokenId(), auth.expiresAt());
        }
        String clearCookie = sessionSigner
                .buildClearCookie(properties.resolveCookieSecure(request))
                .toString();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, clearCookie)
                .body(new SessionResponse(false, null, null));
    }

    @GetMapping("/session")
    public SessionResponse session(HttpServletRequest request) {
        Object attr = request.getAttribute(EnvoyAdminAuthFilter.AUTH_RESULT_ATTRIBUTE);
        if (attr instanceof EnvoyAdminAuthFilter.AuthResult auth) {
            return new SessionResponse(true, auth.method(), auth.expiresAt());
        }
        return new SessionResponse(false, null, null);
    }

    public record LoginRequest(@JsonProperty("token") String token) {}

    public record SessionResponse(
            @JsonProperty("authenticated") boolean authenticated,
            @JsonProperty("auth_method") EnvoyAdminAuthFilter.AuthMethod authMethod,
            @JsonProperty("expires_at") Instant expiresAt) {}
}
