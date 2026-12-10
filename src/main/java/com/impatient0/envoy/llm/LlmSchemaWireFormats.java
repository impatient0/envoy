package com.impatient0.envoy.llm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Symmetric wire-format projections from provider-agnostic {@link LlmParameterSchema} ASTs to
 * JSON Schema (OpenAI / Anthropic) and Google Gemini OpenAPI {@code Schema} (ADR 0003 §1).
 */
public final class LlmSchemaWireFormats {

    private LlmSchemaWireFormats() {}

    /**
     * Projects {@code schema} to strict JSON Schema ({@code additionalProperties: false} at all depths,
     * empty {@code properties: {}} on zero-arg tools, and {@code required} omitted when empty).
     */
    public static Map<String, Object> toJsonSchema(LlmParameterSchema.ObjectSchema schema) {
        Objects.requireNonNull(schema, "schema must not be null");
        return toWireMap(schema, false);
    }

    /**
     * Projects {@code schema} to Google Gemini OpenAPI {@code Schema} (zero {@code additionalProperties},
     * authored {@code propertyOrdering} on every non-empty object, and {@code required} omitted when empty).
     */
    public static Map<String, Object> toGeminiSchema(LlmParameterSchema.ObjectSchema schema) {
        Objects.requireNonNull(schema, "schema must not be null");
        return toWireMap(schema, true);
    }

    private static Map<String, Object> toWireMap(LlmParameterSchema schema, boolean geminiOpenApi) {
        Map<String, Object> map = new LinkedHashMap<>();
        switch (schema) {
            case LlmParameterSchema.ObjectSchema obj -> {
                map.put("type", "object");
                putDescriptionIfPresent(map, obj.description());
                Map<String, Object> props = new LinkedHashMap<>();
                for (Map.Entry<String, LlmParameterSchema> entry : obj.properties().entrySet()) {
                    props.put(entry.getKey(), toWireMap(entry.getValue(), geminiOpenApi));
                }
                map.put("properties", Collections.unmodifiableMap(props));
                if (!obj.required().isEmpty()) {
                    map.put("required", obj.required());
                }
                if (geminiOpenApi) {
                    if (!obj.properties().isEmpty()) {
                        map.put("propertyOrdering", List.copyOf(obj.properties().keySet()));
                    }
                } else {
                    map.put("additionalProperties", false);
                }
            }
            case LlmParameterSchema.ArraySchema arr -> {
                map.put("type", "array");
                putDescriptionIfPresent(map, arr.description());
                map.put("items", toWireMap(arr.items(), geminiOpenApi));
            }
            case LlmParameterSchema.StringSchema str -> {
                map.put("type", "string");
                if (!str.enumValues().isEmpty()) {
                    map.put("enum", str.enumValues());
                }
                putDescriptionIfPresent(map, str.description());
            }
            case LlmParameterSchema.IntegerSchema i -> {
                map.put("type", "integer");
                putDescriptionIfPresent(map, i.description());
            }
            case LlmParameterSchema.NumberSchema n -> {
                map.put("type", "number");
                putDescriptionIfPresent(map, n.description());
            }
            case LlmParameterSchema.BooleanSchema b -> {
                map.put("type", "boolean");
                putDescriptionIfPresent(map, b.description());
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static void putDescriptionIfPresent(Map<String, Object> target, String description) {
        if (description != null && !description.isBlank()) {
            target.put("description", description);
        }
    }
}
