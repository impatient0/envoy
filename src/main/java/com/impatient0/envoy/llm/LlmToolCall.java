package com.impatient0.envoy.llm;

import java.util.Map;
import java.util.Objects;

/**
 * Tool invocation returned by an LLM completion response.
 */
public record LlmToolCall(
        String id,
        String name,
        Map<String, Object> arguments,
        String thoughtSignature) {

    public LlmToolCall {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(name, "name must not be null");
        arguments = arguments == null ? Map.of() : arguments;
        thoughtSignature = (thoughtSignature == null || thoughtSignature.isBlank()) ? null : thoughtSignature;
    }

    public LlmToolCall(String id, String name, Map<String, Object> arguments) {
        this(id, name, arguments, null);
    }
}
