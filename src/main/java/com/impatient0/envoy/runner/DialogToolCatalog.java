package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmParameterSchema;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.policy.ToolpackShaper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Deterministic, byte-stable tool schema registry for Block 1 prompt caching (ADR 0003 §1, ADR 0004 §1, §4).
 * Loaded once from {@code classpath:tools/dialog-tools.yaml} and never exposes runner-internal
 * {@code tg-cadence} tools ({@code get_job_status}, {@code get_message_media}, {@code leave_chat}, {@code cancel_outbound_jobs}).
 */
public final class DialogToolCatalog {

    public static final String DEFAULT_RESOURCE_PATH = "tools/dialog-tools.yaml";

    private static final Set<String> OBJECT_ALLOWED_KEYS = Set.of("type", "properties", "required", "description");
    private static final Set<String> ARRAY_ALLOWED_KEYS = Set.of("type", "items", "description");
    private static final Set<String> STRING_ALLOWED_KEYS = Set.of("type", "description", "enum");
    private static final Set<String> SCALAR_ALLOWED_KEYS = Set.of("type", "description");

    private final Map<String, LlmToolDefinition> definitions;

    DialogToolCatalog(Resource resource) {
        Objects.requireNonNull(resource, "resource must not be null");
        this.definitions = loadFromResource(resource);
    }

    public static DialogToolCatalog loadDefault() {
        return new DialogToolCatalog(new ClassPathResource(DEFAULT_RESOURCE_PATH));
    }

    /**
     * Resolves an alphabetically ordered list of shaped tool names into deterministic {@link LlmToolDefinition} objects.
     */
    public List<LlmToolDefinition> resolve(List<String> shapedToolNames) {
        if (shapedToolNames == null || shapedToolNames.isEmpty()) {
            return List.of();
        }
        List<LlmToolDefinition> result = new ArrayList<>(shapedToolNames.size());
        for (String name : shapedToolNames) {
            LlmToolDefinition def = definitions.get(name);
            if (def != null) {
                result.add(def);
            }
        }
        return List.copyOf(result);
    }

    public Set<String> toolNames() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(definitions.keySet()));
    }

    private static Map<String, LlmToolDefinition> loadFromResource(Resource resource) {
        if (!resource.exists()) {
            throw new IllegalStateException("Dialog tool catalog resource not found: " + resource);
        }
        String yaml;
        try (InputStream in = resource.getInputStream()) {
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read dialog tool catalog resource: " + resource, ex);
        }
        if (yaml.isBlank()) {
            throw new IllegalStateException("Dialog tool catalog YAML must not be blank: " + resource);
        }

        YAMLMapper yamlMapper = YAMLMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
        ToolCatalogYaml root;
        try {
            root = yamlMapper.readValue(yaml, ToolCatalogYaml.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Invalid dialog tool catalog YAML: " + ex.getOriginalMessage(), ex);
        }
        if (root == null || root.tools() == null || root.tools().isEmpty()) {
            throw new IllegalStateException("Dialog tool catalog YAML must define non-empty 'tools'");
        }

        Map<String, LlmToolDefinition> defs = new LinkedHashMap<>();
        for (Map.Entry<String, ToolEntryYaml> entry : root.tools().entrySet()) {
            String name = entry.getKey() == null ? "" : entry.getKey().strip();
            if (name.isEmpty()) {
                throw new IllegalStateException("Dialog tool catalog must not contain blank tool names");
            }
            if (ToolpackShaper.FORBIDDEN_LLM_TOOLS.contains(name)) {
                throw new IllegalStateException(
                        "Dialog tool catalog must never define runner-internal tool '" + name + "'");
            }
            ToolEntryYaml spec = entry.getValue();
            if (spec == null || spec.description() == null || spec.description().isBlank()) {
                throw new IllegalStateException("Dialog tool '" + name + "' must have a non-blank description");
            }
            if (spec.inputSchema() == null) {
                throw new IllegalStateException("Dialog tool '" + name + "' must define input_schema");
            }
            LlmParameterSchema parsed = parseSchemaNode(name + ".input_schema", spec.inputSchema(), false);
            if (!(parsed instanceof LlmParameterSchema.ObjectSchema objectSchema)) {
                throw new IllegalStateException("Dialog tool '" + name + "' input_schema.type must be 'object'");
            }
            defs.put(name, new LlmToolDefinition(name, spec.description().strip(), objectSchema));
        }
        return Collections.unmodifiableMap(defs);
    }

    private static LlmParameterSchema parseSchemaNode(
            String path, Map<?, ?> rawSchema, boolean requireDescription) {
        Object rawType = rawSchema.get("type");
        if (!(rawType instanceof String type) || type.isBlank()) {
            throw new IllegalStateException("Schema at '" + path + "' must define a string 'type'");
        }
        Set<String> allowedKeys = switch (type) {
            case "object" -> OBJECT_ALLOWED_KEYS;
            case "array" -> ARRAY_ALLOWED_KEYS;
            case "string" -> STRING_ALLOWED_KEYS;
            case "integer", "number", "boolean" -> SCALAR_ALLOWED_KEYS;
            default -> throw new IllegalStateException(
                    "Schema at '" + path + "' has unsupported type '" + type + "'");
        };
        for (Object rawKey : rawSchema.keySet()) {
            String key = String.valueOf(rawKey);
            if (!allowedKeys.contains(key)) {
                throw new IllegalStateException(
                        "Schema at '" + path + "' contains unsupported or provider-dialect key '" + key + "'");
            }
        }

        String description = extractDescription(path, rawSchema, requireDescription);

        return switch (type) {
            case "object" -> parseObjectSchema(path, rawSchema, description);
            case "array" -> parseArraySchema(path, rawSchema, description);
            case "string" -> parseStringSchema(path, rawSchema, description);
            case "integer" -> new LlmParameterSchema.IntegerSchema(description);
            case "number" -> new LlmParameterSchema.NumberSchema(description);
            case "boolean" -> new LlmParameterSchema.BooleanSchema(description);
            default -> throw new IllegalStateException("Unsupported schema type: " + type);
        };
    }

    private static String extractDescription(String path, Map<?, ?> rawSchema, boolean requireDescription) {
        if (!rawSchema.containsKey("description")) {
            if (requireDescription) {
                throw new IllegalStateException("Schema at '" + path + "' must have a non-blank description");
            }
            return null;
        }
        Object rawDesc = rawSchema.get("description");
        if (!(rawDesc instanceof String desc) || desc.isBlank()) {
            throw new IllegalStateException("Schema at '" + path + "' must have a non-blank string description");
        }
        return desc.strip();
    }

    private static LlmParameterSchema.ObjectSchema parseObjectSchema(
            String path, Map<?, ?> rawSchema, String description) {
        Object rawProps = rawSchema.get("properties");
        if (!(rawProps instanceof Map<?, ?> rawPropsMap)) {
            throw new IllegalStateException("Schema at '" + path + "' must define 'properties' as a map");
        }
        Map<String, LlmParameterSchema> properties = new LinkedHashMap<>();
        for (Map.Entry<?, ?> propEntry : rawPropsMap.entrySet()) {
            if (!(propEntry.getKey() instanceof String propName) || propName.isBlank()) {
                throw new IllegalStateException("Schema at '" + path + ".properties' must not contain blank keys");
            }
            if (!(propEntry.getValue() instanceof Map<?, ?> propSchemaMap)) {
                throw new IllegalStateException(
                        "Property '" + propName + "' at '" + path + "' must be a schema map");
            }
            properties.put(
                    propName,
                    parseSchemaNode(path + ".properties." + propName, propSchemaMap, true));
        }

        List<String> required = List.of();
        if (rawSchema.containsKey("required")) {
            Object rawReq = rawSchema.get("required");
            if (!(rawReq instanceof List<?> rawReqList)) {
                throw new IllegalStateException("Schema at '" + path + "' 'required' must be a list");
            }
            List<String> parsedReq = new ArrayList<>(rawReqList.size());
            for (Object item : rawReqList) {
                if (!(item instanceof String reqName) || reqName.isBlank()) {
                    throw new IllegalStateException(
                            "Schema at '" + path + "' 'required' entries must be non-blank strings");
                }
                parsedReq.add(reqName);
            }
            required = parsedReq;
        }

        try {
            return new LlmParameterSchema.ObjectSchema(description, properties, required);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid object schema at '" + path + "': " + ex.getMessage(), ex);
        }
    }

    private static LlmParameterSchema.ArraySchema parseArraySchema(
            String path, Map<?, ?> rawSchema, String description) {
        Object rawItems = rawSchema.get("items");
        if (!(rawItems instanceof Map<?, ?> rawItemsMap)) {
            throw new IllegalStateException("Array schema at '" + path + "' must define 'items' as a map");
        }
        LlmParameterSchema itemsSchema = parseSchemaNode(path + ".items", rawItemsMap, false);
        return new LlmParameterSchema.ArraySchema(description, itemsSchema);
    }

    private static LlmParameterSchema.StringSchema parseStringSchema(
            String path, Map<?, ?> rawSchema, String description) {
        List<String> enumValues = List.of();
        if (rawSchema.containsKey("enum")) {
            Object rawEnum = rawSchema.get("enum");
            if (!(rawEnum instanceof List<?> rawEnumList) || rawEnumList.isEmpty()) {
                throw new IllegalStateException("String schema at '" + path + "' 'enum' must be a non-empty list");
            }
            List<String> parsedEnum = new ArrayList<>(rawEnumList.size());
            for (Object item : rawEnumList) {
                if (!(item instanceof String val) || val.isBlank()) {
                    throw new IllegalStateException(
                            "String schema at '" + path + "' 'enum' entries must be non-blank strings");
                }
                parsedEnum.add(val);
            }
            enumValues = parsedEnum;
        }
        return new LlmParameterSchema.StringSchema(description, enumValues);
    }

    private record ToolCatalogYaml(Map<String, ToolEntryYaml> tools) {}

    private record ToolEntryYaml(
            String description,
            @JsonProperty("input_schema") Map<String, Object> inputSchema) {}
}
