package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for Cadence Protocol v1.6 structured {@code OutboundBubble}, {@code OutboundJobRecord}
 * JSON round-trip, {@code send_message.bubbles} parsing/validation, and {@code PromptAssembler} formatting
 * (ADR 0011 §1, §4).
 */
class OutboundBubbleAndPerBubbleReplyTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    @Test
    void outboundBubbleValidatesAndOmitsNullReplyToMsgIdOnSerialization() throws Exception {
        assertThatThrownBy(() -> new OutboundBubble(null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboundBubble("   ", 10L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboundBubble("ok", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboundBubble("ok", -5L))
                .isInstanceOf(IllegalArgumentException.class);

        OutboundBubble unquoted = OutboundBubble.plain("hey");
        JsonNode unquotedNode = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(unquoted));
        assertThat(unquotedNode.get("text").asString()).isEqualTo("hey");
        assertThat(unquotedNode.has("reply_to_msg_id")).isFalse();

        OutboundBubble quoted = new OutboundBubble("yes on Friday", 401L);
        JsonNode quotedNode = JSON_MAPPER.readTree(JSON_MAPPER.writeValueAsString(quoted));
        assertThat(quotedNode.get("text").asString()).isEqualTo("yes on Friday");
        assertThat(quotedNode.get("reply_to_msg_id").asLong()).isEqualTo(401L);
    }

    @Test
    void outboundJobRecordRoundTripsStructuredBubblesThroughJson() throws Exception {
        OutboundJobRecord original = new OutboundJobRecord(
                "job_v16",
                1001L,
                "send_message",
                List.of(
                        new OutboundBubble("answer to first", 400L),
                        new OutboundBubble("answer to second", 402L),
                        OutboundBubble.plain("closing thought")),
                null,
                null,
                true,
                0.65,
                "in_progress",
                List.of(500L),
                null,
                1795975810L,
                1795975816L);

        String json = JSON_MAPPER.writeValueAsString(original);
        JsonNode tree = JSON_MAPPER.readTree(json);
        assertThat(tree.has("reply_to_msg_id")).isFalse();
        assertThat(tree.path("bubbles")).hasSize(3);
        assertThat(tree.path("bubbles").get(0).path("reply_to_msg_id").asLong()).isEqualTo(400L);
        assertThat(tree.path("bubbles").get(1).path("reply_to_msg_id").asLong()).isEqualTo(402L);
        assertThat(tree.path("bubbles").get(2).has("reply_to_msg_id")).isFalse();

        OutboundJobRecord decoded = JSON_MAPPER.readValue(json, OutboundJobRecord.class);
        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void parseSendMessageBubblesEnforcesSchemaAndSupportsPerBubbleQuoteReplies() {
        // Reject missing, non-list, or empty bubbles
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles("plain string"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // Reject non-map elements or blank text in any bubble
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(List.of("plain")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(
                List.of(Map.of("text", "valid"), Map.of("text", "   "))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(
                List.of(Map.of("reply_to_msg_id", 10L))))
                .isInstanceOf(IllegalArgumentException.class);

        // Reject non-positive or malformed reply_to_msg_id
        for (Object badId : List.of(0, -1, 0L, -42L, "0", "-7", "abc", 12.5)) {
            assertThatThrownBy(() -> DialogWriteBatchEngine.parseSendMessageBubbles(
                    List.of(Map.of("text", "valid", "reply_to_msg_id", badId))))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Accept valid multi-bubble burst with distinct per-bubble quote targets + null reply_to_msg_id
        List<Map<String, Object>> validPayload = new ArrayList<>();
        Map<String, Object> b1 = new LinkedHashMap<>();
        b1.put("text", "re: earlier question");
        b1.put("reply_to_msg_id", 101);
        Map<String, Object> b2 = new LinkedHashMap<>();
        b2.put("text", "re: second topic");
        b2.put("reply_to_msg_id", "#104");
        Map<String, Object> b3 = new LinkedHashMap<>();
        b3.put("text", "and about right now");
        b3.put("reply_to_msg_id", null);
        validPayload.add(b1);
        validPayload.add(b2);
        validPayload.add(b3);

        List<OutboundBubble> parsed = DialogWriteBatchEngine.parseSendMessageBubbles(validPayload);
        assertThat(parsed).containsExactly(
                new OutboundBubble("re: earlier question", 101L),
                new OutboundBubble("re: second topic", 104L),
                new OutboundBubble("and about right now", null));
    }

    @Test
    void promptAssemblerFormatsStructuredBubblesAndPlainAbortedDrafts() {
        String inline = PromptAssembler.formatBubblesInline(List.of(
                new OutboundBubble("first", 301L),
                OutboundBubble.plain("second")));
        assertThat(inline).isEqualTo("[\"first\" [reply_to=301] | \"second\"]");

        OutboundJobRecord activeJob = new OutboundJobRecord(
                "job-1",
                101L,
                "send_message",
                List.of(new OutboundBubble("yep friday", 301L), new OutboundBubble("7pm works", 303L)),
                null,
                null,
                true,
                0.7,
                "in_progress",
                List.of(),
                null,
                1700000000L,
                1700000001L);
        AbortedDraftSummary abort = new AbortedDraftSummary(
                "job-0", "aborted_new_message", List.of("sent part"), List.of("unsent part"));

        String block4 = new PromptAssembler().buildBlock4VolatileSuffix(
                NOW, ZoneOffset.UTC, 1, abort, List.of(), null, null, List.of(), true, activeJob, null);
        assertThat(block4)
                .contains("  bubbles: [\"yep friday\" [reply_to=301] | \"7pm works\" [reply_to=303]]")
                .contains("  sent_bubbles: [\"sent part\"]")
                .contains("  unsent_bubbles: [\"unsent part\"]");
    }
}
