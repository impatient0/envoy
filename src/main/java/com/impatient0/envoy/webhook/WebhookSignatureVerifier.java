package com.impatient0.envoy.webhook;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies {@code tg-cadence} V2 webhook signatures ({@code X-Webhook-Timestamp} +
 * {@code X-Webhook-Signature-V2}) using constant-time comparison and an injectable {@link Clock}.
 */
public class WebhookSignatureVerifier {

    public static final String TIMESTAMP_HEADER = "X-Webhook-Timestamp";
    public static final String SIGNATURE_V2_HEADER = "X-Webhook-Signature-V2";

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final WebhookProperties properties;
    private final Clock clock;

    public WebhookSignatureVerifier(WebhookProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public enum VerificationResult {
        VALID,
        UNCONFIGURED,
        INVALID_TIMESTAMP,
        INVALID_SIGNATURE
    }

    public VerificationResult verify(
            String timestampHeader, String signatureHeader, byte[] rawBody) {
        if (!properties.hasSecret()) {
            return VerificationResult.UNCONFIGURED;
        }
        if (!isValidTimestamp(timestampHeader)) {
            return VerificationResult.INVALID_TIMESTAMP;
        }
        if (!isLowercaseSha256Hex(signatureHeader)) {
            return VerificationResult.INVALID_SIGNATURE;
        }

        byte[] body = rawBody == null ? new byte[0] : rawBody;
        byte[] expectedHexBytes = computeV2SignatureHex(properties.secret(), timestampHeader, body)
                .getBytes(StandardCharsets.UTF_8);
        byte[] providedHexBytes = signatureHeader.getBytes(StandardCharsets.UTF_8);

        return MessageDigest.isEqual(expectedHexBytes, providedHexBytes)
                ? VerificationResult.VALID
                : VerificationResult.INVALID_SIGNATURE;
    }

    /**
     * Computes bare lowercase hex {@code HMAC-SHA256("<timestamp>.<raw_body>")} for V2 webhooks (ADR 0002 §3).
     */
    public static String computeV2SignatureHex(String secret, String timestamp, byte[] rawBody) {
        Objects.requireNonNull(secret, "secret must not be null");
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return HEX.formatHex(mac.doFinal());
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    private boolean isValidTimestamp(String timestampHeader) {
        if (timestampHeader == null || timestampHeader.isEmpty()) {
            return false;
        }
        for (int i = 0; i < timestampHeader.length(); i++) {
            char c = timestampHeader.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        long timestampSec;
        try {
            timestampSec = Long.parseLong(timestampHeader);
        } catch (NumberFormatException ex) {
            return false;
        }
        long nowSec = clock.instant().getEpochSecond();
        long skewSec = Math.abs(nowSec - timestampSec);
        return skewSec <= properties.replayWindow().toSeconds();
    }

    private static boolean isLowercaseSha256Hex(String signatureHeader) {
        if (signatureHeader == null || signatureHeader.length() != 64) {
            return false;
        }
        for (int i = 0; i < signatureHeader.length(); i++) {
            char c = signatureHeader.charAt(i);
            boolean isDigit = c >= '0' && c <= '9';
            boolean isLowerHex = c >= 'a' && c <= 'f';
            if (!isDigit && !isLowerHex) {
                return false;
            }
        }
        return true;
    }
}
