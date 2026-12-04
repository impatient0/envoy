package com.impatient0.envoy.media;

/**
 * Thrown when a jailed document lookup violates jail security invariants, format allowlists, or configuration state.
 */
public final class JailedDocumentException extends RuntimeException {

    public JailedDocumentException(String message) {
        super(message);
    }

    public JailedDocumentException(String message, Throwable cause) {
        super(message, cause);
    }
}
