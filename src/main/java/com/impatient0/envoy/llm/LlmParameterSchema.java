package com.impatient0.envoy.llm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provider-agnostic AST for tool parameter schemas (ADR 0003 §1).
 * Projected symmetrically into JSON Schema or Google Gemini OpenAPI {@code Schema} by {@link LlmSchemaWireFormats}.
 */
public sealed interface LlmParameterSchema
        permits LlmParameterSchema.ObjectSchema,
                LlmParameterSchema.ArraySchema,
                LlmParameterSchema.StringSchema,
                LlmParameterSchema.IntegerSchema,
                LlmParameterSchema.NumberSchema,
                LlmParameterSchema.BooleanSchema {

    String description();

    /**
     * Object parameter schema preserving {@code LinkedHashMap} insertion order and enforcing
     * required-before-optional property declaration order (ADR 0003 §1).
     */
    record ObjectSchema(
            String description,
            Map<String, LlmParameterSchema> properties,
            List<String> required)
            implements LlmParameterSchema {

        public static final ObjectSchema EMPTY = new ObjectSchema(null, Map.of(), List.of());

        public ObjectSchema {
            Map<String, LlmParameterSchema> ordered = new LinkedHashMap<>();
            if (properties != null) {
                for (Map.Entry<String, LlmParameterSchema> entry : properties.entrySet()) {
                    String propName = entry.getKey();
                    if (propName == null || propName.isBlank()) {
                        throw new IllegalArgumentException("ObjectSchema property name must not be blank");
                    }
                    LlmParameterSchema propSchema = entry.getValue();
                    if (propSchema == null) {
                        throw new IllegalArgumentException("ObjectSchema property '" + propName + "' must not be null");
                    }
                    ordered.put(propName, propSchema);
                }
            }
            properties = ordered.isEmpty() ? Map.of() : Collections.unmodifiableMap(ordered);

            Set<String> requiredSet = new LinkedHashSet<>();
            if (required != null) {
                for (String req : required) {
                    if (req == null || req.isBlank()) {
                        throw new IllegalArgumentException("ObjectSchema required property name must not be blank");
                    }
                    if (!properties.containsKey(req)) {
                        throw new IllegalArgumentException(
                                "ObjectSchema required property '" + req + "' is not defined in properties");
                    }
                    if (!requiredSet.add(req)) {
                        throw new IllegalArgumentException(
                                "ObjectSchema duplicate required property '" + req + "'");
                    }
                }
            }
            required = requiredSet.isEmpty() ? List.of() : List.copyOf(requiredSet);

            // ADR 0003 §1: required properties must precede optional properties in declaration order
            // so schema-order constrained decoders emit required fields before optional ones.
            boolean seenOptional = false;
            for (String propName : properties.keySet()) {
                if (requiredSet.contains(propName)) {
                    if (seenOptional) {
                        throw new IllegalArgumentException(
                                "ObjectSchema required property '" + propName
                                        + "' must be declared before optional properties");
                    }
                } else {
                    seenOptional = true;
                }
            }
        }

        public ObjectSchema(Map<String, LlmParameterSchema> properties, List<String> required) {
            this(null, properties, required);
        }

        public ObjectSchema(Map<String, LlmParameterSchema> properties) {
            this(null, properties, List.of());
        }
    }

    record ArraySchema(String description, LlmParameterSchema items) implements LlmParameterSchema {

        public ArraySchema {
            Objects.requireNonNull(items, "ArraySchema items must not be null");
        }

        public ArraySchema(LlmParameterSchema items) {
            this(null, items);
        }
    }

    record StringSchema(String description, List<String> enumValues) implements LlmParameterSchema {

        public StringSchema {
            if (enumValues == null || enumValues.isEmpty()) {
                enumValues = List.of();
            } else {
                for (String val : enumValues) {
                    if (val == null || val.isBlank()) {
                        throw new IllegalArgumentException("StringSchema enumValues must not contain blank values");
                    }
                }
                enumValues = List.copyOf(enumValues);
            }
        }

        public StringSchema(String description) {
            this(description, List.of());
        }

        public StringSchema() {
            this(null, List.of());
        }
    }

    record IntegerSchema(String description) implements LlmParameterSchema {

        public IntegerSchema() {
            this(null);
        }
    }

    record NumberSchema(String description) implements LlmParameterSchema {

        public NumberSchema() {
            this(null);
        }
    }

    record BooleanSchema(String description) implements LlmParameterSchema {

        public BooleanSchema() {
            this(null);
        }
    }
}
