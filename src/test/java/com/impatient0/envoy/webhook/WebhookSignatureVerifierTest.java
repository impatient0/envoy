package com.impatient0.envoy.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.webhook.WebhookSignatureVerifier.VerificationResult;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class WebhookSignatureVerifierTest {

    private static final Instant FIXED_NOW = Instant.ofEpochSecond(1_732_560_000L);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final String SECRET = "test-webhook-secret-value";

    @Test
    void acceptsValidV2SignatureWithinReplayWindow() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                StateWebhookFixtures.webhookProperties(SECRET, Duration.ofSeconds(300)), FIXED_CLOCK);
        byte[] body = "{\"event\":\"incoming_burst\",\"chat_id\":42}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(FIXED_NOW.getEpochSecond() - 300);
        String sig = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, body);

        assertThat(verifier.verify(ts, sig, body)).isEqualTo(VerificationResult.VALID);

        String futureBoundaryTs = String.valueOf(FIXED_NOW.getEpochSecond() + 300);
        String futureSig = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, futureBoundaryTs, body);
        assertThat(verifier.verify(futureBoundaryTs, futureSig, body)).isEqualTo(VerificationResult.VALID);
    }

    @Test
    void failsClosedWhenSecretIsUnconfiguredOrBlank() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(FIXED_NOW.getEpochSecond());
        String sig = WebhookSignatureVerifier.computeV2SignatureHex("any", ts, body);

        assertThat(new WebhookSignatureVerifier(
                        StateWebhookFixtures.webhookProperties(null, Duration.ofSeconds(300)), FIXED_CLOCK)
                        .verify(ts, sig, body))
                .isEqualTo(VerificationResult.UNCONFIGURED);
        assertThat(new WebhookSignatureVerifier(
                        StateWebhookFixtures.webhookProperties("   ", Duration.ofSeconds(300)), FIXED_CLOCK)
                        .verify(ts, sig, body))
                .isEqualTo(VerificationResult.UNCONFIGURED);
    }

    @Test
    void rejectsMissingMalformedOrExpiredTimestamp() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                StateWebhookFixtures.webhookProperties(SECRET, Duration.ofSeconds(300)), FIXED_CLOCK);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

        assertThat(verifier.verify(null, "a".repeat(64), body)).isEqualTo(VerificationResult.INVALID_TIMESTAMP);
        assertThat(verifier.verify("", "a".repeat(64), body)).isEqualTo(VerificationResult.INVALID_TIMESTAMP);
        assertThat(verifier.verify(" " + FIXED_NOW.getEpochSecond(), "a".repeat(64), body))
                .isEqualTo(VerificationResult.INVALID_TIMESTAMP);
        assertThat(verifier.verify("-1", "a".repeat(64), body)).isEqualTo(VerificationResult.INVALID_TIMESTAMP);
        assertThat(verifier.verify("not-a-number", "a".repeat(64), body))
                .isEqualTo(VerificationResult.INVALID_TIMESTAMP);

        String expiredPast = String.valueOf(FIXED_NOW.getEpochSecond() - 301);
        String sigPast = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, expiredPast, body);
        assertThat(verifier.verify(expiredPast, sigPast, body)).isEqualTo(VerificationResult.INVALID_TIMESTAMP);

        String expiredFuture = String.valueOf(FIXED_NOW.getEpochSecond() + 301);
        String sigFuture = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, expiredFuture, body);
        assertThat(verifier.verify(expiredFuture, sigFuture, body)).isEqualTo(VerificationResult.INVALID_TIMESTAMP);
    }

    @Test
    void rejectsTamperedBodyOrWrongSignatureFormat() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
                StateWebhookFixtures.webhookProperties(SECRET, Duration.ofSeconds(300)), FIXED_CLOCK);
        byte[] body = "{\"event\":\"incoming_burst\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(FIXED_NOW.getEpochSecond());
        String sig = WebhookSignatureVerifier.computeV2SignatureHex(SECRET, ts, body);

        assertThat(verifier.verify(ts, null, body)).isEqualTo(VerificationResult.INVALID_SIGNATURE);
        assertThat(verifier.verify(ts, "sha256=" + sig, body)).isEqualTo(VerificationResult.INVALID_SIGNATURE);
        assertThat(verifier.verify(ts, sig.toUpperCase(Locale.ROOT), body))
                .isEqualTo(VerificationResult.INVALID_SIGNATURE);
        assertThat(verifier.verify(ts, sig.substring(0, 63), body))
                .isEqualTo(VerificationResult.INVALID_SIGNATURE);

        byte[] tamperedBody = "{\"event\":\"incoming_burst\",\"chat_id\":999}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.verify(ts, sig, tamperedBody)).isEqualTo(VerificationResult.INVALID_SIGNATURE);
    }

    @Test
    void redactsSecretInPropertiesToString() {
        WebhookProperties props = StateWebhookFixtures.webhookProperties("super-secret-hmac", Duration.ofSeconds(120));
        assertThat(props.toString()).doesNotContain("super-secret-hmac").contains("[REDACTED]");
    }
}
