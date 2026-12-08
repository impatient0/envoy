package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.Objects;

/**
 * 3-tier Envoy-owned behavioral takeover blackout durations per {@code human_takeover.trigger_reason}
 * (ADR 0011 §2). {@link Duration#ZERO} ({@code 0s}) disables Envoy's behavioral blackout for that trigger.
 */
public record TakeoverCooldown(
        Duration outgoingMessage,
        Duration readReceipt,
        Duration draft) {

    public static final Duration DEFAULT_OUTGOING_MESSAGE = Duration.ofMinutes(15);
    public static final Duration DEFAULT_READ_RECEIPT = Duration.ofMinutes(2);
    public static final Duration DEFAULT_DRAFT = Duration.ofMinutes(3);

    public TakeoverCooldown {
        requireNonNegative(outgoingMessage, "takeover_cooldown.outgoing_message");
        requireNonNegative(readReceipt, "takeover_cooldown.read_receipt");
        requireNonNegative(draft, "takeover_cooldown.draft");
    }

    public static TakeoverCooldown standard() {
        return new TakeoverCooldown(DEFAULT_OUTGOING_MESSAGE, DEFAULT_READ_RECEIPT, DEFAULT_DRAFT);
    }

    public TakeoverCooldown applyPatch(Patch patch) {
        if (patch == null || patch.isEmpty()) {
            return this;
        }
        return new TakeoverCooldown(
                patch.outgoingMessage() != null ? patch.outgoingMessage() : outgoingMessage,
                patch.readReceipt() != null ? patch.readReceipt() : readReceipt,
                patch.draft() != null ? patch.draft() : draft);
    }

    /**
     * Resolves the behavioral cooldown duration for a {@code human_takeover.trigger_reason}
     * ({@code outgoing_message}, {@code read_receipt}, or {@code draft}); unknown triggers fall
     * back safely to {@link Duration#ZERO} (ADR 0011 §2).
     */
    public Duration forTriggerReason(String triggerReason) {
        if (triggerReason == null) {
            return Duration.ZERO;
        }
        return switch (triggerReason.trim()) {
            case "outgoing_message" -> outgoingMessage;
            case "read_receipt" -> readReceipt;
            case "draft" -> draft;
            default -> Duration.ZERO;
        };
    }

    private static void requireNonNegative(Duration value, String path) {
        Objects.requireNonNull(value, path + " must not be null");
        if (value.isNegative()) {
            throw new PolicyValidationException(path + " must not be negative");
        }
    }

    public record Patch(
            Duration outgoingMessage,
            Duration readReceipt,
            Duration draft) {

        public static final Patch EMPTY = new Patch(null, null, null);

        public Patch {
            if (outgoingMessage != null && outgoingMessage.isNegative()) {
                throw new PolicyValidationException("takeover_cooldown.outgoing_message must not be negative");
            }
            if (readReceipt != null && readReceipt.isNegative()) {
                throw new PolicyValidationException("takeover_cooldown.read_receipt must not be negative");
            }
            if (draft != null && draft.isNegative()) {
                throw new PolicyValidationException("takeover_cooldown.draft must not be negative");
            }
        }

        public boolean isEmpty() {
            return outgoingMessage == null && readReceipt == null && draft == null;
        }
    }
}
