package com.impatient0.envoy.policy;

/**
 * Thrown when policy YAML configuration cannot be loaded or violates startup schema/safety invariants (ADR 0004).
 */
public class PolicyValidationException extends RuntimeException {

    public PolicyValidationException(String message) {
        super(message);
    }

    public PolicyValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
