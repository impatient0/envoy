package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class LastPromptSnapshotStoreTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-05T20:00:00Z");

    @Test
    void evictsLeastRecentlyUsedChatWhenBoundedCapacityExceeded() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(2);
        ResolvedPolicy policy = sampleFriendPolicy(101L);

        store.put(sampleSnapshot(101L, policy, "b1", "b2-101", "b4-101"));
        store.put(sampleSnapshot(102L, policy, "b1", "b2-102", "b4-102"));
        assertThat(store.size()).isEqualTo(2);

        // Accessing 101 refreshes its recency so 102 becomes least recently used.
        assertThat(store.findByChatId(101L)).isPresent();
        store.put(sampleSnapshot(103L, policy, "b1", "b2-103", "b4-103"));

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.findByChatId(101L)).isPresent();
        assertThat(store.findByChatId(102L)).isEmpty();
        assertThat(store.findByChatId(103L)).isPresent();
        assertThat(store.findByChatId(0L)).isEmpty();
        assertThat(store.findByChatId(-5L)).isEmpty();
        assertThatThrownBy(() -> new LastPromptSnapshotStore(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stripsBinaryBase64MediaPayloadsAndPreservesTextAndToolParts() {
        ResolvedPolicy policy = sampleFriendPolicy(202L);
        byte[] rawImage = new byte[1024];
        byte[] rawAudio = new byte[768];
        String imageB64 = Base64.getEncoder().encodeToString(rawImage);
        String audioB64 = Base64.getEncoder().encodeToString(rawAudio);

        List<LlmMessage> block3 = List.of(
                new LlmMessage(
                        LlmMessage.Role.USER,
                        List.of(
                                new LlmContentPart.TextPart("<conversation_history>\n[12-05 19:55] Peer: check this\n</conversation_history>"),
                                new LlmContentPart.ImagePart("image/jpeg", imageB64),
                                new LlmContentPart.AudioPart("ogg", audioB64)),
                        true,
                        null),
                new LlmMessage(
                        LlmMessage.Role.ASSISTANT,
                        List.of(new LlmContentPart.ToolUsePart("call_1", "recall_memory", Map.of("query", "dinner"))),
                        false,
                        "Checking dinner plans first."),
                new LlmMessage(
                        LlmMessage.Role.TOOL_RESULT,
                        List.of(new LlmContentPart.ToolResultPart("call_1", "recall_memory", "{\"facts\":[]}", false)),
                        false,
                        null));

        List<LlmToolDefinition> tools = List.of(
                new LlmToolDefinition("read_chat", "Read messages", Map.of()),
                new LlmToolDefinition("send_message", "Send reply", Map.of()));

        LlmUsage usage = new LlmUsage(1200, 150, 300, 900, null, 0.0042, 40);

        LastPromptSnapshot snapshot = LastPromptSnapshotStore.capture(
                202L,
                NOW,
                "sess-202",
                policy,
                tools,
                "Global runtime rules",
                "## Chat Context\n- chat_id: 202",
                block3,
                "<turn_state>unread=1</turn_state>",
                2,
                "send_message",
                usage,
                JSON_MAPPER);

        String serialized = JSON_MAPPER.writeValueAsString(snapshot);
        assertThat(serialized).doesNotContain(imageB64).doesNotContain(audioB64);

        assertThat(snapshot.chatId()).isEqualTo(202L);
        assertThat(snapshot.toolNames()).containsExactly("read_chat", "send_message");
        assertThat(snapshot.toolRounds()).isEqualTo(2);
        assertThat(snapshot.terminalAction()).isEqualTo("send_message");
        assertThat(snapshot.block1().cached()).isTrue();
        assertThat(snapshot.block2().cached()).isTrue();
        assertThat(snapshot.block3().cached()).isTrue();
        assertThat(snapshot.block4().cached()).isFalse();
        assertThat(snapshot.block3().hasBinaryMediaPlaceholders()).isTrue();
        assertThat(snapshot.block3().messageCount()).isEqualTo(3);

        var userParts = snapshot.block3().messages().get(0).parts();
        assertThat(userParts).hasSize(3);
        assertThat(userParts.get(1).type()).isEqualTo("image");
        assertThat(userParts.get(1).mimeType()).isEqualTo("image/jpeg");
        assertThat(userParts.get(1).approxBytes()).isEqualTo(1024L);
        assertThat(userParts.get(2).type()).isEqualTo("audio");
        assertThat(userParts.get(2).mimeType()).isEqualTo("audio/ogg");
        assertThat(userParts.get(2).approxBytes()).isEqualTo(768L);

        var assistantMsg = snapshot.block3().messages().get(1);
        assertThat(assistantMsg.reasoningContent()).isEqualTo("Checking dinner plans first.");
        assertThat(assistantMsg.parts().getFirst().type()).isEqualTo("tool_use");
        assertThat(assistantMsg.parts().getFirst().toolName()).isEqualTo("recall_memory");
        assertThat(assistantMsg.parts().getFirst().argumentsJson()).contains("\"query\":\"dinner\"");

        var toolResultMsg = snapshot.block3().messages().get(2);
        assertThat(toolResultMsg.parts().getFirst().type()).isEqualTo("tool_result");
        assertThat(toolResultMsg.parts().getFirst().isError()).isFalse();
        assertThat(snapshot.totalEstimatedTokens()).isEqualTo(
                snapshot.block1().estimatedTokens()
                        + snapshot.block2().estimatedTokens()
                        + snapshot.block3().estimatedTokens()
                        + snapshot.block4().estimatedTokens());
    }

    private static ResolvedPolicy sampleFriendPolicy(long chatId) {
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        return new PolicyResolver(catalog).resolve(chatId, List.of("friend"));
    }

    private static LastPromptSnapshot sampleSnapshot(
            long chatId, ResolvedPolicy policy, String b1, String b2, String b4) {
        return LastPromptSnapshotStore.capture(
                chatId,
                NOW,
                "sess-" + chatId,
                policy,
                List.of(),
                b1,
                b2,
                List.of(LlmMessage.userText("hello")),
                b4,
                1,
                "noop",
                LlmUsage.ZERO,
                JSON_MAPPER);
    }
}
