package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmParameterSchema;
import com.impatient0.envoy.llm.LlmSchemaWireFormats;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.testsupport.LlmFixtures;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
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
            "send_sticker",
            "web_search");

    @Test
    void loadsCanonicalToolCatalogFromYamlWithValidSchemasAndZeroForbiddenTools() {
        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();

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
            assertThat(def.parameters()).isNotNull();
            assertThat(def.parameters().properties()).isNotNull();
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
        assertThat(escalate.parameters().required()).containsExactly("reason", "summary");
        Map<String, LlmParameterSchema> escalateProps = escalate.parameters().properties();
        assertThat(escalateProps.keySet()).containsExactly("reason", "summary", "suggested_reply", "soft_stall_bubbles");
        assertThat(escalateProps.get("summary").description())
                .contains("third person")
                .contains("the owner")
                .contains("Envoy")
                .contains("driving agent")
                .doesNotContainIgnoringCase("hermes");
        assertThat(escalateProps.get("soft_stall_bubbles"))
                .isInstanceOf(LlmParameterSchema.ArraySchema.class);
        assertThat(escalateProps.get("soft_stall_bubbles").description())
                .contains("REQUIRED (must be non-empty)")
                .contains("[media_gate: escalate ...]")
                .contains("recently_in_chat: true")
                .contains("OMIT completely");

        LlmToolDefinition sendMessage = catalog.resolve(List.of("send_message")).getFirst();
        assertThat(sendMessage.parameters().required()).containsExactly("bubbles");
        Map<String, LlmParameterSchema> sendMessageProps = sendMessage.parameters().properties();
        assertThat(sendMessageProps.keySet()).containsExactly("bubbles", "mark_read");
        LlmParameterSchema.ArraySchema bubblesProp =
                (LlmParameterSchema.ArraySchema) sendMessageProps.get("bubbles");
        assertThat(bubblesProp.items()).isInstanceOf(LlmParameterSchema.ObjectSchema.class);
        LlmParameterSchema.ObjectSchema bubbleItemSchema = (LlmParameterSchema.ObjectSchema) bubblesProp.items();
        assertThat(bubbleItemSchema.required()).containsExactly("text");
        assertThat(bubbleItemSchema.properties().keySet()).containsExactly("text", "reply_to_msg_id");
        assertThat(bubbleItemSchema.properties().get("reply_to_msg_id").description())
                .contains("anchoring a bubble keeps the thread clear")
                .contains("aborted_draft_recovery")
                .contains("active_outbound_job")
                .contains("sent_bubbles")
                .contains("interleaved or split threads")
                .contains("multi-topic burst")
                .contains("Leave reply_to_msg_id unset")
                .doesNotContain("Omit reply_to_msg_id")
                .contains("very last message")
                .contains("latest peer burst as a single unambiguous unit")
                .doesNotContain("You MUST set reply_to_msg_id")
                .doesNotContain("NEVER set reply_to_msg_id")
                .doesNotContain("quote-replying is fine");

        LlmToolDefinition directiveOutcome = catalog.resolve(List.of("record_directive_outcome")).getFirst();
        assertThat(directiveOutcome.parameters().required()).containsExactly("status", "summary");
        assertThat(directiveOutcome.parameters().properties().keySet())
                .containsExactly("status", "summary", "directive_id", "evidence_msg_id", "evidence_quote");
        LlmParameterSchema.StringSchema statusProp =
                (LlmParameterSchema.StringSchema) directiveOutcome.parameters().properties().get("status");
        assertThat(statusProp.enumValues())
                .containsExactly("confirmed", "declined", "tentative", "needs_owner_input");

        LlmToolDefinition recallMemory = catalog.resolve(List.of("recall_memory")).getFirst();
        assertThat(recallMemory.parameters().required()).containsExactly("question");
        assertThat(recallMemory.parameters().properties().keySet()).containsExactly("question", "subject");
        LlmParameterSchema.StringSchema subjectProp =
                (LlmParameterSchema.StringSchema) recallMemory.parameters().properties().get("subject");
        assertThat(subjectProp.enumValues()).containsExactly("contact", "owner", "shared");
        assertThat(subjectProp.description())
                .contains("'contact'")
                .contains("'owner'")
                .contains("'shared'");

        LlmToolDefinition listDocs = catalog.resolve(List.of("list_jailed_docs")).getFirst();
        assertThat(listDocs.parameters().properties()).isEmpty();
        assertThat(listDocs.parameters().required()).isEmpty();
    }

    @Test
    void producesByteStableJsonAndPreservesAuthoredPropertyOrderAcrossCatalogInstances() {
        // ADR 0003 §1: byte stability comes from LinkedHashMap insertion order, never ORDER_MAP_ENTRIES_BY_KEYS.
        JsonMapper insertionOrderMapper = JsonMapper.builder().build();

        DialogToolCatalog first = DialogToolCatalog.loadDefault();
        DialogToolCatalog second = DialogToolCatalog.loadDefault();

        String json1 = insertionOrderMapper.writeValueAsString(first.resolve(EXPECTED_RUNTIME_TOOLS));
        String json2 = insertionOrderMapper.writeValueAsString(second.resolve(EXPECTED_RUNTIME_TOOLS));
        assertThat(json1).isEqualTo(json2);

        String sendMessageJson = insertionOrderMapper.writeValueAsString(
                LlmSchemaWireFormats.toJsonSchema(first.resolve(List.of("send_message")).getFirst().parameters()));
        assertThat(sendMessageJson.indexOf("\"bubbles\""))
                .isGreaterThan(-1)
                .isLessThan(sendMessageJson.indexOf("\"mark_read\""));
        assertThat(sendMessageJson.indexOf("\"text\""))
                .isGreaterThan(-1)
                .isLessThan(sendMessageJson.indexOf("\"reply_to_msg_id\""));

        String escalateJson = insertionOrderMapper.writeValueAsString(
                LlmSchemaWireFormats.toJsonSchema(first.resolve(List.of("escalate_to_owner")).getFirst().parameters()));
        assertThat(escalateJson.indexOf("\"reason\""))
                .isGreaterThan(-1)
                .isLessThan(escalateJson.indexOf("\"summary\""));
        assertThat(escalateJson.indexOf("\"summary\""))
                .isLessThan(escalateJson.indexOf("\"suggested_reply\""));
        assertThat(escalateJson.indexOf("\"suggested_reply\""))
                .isLessThan(escalateJson.indexOf("\"soft_stall_bubbles\""));

        String reactionJson = insertionOrderMapper.writeValueAsString(
                LlmSchemaWireFormats.toJsonSchema(first.resolve(List.of("send_reaction")).getFirst().parameters()));
        assertThat(reactionJson.indexOf("\"msg_id\""))
                .isGreaterThan(-1)
                .isLessThan(reactionJson.indexOf("\"emoji\""));
        assertThat(reactionJson.indexOf("\"emoji\""))
                .isLessThan(reactionJson.indexOf("\"mark_read\""));

        // Cadence Protocol v1.8 / ADR 0013 §1, §3: send_sticker schema preserves authored property order and omits presence timing args.
        LlmToolDefinition sendSticker = first.resolve(List.of("send_sticker")).getFirst();
        assertThat(sendSticker.parameters().required()).containsExactly("sticker_id");
        assertThat(sendSticker.parameters().properties().keySet())
                .containsExactly("sticker_id", "reply_to_msg_id", "mark_read");
        String stickerJson = insertionOrderMapper.writeValueAsString(
                LlmSchemaWireFormats.toJsonSchema(sendSticker.parameters()));
        assertThat(stickerJson.indexOf("\"sticker_id\""))
                .isGreaterThan(-1)
                .isLessThan(stickerJson.indexOf("\"reply_to_msg_id\""));
        assertThat(stickerJson.indexOf("\"reply_to_msg_id\""))
                .isLessThan(stickerJson.indexOf("\"mark_read\""));

        // ADR 0003 §1, ADR 0022 §4: recall_memory keeps required question strictly before optional subject.
        String recallJson = insertionOrderMapper.writeValueAsString(
                LlmSchemaWireFormats.toJsonSchema(first.resolve(List.of("recall_memory")).getFirst().parameters()));
        assertThat(recallJson.indexOf("\"question\""))
                .isGreaterThan(-1)
                .isLessThan(recallJson.indexOf("\"subject\""));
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
                """;
        ByteArrayResource resource = new ByteArrayResource(forbiddenYaml.getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new DialogToolCatalog(resource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cancel_outbound_jobs");
    }

    @Test
    void rejectsProviderDialectKeysAndInvalidSchemas() {
        String withAdditionalProperties = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties: {}
                      additionalProperties: false
                """;
        assertThatThrownBy(() -> loadYaml(withAdditionalProperties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("additionalProperties");

        String withNestedAdditionalProperties = """
                tools:
                  send_message:
                    description: "Send bubbles"
                    input_schema:
                      type: object
                      properties:
                        bubbles:
                          type: array
                          description: "Bubbles"
                          items:
                            type: object
                            properties:
                              text:
                                type: string
                                description: "Text"
                            required: [text]
                            additionalProperties: false
                      required: [bubbles]
                """;
        assertThatThrownBy(() -> loadYaml(withNestedAdditionalProperties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("additionalProperties");

        String withPropertyOrdering = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties:
                        reason:
                          type: string
                          description: "Reason"
                      propertyOrdering: [reason]
                """;
        assertThatThrownBy(() -> loadYaml(withPropertyOrdering))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("propertyOrdering");

        String withOptionalBeforeRequired = """
                tools:
                  edit_message:
                    description: "Edit"
                    input_schema:
                      type: object
                      properties:
                        optional_note:
                          type: string
                          description: "Optional"
                        msg_id:
                          type: integer
                          description: "Required ID"
                      required: [msg_id]
                """;
        assertThatThrownBy(() -> loadYaml(withOptionalBeforeRequired))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("before optional");

        String withUnknownRequired = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties: {}
                      required: [missing_field]
                """;
        assertThatThrownBy(() -> loadYaml(withUnknownRequired))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing_field");

        String withMissingArrayItems = """
                tools:
                  save_shadow_draft:
                    description: "Draft"
                    input_schema:
                      type: object
                      properties:
                        bubbles:
                          type: array
                          description: "Bubbles"
                      required: [bubbles]
                """;
        assertThatThrownBy(() -> loadYaml(withMissingArrayItems))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("items");

        String withBlankPropertyDescription = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties:
                        reason:
                          type: string
                          description: "   "
                """;
        assertThatThrownBy(() -> loadYaml(withBlankPropertyDescription))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("description");

        String withInvalidType = """
                tools:
                  noop:
                    description: "Stay silent"
                    input_schema:
                      type: object
                      properties:
                        reason:
                          type: map
                          description: "Bad type"
                """;
        assertThatThrownBy(() -> loadYaml(withInvalidType))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("map");
    }

    @Test
    void enforcesObjectSchemaInvariantsDirectlyAndDefaultsNullToolParametersToEmpty() {
        LlmToolDefinition def = new LlmToolDefinition("list_jailed_docs", "List docs", null);
        assertThat(def.parameters()).isSameAs(LlmParameterSchema.ObjectSchema.EMPTY);
        assertThat(def.parameters().properties()).isEmpty();

        Map<String, LlmParameterSchema> badOrder = new LinkedHashMap<>();
        badOrder.put("opt", LlmFixtures.stringSchema("optional"));
        badOrder.put("req", LlmFixtures.stringSchema("required"));
        assertThatThrownBy(() -> LlmFixtures.objectSchema(badOrder, List.of("req")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("before optional");

        assertThatThrownBy(() -> LlmFixtures.objectSchema(
                        Map.of("a", LlmFixtures.stringSchema("a")), List.of("b")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not defined in properties");
    }

    private static DialogToolCatalog loadYaml(String yaml) {
        return new DialogToolCatalog(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
    }
}
