package com.impatient0.envoy.mcp;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Machine-readable {@code tg-cadence} {@code WritePolicyError} and media error reason codes
 * (Cadence Protocol v1.2 §6, ADR 0004 §4, ADR 0006 §1).
 */
public enum WritePolicyReason {
    HUMAN_TAKEOVER_ACTIVE("human_takeover_active", true),
    READ_ONLY_MODE("read_only_mode", false),
    CHAT_NOT_ALLOWED("chat_not_allowed", false),
    CONTACT_NOT_FOUND("contact_not_found", false),
    DENYLISTED_CHAT("denylisted_chat", false),
    MESSAGE_NOT_FOUND("message_not_found", false),
    MESSAGE_ALREADY_DELETED("message_already_deleted", false),
    MESSAGE_NOT_DAEMON_ORIGIN("message_not_daemon_origin", false),
    MUTATION_WINDOW_EXPIRED("mutation_window_expired", false),
    MEDIA_UNAVAILABLE("media_unavailable", false),
    // Cadence Protocol v1.8 §6, ADR 0013 §1: non-retryable refusal when sticker_id is unknown to tg-cadence.
    STICKER_NOT_FOUND("sticker_not_found", false),
    UNKNOWN("unknown", false);

    private static final Map<String, WritePolicyReason> BY_CODE = Arrays.stream(values())
            .filter(r -> r != UNKNOWN)
            .collect(Collectors.toUnmodifiableMap(WritePolicyReason::code, Function.identity()));

    private final String code;
    private final boolean silentAbort;

    WritePolicyReason(String code, boolean silentAbort) {
        this.code = code;
        this.silentAbort = silentAbort;
    }

    public String code() {
        return code;
    }

    /**
     * Returns {@code true} when this policy reason indicates mid-inference human takeover
     * and must abort silently without retries or owner alerts (ADR 0004 §4).
     */
    public boolean isSilentAbort() {
        return silentAbort;
    }

    public static WritePolicyReason fromCode(String code) {
        if (code == null || code.isBlank()) {
            return UNKNOWN;
        }
        return BY_CODE.getOrDefault(code.strip(), UNKNOWN);
    }
}
