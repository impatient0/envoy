package com.impatient0.envoy.admin;

/**
 * Signals a missing resource inside {@code /admin/api/**} mapped to HTTP {@code 404 Not Found}
 * with an optional machine-readable {@code code} by {@link AdminExceptionHandler} (ADR 0009 §3).
 */
public final class AdminNotFoundException extends RuntimeException {

    private final String code;

    public AdminNotFoundException(String message) {
        this(null, message);
    }

    public AdminNotFoundException(String code, String message) {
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
