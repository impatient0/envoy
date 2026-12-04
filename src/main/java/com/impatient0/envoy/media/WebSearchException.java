package com.impatient0.envoy.media;

/**
 * Thrown when a web search call fails, is unconfigured, or returns an unexpected provider error.
 */
public final class WebSearchException extends RuntimeException {

    private final int statusCode;
    private final boolean retryable;

    public WebSearchException(String message) {
        this(0, false, message, null);
    }

    public WebSearchException(int statusCode, boolean retryable, String message) {
        this(statusCode, retryable, message, null);
    }

    public WebSearchException(int statusCode, boolean retryable, String message, Throwable cause) {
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
}
