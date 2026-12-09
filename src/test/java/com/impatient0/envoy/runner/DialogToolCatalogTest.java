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

        LlmToolDefinition sendMessage = catalog.resolve(List.of("send_message")).getFirst();
        assertThat(sendMessage.inputSchema().get("required")).isEqualTo(List.of("bubbles"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sendMessageProps = (Map<String, Object>) sendMessage.inputSchema().get("properties");
        assertThat(sendMessageProps).containsOnlyKeys("bubbles", "mark_read");
        @SuppressWarnings("unchecked")
        Map<String, Object> bubblesProp = (Map<String, Object>) sendMessageProps.get("bubbles");
        assertThat(bubblesProp).containsEntry("type", "array");
        @SuppressWarnings("unchecked")
        Map<String, Object> bubbleItemSchema = (Map<String, Object>) bubblesProp.get("items");
        assertThat(bubbleItemSchema).containsEntry("type", "object");
        assertThat(bubbleItemSchema).containsEntry("additionalProperties", false);
        assertThat(bubbleItemSchema.get("required")).isEqualTo(List.of("text"));
        @SuppressWarnings("unchecked")
        Map<String, Object> bubbleItemProps = (Map<String, Object>) bubbleItemSchema.get("properties");
        assertThat(bubbleItemProps).containsOnlyKeys("text", "reply_to_msg_id");
        @SuppressWarnings("unchecked")
        Map<String, Object> replyToProp = (Map<String, Object>) bubbleItemProps.get("reply_to_msg_id");
        assertThat(String.valueOf(replyToProp.get("description")))
                .contains("earlier peer message with at least one message after it")
                .contains("interleaved threads")
                .contains("active_outbound_job")
                .contains("Omit reply_to_msg_id")
                .contains("very last message")
                .contains("latest peer burst as a single unit")
                .doesNotContain("You MUST set reply_to_msg_id")
                .doesNotContain("NEVER set reply_to_msg_id")
                .doesNotContain("quote-replying is fine");
    }

    @Test
    void producesByteStableJsonAndPreservesAuthoredPropertyOrderAcrossCatalogInstances() {
        // ADR 0003 §1: byte stability comes from LinkedHashMap insertion order, never ORDER_MAP_ENTRIES_BY_KEYS.
        JsonMapper insertionOrderMapper = JsonMapper.builder().build();

        DialogToolCatalog first = new DialogToolCatalog();
        DialogToolCatalog second = new DialogToolCatalog();

        String json1 = insertionOrderMapper.writeValueAsString(first.resolve(EXPECTED_RUNTIME_TOOLS));
        String json2 = insertionOrderMapper.writeValueAsString(second.resolve(EXPECTED_RUNTIME_TOOLS));
        assertThat(json1).isEqualTo(json2);

        String sendMessageJson = insertionOrderMapper.writeValueAsString(first.resolve(List.of("send_message")));
        assertThat(sendMessageJson.indexOf("\"bubbles\""))
                .isGreaterThan(-1)
                .isLessThan(sendMessageJson.indexOf("\"mark_read\""));
        assertThat(sendMessageJson.indexOf("\"text\""))
                .isGreaterThan(-1)
                .isLessThan(sendMessageJson.indexOf("\"reply_to_msg_id\""));

        String escalateJson = insertionOrderMapper.writeValueAsString(first.resolve(List.of("escalate_to_owner")));
        assertThat(escalateJson.indexOf("\"reason\""))
                .isGreaterThan(-1)
                .isLessThan(escalateJson.indexOf("\"summary\""));
        assertThat(escalateJson.indexOf("\"summary\""))
                .isLessThan(escalateJson.indexOf("\"suggested_reply\""));
        assertThat(escalateJson.indexOf("\"suggested_reply\""))
                .isLessThan(escalateJson.indexOf("\"soft_stall_bubbles\""));

        String reactionJson = insertionOrderMapper.writeValueAsString(first.resolve(List.of("send_reaction")));
        assertThat(reactionJson.indexOf("\"msg_id\""))
                .isGreaterThan(-1)
                .isLessThan(reactionJson.indexOf("\"emoji\""));
        assertThat(reactionJson.indexOf("\"emoji\""))
                .isLessThan(reactionJson.indexOf("\"mark_read\""));

        // Cadence Protocol v1.8 / ADR 0013 §1, §3: send_sticker schema preserves authored property order and omits presence timing args.
        LlmToolDefinition sendSticker = first.resolve(List.of("send_sticker")).getFirst();
        assertThat(sendSticker.inputSchema().get("required")).isEqualTo(List.of("sticker_id"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sendStickerProps = (Map<String, Object>) sendSticker.inputSchema().get("properties");
        assertThat(sendStickerProps).containsOnlyKeys("sticker_id", "reply_to_msg_id", "mark_read");
        String stickerJson = insertionOrderMapper.writeValueAsString(List.of(sendSticker));
        assertThat(stickerJson.indexOf("\"sticker_id\""))
                .isGreaterThan(-1)
                .isLessThan(stickerJson.indexOf("\"reply_to_msg_id\""));
        assertThat(stickerJson.indexOf("\"reply_to_msg_id\""))
                .isLessThan(stickerJson.indexOf("\"mark_read\""));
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
