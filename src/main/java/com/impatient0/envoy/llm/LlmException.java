package com.impatient0.envoy.llm;

/**
 * Exception raised when an upstream LLM provider call fails or returns a malformed response.
 */
public class LlmException extends RuntimeException {

    private final String provider;
    private final int statusCode;
    private final boolean retryable;

    public LlmException(String provider, int statusCode, boolean retryable, String message) {
        super(message);
        this.provider = provider;
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public LlmException(String provider, int statusCode, boolean retryable, String message, Throwable cause) {
        super(message, cause);
        this.provider = provider;
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public String provider() {
        return provider;
    }

    public int statusCode() {
        return statusCode;
    }

    public boolean retryable() {
        return retryable;
    }
}
