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
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.runner.RunnerProperties;
import com.impatient0.envoy.state.MediaArtifact;
import java.net.http.HttpClient;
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

class HistoricalReplayEvaluatorWireMockTest {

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
    void teacherForcedReplayMaintainsByteStablePrefixAndClampsToolsToCurrentTurn() throws Exception {
        long t0 = Instant.parse("2026-12-01T10:00:00Z").getEpochSecond();
        List<MessageRecord> messages = List.of(
                // Prior session context (>60m earlier) + media artifact on #1
                msg(101L, 1L, false, "peer", "", "voice", null, t0 - 7200),
                msg(101L, 2L, true, "human", "созвон в пятницу в 15", null, null, t0 - 7180),
                // Sampled Session: Turn 0
                msg(101L, 3L, false, "peer", "секрет_прошлого: когда созвон?", null, null, t0 + 120),
                msg(101L, 4L, true, "human", "в пятницу в 15", null, 3L, t0 + 180),
                msg(101L, 5L, true, "unknown", "не забудь", null, null, t0 + 185),
                // Turn 1 (future relative to Turn 0; contains future secret keyword!)
                msg(101L, 6L, false, "peer", "FUTURE_LEAK_TOKEN ок супер", null, null, t0 + 600),
                msg(101L, 7L, true, "human", "договорились", null, null, t0 + 650));

        MediaArtifact voiceArtifact = new MediaArtifact(
                101L,
                1L,
                "voice",
                "audio/ogg",
                1200L,
                5.0,
                "привет, напомни про пятницу",
                "friendly",
                null,
                null,
                "openrouter",
                Instant.ofEpochSecond(t0),
                Instant.ofEpochSecond(t0));

        ContactHistory contact = new ContactHistory(
                101L,
                "Alice",
                "alice_tg",
                List.of("friend"),
                null,
                messages,
                Map.of(1L, voiceArtifact));
        ReplayDataset dataset = new ReplayDataset(List.of(contact), messages.size());

        // Turn 0 Round 1 -> calls search_chat_history("FUTURE_LEAK_TOKEN") + read_chat(after_msg_id=1)
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-replay")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-t0-r1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [
                                        {
                                          "id": "call_search_future",
                                          "type": "function",
                                          "function": {
                                            "name": "search_chat_history",
                                            "arguments": "{\\"query\\":\\"FUTURE_LEAK_TOKEN\\"}"
                                          },
                                          "extra_content": {
                                            "google": {
                                              "thought_signature": "sig_eval_round1"
                                            }
                                          }
                                        },
                                        {
                                          "id": "call_read_after",
                                          "type": "function",
                                          "function": {
                                            "name": "read_chat",
                                            "arguments": "{\\"after_msg_id\\":1,\\"limit\\":20}"
                                          }
                                        }
                                      ]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 1000,
                                    "completion_tokens": 30,
                                    "cache_creation_input_tokens": 900,
                                    "cache_read_input_tokens": 0,
                                    "completion_tokens_details": {"reasoning_tokens": 12},
                                    "cost": 0.0012
                                  }
                                }
                                """))
                .willSetStateTo("turn0-round2"));

        // Turn 0 Round 2 -> returns noop (testing that Turn 1 still receives teacher-forced historical owner turn!)
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-replay")
                .whenScenarioStateIs("turn0-round2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-t0-r2",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_noop_0",
                                        "type": "function",
                                        "function": {
                                          "name": "noop",
                                          "arguments": "{\\"reason\\":\\"waiting\\"}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 200,
                                    "completion_tokens": 10,
                                    "cache_creation_input_tokens": 100,
                                    "cache_read_input_tokens": 900,
                                    "cost": 0.0005
                                  }
                                }
                                """))
                .willSetStateTo("turn1-round1"));

        // Turn 1 Round 1 -> send_message with reply_to_msg_id
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-replay")
                .whenScenarioStateIs("turn1-round1")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-t1-r1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_send_1",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"да, всё в силе\\",\\"reply_to_msg_id\\":6}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 200,
                                    "completion_tokens": 18,
                                    "cache_creation_input_tokens": 150,
                                    "cache_read_input_tokens": 1100,
                                    "completion_tokens_details": {"reasoning_tokens": 4},
                                    "cost": 0.0007
                                  }
                                }
                                """)));

        StyleProfile frozenStyle = new StyleProfile(
                12,
                22L,
                List.of("👍"),
                List.of("🔥"),
                new StyleMetrics(1.8, 14, 0.9, 0.0, 0.05, 0.0, 0.15),
                List.of(new StyleCandidateSnippet(
                        "s1",
                        "reply",
                        List.of(
                                new StyleCandidateMessage(21L, "peer", 1_764_310_000L, "ты где?", null, null, null, List.of()),
                                new StyleCandidateMessage(22L, "owner", 1_764_310_010L, "еду уже", null, null, null, List.of())))));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = new EvalConfig(
                ZoneId.of("+03:00"),
                1,
                2,
                60,
                42L,
                null,
                null,
                false,
                StyleProfileSource.single(frozenStyle),
                "messages.db",
                "envoy.db",
                "style.json",
                "config/policies.yaml");

        ReplayReport report = evaluator.evaluate(dataset, config);

        assertThat(report.windowsSampled()).isEqualTo(1);
        assertThat(report.totalTurns()).isEqualTo(2);
        assertThat(report.windows().getFirst().usedFrozenStyleProfile()).isTrue();
        assertThat(report.windows().getFirst().styleProfileSource()).isEqualTo(ReplayReport.STYLE_SOURCE_JSON);
        assertThat(report.formatMarkdown()).contains("**Style Profile:** `json`");

        assertThat(report.turns().get(0).envoyTerminalAction()).isEqualTo("noop");
        assertThat(report.turns().get(0).toolRounds()).isEqualTo(2);
        assertThat(report.turns().get(0).historicalOwnerBubbles()).containsExactly("в пятницу в 15", "не забудь");
        assertThat(report.turns().get(0).historicalReplyToMsgId()).isEqualTo(3L);

        assertThat(report.turns().get(1).envoyTerminalAction()).isEqualTo("send_message");
        assertThat(report.turns().get(1).envoyBubbles()).containsExactly("да, всё в силе");
        assertThat(report.turns().get(1).envoyReplyToMsgId()).isEqualTo(6L);

        // Canonical uncached inputTokens: Turn0R1=1000-900=100, Turn0R2=max(0,200-1000)=0, Turn1R1=max(0,200-1250)=0.
        assertThat(report.tokens().totalInputTokens()).isEqualTo(100L);
        assertThat(report.tokens().totalOutputTokens()).isEqualTo(58L);
        assertThat(report.tokens().totalReasoningTokens()).isEqualTo(16L);
        assertThat(report.tokens().totalCacheCreationInputTokens()).isEqualTo(1150L);
        assertThat(report.tokens().totalCacheReadInputTokens()).isEqualTo(2000L);
        assertThat(report.tokens().totalCostUsd()).isCloseTo(0.0024, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(report.latencyMs().count()).isEqualTo(2);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        JsonNode req1 = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());
        JsonNode req2 = JSON_MAPPER.readTree(requests.get(2).getBodyAsString());

        // Block 1 & Block 2 system prompt is byte-identical across turns and includes frozen StyleProfile
        assertThat(req0.path("messages").get(0)).isEqualTo(req2.path("messages").get(0));
        assertThat(req0.path("messages").get(0).toString())
                .contains("12 authentic owner turns")
                .contains("ты где?")
                .contains("еду уже");

        // Verify Turn 0 initial Block 3 contains media_artifacts transcript enrichment and stops at msg #3
        JsonNode req0Block3 = req0.path("messages").get(1);
        String req0Block3Text = req0Block3.path("content").get(0).path("text").asString();
        assertThat(req0Block3Text)
                .contains("<conversation_history>")
                .contains("привет, напомни про пятницу")
                .contains("[#3")
                .doesNotContain("FUTURE_LEAK_TOKEN");
        assertThat(req0Block3.path("content").get(0).has("cache_control")).isTrue();

        // Verify Turn 0 Round 2 tool responses had ZERO future leakage (clamped <= msg #3)
        // req1 messages: [0]=system, [1]=Block3 user, [2]=assistant(search+read), [3]=tool(search), [4]=tool(read, Breakpoint 3), [5]=Block4
        assertThat(req1.path("messages").get(2).path("tool_calls").get(0)
                .path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("sig_eval_round1");
        String searchToolContent = req1.path("messages").get(3).path("content").asString();
        JsonNode readToolNode = req1.path("messages").get(4).path("content").get(0);
        String readToolContent = readToolNode.path("text").asString();
        assertThat(readToolNode.has("cache_control")).isTrue();
        assertThat(JSON_MAPPER.readTree(searchToolContent).path("matches")).isEmpty();
        assertThat(readToolContent).doesNotContain("FUTURE_LEAK_TOKEN").contains("созвон в пятницу в 15");

        // Verify Turn 1 (req2) has exact same initial Block 3 text + teacher-forced synthetic historical owner turn!
        // req2 messages:
        // [0] system (Block 1 + Block 2)
        // [1] user (initial Block 3 <conversation_history>, byte-identical text to req0[1], cache_control now moved!)
        // [2] assistant (teacher-forced send_message with historical bubbles + reply_to_msg_id=3)
        // [3] tool ({"status":"queued"})
        // [4] user (<new_messages> with msg #6, cache_control=ephemeral Breakpoint 3)
        // [5] user (<turn_state> uncached Block 4)
        JsonNode req2Msgs = req2.path("messages");
        assertThat(req2Msgs).hasSize(6);
        assertThat(req2Msgs.get(1).path("content").get(0).path("text").asString()).isEqualTo(req0Block3Text);
        assertThat(req2Msgs.get(1).path("content").get(0).has("cache_control")).isFalse();

        JsonNode teacherAssistant = req2Msgs.get(2);
        assertThat(teacherAssistant.path("role").asString()).isEqualTo("assistant");
        assertThat(teacherAssistant.path("tool_calls").get(0).path("function").path("name").asString())
                .isEqualTo("send_message");
        String teacherArgs = teacherAssistant.path("tool_calls").get(0).path("function").path("arguments").asString();
        assertThat(teacherArgs)
                .contains("в пятницу в 15")
                .contains("не забудь")
                .contains("\"reply_to_msg_id\":3");

        JsonNode teacherToolResult = req2Msgs.get(3);
        assertThat(teacherToolResult.path("role").asString()).isEqualTo("tool");
        assertThat(teacherToolResult.path("content").asString()).isEqualTo("{\"status\":\"queued\"}");

        JsonNode nextPeerChunk = req2Msgs.get(4);
        assertThat(nextPeerChunk.path("role").asString()).isEqualTo("user");
        assertThat(nextPeerChunk.path("content").get(0).path("text").asString())
                .contains("<new_messages>")
                .contains("FUTURE_LEAK_TOKEN ок супер");
        assertThat(nextPeerChunk.path("content").get(0).has("cache_control")).isTrue();

        JsonNode block4Turn1 = req2Msgs.get(5);
        assertThat(block4Turn1.path("role").asString()).isEqualTo("user");
        assertThat(block4Turn1.path("content").get(0).path("text").asString()).contains("<turn_state>");
        assertThat(block4Turn1.path("content").get(0).has("cache_control")).isFalse();
    }

    @Test
    void sessionSegmentationDeterministicSamplingAndDryRunMakeZeroLlmCalls() throws Exception {
        long t0 = Instant.parse("2026-12-01T08:00:00Z").getEpochSecond();
        // Session 1: 2 turns; gap 90 min -> Session 2: 2 turns (contains daemon message breaking a bogus pair)
        List<MessageRecord> msgs = List.of(
                // Session 1
                msg(202L, 1L, false, "peer", "s1 p1", null, null, t0),
                msg(202L, 2L, true, "human", "s1 o1", null, null, t0 + 30),
                msg(202L, 3L, false, "peer", "s1 p2", null, null, t0 + 60),
                msg(202L, 4L, true, "human", "s1 o2", null, null, t0 + 90),
                // 90m gap -> new session
                msg(202L, 5L, false, "peer", "s2 p1", null, null, t0 + 5500),
                msg(202L, 6L, true, "daemon", "daemon reply ignored as owner", null, null, t0 + 5520),
                msg(202L, 7L, true, "human", "owner after daemon should not pair with msg 5", null, null, t0 + 5540),
                msg(202L, 8L, false, "peer", "s2 p2", null, null, t0 + 5600),
                msg(202L, 9L, true, "human", "s2 o2", null, null, t0 + 5620));

        ContactHistory contact = new ContactHistory(
                202L, "Bob", null, List.of("friend"), null, msgs, Map.of());
        ReplayDataset dataset = new ReplayDataset(List.of(contact), msgs.size());

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig dryRunConfig = new EvalConfig(
                ZoneId.of("+03:00"),
                3,
                2,
                60,
                42L,
                "anthropic/claude-sonnet-5.5",
                null,
                true,
                StyleProfileSource.empty(),
                "messages.db",
                null,
                null,
                "config/policies.yaml");

        ReplayReport report = evaluator.evaluate(dataset, dryRunConfig);
        // Only Session 1 has 2 paired peer->human turns; Session 2 only has 1 valid pair (msg 8->9)
        assertThat(report.windowsSampled()).isEqualTo(1);
        assertThat(report.totalTurns()).isEqualTo(2);
        assertThat(report.windows().getFirst().usedFrozenStyleProfile()).isFalse();
        assertThat(report.windows().getFirst().styleProfileSource()).isEqualTo(ReplayReport.STYLE_SOURCE_COLD_START);
        assertThat(report.formatMarkdown()).contains("**Style Profile:** `cold_start_voice_notes`");
        assertThat(report.windows().getFirst().model()).isEqualTo("anthropic/claude-sonnet-5.5");
        assertThat(report.turns()).extracting(ReplayReport.TurnResult::envoyTerminalAction)
                .containsExactly("dry_run", "dry_run");
        assertThat(report.turns().get(0).estimatedPromptTokens()).isGreaterThan(100);
        assertThat(report.turns().get(1).estimatedPromptTokens())
                .isGreaterThan(report.turns().get(0).estimatedPromptTokens());

        wireMock.verify(0, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
    }

    @Test
    void inMemoryReadChatClampsAroundAndBeforeAndAfterToMaxAllowedMsgId() {
        long t0 = 1_700_000_000L;
        ContactHistory contact = new ContactHistory(
                303L,
                "Cara",
                "cara",
                List.of("friend"),
                null,
                List.of(
                        msg(303L, 10L, false, "peer", "m10", null, null, t0),
                        msg(303L, 11L, true, "human", "m11", null, null, t0 + 10),
                        msg(303L, 12L, false, "peer", "m12", null, null, t0 + 20),
                        msg(303L, 13L, true, "human", "m13 future", null, null, t0 + 30),
                        msg(303L, 14L, false, "peer", "m14 future", null, null, t0 + 40)),
                Map.of());

        ReadChatResponse around = HistoricalReplayEvaluator.executeReadChatInMemory(
                contact, 12L, 10, null, 14L, null);
        assertThat(around.messages()).extracting(MessageRecord::msgId).containsExactly(10L, 11L, 12L);

        ReadChatResponse after = HistoricalReplayEvaluator.executeReadChatInMemory(
                contact, 12L, 10, null, null, 10L);
        assertThat(after.messages()).extracting(MessageRecord::msgId).containsExactly(11L, 12L);

        SearchChatHistoryResponse search = HistoricalReplayEvaluator.executeSearchInMemory(
                contact, 12L, "future", 10);
        assertThat(search.matches()).isEmpty();
    }

    @Test
    void mediaOnlyAndMixedOwnerTurnsNeverSynthesizePlaceholderSendMessage() throws Exception {
        long t0 = Instant.parse("2026-12-01T12:00:00Z").getEpochSecond();
        List<MessageRecord> messages = List.of(
                // Turn 0: peer -> owner text + owner photo
                msg(404L, 10L, false, "peer", "привет", null, null, t0),
                msg(404L, 11L, true, "human", "смотри че нашел", null, null, t0 + 10),
                msg(404L, 12L, true, "human", null, "photo", 11L, t0 + 12),
                // Turn 1: peer -> owner media-only photo
                msg(404L, 13L, false, "peer", "хаха круто", null, null, t0 + 30),
                msg(404L, 14L, true, "human", null, "photo", null, t0 + 40),
                // Turn 2: peer -> owner text
                msg(404L, 15L, false, "peer", "чтоб знали", null, null, t0 + 60),
                msg(404L, 16L, true, "human", "пральна", null, null, t0 + 70));

        ContactHistory contact = new ContactHistory(
                404L, "Dan", "dan", List.of("friend"), null, messages, Map.of());
        ReplayDataset dataset = new ReplayDataset(List.of(contact), messages.size());

        String sendResp = """
                {
                  "id": "cmpl-media",
                  "choices": [{
                    "index": 0,
                    "finish_reason": "tool_calls",
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [{
                        "id": "call_m",
                        "type": "function",
                        "function": {"name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ок\\"}]}"}
                      }]
                    }
                  }],
                  "usage": {"prompt_tokens": 100, "completion_tokens": 10}
                }
                """;
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(sendResp)));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog,
                new DialogToolCatalog(),
                new PromptAssembler(),
                new PromptResourceLoader("rules", "owner"),
                router,
                new RunnerProperties(),
                JSON_MAPPER);
        EvalConfig config = new EvalConfig(
                ZoneId.of("+03:00"), 1, 3, 60, 42L, null, null, false,
                StyleProfileSource.empty(), "messages.db", null, null, "config/policies.yaml");

        ReplayReport report = evaluator.evaluate(dataset, config);
        assertThat(report.totalTurns()).isEqualTo(3);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        // Turn 2 request must contain Turn 0's text in send_message (without "[media: photo]"),
        // Turn 1 as noop (never send_message(["[media: photo]"])), and both photos inside <new_messages>.
        JsonNode turn2Body = JSON_MAPPER.readTree(requests.get(2).getBodyAsString());
        JsonNode turn2Msgs = turn2Body.get("messages");
        boolean sawTurn0TextSend = false;
        boolean sawTurn1Noop = false;
        boolean sawPhoto12InUser = false;
        boolean sawPhoto14InUser = false;
        for (JsonNode m : turn2Msgs) {
            String role = m.get("role").asString();
            if ("assistant".equals(role) && m.has("tool_calls")) {
                for (JsonNode tc : m.get("tool_calls")) {
                    String fnName = tc.get("function").get("name").asString();
                    String fnArgs = tc.get("function").get("arguments").asString();
                    assertThat(fnArgs).doesNotContain("[media:");
                    if ("send_message".equals(fnName) && fnArgs.contains("смотри че нашел")) {
                        sawTurn0TextSend = true;
                    }
                    if ("noop".equals(fnName)) {
                        sawTurn1Noop = true;
                    }
                }
            } else if ("user".equals(role)) {
                String content = m.get("content").toString();
                if (content.contains("<new_messages>") && content.contains("[#12 ") && content.contains("[media: photo]")) {
                    sawPhoto12InUser = true;
                }
                if (content.contains("<new_messages>") && content.contains("[#14 ") && content.contains("[media: photo]")) {
                    sawPhoto14InUser = true;
                }
            }
        }
        assertThat(sawTurn0TextSend).isTrue();
        assertThat(sawTurn1Noop).isTrue();
        assertThat(sawPhoto12InUser).isTrue();
        assertThat(sawPhoto14InUser).isTrue();
    }

    @Test
    void executeInMemoryToolHandlesSendStickerAndValidatesArguments() {
        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog,
                toolCatalog,
                new PromptAssembler(),
                promptResources,
                router,
                runnerProperties,
                JSON_MAPPER);
        ContactHistory contact = new ContactHistory(
                42L,
                "Alice",
                "alice",
                List.of("friend"),
                com.impatient0.envoy.policy.PolicyMode.AUTONOMOUS,
                List.of(msg(42L, 10L, false, "peer", "lol", null, null, 1_764_310_000L)),
                Map.of());

        var ok = evaluator.executeInMemoryTool(
                new com.impatient0.envoy.llm.LlmToolCall(
                        "call_s1", "send_sticker", Map.of("sticker_id", "AgAD_cat_1", "reply_to_msg_id", 10L)),
                contact,
                10L);
        assertThat(ok.terminal()).isTrue();
        assertThat(ok.isError()).isFalse();
        assertThat(ok.terminalAction()).isEqualTo("send_sticker");
        assertThat(ok.replyToMsgId()).isEqualTo(10L);
        assertThat(ok.resultJson()).contains("\"status\":\"queued\"").contains("eval-sticker");

        var missingId = evaluator.executeInMemoryTool(
                new com.impatient0.envoy.llm.LlmToolCall("call_s2", "send_sticker", Map.of("sticker_id", "  ")),
                contact,
                10L);
        assertThat(missingId.terminal()).isFalse();
        assertThat(missingId.isError()).isTrue();
        assertThat(missingId.resultJson()).contains("sticker_id is required");

        var badReply = evaluator.executeInMemoryTool(
                new com.impatient0.envoy.llm.LlmToolCall(
                        "call_s3", "send_sticker", Map.of("sticker_id", "AgAD_cat_1", "reply_to_msg_id", 0)),
                contact,
                10L);
        assertThat(badReply.terminal()).isFalse();
        assertThat(badReply.isError()).isTrue();
        assertThat(badReply.resultJson()).contains("reply_to_msg_id must be positive");
    }

    private static MessageRecord msg(
            long chatId,
            long msgId,
            boolean isOutgoing,
            String origin,
            String text,
            String mediaType,
            Long replyToMsgId,
            long ts) {
        return new MessageRecord(
                chatId,
                msgId,
                isOutgoing ? 1L : chatId,
                isOutgoing,
                origin,
                text,
                mediaType,
                null,
                replyToMsgId,
                ts,
                null,
                null,
                List.of(),
                ts);
    }
}
