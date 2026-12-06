package com.impatient0.envoy.llm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Byte-stable tool schema passed in Block 1 of every LLM completion request (ADR 0003 §1).
 * Preserves {@code LinkedHashMap} insertion order (never {@code Map.copyOf}) so JSON Schema
 * {@code properties} stay in their authored required-first order for schema-order constrained decoders.
 */
public record LlmToolDefinition(
        String name,
        String description,
        Map<String, Object> inputSchema) {

    public LlmToolDefinition {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(description, "description must not be null");
        inputSchema = inputSchema == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
    }
}
