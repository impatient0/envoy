package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.policy.ToolpackShaper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DialogToolCatalogTest {

    private static final List<String> EXPECTED_RUNTIME_TOOLS = List.of(
            "delete_message",
            "edit_message",
            "escalate_to_owner",
            "list_jailed_docs",
            "mark_as_read",
            "noop",
            "read_chat",
            "read_jailed_doc",
            "recall_memory",
            "record_directive_outcome",
            "save_shadow_draft",
            "search_chat_history",
            "send_message",
            "send_reaction",
            "web_search");

    @Test
    void loadsCanonicalToolCatalogFromYamlWithValidSchemasAndZeroForbiddenTools() {
        DialogToolCatalog catalog = new DialogToolCatalog();

        assertThat(catalog.toolNames()).containsExactlyElementsOf(EXPECTED_RUNTIME_TOOLS);
        assertThat(catalog.toolNames()).doesNotContainAnyElementsOf(ToolpackShaper.FORBIDDEN_LLM_TOOLS);

        List<LlmToolDefinition> resolved = catalog.resolve(EXPECTED_RUNTIME_TOOLS);
        assertThat(resolved).hasSize(EXPECTED_RUNTIME_TOOLS.size());

        for (LlmToolDefinition def : resolved) {
            assertThat(def.description()).isNotBlank();
            assertThat(def.description())
                    .satisfiesAnyOf(
                            d -> assertThat(d).startsWith("Terminal action:"),
                            d -> assertThat(d).startsWith("Non-terminal action:"));
            assertThat(def.inputSchema()).containsEntry("type", "object");
            assertThat(def.inputSchema()).containsEntry("additionalProperties", false);
            assertThat(def.inputSchema().get("properties")).isInstanceOf(Map.class);
        }

        LlmToolDefinition escalate = catalog.resolve(List.of("escalate_to_owner")).getFirst();
        for (String canonicalSlug : RunnerProperties.DEFAULT_SOFT_STALL_ALLOWED_REASONS) {
            assertThat(escalate.description()).contains(canonicalSlug);
        }
        assertThat(escalate.description())
                .contains("Mode 2 Soft-Stall")
                .contains("Mode 1 Silent Escalation")
                .contains("[media_gate: escalate ...]")
                .contains("recently_in_chat: true")
                .contains("MUST populate soft_stall_bubbles");

        // Contract check: soft_stall_bubbles MUST remain schema-optional so Mode 1 silent escalations stay valid.
        assertThat(escalate.inputSchema().get("required"))
                .isEqualTo(List.of("reason", "summary"));
        @SuppressWarnings("unchecked")
        Map<String, Object> escalateProps = (Map<String, Object>) escalate.inputSchema().get("properties");
        assertThat(escalateProps).containsOnlyKeys("reason", "summary", "suggested_reply", "soft_stall_bubbles");
        @SuppressWarnings("unchecked")
        Map<String, Object> summaryProp = (Map<String, Object>) escalateProps.get("summary");
        assertThat(String.valueOf(summaryProp.get("description")))
                .contains("third person")
                .contains("the owner")
                .contains("Envoy")
                .contains("driving agent")
                .doesNotContainIgnoringCase("hermes");
        @SuppressWarnings("unchecked")
        Map<String, Object> softStallProp = (Map<String, Object>) escalateProps.get("soft_stall_bubbles");
        assertThat(softStallProp).containsEntry("type", "array");
        assertThat(String.valueOf(softStallProp.get("description")))
                .contains("REQUIRED (must be non-empty)")
                .contains("[media_gate: escalate ...]")
                .contains("recently_in_chat: true")
                .contains("OMIT completely");
    }

    @Test
    void producesByteStableJsonAcrossCatalogInstances() {
        JsonMapper deterministicMapper = JsonMapper.builder()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build();

        DialogToolCatalog first = new DialogToolCatalog();
        DialogToolCatalog second = new DialogToolCatalog();

        String json1 = deterministicMapper.writeValueAsString(first.resolve(EXPECTED_RUNTIME_TOOLS));
        String json2 = deterministicMapper.writeValueAsString(second.resolve(EXPECTED_RUNTIME_TOOLS));
        assertThat(json1).isEqualTo(json2);
    }

    @Test
    void rejectsForbiddenRunnerInternalToolsInCatalogYaml() {
        String forbiddenYaml = """
                tools:
                  cancel_outbound_jobs:
                    description: "Must never be exposed to LLM"
                    input_schema:
                      type: object
                      properties: {}
                      additionalProperties: false
                """;
        ByteArrayResource resource = new ByteArrayResource(forbiddenYaml.getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new DialogToolCatalog(resource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cancel_outbound_jobs");
    }

    @Test
    void rejectsSchemasMissingAdditionalPropertiesFalse() {
        String invalidSchemaYaml = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties: {}
                """;
        ByteArrayResource resource = new ByteArrayResource(invalidSchemaYaml.getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new DialogToolCatalog(resource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("additionalProperties");
    }
}
