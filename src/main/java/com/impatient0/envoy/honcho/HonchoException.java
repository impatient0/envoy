package com.impatient0.envoy.honcho;

/**
 * Exception raised when a Honcho REST API call fails, returns a non-2xx HTTP status, or cannot be parsed.
 */
public class HonchoException extends RuntimeException {

    private final int statusCode;
    private final boolean retryable;

    public HonchoException(int statusCode, boolean retryable, String message) {
        super(message);
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public HonchoException(int statusCode, boolean retryable, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public int statusCode() {
        return statusCode;
    }

    public boolean retryable() {
        return retryable;
    }

    public boolean isNotFound() {
        return statusCode == 404;
    }
}
