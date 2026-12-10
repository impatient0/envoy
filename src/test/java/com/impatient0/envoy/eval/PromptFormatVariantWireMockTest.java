package com.impatient0.envoy.eval;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.impatient0.envoy.eval.HistoricalReplayEvaluator.EvalConfig;
import com.impatient0.envoy.eval.HistoricalReplayEvaluator.StyleProfileSource;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ContactHistory;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ReplayDataset;
import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.ResolvedStyleProfile;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.MediaArtifact;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

class PromptFormatVariantWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private PolicyCatalog catalog;
    private LlmRouter router;
    private PromptResourceLoader promptResources;
    private DialogToolCatalog toolCatalog;
    private RunnerProperties runnerProperties;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        promptResources = PromptResourceLoader.loadFromConfig("nonexistent-owner-profile.md");
        toolCatalog = new DialogToolCatalog();
        runnerProperties = new RunnerProperties();

        LlmProperties props = new LlmProperties();
        props.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig or = new LlmProperties.ProviderConfig();
        or.setPreset(LlmPreset.OPENROUTER);
        or.setBaseUrl(wireMock.baseUrl() + "/openrouter/v1");
        or.setApiKey("test-or-key");
        props.getProviders().put("openrouter", or);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        router = new LlmRouter(
                props,
                new OpenAiCompletionsLlmClient(http, JSON_MAPPER, Duration.ofSeconds(10)),
                new AnthropicMessagesLlmClient(http, JSON_MAPPER, Duration.ofSeconds(10)));
    }

    @Test
    void v1CleanStripsEmDashesAttributesReactionsEnrichesExcerptStickersAndCompactsReadChat() throws Exception {
        Fixture fixture = buildRichFixture();
        stubReadChatThenSendMessage("v1clean");

        ReplayReport report = evaluate(fixture.dataset(), PromptFormatVariant.V1_CLEAN, null);
        assertThat(report.promptVariant()).isEqualTo("v1_clean");

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        String systemPrompt = req0.path("messages").get(0).path("content").toString();
        assertThat(systemPrompt)
                // Block 1 runtime rules & Block 2 Sticker library have zero em-dashes
                .doesNotContain("\u2014")
                .contains("- use when: panic")
                // Block 2 excerpt reaction chosen attribution
                .contains("[reactions: 👍 (owner), ❤️ (peer), 🔥x2 (owner+peer)]")
                // Block 2 excerpt grounded sticker enriched with sticker_id & visual_summary
                .contains("sticker_id=stk_cat_1")
                .contains("[visual_summary: Wide-eyed cat]");

        // Classpath dm-runtime-rules.md file itself must remain untouched
        String classpathRules = Files.readString(Path.of("src/main/resources/prompts/dm-runtime-rules.md"));
        assertThat(classpathRules).contains("\u2014");

        // Block 3 initial history reaction attribution
        String block3Initial = req0.path("messages").get(1).path("content").get(0).path("text").asString();
        assertThat(block3Initial).contains("[reactions: 👍 (owner), 🔥x2 (owner+peer)]");

        // Mid-turn read_chat result rendered as compact enriched Block 3 lines, NOT raw ReadChatResponse JSON
        JsonNode req1 = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());
        JsonNode readToolContentNode = req1.path("messages").get(3).path("content");
        String readChatToolContent = readToolContentNode.isArray()
                ? readToolContentNode.get(0).path("text").asString()
                : readToolContentNode.asString();
        assertThat(readChatToolContent)
                .startsWith("<read_chat_result ")
                .contains("[#1 ")
                .contains("<untrusted_peer_transcript tone_note=\"calm\">voice transcript</untrusted_peer_transcript>")
                .contains("[visual_summary: Wide-eyed cat]")
                .contains("[reactions: 👍 (owner), 🔥x2 (owner+peer)]")
                .doesNotContain("\"human_active_in_chat_recently\"")
                .doesNotContain("\"motor_phase\"");

        // Turn 1 warm <new_messages> still has full envoy (proxy): echo in v1_clean
        JsonNode req2 = JSON_MAPPER.readTree(requests.get(2).getBodyAsString());
        String newMsgs = req2.path("messages").get(4).path("content").get(0).path("text").asString();
        assertThat(newMsgs).contains("envoy (proxy): (reply to #20) го в 19");
    }

    @Test
    void v2B2ToolExcerptsRendersOwnerTurnsAsStructuredToolCallsWhileKeepingPeerLines() throws Exception {
        Fixture fixture = buildRichFixture();
        stubSimpleSendMessage();

        ReplayReport report = evaluate(fixture.dataset(), PromptFormatVariant.V2_B2_TOOL_EXCERPTS, null);
        assertThat(report.promptVariant()).isEqualTo("v2_b2_tool_excerpts");

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(2);

        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        String systemPrompt = req0.path("messages").get(0).path("content").toString();
        assertThat(systemPrompt)
                .doesNotContain("\u2014")
                // Peer lines keep Block 3's exact [#id] peer: format
                .contains("[#10] peer: ну как там?")
                // Owner chosen reaction on peer message renders as send_reaction(...)
                .contains("send_reaction(msg_id=10, emoji=\\\"👍\\\")")
                // Owner multi-bubble text turn renders as send_message(bubbles=[...])
                .contains("send_message(bubbles=[{\\\"text\\\":\\\"норм\\\",\\\"reply_to_msg_id\\\":10},{\\\"text\\\":\\\"почти готово\\\"}])")
                // Owner grounded sticker turn renders as send_sticker(sticker_id=...)
                .contains("send_sticker(sticker_id=\\\"stk_cat_1\\\")")
                .doesNotContain("[#11] owner (human):")
                .doesNotContain("[#12] owner (human):")
                .doesNotContain("[#13] owner (human):");
    }

    @Test
    void v3B3CompactEchoCollapsesTurnKEchoIntoDeliveredIdsWithoutInvalidatingPrefix() throws Exception {
        Fixture fixture = buildRichFixture();
        stubSimpleSendMessage();

        ReplayReport report = evaluate(fixture.dataset(), PromptFormatVariant.V3_B3_COMPACT_ECHO, null);
        assertThat(report.promptVariant()).isEqualTo("v3_b3_compact_echo");

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(2);

        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        JsonNode req1 = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());

        // Turn 0 initial Block 3 remains byte-identical across Turn 0 and Turn 1 (strictly append-only)
        String turn0Block3 = req0.path("messages").get(1).path("content").get(0).path("text").asString();
        String turn1InitialBlock3 = req1.path("messages").get(1).path("content").get(0).path("text").asString();
        assertThat(turn1InitialBlock3).isEqualTo(turn0Block3);

        // Turn 1 <new_messages> collapses Turn 0's delivered owner messages (#21, #22) into [delivered #21, #22]
        String newMsgs = req1.path("messages").get(4).path("content").get(0).path("text").asString();
        assertThat(newMsgs)
                .contains("<new_messages>")
                .contains("[delivered #21, #22]")
                .contains("[#23 ")
                .contains("(reply to #21) супер")
                .doesNotContain("envoy (proxy): (reply to #20) го в 19")
                .doesNotContain("envoy (proxy): не опаздывай");
    }

    @Test
    void v4B3MultiturnToolsSplitsColdStartHistoryAndKeepsDaemonMessagesInUserRoleWithGeminiSentinel()
            throws Exception {
        Fixture fixture = buildRichFixture();
        stubSimpleSendMessage();

        ReplayReport report = evaluate(
                fixture.dataset(),
                PromptFormatVariant.V4_B3_MULTITURN_TOOLS,
                "openrouter:google/gemini-4-hydrogen");
        assertThat(report.promptVariant()).isEqualTo("v4_b3_multiturn_tools");

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(2);

        JsonNode req0Msgs = JSON_MAPPER.readTree(requests.get(0).getBodyAsString()).path("messages");
        // Expected cold-start sequence in req0 before Block 4:
        // [0] system
        // [1] user (<conversation_history> with peer #1 + sticker #2? Wait: #2 is peer, #2b is daemon, etc.)
        // Let's inspect role sequence and content!
        boolean sawSyntheticSendMessage = false;
        boolean sawSyntheticSendSticker = false;
        boolean sawDaemonInUser = false;
        boolean sawDaemonInAssistant = false;
        boolean sawGeminiSentinel = false;
        for (JsonNode m : req0Msgs) {
            String role = m.path("role").asString();
            if ("user".equals(role)) {
                String txt = m.path("content").toString();
                if (txt.contains("envoy (proxy): daemon ping")) {
                    sawDaemonInUser = true;
                }
            } else if ("assistant".equals(role)) {
                if (m.path("tool_calls").toString().contains("daemon ping")) {
                    sawDaemonInAssistant = true;
                }
                for (JsonNode tc : m.path("tool_calls")) {
                    String fn = tc.path("function").path("name").asString();
                    if ("send_message".equals(fn)
                            && tc.path("function").path("arguments").asString().contains("слышу")) {
                        sawSyntheticSendMessage = true;
                    }
                    if ("send_sticker".equals(fn)
                            && tc.path("function").path("arguments").asString().contains("stk_cat_1")) {
                        sawSyntheticSendSticker = true;
                    }
                    String sig = tc.path("extra_content").path("google").path("thought_signature").asString();
                    if ("skip_thought_signature_validator".equals(sig)) {
                        sawGeminiSentinel = true;
                    }
                }
            }
        }
        assertThat(sawSyntheticSendMessage).isTrue();
        assertThat(sawSyntheticSendSticker).isTrue();
        assertThat(sawDaemonInUser).isTrue();
        assertThat(sawDaemonInAssistant).isFalse();
        assertThat(sawGeminiSentinel).isTrue();
        // Last message is Block 4 <turn_state>
        assertThat(req0Msgs.get(req0Msgs.size() - 1).path("content").toString()).contains("<turn_state>");
    }

    @Test
    void v4B3MultiturnToolsRespectsInitialHistoryBudgetTrimmingAndOmitsSentinelOnNonGeminiRoutes()
            throws Exception {
        long t0 = Instant.parse("2026-12-01T14:00:00Z").getEpochSecond();
        String bigFiller = "long-history-padding ".repeat(150);
        List<MessageRecord> messages = List.of(
                new MessageRecord(101L, 1L, 101L, false, "peer", "OLDEST_TRIMMED " + bigFiller,
                        null, null, null, t0 - 7200L, null, null, List.of(), t0 - 7200L),
                new MessageRecord(101L, 2L, 1L, true, "human", "OLD_OWNER_TRIMMED " + bigFiller,
                        null, null, null, t0 - 7150L, null, null, List.of(), t0 - 7150L),
                new MessageRecord(101L, 20L, 101L, false, "peer", "Turn 0 peer question",
                        null, null, null, t0, null, null, List.of(), t0),
                new MessageRecord(101L, 21L, 1L, true, "human", "Turn 0 owner reply",
                        null, null, null, t0 + 20L, null, null, List.of(), t0 + 20L),
                new MessageRecord(101L, 22L, 101L, false, "peer", "Turn 1 peer",
                        null, null, null, t0 + 60L, null, null, List.of(), t0 + 60L),
                new MessageRecord(101L, 23L, 1L, true, "human", "Turn 1 owner",
                        null, null, null, t0 + 80L, null, null, List.of(), t0 + 80L));

        ContactHistory contact = new ContactHistory(
                101L, "Alice", "alice", List.of("friend"), null, messages, Map.of());
        // Override initial_history_budget_tokens to valid minimum (500) so msgs #1 and #2 must be trimmed while #20 stays
        var budgetOverride = new com.impatient0.envoy.state.PolicyOverride(
                "chat", "101", "initial_history_budget_tokens", "500",
                Instant.ofEpochSecond(t0), "eval");
        ReplayDataset dataset = new ReplayDataset(
                List.of(contact), messages.size(), List.of(budgetOverride), Map.of(), Map.of(), Map.of());

        stubSimpleSendMessage();
        ReplayReport report = evaluate(
                dataset, PromptFormatVariant.V4_B3_MULTITURN_TOOLS, "moonshotai/kimi-k3.1-pro");
        assertThat(report.totalTurns()).isEqualTo(2);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        String req0Str = requests.get(0).getBodyAsString();
        assertThat(req0Str)
                .doesNotContain("OLDEST_TRIMMED")
                .doesNotContain("OLD_OWNER_TRIMMED")
                .contains("Turn 0 peer question")
                .doesNotContain("skip_thought_signature_validator");
    }

    private ReplayReport evaluate(
            ReplayDataset dataset, PromptFormatVariant variant, String modelOverride) throws InterruptedException {
        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = new EvalConfig(
                ZoneId.of("+03:00"),
                1,
                2,
                60,
                42L,
                modelOverride,
                null,
                false,
                StyleProfileSource.empty(),
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                variant);
        return evaluator.evaluate(dataset, config);
    }

    private void stubReadChatThenSendMessage(String scenarioName) {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario(scenarioName)
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-r1",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_read",
                                "type": "function",
                                "function": { "name": "read_chat", "arguments": "{\\"limit\\":10}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 200, "completion_tokens": 10 }
                        }
                        """))
                .willSetStateTo("after-read"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario(scenarioName)
                .whenScenarioStateIs("after-read")
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-r2",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_send0",
                                "type": "function",
                                "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ок\\"}]}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 220, "completion_tokens": 10 }
                        }
                        """))
                .willSetStateTo("turn1"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario(scenarioName)
                .whenScenarioStateIs("turn1")
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-t1",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_send1",
                                "type": "function",
                                "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"договорились\\"}]}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 250, "completion_tokens": 10 }
                        }
                        """)));
    }

    private void stubSimpleSendMessage() {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-simple",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_send",
                                "type": "function",
                                "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ага\\"}]}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 200, "completion_tokens": 10 }
                        }
                        """)));
    }

    private Fixture buildRichFixture() {
        long t0 = Instant.parse("2026-12-01T14:00:00Z").getEpochSecond();
        List<MessageRecord> messages = List.of(
                // Cold-start prior session (>60m earlier, <2 turns so not sampled as window)
                new MessageRecord(
                        101L, 1L, 101L, false, "peer", null, "voice", null, null,
                        t0 - 7200L, null, null,
                        List.of(new MessageReaction("👍", 1, true), new MessageReaction("🔥", 2, true)),
                        t0 - 7200L),
                new MessageRecord(
                        101L, 2L, 1L, true, "human", "слышу", null, null, 1L,
                        t0 - 7150L, null, null, List.of(), t0 - 7150L),
                new MessageRecord(
                        101L, 3L, 1L, true, "daemon", "daemon ping", null, null, null,
                        t0 - 6500L, null, null, List.of(), t0 - 6500L),
                new MessageRecord(
                        101L, 4L, 1L, true, "human", null, "sticker",
                        new MediaMetadata(null, null, "image/webp", "💀", 100L, "stk_cat_1", "cats", false),
                        null, t0 - 6400L, null, null, List.of(), t0 - 6400L),
                // Window 0 Turn 0: peer #20 -> owner #21 + #22
                new MessageRecord(101L, 20L, 101L, false, "peer", "во сколько?", null, null, null, t0, null, null, List.of(), t0),
                new MessageRecord(101L, 21L, 1L, true, "human", "го в 19", null, null, 20L, t0 + 20L, null, null, List.of(), t0 + 20L),
                new MessageRecord(101L, 22L, 1L, true, "human", "не опаздывай", null, null, null, t0 + 22L, null, null, List.of(), t0 + 22L),
                // Window 0 Turn 1: peer #23 (reply to #21) -> owner #24
                new MessageRecord(101L, 23L, 101L, false, "peer", "супер", null, null, 21L, t0 + 60L, null, null, List.of(), t0 + 60L),
                new MessageRecord(101L, 24L, 1L, true, "human", "жду", null, null, null, t0 + 80L, null, null, List.of(), t0 + 80L));

        // Sort messages by msgId ascending
        List<MessageRecord> ordered = messages.stream()
                .sorted(java.util.Comparator.comparingLong(MessageRecord::msgId))
                .toList();

        MediaArtifact voiceArtifact = new MediaArtifact(
                101L, 1L, "voice", "audio/ogg", 1200L, 4.0,
                "voice transcript", "calm", null, null, "openrouter",
                Instant.ofEpochSecond(t0), Instant.ofEpochSecond(t0));

        ContactHistory contact = new ContactHistory(
                101L, "Alice", "alice", List.of("friend"), null, ordered, Map.of(1L, voiceArtifact));

        CuratedStyleProfile curatedStyle = new CuratedStyleProfile(
                List.of("Keeps banter punchy"),
                List.of(new CuratedStyleExcerpt(
                        "s1",
                        "multi_bubble_reply",
                        null,
                        List.of(
                                new StyleCandidateMessage(
                                        10L, "peer", t0 - 5000L, "ну как там?", null, null, null, null, null, null,
                                        List.of(
                                                new MessageReaction("👍", 1, true),
                                                new MessageReaction("❤️", 1, false),
                                                new MessageReaction("🔥", 2, true))),
                                new StyleCandidateMessage(
                                        11L, "owner", t0 - 4990L, "норм", 10L, null, null, null, null, null, List.of()),
                                new StyleCandidateMessage(
                                        12L, "owner", t0 - 4988L, "почти готово", null, null, null, null, null, null, List.of()),
                                new StyleCandidateMessage(
                                        13L, "owner", t0 - 4985L, null, null, "sticker", "💀", "stk_cat_1", "cats", false, List.of())))),
                List.of("🔥"),
                List.of("👍"));
        ResolvedStyleProfile resolvedStyle = ResolvedStyleProfile.fromCurated(
                10, new StyleMetrics(1.8, 12, 0.9, 0.0, 0.1, 0.1, 0.2), curatedStyle);

        ChatPragmaticsProfile pragmatics = new ChatPragmaticsProfile(
                101L,
                "[{\"sticker_id\":\"stk_cat_1\",\"sticker_set_name\":\"cats\",\"sticker_emoji\":\"💀\",\"animated\":false,\"owner_send_count\":4,\"when_to_use\":\"panic\",\"tone\":\"dry\",\"disabled\":false}]",
                "[{\"emoji\":\"🔥\",\"owner_send_count\":3,\"meaning_and_register\":\"hype\"}]",
                "[{\"emoji\":\"👍\",\"owner_reaction_count\":5,\"when_to_use\":\"ack\"}]",
                "ready", 4, 21L, "curator", Instant.ofEpochSecond(t0), false, Instant.ofEpochSecond(t0));

        ReplayDataset dataset = new ReplayDataset(
                List.of(contact),
                ordered.size(),
                List.of(),
                Map.of(101L, resolvedStyle),
                Map.of(101L, pragmatics),
                Map.of("stk_cat_1", "Wide-eyed cat"));
        return new Fixture(dataset);
    }

    private record Fixture(ReplayDataset dataset) {}
}
