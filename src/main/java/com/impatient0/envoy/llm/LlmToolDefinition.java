package com.impatient0.envoy.llm;

import java.util.Map;
import java.util.Objects;

/**
 * Byte-stable tool schema passed in Block 1 of every LLM completion request (ADR 0003 §1).
 */
public record LlmToolDefinition(
        String name,
        String description,
        Map<String, Object> inputSchema) {

    public LlmToolDefinition {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(description, "description must not be null");
        inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
    }
}
