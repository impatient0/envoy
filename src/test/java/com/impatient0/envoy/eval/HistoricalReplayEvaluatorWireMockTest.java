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
import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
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
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.testsupport.EvalFixtures;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        toolCatalog = DialogToolCatalog.loadDefault();
        runnerProperties = new RunnerProperties();

        LlmProperties props = new LlmProperties();
        props.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig or = new LlmProperties.ProviderConfig();
        or.setPreset(LlmPreset.OPENROUTER);
        or.setBaseUrl(wireMock.baseUrl() + "/openrouter/v1");
        or.setApiKey("test-or-key");
        props.getProviders().put("openrouter", or);

        router = LlmFixtures.router(props, Duration.ofSeconds(10));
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
        ReplayDataset dataset = EvalFixtures.replayDataset(List.of(contact), messages.size());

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
                                McpFixtures.styleCandidateMessage(21L, "peer", 1_764_310_000L, "ты где?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(22L, "owner", 1_764_310_010L, "еду уже", null, null, null, List.of())))));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = EvalFixtures.evalConfig(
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

        // Verify Turn 0 initial Block 3 uses bounded-tail multi-turn cold-start history:
        // [0]=system, [1]=user(<conversation_history> #1), [2]=assistant(send_message #2), [3]=tool(#2), [4]=user(<new_messages> #3, Breakpoint 3), [5]=user(Block 4)
        JsonNode req0Msgs = req0.path("messages");
        assertThat(req0Msgs).hasSize(6);
        String req0InitialText = req0Msgs.get(1).path("content").get(0).path("text").asString();
        String req0TailText = req0Msgs.get(4).path("content").get(0).path("text").asString();
        assertThat(req0InitialText)
                .contains("<conversation_history>")
                .contains("привет, напомни про пятницу")
                .doesNotContain("FUTURE_LEAK_TOKEN");
        assertThat(req0TailText)
                .contains("<new_messages>")
                .contains("[#3")
                .doesNotContain("FUTURE_LEAK_TOKEN");
        assertThat(req0Msgs.get(4).path("content").get(0).has("cache_control")).isTrue();

        // Verify Turn 0 Round 2 tool responses had ZERO future leakage (clamped <= msg #3)
        // req1 messages: [0]=system, [1..4]=Block3, [5]=assistant(search+read), [6]=tool(search), [7]=tool(read, Breakpoint 3), [8]=Block4
        assertThat(req1.path("messages").get(5).path("tool_calls").get(0)
                .path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("sig_eval_round1");
        String searchToolContent = req1.path("messages").get(6).path("content").asString();
        JsonNode readToolNode = req1.path("messages").get(7).path("content").get(0);
        String readToolContent = readToolNode.path("text").asString();
        assertThat(readToolNode.has("cache_control")).isTrue();
        assertThat(JSON_MAPPER.readTree(searchToolContent).path("matches")).isEmpty();
        assertThat(readToolContent)
                .startsWith("<read_chat_result ")
                .doesNotContain("FUTURE_LEAK_TOKEN")
                .contains("созвон в пятницу в 15");

        // Verify Turn 1 (req2) has exact same initial Block 3 prefix + teacher-forced synthetic historical owner turn!
        JsonNode req2Msgs = req2.path("messages");
        assertThat(req2Msgs).hasSize(9);
        assertThat(req2Msgs.get(1).path("content").get(0).path("text").asString()).isEqualTo(req0InitialText);
        assertThat(req2Msgs.get(4).path("content").get(0).path("text").asString()).isEqualTo(req0TailText);
        assertThat(req2Msgs.get(4).path("content").get(0).has("cache_control")).isFalse();

        JsonNode teacherAssistant = req2Msgs.get(5);
        assertThat(teacherAssistant.path("role").asString()).isEqualTo("assistant");
        assertThat(teacherAssistant.path("tool_calls").get(0).path("function").path("name").asString())
                .isEqualTo("send_message");
        // Non-Gemini route must NEVER receive extra_content.google.thought_signature on synthetic calls
        assertThat(teacherAssistant.path("tool_calls").get(0).has("extra_content")).isFalse();
        String teacherArgs = teacherAssistant.path("tool_calls").get(0).path("function").path("arguments").asString();
        assertThat(teacherArgs)
                .contains("в пятницу в 15")
                .contains("не забудь")
                .contains("\"reply_to_msg_id\":3");

        JsonNode teacherToolResult = req2Msgs.get(6);
        assertThat(teacherToolResult.path("role").asString()).isEqualTo("tool");
        assertThat(teacherToolResult.path("content").asString())
                .isEqualTo("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[4,5]}");

        JsonNode nextPeerChunk = req2Msgs.get(7);
        assertThat(nextPeerChunk.path("role").asString()).isEqualTo("user");
        assertThat(nextPeerChunk.path("content").get(0).path("text").asString())
                .contains("<new_messages>")
                .contains("[delivered #4, #5]")
                .doesNotContain("envoy (proxy): (reply to #3) в пятницу в 15")
                .doesNotContain("envoy (proxy): не забудь")
                .contains("FUTURE_LEAK_TOKEN ок супер");
        assertThat(nextPeerChunk.path("content").get(0).has("cache_control")).isTrue();

        JsonNode block4Turn1 = req2Msgs.get(8);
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
        ReplayDataset dataset = EvalFixtures.replayDataset(List.of(contact), msgs.size());

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig dryRunConfig = EvalFixtures.evalConfig(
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
                contact, 12L, Set.of(), 10, null, 14L, null);
        assertThat(around.messages()).extracting(MessageRecord::msgId).containsExactly(10L, 11L, 12L);

        ReadChatResponse after = HistoricalReplayEvaluator.executeReadChatInMemory(
                contact, 12L, Set.of(), 10, null, null, 10L);
        assertThat(after.messages()).extracting(MessageRecord::msgId).containsExactly(11L, 12L);

        SearchChatHistoryResponse search = HistoricalReplayEvaluator.executeSearchInMemory(
                contact, 12L, "future", 10);
        assertThat(search.matches()).isEmpty();
    }

    @Test
    void inMemoryReadChatStripsCurrentTurnChosenReactionsWhilePreservingPriorAndPeer() {
        long t0 = 1_700_000_000L;
        ContactHistory contact = new ContactHistory(
                304L,
                "Cara",
                "cara",
                List.of("friend"),
                null,
                List.of(
                        new MessageRecord(
                                304L, 10L, 304L, false, "peer", "prior peer", null, null, null, t0,
                                null, null, List.of(new MessageReaction("❤️", 1, true)), t0),
                        msg(304L, 11L, true, "human", "prior owner", null, null, t0 + 10),
                        new MessageRecord(
                                304L, 12L, 304L, false, "peer", "current peer", null, null, null, t0 + 20,
                                null, null,
                                List.of(
                                        new MessageReaction("👍", 1, true),
                                        new MessageReaction("🔥", 2, true),
                                        new MessageReaction("😂", 1, false)),
                                t0 + 20),
                        msg(304L, 13L, true, "human", "future owner", null, null, t0 + 30)),
                Map.of());

        ReadChatResponse resp = HistoricalReplayEvaluator.executeReadChatInMemory(
                contact, 12L, Set.of(12L), 10, null, null, null);
        assertThat(resp.messages()).extracting(MessageRecord::msgId).containsExactly(10L, 11L, 12L);
        assertThat(resp.messages().get(0).reactions())
                .containsExactly(new MessageReaction("❤️", 1, true));
        assertThat(resp.messages().get(2).reactions())
                .containsExactly(
                        new MessageReaction("🔥", 1, false),
                        new MessageReaction("😂", 1, false));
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
        ReplayDataset dataset = EvalFixtures.replayDataset(List.of(contact), messages.size());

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
                DialogToolCatalog.loadDefault(),
                new PromptAssembler(),
                PromptResourceLoader.forStatic("rules", "owner"),
                router,
                new RunnerProperties(),
                JSON_MAPPER);
        EvalConfig config = EvalFixtures.evalConfig(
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
                LlmFixtures.toolCall(
                        "call_s1", "send_sticker", Map.of("sticker_id", "AgAD_cat_1", "reply_to_msg_id", 10L)),
                contact,
                10L,
                Set.of(10L),
                Set.of("AgAD_cat_1"),
                PromptFormatVariant.BASELINE,
                ZoneId.of("+03:00"),
                Map.of());
        assertThat(ok.terminal()).isTrue();
        assertThat(ok.isError()).isFalse();
        assertThat(ok.invalidStickerId()).isFalse();
        assertThat(ok.terminalAction()).isEqualTo("send_sticker");
        assertThat(ok.stickerId()).isEqualTo("AgAD_cat_1");
        assertThat(ok.replyToMsgId()).isEqualTo(10L);
        assertThat(ok.resultJson()).contains("\"status\":\"queued\"").contains("eval-sticker");

        var ungrounded = evaluator.executeInMemoryTool(
                LlmFixtures.toolCall(
                        "call_s_bad", "send_sticker", Map.of("sticker_id", "hallucinated_id")),
                contact,
                10L,
                Set.of(10L),
                Set.of("AgAD_cat_1"),
                PromptFormatVariant.BASELINE,
                ZoneId.of("+03:00"),
                Map.of());
        assertThat(ungrounded.terminal()).isFalse();
        assertThat(ungrounded.isError()).isTrue();
        assertThat(ungrounded.invalidStickerId()).isTrue();
        assertThat(ungrounded.resultJson()).contains("active grounded Sticker library");

        var missingId = evaluator.executeInMemoryTool(
                LlmFixtures.toolCall("call_s2", "send_sticker", Map.of("sticker_id", "  ")),
                contact,
                10L,
                Set.of(10L),
                Set.of("AgAD_cat_1"),
                PromptFormatVariant.BASELINE,
                ZoneId.of("+03:00"),
                Map.of());
        assertThat(missingId.terminal()).isFalse();
        assertThat(missingId.isError()).isTrue();
        assertThat(missingId.invalidStickerId()).isTrue();
        assertThat(missingId.resultJson()).contains("sticker_id is required");

        var badReply = evaluator.executeInMemoryTool(
                LlmFixtures.toolCall(
                        "call_s3", "send_sticker", Map.of("sticker_id", "AgAD_cat_1", "reply_to_msg_id", 0)),
                contact,
                10L,
                Set.of(10L),
                Set.of("AgAD_cat_1"),
                PromptFormatVariant.BASELINE,
                ZoneId.of("+03:00"),
                Map.of());
        assertThat(badReply.terminal()).isFalse();
        assertThat(badReply.isError()).isTrue();
        assertThat(badReply.invalidStickerId()).isFalse();
        assertThat(badReply.resultJson()).contains("reply_to_msg_id must be a positive");
    }

    @Test
    void v18PlusParityWiresPragmaticsStickersFailClosedValidationTeacherForcedStickerAndGeminiSentinel()
            throws Exception {
        long t0 = Instant.parse("2026-12-01T14:00:00Z").getEpochSecond();
        List<MessageRecord> messages = new ArrayList<>();
        // 25 prior-context messages (>60m earlier, ending in a single paired turn so Session 1 has < 2 turns)
        // -> bounded prior_context must keep last 20 (msgs 6..25)
        for (int i = 1; i <= 25; i++) {
            boolean out = (i % 2 == 0);
            String origin = out ? "daemon" : "peer";
            messages.add(msg(505L, i, out, origin, "prior-" + i, null, null, t0 - 10_000L + i * 10L));
        }
        // Turn 0: peer #26 -> grounded owner sticker-only #27 (stk_cat_1)
        messages.add(msg(505L, 26L, false, "peer", "prod just crashed", null, null, t0));
        messages.add(new MessageRecord(
                505L, 27L, 1L, true, "human", null, "sticker",
                new MediaMetadata(null, null, "image/webp", "💀", 4200L, "stk_cat_1", "cats", false),
                26L, t0 + 15L, null, null, List.of(), t0 + 15L));
        // Turn 1: peer #28 (reply to #27!) and #29 -> owner multi-bubble quote-replies #30, #31
        messages.add(msg(505L, 28L, false, "peer", "хаха точный стикер", null, 27L, t0 + 60L));
        messages.add(msg(505L, 29L, false, "peer", "во сколько чиним?", null, null, t0 + 65L));
        messages.add(msg(505L, 30L, true, "human", "ага)", null, 28L, t0 + 80L));
        messages.add(msg(505L, 31L, true, "human", "в 19:00", null, 29L, t0 + 85L));

        ContactHistory contact = new ContactHistory(
                505L, "Eva", "eva_tg", List.of("friend"), null, messages, Map.of());
        ChatPragmaticsProfile pragmaticsRow = new ChatPragmaticsProfile(
                505L,
                "[{\"sticker_id\":\"stk_cat_1\",\"sticker_set_name\":\"cats\",\"sticker_emoji\":\"💀\",\"animated\":false,\"owner_send_count\":5,\"when_to_use\":\"when prod breaks\",\"tone\":\"deadpan\",\"disabled\":false}]",
                "[{\"emoji\":\"🔥\",\"owner_send_count\":4,\"meaning_and_register\":\"hype\"}]",
                "[{\"emoji\":\"👍\",\"owner_reaction_count\":6,\"when_to_use\":\"quick ack\"}]",
                "ready",
                5,
                27L,
                "curator-model",
                Instant.ofEpochSecond(t0),
                false,
                Instant.ofEpochSecond(t0));

        ReplayDataset dataset = new ReplayDataset(
                List.of(contact),
                messages.size(),
                List.of(),
                Map.of(),
                Map.of(505L, pragmaticsRow),
                Map.of(),
                Map.of("stk_cat_1", "Wide-eyed gray cat staring blankly"),
                null);

        // Turn 0 Round 1: hallucinated sticker_id -> fail-closed tool error
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("v18-parity")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-t0-r1",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_bad_stk",
                                "type": "function",
                                "function": { "name": "send_sticker", "arguments": "{\\"sticker_id\\":\\"bogus_stk\\"}" },
                                "extra_content": { "google": { "thought_signature": "sig_r1" } }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 300, "completion_tokens": 10 }
                        }
                        """))
                .willSetStateTo("t0-r2"));

        // Turn 0 Round 2: recovers with grounded stk_cat_1
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("v18-parity")
                .whenScenarioStateIs("t0-r2")
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-t0-r2",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_good_stk",
                                "type": "function",
                                "function": { "name": "send_sticker", "arguments": "{\\"sticker_id\\":\\"stk_cat_1\\",\\"reply_to_msg_id\\":26}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 350, "completion_tokens": 12 }
                        }
                        """))
                .willSetStateTo("t1-r1"));

        // Turn 1 Round 1: multi-bubble quote-replies
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("v18-parity")
                .whenScenarioStateIs("t1-r1")
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {
                          "id": "g-t1-r1",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "c_send_t1",
                                "type": "function",
                                "function": {
                                  "name": "send_message",
                                  "arguments": "{\\"bubbles\\":[{\\"text\\":\\"да)\\",\\"reply_to_msg_id\\":28},{\\"text\\":\\"в 19\\",\\"reply_to_msg_id\\":29}]}"
                                }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 420, "completion_tokens": 18 }
                        }
                        """)));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = EvalFixtures.evalConfig(
                ZoneId.of("+03:00"),
                1,
                2,
                60,
                42L,
                "openrouter:google/gemini-4-hydrogen",
                null,
                false,
                StyleProfileSource.empty(),
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml");

        ReplayReport report = evaluator.evaluate(dataset, config);

        assertThat(report.windows()).hasSize(1);
        var win = report.windows().getFirst();
        assertThat(win.pragmaticsSource()).isEqualTo(ReplayReport.PRAGMATICS_SOURCE_CURATED);
        assertThat(win.groundedStickerCount()).isEqualTo(1);
        assertThat(win.toolNames()).contains("send_sticker");
        assertThat(win.priorContext()).hasSize(20);
        assertThat(win.priorContext().getFirst().msgId()).isEqualTo(6L);
        assertThat(win.priorContext().getLast().msgId()).isEqualTo(25L);

        var t0Result = report.turns().get(0);
        assertThat(t0Result.envoyTerminalAction()).isEqualTo("send_sticker");
        assertThat(t0Result.envoyStickerId()).isEqualTo("stk_cat_1");
        assertThat(t0Result.envoyReplyToMsgId()).isEqualTo(26L);
        assertThat(t0Result.invalidStickerIdCount()).isEqualTo(1);
        assertThat(t0Result.historicalOwnerStickerId()).isEqualTo("stk_cat_1");
        assertThat(t0Result.historicalReplyToMsgId()).isEqualTo(26L);

        var t1Result = report.turns().get(1);
        assertThat(t1Result.envoyBubblesStructured()).containsExactly(
                new BubbleSummary("да)", 28L),
                new BubbleSummary("в 19", 29L));
        assertThat(t1Result.historicalOwnerBubblesStructured()).containsExactly(
                new BubbleSummary("ага)", 28L),
                new BubbleSummary("в 19:00", 29L));

        assertThat(report.styleTells().envoy().sendStickerCount()).isEqualTo(1);
        assertThat(report.styleTells().envoy().invalidStickerIdCount()).isEqualTo(1);
        assertThat(report.styleTells().envoy().replyToMsgIdCount()).isEqualTo(3);
        assertThat(report.styleTells().historicalBaseline().sendStickerCount()).isEqualTo(1);
        assertThat(report.styleTells().historicalBaseline().replyToMsgIdCount()).isEqualTo(3);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        // req0: Block 2 must have grounded Sticker library, Emoji pragmatics, Reaction pragmatics, and send_sticker tool
        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        String systemText = req0.path("messages").get(0).path("content").toString();
        assertThat(systemText)
                .contains("Emoji pragmatics:")
                .contains("Reaction pragmatics:")
                .contains("Sticker library:")
                .contains("stk_cat_1")
                .contains("Wide-eyed gray cat staring blankly");
        assertThat(req0.path("tools").toString()).contains("send_sticker");

        // req1: fail-closed error returned to model on bogus_stk
        JsonNode req1 = JSON_MAPPER.readTree(requests.get(1).getBodyAsString());
        assertThat(req1.path("messages").get(3).path("content").get(0).path("text").asString())
                .contains("active grounded Sticker library");

        // req2 (Turn 1): synthetic teacher-forced send_sticker with Gemini thought_signature sentinel +
        // <new_messages> collapsing Turn 0's delivered sticker #27 into [delivered #27] (ADR 0014 §6)
        JsonNode req2 = JSON_MAPPER.readTree(requests.get(2).getBodyAsString());
        JsonNode teacherAssistantCall = req2.path("messages").get(2).path("tool_calls").get(0);
        assertThat(teacherAssistantCall.path("function").path("name").asString()).isEqualTo("send_sticker");
        assertThat(teacherAssistantCall.path("function").path("arguments").asString())
                .contains("\"sticker_id\":\"stk_cat_1\"")
                .contains("\"reply_to_msg_id\":26");
        assertThat(teacherAssistantCall.path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("skip_thought_signature_validator");

        String newMessagesText = req2.path("messages").get(4).path("content").get(0).path("text").asString();
        assertThat(newMessagesText)
                .contains("[delivered #27]")
                .doesNotContain("envoy (proxy): (reply to #26)")
                .contains("[#28 ")
                .contains("(reply to #27) хаха точный стикер");
    }

    @Test
    void multiToolBatchHybridRetryDedupAndMixedTeacherForcingParity() throws Exception {
        long t0 = Instant.parse("2026-12-01T12:00:00Z").getEpochSecond();
        List<MessageRecord> msgs = List.of(
                // Turn 0 peer burst with chosen owner reaction, followed by mixed owner text + grounded sticker
                new MessageRecord(
                        808L, 1L, 808L, false, "peer", "пойдём в кино?", null, null, null, t0,
                        null, null, List.of(new MessageReaction("👍", 1, true)), t0),
                msg(808L, 2L, true, "human", "отлично", null, null, t0 + 10),
                new MessageRecord(
                        808L, 3L, 1L, true, "human", "", "sticker",
                        new MediaMetadata(null, null, "image/webp", "😸", 4200L, "stk_cat_1", "cats", false),
                        null, t0 + 15, null, null, List.of(), t0 + 15),
                // Turn 1 peer burst
                msg(808L, 4L, false, "peer", "в 20:00 ок?", null, null, t0 + 60),
                msg(808L, 5L, true, "human", "да, до встречи", null, null, t0 + 70));

        ContactHistory contact = new ContactHistory(
                808L, "Mira", "mira", List.of("friend"), null, msgs, Map.of());
        ChatPragmaticsProfile pragmatics = new ChatPragmaticsProfile(
                808L,
                "[{\"sticker_id\":\"stk_cat_1\",\"sticker_set_name\":\"cats\",\"sticker_emoji\":\"😸\",\"animated\":false,\"owner_send_count\":5,\"when_to_use\":\"happy agreement\",\"tone\":\"playful\",\"disabled\":false}]",
                "[{\"emoji\":\"🔥\",\"owner_send_count\":3,\"meaning_and_register\":\"hype\"}]",
                "[{\"emoji\":\"👍\",\"owner_reaction_count\":5,\"when_to_use\":\"quick approval\"}]",
                "ready", 5, 3L, "curator-model", Instant.ofEpochSecond(t0), false, Instant.ofEpochSecond(t0));
        ReplayDataset dataset = new ReplayDataset(
                List.of(contact),
                msgs.size(),
                List.of(),
                Map.of(),
                Map.of(808L, pragmatics),
                Map.of(),
                Map.of("stk_cat_1", "Smiling cat giving thumbs up"),
                null);

        // Turn 0 Round 1: valid prefix [send_reaction, send_message] + invalid trailing send_sticker ("bad_stk")
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-batch")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                        {
                          "id": "r0",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [
                                {
                                  "id": "b1_react",
                                  "type": "function",
                                  "function": { "name": "send_reaction", "arguments": "{\\"msg_id\\":1,\\"emoji\\":\\"🔥\\"}" }
                                },
                                {
                                  "id": "b1_msg",
                                  "type": "function",
                                  "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"погнали!\\"}]}" }
                                },
                                {
                                  "id": "b1_bad_stk",
                                  "type": "function",
                                  "function": { "name": "send_sticker", "arguments": "{\\"sticker_id\\":\\"bad_stk\\"}" }
                                }
                              ]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 300, "completion_tokens": 20 }
                        }
                        """))
                .willSetStateTo("turn0_retry"));

        // Turn 0 Round 2: model repeats [send_reaction, send_message] (strict-prefix dedup) + corrected send_sticker
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-batch")
                .whenScenarioStateIs("turn0_retry")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                        {
                          "id": "r1",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [
                                {
                                  "id": "b2_react",
                                  "type": "function",
                                  "function": { "name": "send_reaction", "arguments": "{\\"msg_id\\":1,\\"emoji\\":\\"🔥\\"}" }
                                },
                                {
                                  "id": "b2_msg",
                                  "type": "function",
                                  "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"погнали!\\"}]}" }
                                },
                                {
                                  "id": "b2_good_stk",
                                  "type": "function",
                                  "function": { "name": "send_sticker", "arguments": "{\\"sticker_id\\":\\"stk_cat_1\\"}" }
                                }
                              ]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 360, "completion_tokens": 22 }
                        }
                        """))
                .willSetStateTo("turn1"));

        // Turn 1: single send_message
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("eval-batch")
                .whenScenarioStateIs("turn1")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                        {
                          "id": "r2",
                          "model": "google/gemini-4-hydrogen",
                          "choices": [{
                            "message": {
                              "role": "assistant",
                              "content": null,
                              "tool_calls": [{
                                "id": "t1_msg",
                                "type": "function",
                                "function": { "name": "send_message", "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ок в 20:00\\"}]}" }
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": { "prompt_tokens": 420, "completion_tokens": 14 }
                        }
                        """)));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = EvalFixtures.evalConfig(
                ZoneId.of("+03:00"),
                1,
                2,
                60,
                42L,
                "openrouter:google/gemini-4-hydrogen",
                null,
                false,
                StyleProfileSource.empty(),
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml");

        ReplayReport report = evaluator.evaluate(dataset, config);

        assertThat(report.turns()).hasSize(2);
        var turn0 = report.turns().get(0);
        assertThat(turn0.envoyTerminalAction()).isEqualTo("write_batch");
        assertThat(turn0.envoyExecutedActions())
                .containsExactly("send_reaction", "send_message", "send_sticker");
        // Strict-prefix dedup must NOT duplicate bubbles, reactions, or stickers across retry rounds
        assertThat(turn0.envoyBubbles()).containsExactly("погнали!");
        assertThat(turn0.envoyReactions()).containsExactly("🔥");
        assertThat(turn0.envoyStickerIds()).containsExactly("stk_cat_1");
        assertThat(turn0.envoyReactionEmoji()).isEqualTo("🔥");
        assertThat(turn0.envoyStickerId()).isEqualTo("stk_cat_1");
        assertThat(turn0.invalidStickerIdCount()).isEqualTo(1);
        assertThat(turn0.toolRounds()).isEqualTo(2);

        // StyleTellAnalyzer must independently score all three modalities on Turn 0 + Turn 1's send_message
        assertThat(report.styleTells().envoy().replyTurns()).isEqualTo(2);
        assertThat(report.styleTells().envoy().totalBubbles()).isEqualTo(2);
        assertThat(report.styleTells().envoy().sendReactionCount()).isEqualTo(1);
        assertThat(report.styleTells().envoy().sendStickerCount()).isEqualTo(1);
        assertThat(report.styleTells().envoy().invalidStickerIdCount()).isEqualTo(1);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        // Turn 0 must NOT leak or synthesize msg #1's future chosen == true owner reaction before Turn 0 is evaluated
        JsonNode req0 = JSON_MAPPER.readTree(requests.get(0).getBodyAsString());
        assertThat(req0.path("messages").toString())
                .doesNotContain("\"name\":\"send_reaction\"")
                .doesNotContain("(owner)");

        // Verify Round 2 received earlier_calls_already_queued error for bad_stk
        JsonNode req1Msgs = JSON_MAPPER.readTree(requests.get(1).getBodyAsString()).path("messages");
        JsonNode badStkToolResult = req1Msgs.get(req1Msgs.size() - 2);
        assertThat(badStkToolResult.path("content").get(0).path("text").asString())
                .contains("\"earlier_calls_already_queued\":true")
                .contains("active grounded Sticker library");

        // Verify Turn 1 received teacher-forced multi-tool ASSISTANT batch [send_reaction, send_message, send_sticker]
        JsonNode req2Msgs = JSON_MAPPER.readTree(requests.get(2).getBodyAsString()).path("messages");
        JsonNode teacherAssistant = null;
        for (JsonNode m : req2Msgs) {
            if ("assistant".equals(m.path("role").asString())
                    && m.path("tool_calls").isArray()
                    && !m.path("tool_calls").isEmpty()
                    && m.path("tool_calls").get(0).path("id").asString().startsWith("hist_turn_0_")) {
                teacherAssistant = m;
                break;
            }
        }
        assertThat(teacherAssistant).isNotNull();
        JsonNode teacherCalls = teacherAssistant.path("tool_calls");
        assertThat(teacherCalls).hasSize(3);
        assertThat(teacherCalls.get(0).path("function").path("name").asString()).isEqualTo("send_reaction");
        assertThat(teacherCalls.get(1).path("function").path("name").asString()).isEqualTo("send_message");
        assertThat(teacherCalls.get(2).path("function").path("name").asString()).isEqualTo("send_sticker");

        // Verify teacher-forced <new_messages> delivered #2 & #3 and tagged tool results with explicit origins
        assertThat(req2Msgs.get(req2Msgs.size() - 2).path("content").get(0).path("text").asString())
                .contains("[delivered #2, #3]");
        assertThat(req1Msgs.get(req1Msgs.size() - 4).path("content").asString())
                .contains("\"origin\":\"envoy (proxy)\"");
        assertThat(req2Msgs.get(3).path("content").asString())
                .contains("\"origin\":\"owner (human)\"");
    }

    @Test
    void stripsFutureChosenReactionsOnEvaluatedPeerBurstsInColdStartAndAdvanceTeacherForcedBlock3()
            throws Exception {
        long t0 = Instant.parse("2026-12-01T13:00:00Z").getEpochSecond();
        List<MessageRecord> msgs = List.of(
                // Prior session context (>60m earlier): prior peer msg keeps its chosen == true owner reaction
                new MessageRecord(
                        909L, 1L, 909L, false, "peer", "привет из прошлого", null, null, null, t0 - 7200L,
                        null, null, List.of(new MessageReaction("❤️", 1, true)), t0 - 7200L),
                msg(909L, 2L, true, "human", "привет!", null, null, t0 - 7180L),
                // Window Turn 0: peer #10 has owner-only 👍, shared owner+peer 🔥(count=2), and peer-only 😂
                new MessageRecord(
                        909L, 10L, 909L, false, "peer", "первый вопрос", null, null, null, t0,
                        null, null,
                        List.of(
                                new MessageReaction("👍", 1, true),
                                new MessageReaction("🔥", 2, true),
                                new MessageReaction("😂", 1, false)),
                        t0),
                msg(909L, 11L, true, "human", "ответ 0", null, null, t0 + 10L),
                // Window Turn 1: peer #12 has owner-only 👏, shared owner+peer 🎉(count=2), and peer-only 😮
                new MessageRecord(
                        909L, 12L, 909L, false, "peer", "второй вопрос", null, null, null, t0 + 60L,
                        null, null,
                        List.of(
                                new MessageReaction("👏", 1, true),
                                new MessageReaction("🎉", 2, true),
                                new MessageReaction("😮", 1, false)),
                        t0 + 60L),
                msg(909L, 13L, true, "human", "ответ 1", null, null, t0 + 70L),
                // Window Turn 2: peer #14 -> owner #15
                msg(909L, 14L, false, "peer", "третий вопрос", null, null, t0 + 120L),
                msg(909L, 15L, true, "human", "ответ 2", null, null, t0 + 130L));

        ReplayDataset dataset = EvalFixtures.replayDataset(
                List.of(new ContactHistory(909L, "Nina", "nina", List.of("friend"), null, msgs, Map.of())),
                msgs.size());

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "g-rxn",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "c_msg",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ок\\"}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": { "prompt_tokens": 200, "completion_tokens": 10 }
                                }
                                """)));

        HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                catalog, toolCatalog, new PromptAssembler(), promptResources, router, runnerProperties, JSON_MAPPER);
        EvalConfig config = new EvalConfig(
                ZoneId.of("+03:00"),
                1,
                3,
                60,
                42L,
                null,
                null,
                false,
                StyleProfileSource.empty(),
                "messages.db",
                null,
                null,
                "config/policies.yaml",
                PromptFormatVariant.BASELINE);

        ReplayReport report = evaluator.evaluate(dataset, config);
        assertThat(report.totalTurns()).isEqualTo(3);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(3);

        // Turn 0 (cold start): prior #1 keeps its synthetic send_reaction("❤️"),
        // while evaluated peerBurst #10 strips 👍 & owner part of 🔥, preserving 🔥(peer) and 😂(peer).
        JsonNode req0Msgs = JSON_MAPPER.readTree(requests.get(0).getBodyAsString()).path("messages");
        List<String> req0ColdReactionCalls = collectToolCallSummaries(req0Msgs, "hist_init_", "send_reaction");
        assertThat(req0ColdReactionCalls).containsExactly("1:❤️");
        String req0UserText = collectUserTexts(req0Msgs);
        assertThat(req0UserText)
                .contains("первый вопрос [reactions: 🔥 (peer), 😂 (peer)]")
                .doesNotContain("👍")
                .doesNotContain("(owner+peer)");

        // Turn 1 (after advanceTeacherForcedBlock3): Turn 0 authentic owner reactions on #10 (👍, 🔥) are restored,
        // while Turn 1's peerBurst #12 in <new_messages> strips 👏 & owner part of 🎉, preserving 🎉(peer) and 😮(peer).
        JsonNode req1Msgs = JSON_MAPPER.readTree(requests.get(1).getBodyAsString()).path("messages");
        List<String> turn0TeacherReactions = collectToolCallSummaries(req1Msgs, "hist_turn_0_", "send_reaction");
        assertThat(turn0TeacherReactions).containsExactly("10:👍", "10:🔥");
        String req1NewMessages = req1Msgs.get(req1Msgs.size() - 2).path("content").get(0).path("text").asString();
        assertThat(req1NewMessages)
                .contains("<new_messages>")
                .contains("второй вопрос [reactions: 🎉 (peer), 😮 (peer)]")
                .doesNotContain("👏")
                .doesNotContain("(owner+peer)");

        // Turn 2 (after advanceTeacherForcedBlock3): Turn 1 authentic owner reactions on #12 (👏, 🎉) are restored.
        JsonNode req2Msgs = JSON_MAPPER.readTree(requests.get(2).getBodyAsString()).path("messages");
        List<String> turn1TeacherReactions = collectToolCallSummaries(req2Msgs, "hist_turn_1_", "send_reaction");
        assertThat(turn1TeacherReactions).containsExactly("12:👏", "12:🎉");
    }

    @Test
    void stripsFutureChosenReactionsInFlatColdStartWhilePreservingPriorAndPeerReactions() throws Exception {
        long t0 = Instant.parse("2026-12-01T13:30:00Z").getEpochSecond();
        List<MessageRecord> msgs = List.of(
                new MessageRecord(
                        910L, 1L, 910L, false, "peer", "раннее сообщение", null, null, null, t0 - 7200L,
                        null, null, List.of(new MessageReaction("❤️", 1, true)), t0 - 7200L),
                msg(910L, 2L, true, "human", "ок", null, null, t0 - 7180L),
                new MessageRecord(
                        910L, 10L, 910L, false, "peer", "текущий вопрос", null, null, null, t0,
                        null, null,
                        List.of(
                                new MessageReaction("👍", 1, true),
                                new MessageReaction("🔥", 2, true),
                                new MessageReaction("😂", 1, false)),
                        t0),
                msg(910L, 11L, true, "human", "ответ 0", null, null, t0 + 10L),
                new MessageRecord(
                        910L, 12L, 910L, false, "peer", "следующий вопрос", null, null, null, t0 + 60L,
                        null, null,
                        List.of(
                                new MessageReaction("👏", 1, true),
                                new MessageReaction("🎉", 2, true),
                                new MessageReaction("😮", 1, false)),
                        t0 + 60L),
                msg(910L, 13L, true, "human", "ответ 1", null, null, t0 + 70L));

        ReplayDataset dataset = EvalFixtures.replayDataset(
                List.of(new ContactHistory(910L, "Oleg", "oleg", List.of("friend"), null, msgs, Map.of())),
                msgs.size());

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "g-flat",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "c_msg",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"понял\\"}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": { "prompt_tokens": 200, "completion_tokens": 10 }
                                }
                                """)));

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
                StyleProfileSource.empty(),
                "messages.db",
                null,
                null,
                "config/policies.yaml",
                PromptFormatVariant.FLAT_COLD_START);

        ReplayReport report = evaluator.evaluate(dataset, config);
        assertThat(report.totalTurns()).isEqualTo(2);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(2);

        JsonNode req0Msgs = JSON_MAPPER.readTree(requests.get(0).getBodyAsString()).path("messages");
        String coldHistory = req0Msgs.get(1).path("content").get(0).path("text").asString();
        assertThat(coldHistory)
                .contains("раннее сообщение [reactions: ❤️ (owner)]")
                .contains("текущий вопрос [reactions: 🔥 (peer), 😂 (peer)]")
                .doesNotContain("👍")
                .doesNotContain("текущий вопрос [reactions: 👍")
                .doesNotContain("(owner+peer)");

        JsonNode req1Msgs = JSON_MAPPER.readTree(requests.get(1).getBodyAsString()).path("messages");
        assertThat(collectToolCallSummaries(req1Msgs, "hist_turn_0_", "send_reaction"))
                .containsExactly("10:👍", "10:🔥");
        String newMessages = req1Msgs.get(req1Msgs.size() - 2).path("content").get(0).path("text").asString();
        assertThat(newMessages)
                .contains("следующий вопрос [reactions: 🎉 (peer), 😮 (peer)]")
                .doesNotContain("👏")
                .doesNotContain("(owner+peer)");
    }

    @Test
    void midTurnReadChatStripsFutureChosenReactionsOnCurrentPeerBurstWhilePreservingPriorAndPeer()
            throws Exception {
        long t0 = Instant.parse("2026-12-01T14:00:00Z").getEpochSecond();
        List<MessageRecord> msgs = List.of(
                new MessageRecord(
                        911L, 1L, 911L, false, "peer", "привет из прошлого", null, null, null, t0 - 7200L,
                        null, null, List.of(new MessageReaction("❤️", 1, true)), t0 - 7200L),
                msg(911L, 2L, true, "human", "привет!", null, null, t0 - 7180L),
                new MessageRecord(
                        911L, 10L, 911L, false, "peer", "первый вопрос", null, null, null, t0,
                        null, null,
                        List.of(
                                new MessageReaction("👍", 1, true),
                                new MessageReaction("🔥", 2, true),
                                new MessageReaction("😂", 1, false)),
                        t0),
                msg(911L, 11L, true, "human", "ответ 0", null, null, t0 + 10L),
                new MessageRecord(
                        911L, 12L, 911L, false, "peer", "второй вопрос", null, null, null, t0 + 60L,
                        null, null,
                        List.of(
                                new MessageReaction("👏", 1, true),
                                new MessageReaction("🎉", 2, true),
                                new MessageReaction("😮", 1, false)),
                        t0 + 60L),
                msg(911L, 13L, true, "human", "ответ 1", null, null, t0 + 70L));

        ReplayDataset dataset = EvalFixtures.replayDataset(
                List.of(new ContactHistory(911L, "Vera", "vera", List.of("friend"), null, msgs, Map.of())),
                msgs.size());

        String readChatToolResp = """
                {
                  "id": "g-rc",
                  "model": "moonshotai/kimi-k3.1-pro",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [{
                        "id": "c_read",
                        "type": "function",
                        "function": {
                          "name": "read_chat",
                          "arguments": "{\\"limit\\":10}"
                        }
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": { "prompt_tokens": 200, "completion_tokens": 10 }
                }
                """;
        String sendMsgResp = """
                {
                  "id": "g-send",
                  "model": "moonshotai/kimi-k3.1-pro",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "content": null,
                      "tool_calls": [{
                        "id": "c_send",
                        "type": "function",
                        "function": {
                          "name": "send_message",
                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ок\\"}]}"
                        }
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": { "prompt_tokens": 210, "completion_tokens": 10 }
                }
                """;

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("mid-turn-read-chat-reactions")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(readChatToolResp))
                .willSetStateTo("turn0-round2"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("mid-turn-read-chat-reactions")
                .whenScenarioStateIs("turn0-round2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(sendMsgResp))
                .willSetStateTo("turn1-round1"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("mid-turn-read-chat-reactions")
                .whenScenarioStateIs("turn1-round1")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(readChatToolResp))
                .willSetStateTo("turn1-round2"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("mid-turn-read-chat-reactions")
                .whenScenarioStateIs("turn1-round2")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(sendMsgResp)));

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
                StyleProfileSource.empty(),
                "messages.db",
                null,
                null,
                "config/policies.yaml",
                PromptFormatVariant.BASELINE);

        ReplayReport report = evaluator.evaluate(dataset, config);
        assertThat(report.totalTurns()).isEqualTo(2);

        List<LoggedRequest> requests = wireMock.findAll(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        assertThat(requests).hasSize(4);

        // Turn 0 Round 2: <read_chat_result> must preserve prior #1's ❤️ (owner),
        // while stripping future 👍 & owner half of 🔥 on current Turn 0 peerBurst #10.
        JsonNode t0r2Msgs = JSON_MAPPER.readTree(requests.get(1).getBodyAsString()).path("messages");
        String t0ReadChatResult = t0r2Msgs.get(t0r2Msgs.size() - 2).path("content").get(0).path("text").asString();
        assertThat(t0ReadChatResult)
                .contains("<read_chat_result")
                .contains("привет из прошлого [reactions: ❤️ (owner)]")
                .contains("первый вопрос [reactions: 🔥 (peer), 😂 (peer)]")
                .doesNotContain("👍")
                .doesNotContain("(owner+peer)")
                .doesNotContain("второй вопрос");

        // Turn 1 Round 2: <read_chat_result> must preserve prior Turn 0 #10's restored 👍 (owner) & 🔥x2 (owner+peer),
        // while stripping future 👏 & owner half of 🎉 on current Turn 1 peerBurst #12.
        JsonNode t1r2Msgs = JSON_MAPPER.readTree(requests.get(3).getBodyAsString()).path("messages");
        String t1ReadChatResult = t1r2Msgs.get(t1r2Msgs.size() - 2).path("content").get(0).path("text").asString();
        assertThat(t1ReadChatResult)
                .contains("<read_chat_result")
                .contains("привет из прошлого [reactions: ❤️ (owner)]")
                .contains("первый вопрос [reactions: 👍 (owner), 🔥x2 (owner+peer), 😂 (peer)]")
                .contains("второй вопрос [reactions: 🎉 (peer), 😮 (peer)]")
                .doesNotContain("👏")
                .doesNotContain("второй вопрос [reactions: 👏")
                .doesNotContain("🎉x2");
    }

    private static List<String> collectToolCallSummaries(
            JsonNode messages, String idPrefix, String toolName) throws Exception {
        List<String> summaries = new ArrayList<>();
        for (JsonNode m : messages) {
            if ("assistant".equals(m.path("role").asString()) && m.path("tool_calls").isArray()) {
                for (JsonNode tc : m.path("tool_calls")) {
                    String id = tc.path("id").asString();
                    String fn = tc.path("function").path("name").asString();
                    if (id.startsWith(idPrefix) && toolName.equals(fn)) {
                        JsonNode args = JSON_MAPPER.readTree(tc.path("function").path("arguments").asString());
                        summaries.add(args.path("msg_id").asLong() + ":" + args.path("emoji").asString());
                    }
                }
            }
        }
        return summaries;
    }

    private static String collectUserTexts(JsonNode messages) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : messages) {
            if ("user".equals(m.path("role").asString())) {
                JsonNode content = m.path("content");
                if (content.isArray()) {
                    for (JsonNode part : content) {
                        sb.append(part.path("text").asString()).append('\n');
                    }
                } else {
                    sb.append(content.asString()).append('\n');
                }
            }
        }
        return sb.toString();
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
