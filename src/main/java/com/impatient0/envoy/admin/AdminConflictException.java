package com.impatient0.envoy.admin;

/**
 * Signals a state or precondition conflict inside {@code /admin/api/**} mapped to HTTP
 * {@code 409 Conflict} with an optional machine-readable {@code code} by
 * {@link AdminExceptionHandler} (ADR 0009 §3).
 */
public final class AdminConflictException extends RuntimeException {

    private final String code;

    public AdminConflictException(String message) {
        this(null, message);
    }

    public AdminConflictException(String code, String message) {
        super(message);
        this.code = (code == null || code.isBlank()) ? null : code.strip();
    }

    public String code() {
        return code;
    }

    public String getCode() {
        return code;
    }
}
