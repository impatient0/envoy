package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmParameterSchema;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.policy.PolicyOverrideService;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.SanitizedMessage;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.TurnPromptTrace;
import com.impatient0.envoy.state.PolicyOverrideRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.StringNode;

class LastPromptSnapshotStoreTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-05T20:00:00Z");

    @Test
    void evictsLeastRecentlyUsedChatWhenBoundedCapacityExceeded() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(2);
        ResolvedPolicy policy = sampleFriendPolicy(101L);

        store.put(sampleSnapshot(101L, policy, "b1", "b2-101", "b4-101"), List.of());
        store.put(sampleSnapshot(102L, policy, "b1", "b2-102", "b4-102"), List.of());
        assertThat(store.size()).isEqualTo(2);

        // Accessing 101 refreshes its recency so 102 becomes least recently used.
        assertThat(store.findByChatId(101L)).isPresent();
        store.put(sampleSnapshot(103L, policy, "b1", "b2-103", "b4-103"), List.of());

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.findByChatId(101L)).isPresent();
        assertThat(store.findByChatId(102L)).isEmpty();
        assertThat(store.findByChatId(103L)).isPresent();
        assertThat(store.findByChatId(0L)).isEmpty();
        assertThat(store.findByChatId(-5L)).isEmpty();
        assertThat(store.findTurnTraceByChatId(0L)).isEmpty();
        assertThat(store.findTurnTraceByChatId(-5L)).isEmpty();
        assertThatThrownBy(() -> new LastPromptSnapshotStore(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void storesSanitizedPostRoundTurnTraceSeparatelyWithAtomicReplacementAndEviction() {
        LastPromptSnapshotStore store = new LastPromptSnapshotStore(2);
        ResolvedPolicy policy = sampleFriendPolicy(303L);
        String rawImageB64 = Base64.getEncoder().encodeToString(new byte[512]);

        LastPromptSnapshot preRoundSnapshot = sampleSnapshot(303L, policy, "b1", "b2-303", "b4-303");
        List<SanitizedMessage> postRound = LastPromptSnapshotStore.sanitizeMessages(
                List.of(
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(
                                        LlmFixtures.toolUse("call_final", "send_message", Map.of("text", "omw")),
                                        new LlmContentPart.ImagePart("image/png", rawImageB64)),
                                false,
                                "Final round reasoning off REST",
                                List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart(
                                        "call_final", "send_message", "{\"status\":\"queued\"}", false)),
                                false,
                                null,
                                List.of())),
                JSON_MAPPER);

        store.put(preRoundSnapshot, postRound);

        // REST DTO remains strictly pre-final-round input with zero post-round fields or contents.
        LastPromptSnapshot restSnapshot = store.findByChatId(303L).orElseThrow();
        assertThat(restSnapshot.block3().messageCount()).isEqualTo(1);
        assertThat(restSnapshot.block3().messages().getFirst().role()).isEqualTo("user");
        String restJson = JSON_MAPPER.writeValueAsString(restSnapshot);
        assertThat(restJson)
                .doesNotContain("Final round reasoning off REST")
                .doesNotContain("call_final")
                .doesNotContain("post_round")
                .doesNotContain(rawImageB64);

        // Internal non-REST trace pairs snapshot + sanitized post-round delta atomically.
        TurnPromptTrace trace = store.findTurnTraceByChatId(303L).orElseThrow();
        assertThat(trace.snapshot().block3().messageCount()).isEqualTo(1);
        assertThat(trace.postRoundMessages()).hasSize(2);
        SanitizedMessage assistant = trace.postRoundMessages().getFirst();
        assertThat(assistant.role()).isEqualTo("assistant");
        assertThat(assistant.reasoningContent()).isEqualTo("Final round reasoning off REST");
        assertThat(assistant.parts().get(0).type()).isEqualTo("tool_use");
        assertThat(assistant.parts().get(0).toolUseId()).isEqualTo("call_final");
        assertThat(assistant.parts().get(0).toolName()).isEqualTo("send_message");
        assertThat(assistant.parts().get(0).argumentsJson()).contains("\"text\":\"omw\"");
        assertThat(assistant.parts().get(1).type()).isEqualTo("image");
        assertThat(assistant.parts().get(1).mimeType()).isEqualTo("image/png");
        assertThat(assistant.parts().get(1).approxBytes()).isEqualTo(512L);
        assertThat(JSON_MAPPER.writeValueAsString(trace)).doesNotContain(rawImageB64);
        SanitizedMessage toolResult = trace.postRoundMessages().get(1);
        assertThat(toolResult.role()).isEqualTo("tool_result");
        assertThat(toolResult.parts().getFirst().toolUseId()).isEqualTo("call_final");
        assertThat(toolResult.parts().getFirst().text()).contains("\"status\":\"queued\"");
        assertThat(toolResult.parts().getFirst().isError()).isFalse();

        // Overwriting a chat atomically clears stale post-round messages.
        store.put(sampleSnapshot(303L, policy, "b1", "b2-updated", "b4-updated"), List.of());
        assertThat(store.findTurnTraceByChatId(303L).orElseThrow().postRoundMessages()).isEmpty();

        // Bounded LRU eviction evicts snapshot and post-round trace together.
        store.put(sampleSnapshot(304L, policy, "b1", "b2-304", "b4-304"), postRound);
        store.put(sampleSnapshot(305L, policy, "b1", "b2-305", "b4-305"), postRound);
        assertThat(store.findByChatId(303L)).isEmpty();
        assertThat(store.findTurnTraceByChatId(303L)).isEmpty();
        assertThat(store.findTurnTraceByChatId(304L)).isPresent();
        assertThat(store.findTurnTraceByChatId(305L)).isPresent();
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
                        null, List.of()),
                new LlmMessage(
                        LlmMessage.Role.ASSISTANT,
                        List.of(LlmFixtures.toolUse("call_1", "recall_memory", Map.of("query", "dinner"))),
                        false,
                        "Checking dinner plans first.", List.of()),
                new LlmMessage(
                        LlmMessage.Role.TOOL_RESULT,
                        List.of(new LlmContentPart.ToolResultPart("call_1", "recall_memory", "{\"facts\":[]}", false)),
                        false,
                        null, List.of()));

        List<LlmToolDefinition> tools = List.of(
                new LlmToolDefinition("read_chat", "Read messages", LlmParameterSchema.ObjectSchema.EMPTY),
                new LlmToolDefinition("send_message", "Send reply", LlmParameterSchema.ObjectSchema.EMPTY));

        LlmUsage usage = new LlmUsage(1200, 150, 300, 900, null, 0.0042, 40);

        LastPromptSnapshot snapshot = LastPromptSnapshotStore.capture(
                202L,
                NOW,
                "sess-202",
                policy,
                tools,
                "Global runtime rules",
                List.of(),
                "## Chat Context\n- chat_id: 202",
                List.of(),
                block3,
                "<turn_state>unread=1</turn_state>",
                List.of(),
                Map.of(),
                2,
                "send_message",
                null,
                usage,
                JSON_MAPPER);

        String serialized = JSON_MAPPER.writeValueAsString(snapshot);
        assertThat(serialized).doesNotContain(imageB64).doesNotContain(audioB64);

        assertThat(snapshot.chatId()).isEqualTo(202L);
        assertThat(snapshot.toolNames()).containsExactly("read_chat", "send_message");
        assertThat(snapshot.toolRounds()).isEqualTo(2);
        assertThat(snapshot.terminalAction()).isEqualTo("send_message");
        assertThat(snapshot.executedActions()).containsExactly("send_message");
        assertThat(serialized).contains("\"executed_actions\":[\"send_message\"]");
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

    @Test
    void tracesPerTierYamlAndSqlitePolicyOriginsAndEmitsByteIdenticalBlockSpans(@TempDir Path tempDir) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("origin-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(2);
        try (HikariDataSource ds = new HikariDataSource(hc)) {
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            StateConfiguration stateConfig = new StateConfiguration();
            Jdbi jdbi = stateConfig.jdbi(ds);
            PolicyOverrideRepository overrideRepo = stateConfig.policyOverrideRepository(jdbi);
            PolicyLoader loader = new PolicyLoader();
            PolicyCatalog baseline = loader.load(Path.of("config/policies.yaml"));
            Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
            CompositePolicyCatalogProvider provider = new CompositePolicyCatalogProvider(
                    PolicyCatalogProvider.staticCatalog(baseline),
                    overrideRepo,
                    stateConfig.styleLibraryRepository(jdbi),
                    loader,
                    JSON_MAPPER,
                    fixedClock);
            PolicyOverrideService overrideService = new PolicyOverrideService(
                    provider, overrideRepo, loader, jdbi, JSON_MAPPER, fixedClock);

            // Override friend.cache_ttl via admin (not set on vip), vip.instructions via admin, and chat 100042 instructions via mcp.
            overrideService.patchScope(
                    ScopeType.PRIMARY_PROFILE, "friend", Map.of("cache_ttl", StringNode.valueOf("1h")), "admin");
            ArrayNode vipInst = JSON_MAPPER.createArrayNode().add("Prioritize VIP replies.");
            overrideService.patchScope(ScopeType.MODIFIER, "vip", Map.of("instructions", vipInst), "admin");
            ArrayNode chatInst = JSON_MAPPER.createArrayNode()
                    .add("Keep messages playful.")
                    .add("Prefer ramen on Friday.");
            overrideService.patchScope(ScopeType.CHAT, "100042", Map.of("instructions", chatInst), "mcp");

            ResolvedPolicy resolved = new PolicyResolver(provider).resolve(100042L, List.of("friend", "vip"));
            PolicyOverrideService.PromptPolicyOrigins origins =
                    overrideService.resolvePromptPolicyOrigins(100042L, List.of("friend", "vip"));

            assertThat(origins.fieldOrigins().get("model").label()).isEqualTo("profile: friend · YAML");
            assertThat(origins.fieldOrigins().get("cache_ttl").label())
                    .isEqualTo("profile: friend · DB (admin)");
            assertThat(origins.fieldOrigins().get("reasoning_effort").label())
                    .isEqualTo("modifier: vip · YAML");
            assertThat(origins.instructionGroups()).hasSize(3);
            assertThat(origins.instructionGroups().get(0).origin().label()).isEqualTo("profile: friend · YAML");
            assertThat(origins.instructionGroups().get(1).origin().label()).isEqualTo("modifier: vip · DB (admin)");
            assertThat(origins.instructionGroups().get(2).origin().label()).isEqualTo("chat: 100042 · DB (mcp)");
            assertThat(origins.instructionGroups().get(2).lines())
                    .containsExactly("Keep messages playful.", "Prefer ramen on Friday.");

            PromptAssembler assembler = new PromptAssembler();
            String plainBlock1 = assembler.buildBlock1("Runtime rules", "Owner bio");
            PromptAssembler.AssembledBlock spannedBlock1 =
                    assembler.buildBlock1WithSpans("Runtime rules", "Owner bio", "file");
            assertThat(spannedBlock1.text()).isEqualTo(plainBlock1);
            assertThat(spannedBlock1.spans()).hasSize(2);

            String plainBlock2 = assembler.buildBlock2Resolved(
                    100042L, "Alex", "alex_k", resolved, null, null, false, null, List.of(), List.of());
            PromptAssembler.AssembledBlock spannedBlock2 = assembler.buildBlock2ResolvedWithSpans(
                    100042L, "Alex", "alex_k", resolved, null, null, false, null, List.of(), List.of(), false, origins, List.of());
            assertThat(spannedBlock2.text()).isEqualTo(plainBlock2);
            assertThat(spannedBlock2.spans())
                    .anySatisfy(s -> {
                        assertThat(s.sourceId()).isEqualTo("policy:chat:100042:db:mcp");
                        assertThat(s.text()).contains("Keep messages playful.").contains("Prefer ramen on Friday.");
                    })
                    .anySatisfy(s -> {
                        assertThat(s.sourceId()).isEqualTo("policy:modifier:vip:db:admin");
                        assertThat(s.text()).contains("Prioritize VIP replies.");
                    });
        }
    }

    private static ResolvedPolicy sampleFriendPolicy(long chatId) {
        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        return PolicyResolver.forStaticCatalog(catalog).resolve(chatId, List.of("friend"));
    }

    private static LastPromptSnapshot sampleSnapshot(
            long chatId, ResolvedPolicy policy, String b1, String b2, String b4) {
        return RunnerFixtures.promptSnapshot(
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
