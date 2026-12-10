package com.impatient0.envoy.llm;

import java.util.Objects;

/**
 * Byte-stable tool schema passed in Block 1 of every LLM completion request (ADR 0003 §1).
 * Carries a provider-agnostic {@link LlmParameterSchema.ObjectSchema} whose {@code LinkedHashMap} insertion order
 * keeps required-first property ordering intact for schema-order constrained decoders and wire projections.
 */
public record LlmToolDefinition(
        String name,
        String description,
        LlmParameterSchema.ObjectSchema parameters) {

    public LlmToolDefinition {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(description, "description must not be null");
        parameters = parameters == null ? LlmParameterSchema.ObjectSchema.EMPTY : parameters;
    }
}
