package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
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

    private final Map<String, LlmToolDefinition> definitions;

    public DialogToolCatalog() {
        this(new ClassPathResource(DEFAULT_RESOURCE_PATH));
    }

    DialogToolCatalog(Resource resource) {
        Objects.requireNonNull(resource, "resource must not be null");
        this.definitions = loadFromResource(resource);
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
            Map<String, Object> schema = validateAndFreezeSchema(name, spec.inputSchema());
            defs.put(name, new LlmToolDefinition(name, spec.description().strip(), schema));
        }
        return Collections.unmodifiableMap(defs);
    }

    private static Map<String, Object> validateAndFreezeSchema(String toolName, Map<String, Object> rawSchema) {
        if (rawSchema == null) {
            throw new IllegalStateException("Dialog tool '" + toolName + "' must define input_schema");
        }
        if (!"object".equals(rawSchema.get("type"))) {
            throw new IllegalStateException("Dialog tool '" + toolName + "' input_schema.type must be 'object'");
        }
        if (!(rawSchema.get("properties") instanceof Map<?, ?>)) {
            throw new IllegalStateException("Dialog tool '" + toolName + "' input_schema.properties must be a map");
        }
        if (!Boolean.FALSE.equals(rawSchema.get("additionalProperties"))) {
            throw new IllegalStateException(
                    "Dialog tool '" + toolName + "' input_schema.additionalProperties must be false");
        }
        return freezeMap(rawSchema);
    }

    private static Map<String, Object> freezeMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = String.valueOf(entry.getKey());
            copy.put(key, freezeValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object freezeValue(Object value) {
        if (value instanceof Map<?, ?> nestedMap) {
            return freezeMap(nestedMap);
        }
        if (value instanceof List<?> nestedList) {
            List<Object> copy = new ArrayList<>(nestedList.size());
            for (Object item : nestedList) {
                copy.add(freezeValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private record ToolCatalogYaml(Map<String, ToolEntryYaml> tools) {}

    private record ToolEntryYaml(
            String description,
            @JsonProperty("input_schema") Map<String, Object> inputSchema) {}
}
