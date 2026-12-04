package com.impatient0.envoy.admin;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.ResponseCookie;

/**
 * Constant-time token verification, stateless HMAC-SHA256 {@code envoy_admin_session} cookie
 * signing/verification, and bounded in-memory logout revocation tracking (ADR 0007 §5).
 */
public class AdminSessionSigner {

    public static final String COOKIE_NAME = "envoy_admin_session";
    public static final String COOKIE_PATH = "/admin/api";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String KEY_DOMAIN_PREFIX = "envoy-admin-session-v1:";
    private static final int TOKEN_ID_BYTES = 16;

    private final EnvoyAdminProperties properties;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final ConcurrentHashMap<String, Instant> revokedTokens = new ConcurrentHashMap<>();

    public AdminSessionSigner(EnvoyAdminProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Constant-time SHA-256 comparison against {@code envoy.admin.token}.
     */
    public boolean verifyToken(String providedToken) {
        if (!properties.hasToken() || providedToken == null || providedToken.isBlank()) {
            return false;
        }
        byte[] providedHash = sha256(providedToken.strip());
        byte[] expectedHash = sha256(properties.token());
        return MessageDigest.isEqual(providedHash, expectedHash);
    }

    public IssuedSession issueSession() {
        if (!properties.hasToken()) {
            throw new IllegalStateException("Cannot issue admin session without envoy.admin.token");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.sessionTtl());
        byte[] randomBytes = new byte[TOKEN_ID_BYTES];
        secureRandom.nextBytes(randomBytes);
        String tokenId = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String payload = expiresAt.getEpochSecond() + "." + tokenId;
        String signature = signPayload(payload);
        return new IssuedSession(tokenId, expiresAt, payload + "." + signature);
    }

    public Optional<VerifiedSession> verifySessionCookie(String cookieValue) {
        if (!properties.hasToken() || cookieValue == null || cookieValue.isBlank()) {
            return Optional.empty();
        }
        String trimmed = cookieValue.strip();
        int firstDot = trimmed.indexOf('.');
        int secondDot = firstDot < 0 ? -1 : trimmed.indexOf('.', firstDot + 1);
        if (firstDot <= 0 || secondDot <= firstDot + 1 || secondDot >= trimmed.length() - 1) {
            return Optional.empty();
        }
        if (trimmed.indexOf('.', secondDot + 1) >= 0) {
            return Optional.empty();
        }

        String expRaw = trimmed.substring(0, firstDot);
        String tokenId = trimmed.substring(firstDot + 1, secondDot);
        String providedSig = trimmed.substring(secondDot + 1);
        if (tokenId.isBlank() || providedSig.isBlank()) {
            return Optional.empty();
        }

        long expSeconds;
        try {
            expSeconds = Long.parseLong(expRaw);
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }

        String payload = expRaw + "." + tokenId;
        byte[] expectedSigBytes = computeHmac(payload);
        byte[] providedSigBytes;
        try {
            providedSigBytes = Base64.getUrlDecoder().decode(providedSig);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(providedSigBytes, expectedSigBytes)) {
            return Optional.empty();
        }

        Instant now = clock.instant();
        Instant expiresAt = Instant.ofEpochSecond(expSeconds);
        if (!expiresAt.isAfter(now)) {
            return Optional.empty();
        }
        if (isRevoked(tokenId, now)) {
            return Optional.empty();
        }
        return Optional.of(new VerifiedSession(tokenId, expiresAt));
    }

    public void revoke(String tokenId, Instant expiresAt) {
        if (tokenId == null || tokenId.isBlank() || expiresAt == null) {
            return;
        }
        Instant now = clock.instant();
        pruneExpiredRevocations(now);
        if (expiresAt.isAfter(now)) {
            revokedTokens.put(tokenId, expiresAt);
        }
    }

    public boolean isRevoked(String tokenId) {
        return isRevoked(tokenId, clock.instant());
    }

    public ResponseCookie buildSessionCookie(String value, boolean secure) {
        return ResponseCookie.from(COOKIE_NAME, value)
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(COOKIE_PATH)
                .maxAge(properties.sessionTtl())
                .build();
    }

    public ResponseCookie buildClearCookie(boolean secure) {
        return ResponseCookie.from(COOKIE_NAME, "")
                .httpOnly(true)
                .secure(secure)
                .sameSite("Strict")
                .path(COOKIE_PATH)
                .maxAge(0)
                .build();
    }

    private boolean isRevoked(String tokenId, Instant now) {
        Instant revokedUntil = revokedTokens.get(tokenId);
        if (revokedUntil == null) {
            return false;
        }
        if (!revokedUntil.isAfter(now)) {
            revokedTokens.remove(tokenId, revokedUntil);
            return false;
        }
        return true;
    }

    private void pruneExpiredRevocations(Instant now) {
        revokedTokens.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
    }

    private String signPayload(String payload) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(computeHmac(payload));
    }

    private byte[] computeHmac(String payload) {
        try {
            byte[] keyBytes = sha256(KEY_DOMAIN_PREFIX + properties.token());
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(keyBytes, HMAC_ALGORITHM));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public record IssuedSession(String tokenId, Instant expiresAt, String cookieValue) {}

    public record VerifiedSession(String tokenId, Instant expiresAt) {}
}
