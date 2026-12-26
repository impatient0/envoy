package com.impatient0.envoy.runner;

/**
 * Outcome of validating and canonicalizing a single outbound write tool call (ADR 0016 §2).
 */
public record WriteValidationResult(ValidatedWriteSpec spec, String errorMessage, boolean invalidStickerId) {

    static WriteValidationResult valid(ValidatedWriteSpec spec) {
        return new WriteValidationResult(spec, null, false);
    }

    static WriteValidationResult error(String errorMessage) {
        return new WriteValidationResult(null, errorMessage, false);
    }

    static WriteValidationResult invalidSticker(String errorMessage) {
        return new WriteValidationResult(null, errorMessage, true);
    }
}
