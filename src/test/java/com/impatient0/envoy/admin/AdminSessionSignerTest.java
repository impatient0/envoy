package com.impatient0.envoy.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.testsupport.AdminTestFixtures;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AdminSessionSignerTest {

    @Test
    void verifiesTokenConstantTimeAndSignsVerifiesExpiresAndRevokesCookies() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-03T12:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        EnvoyAdminProperties props = AdminTestFixtures.adminProperties(
                "admin-secret-1", true, EnvoyAdminProperties.CookieSecureMode.AUTO, Duration.ofHours(1));
        AdminSessionSigner signer = new AdminSessionSigner(props, clock);

        assertThat(signer.verifyToken("admin-secret-1")).isTrue();
        assertThat(signer.verifyToken("  admin-secret-1  ")).isTrue();
        assertThat(signer.verifyToken("wrong-secret")).isFalse();
        assertThat(signer.verifyToken("")).isFalse();
        assertThat(signer.verifyToken(null)).isFalse();

        AdminSessionSigner.IssuedSession session = signer.issueSession();
        assertThat(session.expiresAt()).isEqualTo(Instant.parse("2026-12-03T13:00:00Z"));
        assertThat(signer.verifySessionCookie(session.cookieValue()))
                .contains(new AdminSessionSigner.VerifiedSession(session.tokenId(), session.expiresAt()));

        // Tampered payload or signature is rejected
        assertThat(signer.verifySessionCookie(session.cookieValue() + "x")).isEmpty();
        assertThat(signer.verifySessionCookie("9999999999." + session.tokenId() + ".bad")).isEmpty();
        assertThat(signer.verifySessionCookie("malformed")).isEmpty();

        // Rotating ENVOY_ADMIN_TOKEN invalidates all existing cookies globally
        AdminSessionSigner rotatedSigner = new AdminSessionSigner(
                AdminTestFixtures.adminProperties(
                        "admin-secret-2", true, EnvoyAdminProperties.CookieSecureMode.AUTO, Duration.ofHours(1)),
                clock);
        assertThat(rotatedSigner.verifySessionCookie(session.cookieValue())).isEmpty();

        // Revocation invalidates the session until expiry
        signer.revoke(session.tokenId(), session.expiresAt());
        assertThat(signer.isRevoked(session.tokenId())).isTrue();
        assertThat(signer.verifySessionCookie(session.cookieValue())).isEmpty();

        // Expiry invalidates unrevoked sessions
        AdminSessionSigner.IssuedSession second = signer.issueSession();
        assertThat(signer.verifySessionCookie(second.cookieValue())).isPresent();
        now.set(Instant.parse("2026-12-03T13:00:00Z"));
        assertThat(signer.verifySessionCookie(second.cookieValue())).isEmpty();
    }
}
