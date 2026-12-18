package com.impatient0.envoy.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.testsupport.LlmFixtures;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LlmWireAdaptersWireMockTest {

    private static final JsonMapper JSON_MAPPER = LlmConfiguration.deterministicJsonMapper();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private LlmProperties properties;
    private LlmRouter router;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        properties = new LlmProperties();
        properties.setDefaultProvider("openrouter");
        properties.setConnectTimeout(Duration.ofSeconds(5));
        properties.setRequestTimeout(Duration.ofSeconds(10));

        properties.getProviders().put("openrouter", provider(LlmPreset.OPENROUTER, wireMock.baseUrl() + "/openrouter/v1", "or-secret-key"));
        properties.getProviders().get("openrouter").setAppTitle("Envoy");
        properties.getProviders().get("openrouter").setAppReferer("https://envoy.local");

        properties.getProviders().put("aitunnel", provider(LlmPreset.AITUNNEL, wireMock.baseUrl() + "/aitunnel/v1", "at-secret-key"));
        properties.getProviders().put("moonshot", provider(LlmPreset.MOONSHOT, wireMock.baseUrl() + "/moonshot/v1", "ms-secret-key"));
        properties.getProviders().put("google", provider(LlmPreset.GOOGLE, wireMock.baseUrl() + "/google/v1beta/openai", "gg-secret-key"));
        properties.getProviders().put("anthropic", provider(LlmPreset.ANTHROPIC, wireMock.baseUrl() + "/anthropic", "an-secret-key"));

        LlmProperties.ModelRouteConfig kimiRoute = new LlmProperties.ModelRouteConfig();
        kimiRoute.setProvider("openrouter");
        kimiRoute.setOpenrouterProvider(new OpenRouterProviderRouting(
                List.of("wafer", "relace"), List.of(), List.of(), true, null, null, null));
        properties.getModelRoutes().put("moonshotai/kimi-k3.1-pro", kimiRoute);

        router = LlmFixtures.router(properties, Duration.ofSeconds(10));
    }

    @Test
    void openRouterSendsSessionIdCacheControlProviderPinningAndParsesToolCalls() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_1",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"text\\":[\\"hey!\\",\\"all good\\"]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 1200,
                                    "completion_tokens": 25,
                                    "cache_creation_input_tokens": 1000,
                                    "cache_read_input_tokens": 0
                                  }
                                }
                                """)));

        LlmResponse response = router.complete(sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW));

        assertThat(response.id()).isEqualTo("gen-or-1");
        assertThat(response.toolCalls()).hasSize(1);
        assertThat(response.toolCalls().getFirst().name()).isEqualTo("send_message");
        assertThat(response.toolCalls().getFirst().arguments().get("text")).isEqualTo(List.of("hey!", "all good"));
        assertThat(response.usage().inputTokens()).isEqualTo(200);
        assertThat(response.usage().cacheCreationInputTokens()).isEqualTo(1000);
        assertThat(response.usage().totalInputTokens()).isEqualTo(1200);
        assertThat(response.usage().costUsd()).isNull();
        assertThat(response.usage().reasoningTokens()).isZero();

        wireMock.verify(postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer or-secret-key"))
                .withHeader("X-Title", equalTo("Envoy"))
                .withHeader("HTTP-Referer", equalTo("https://envoy.local"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg-chat-42")))
                .withRequestBody(matchingJsonPath("$.prompt_cache_key", equalTo("tg-chat-42")))
                .withRequestBody(matchingJsonPath("$.reasoning.effort", equalTo("low")))
                .withRequestBody(matchingJsonPath("$.provider.order[0]", equalTo("wafer")))
                .withRequestBody(matchingJsonPath("$.provider.order[1]", equalTo("relace")))
                .withRequestBody(matchingJsonPath("$.provider.allow_fallbacks", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.messages[0].content[0].cache_control.ttl", equalTo("5m")))
                .withRequestBody(matchingJsonPath("$.messages[0].content[1].cache_control.ttl", equalTo("5m")))
                .withRequestBody(matchingJsonPath("$.messages[1].content[0].cache_control.ttl", equalTo("5m"))));

        // OpenRouter omits top-level reasoning_effort; Block 4 trailing user message remains uncached in typed array form.
        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(rawReq);
        assertThat(root.has("reasoning_effort")).isFalse();
        JsonNode block4Content = root.get("messages").get(2).get("content");
        assertThat(block4Content.isArray()).isTrue();
        assertThat(block4Content).hasSize(1);
        assertThat(block4Content.get(0).get("type").asString()).isEqualTo("text");
        assertThat(block4Content.get(0).has("cache_control")).isFalse();
    }

    @Test
    void aiTunnelSendsSessionIdBodyAndHeaderAndParsesCostRub() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/aitunnel/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "at-1",
                                  "model": "claude-sonnet-5.5",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "tool_calls": [{
                                        "id": "call_noop",
                                        "type": "function",
                                        "function": { "name": "noop", "arguments": "{\\"reason\\":\\"done\\"}" }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 2500,
                                    "completion_tokens": 18,
                                    "cache_creation_input_tokens": 0,
                                    "cache_read_input_tokens": 2100,
                                    "cost_rub": 1.42
                                  }
                                }
                                """)));

        LlmResponse response = router.complete(sampleRequest("aitunnel:claude-sonnet-5.5", CacheTtl.ONE_HOUR, ReasoningEffort.MEDIUM));

        assertThat(response.usage().inputTokens()).isEqualTo(400);
        assertThat(response.usage().cacheReadInputTokens()).isEqualTo(2100);
        assertThat(response.usage().totalInputTokens()).isEqualTo(2500);
        assertThat(response.usage().costRub()).isEqualTo(1.42);
        assertThat(response.toolCalls().getFirst().name()).isEqualTo("noop");

        wireMock.verify(postRequestedFor(urlEqualTo("/aitunnel/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer at-secret-key"))
                .withHeader("x-session-id", equalTo("tg-chat-42"))
                .withRequestBody(matchingJsonPath("$.session_id", equalTo("tg-chat-42")))
                .withRequestBody(matchingJsonPath("$.prompt_cache_key", equalTo("tg-chat-42")))
                .withRequestBody(matchingJsonPath("$.reasoning_effort", equalTo("medium")))
                .withRequestBody(matchingJsonPath("$.messages[0].content[0].cache_control.ttl", equalTo("1h"))));
    }

    @Test
    void moonshotDirectUsesPromptCacheKeyOmitsCacheControlMapsEffortAndPreservesReasoningContent() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/moonshot/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "ms-1",
                                  "model": "kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "reasoning_content": "checking style profile",
                                      "tool_calls": [{
                                        "id": "call_r",
                                        "type": "function",
                                        "function": { "name": "send_reaction", "arguments": "{\\"msg_id\\":10,\\"emoji\\":\\"👍\\"}" }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 900,
                                    "completion_tokens": 30,
                                    "prompt_tokens_details": { "cached_tokens": 750 }
                                  }
                                }
                                """)));

        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "moonshot:kimi-k3.1-pro",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.MEDIUM,
                sampleTools(),
                List.of(new PromptBlock("Block 1", true), new PromptBlock("Block 2", true)),
                List.of(
                        LlmMessage.userText("Initial history").withCacheBreakpoint(true),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(LlmFixtures.toolUse("c0", "search_chat_history", Map.of("query", "rent"))),
                                false,
                                "prior chain of thought", List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart("c0", "search_chat_history", "{\"matches\":[]}", false)),
                                false,
                                null, List.of()),
                        LlmMessage.userText("<turn_state>now</turn_state>")),
                1024);

        LlmResponse response = router.complete(req);

        assertThat(response.reasoningContent()).isEqualTo("checking style profile");
        assertThat(response.usage().inputTokens()).isEqualTo(150);
        assertThat(response.usage().cacheReadInputTokens()).isEqualTo(750);
        assertThat(response.usage().totalInputTokens()).isEqualTo(900);

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        assertThat(rawReq).doesNotContain("cache_control");
        assertThat(rawReq).doesNotContain("\"session_id\"");
        wireMock.verify(postRequestedFor(urlEqualTo("/moonshot/v1/chat/completions"))
                .withHeader("x-session-id", absent())
                .withRequestBody(matchingJsonPath("$.prompt_cache_key", equalTo("tg-chat-42")))
                .withRequestBody(matchingJsonPath("$.reasoning_effort", equalTo("high")))
                .withRequestBody(matchingJsonPath("$.messages[2].reasoning_content", equalTo("prior chain of thought"))));
    }

    @Test
    void googlePresetUsesImplicitCachingWithoutCacheControlOrSessionId() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/google/v1beta/models/gemini-3.8-flash:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "gem-1",
                                  "modelVersion": "gemini-3.8-flash",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [{
                                        "functionCall": { "name": "noop", "args": {} },
                                        "thoughtSignature": "sig_g1"
                                      }]
                                    },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": {
                                    "promptTokenCount": 4500,
                                    "candidatesTokenCount": 12,
                                    "cachedContentTokenCount": 4100,
                                    "thoughtsTokenCount": 33
                                  }
                                }
                                """)));

        LlmResponse response = router.complete(sampleRequest("google:gemini-3.8-flash", CacheTtl.ONE_HOUR, ReasoningEffort.LOW));

        assertThat(response.usage().inputTokens()).isEqualTo(400);
        assertThat(response.usage().cacheReadInputTokens()).isEqualTo(4100);
        assertThat(response.usage().totalInputTokens()).isEqualTo(4500);
        assertThat(response.usage().reasoningTokens()).isEqualTo(33);
        assertThat(response.toolCalls()).hasSize(1);
        assertThat(response.toolCalls().getFirst().thoughtSignature()).isEqualTo("sig_g1");
        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        assertThat(rawReq).doesNotContain("cache_control");
        assertThat(rawReq).doesNotContain("session_id");
        assertThat(rawReq).doesNotContain("prompt_cache_key");
        wireMock.verify(postRequestedFor(urlEqualTo("/google/v1beta/models/gemini-3.8-flash:generateContent"))
                .withHeader("x-goog-api-key", equalTo("gg-secret-key"))
                .withRequestBody(matchingJsonPath("$.generationConfig.thinkingConfig.thinkingLevel", equalTo("low"))));
    }

    @Test
    void anthropicNativeMessagesSetsExplicitCacheBreakpointsAndCoalescesAdjacentUserBlocks() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "msg_01abc",
                                  "model": "claude-sonnet-5-5",
                                  "stop_reason": "tool_use",
                                  "content": [
                                    {
                                      "type": "tool_use",
                                      "id": "toolu_01",
                                      "name": "send_message",
                                      "input": { "text": ["sounds good!"] }
                                    }
                                  ],
                                  "usage": {
                                    "input_tokens": 180,
                                    "output_tokens": 42,
                                    "cache_creation_input_tokens": 0,
                                    "cache_read_input_tokens": 3400
                                  }
                                }
                                """)));

        LlmResponse response = router.complete(sampleRequest("anthropic:claude-sonnet-5-5", CacheTtl.ONE_HOUR, ReasoningEffort.NONE));

        assertThat(response.id()).isEqualTo("msg_01abc");
        assertThat(response.toolCalls()).hasSize(1);
        assertThat(response.toolCalls().getFirst().name()).isEqualTo("send_message");
        assertThat(response.usage().cacheReadInputTokens()).isEqualTo(3400);
        assertThat(response.usage().costRub()).isNull();
        assertThat(response.usage().costUsd()).isNull();
        assertThat(response.usage().reasoningTokens()).isZero();

        wireMock.verify(postRequestedFor(urlEqualTo("/anthropic/v1/messages"))
                .withHeader("x-api-key", equalTo("an-secret-key"))
                .withHeader("anthropic-version", equalTo("2023-06-01"))
                .withRequestBody(matchingJsonPath("$.system[0].cache_control.ttl", equalTo("1h")))
                .withRequestBody(matchingJsonPath("$.system[1].cache_control.ttl", equalTo("1h")))
                .withRequestBody(matchingJsonPath("$.tools[0].input_schema.type", equalTo("object"))));

        // Block 3 user message (cached) + Block 4 user suffix (uncached) coalesce into one Anthropic user turn with 2 blocks.
        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(rawReq);
        assertThat(root.get("messages")).hasSize(1);
        JsonNode userBlocks = root.get("messages").get(0).get("content");
        assertThat(userBlocks).hasSize(2);
        assertThat(userBlocks.get(0).has("cache_control")).isTrue();
        assertThat(userBlocks.get(0).get("cache_control").get("ttl").asString()).isEqualTo("1h");
        assertThat(userBlocks.get(1).has("cache_control")).isFalse();
    }

    @Test
    void surfacesHttpErrorWithoutLeakingApiKey() {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse().withStatus(429).withBody("{\"error\":\"rate limited\"}")));

        assertThatThrownBy(() -> router.complete(sampleRequest("anthropic/claude-sonnet-5.5", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.statusCode()).isEqualTo(429);
                    assertThat(llmEx.retryable()).isTrue();
                    assertThat(llmEx.getMessage()).doesNotContain("or-secret-key");
                });
    }

    @Test
    void openAiCompatSerializesImageAndAudioPartsInOrderWithCacheControlOnFinalBlock() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-mm-1",
                                  "model": "google/gemini-3-flash",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "looks great" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": { "prompt_tokens": 300, "completion_tokens": 5 }
                                }
                                """)));

        LlmMessage cachedMultimodal = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("Check this photo and voice note"),
                        new LlmContentPart.ImagePart("image/jpeg", "AQID"),
                        new LlmContentPart.AudioPart("ogg", "BAUG")),
                true,
                null, List.of());
        LlmMessage uncachedImageOnly = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(new LlmContentPart.ImagePart("image/png", "BwgJ")),
                false,
                null, List.of());

        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google/gemini-3-flash",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Block 1", true)),
                List.of(cachedMultimodal, uncachedImageOnly),
                512);

        LlmResponse resp = router.complete(req);
        assertThat(resp.textContent()).isEqualTo("looks great");

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(rawReq);
        JsonNode msg1Content = root.get("messages").get(1).get("content");
        assertThat(msg1Content.isArray()).isTrue();
        assertThat(msg1Content).hasSize(3);
        assertThat(msg1Content.get(0).get("type").asString()).isEqualTo("text");
        assertThat(msg1Content.get(0).get("text").asString()).isEqualTo("Check this photo and voice note");
        assertThat(msg1Content.get(0).has("cache_control")).isFalse();

        assertThat(msg1Content.get(1).get("type").asString()).isEqualTo("image_url");
        assertThat(msg1Content.get(1).get("image_url").get("url").asString()).isEqualTo("data:image/jpeg;base64,AQID");
        assertThat(msg1Content.get(1).has("cache_control")).isFalse();

        assertThat(msg1Content.get(2).get("type").asString()).isEqualTo("input_audio");
        assertThat(msg1Content.get(2).get("input_audio").get("data").asString()).isEqualTo("BAUG");
        assertThat(msg1Content.get(2).get("input_audio").get("format").asString()).isEqualTo("ogg");
        assertThat(msg1Content.get(2).get("cache_control").get("type").asString()).isEqualTo("ephemeral");
        assertThat(msg1Content.get(2).get("cache_control").get("ttl").asString()).isEqualTo("5m");

        JsonNode msg2Content = root.get("messages").get(2).get("content");
        assertThat(msg2Content.isArray()).isTrue();
        assertThat(msg2Content).hasSize(1);
        assertThat(msg2Content.get(0).get("type").asString()).isEqualTo("image_url");
        assertThat(msg2Content.get(0).get("image_url").get("url").asString()).isEqualTo("data:image/png;base64,BwgJ");
        assertThat(msg2Content.get(0).has("cache_control")).isFalse();
    }

    @Test
    void googlePresetSerializesMultimodalBlocksWithoutCacheControl() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/google/v1beta/models/gemini-3-flash:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "gem-mm",
                                  "modelVersion": "gemini-3-flash",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [{ "text": "heard" }]
                                    },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": { "promptTokenCount": 120, "candidatesTokenCount": 3 }
                                }
                                """)));

        LlmMessage audioTurn = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("Transcribe"),
                        new LlmContentPart.AudioPart("wav", "UklGRg==")),
                true,
                null, List.of());

        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-3-flash",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("System", true)),
                List.of(audioTurn),
                256);

        LlmResponse resp = router.complete(req);
        assertThat(resp.textContent()).isEqualTo("heard");

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        assertThat(rawReq).doesNotContain("cache_control");
        JsonNode root = JSON_MAPPER.readTree(rawReq);
        JsonNode parts = root.get("contents").get(0).get("parts");
        assertThat(parts.isArray()).isTrue();
        assertThat(parts.get(0).get("text").asString()).isEqualTo("Transcribe");
        assertThat(parts.get(1).get("inlineData").get("mimeType").asString()).isEqualTo("audio/wav");
        assertThat(parts.get(1).get("inlineData").get("data").asString()).isEqualTo("UklGRg==");
    }

    @Test
    void anthropicSerializesImagePartWithCacheControlAndRejectsAudioPartNonRetryably() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "msg_img",
                                  "model": "claude-sonnet-5-5",
                                  "stop_reason": "end_turn",
                                  "content": [{ "type": "text", "text": "nice pic" }],
                                  "usage": { "input_tokens": 200, "output_tokens": 10 }
                                }
                                """)));

        LlmMessage imageTurn = new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("Look at this"),
                        new LlmContentPart.ImagePart("image/webp", "UklGRg==")),
                true,
                null, List.of());

        LlmRequest imgReq = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "anthropic:claude-sonnet-5-5",
                CacheTtl.ONE_HOUR,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Rules", true)),
                List.of(imageTurn),
                512);

        LlmResponse resp = router.complete(imgReq);
        assertThat(resp.textContent()).isEqualTo("nice pic");

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(rawReq);
        JsonNode blocks = root.get("messages").get(0).get("content");
        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0).get("type").asString()).isEqualTo("text");
        assertThat(blocks.get(0).has("cache_control")).isFalse();
        assertThat(blocks.get(1).get("type").asString()).isEqualTo("image");
        assertThat(blocks.get(1).get("source").get("type").asString()).isEqualTo("base64");
        assertThat(blocks.get(1).get("source").get("media_type").asString()).isEqualTo("image/webp");
        assertThat(blocks.get(1).get("source").get("data").asString()).isEqualTo("UklGRg==");
        assertThat(blocks.get(1).get("cache_control").get("ttl").asString()).isEqualTo("1h");

        wireMock.resetRequests();
        LlmRequest audioReq = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "anthropic:claude-sonnet-5-5",
                CacheTtl.ONE_HOUR,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Rules", true)),
                List.of(new LlmMessage(
                        LlmMessage.Role.USER,
                        List.of(new LlmContentPart.AudioPart("mp3", "SUQz")),
                        false,
                        null, List.of())),
                512);

        assertThatThrownBy(() -> router.complete(audioReq))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.retryable()).isFalse();
                    assertThat(llmEx.provider()).isEqualTo("anthropic");
                    assertThat(llmEx.getMessage()).contains("AudioPart");
                });
        wireMock.verify(0, postRequestedFor(urlEqualTo("/anthropic/v1/messages")));
    }

    @Test
    void validatesMultimodalPartsAndResolvesSupportsVisionFlag() {
        assertThatThrownBy(() -> new LlmContentPart.ImagePart("  ", "AQID"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmContentPart.ImagePart("image/jpeg", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmContentPart.AudioPart(null, "AQID"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmContentPart.AudioPart("ogg", " "))
                .isInstanceOf(IllegalArgumentException.class);

        LlmContentPart.ImagePart img = new LlmContentPart.ImagePart(" IMAGE/JPEG ", " AQID ");
        assertThat(img.mimeType()).isEqualTo("image/jpeg");
        assertThat(img.base64Data()).isEqualTo("AQID");

        LlmContentPart.AudioPart audio = new LlmContentPart.AudioPart(" OGG ", " BAUG ");
        assertThat(audio.format()).isEqualTo("ogg");
        assertThat(audio.base64Data()).isEqualTo("BAUG");

        assertThat(router.resolveRoute("moonshotai/kimi-k3.1-pro").supportsVision()).isTrue();
        assertThat(router.resolveRoute("google:gemini-3-flash").supportsVision()).isTrue();

        LlmProperties.ModelRouteConfig textOnlyRoute = new LlmProperties.ModelRouteConfig();
        textOnlyRoute.setProvider("openrouter");
        textOnlyRoute.setTargetModel("deepseek/deepseek-v3");
        textOnlyRoute.setSupportsVision(false);
        properties.getModelRoutes().put("deepseek/deepseek-v3", textOnlyRoute);

        ResolvedLlmRoute resolved = router.resolveRoute("deepseek/deepseek-v3");
        assertThat(resolved.supportsVision()).isFalse();

        ResolvedLlmRoute prefixed = router.resolveRoute("openrouter:deepseek/deepseek-v3");
        assertThat(prefixed.supportsVision()).isFalse();
    }

    @Test
    void openAiClientEnforcesPerRequestTimeoutOverrideAndFallsBackToClientDefaultWhenNull() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withFixedDelay(350)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-timeout-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        OpenAiCompletionsLlmClient longDefaultClient =
                new OpenAiCompletionsLlmClient(http, JSON_MAPPER, Duration.ofSeconds(5));
        ResolvedLlmRoute route = router.resolveRoute("moonshotai/kimi-k3.1-pro");

        LlmRequest shortOverride = withRequestTimeout(
                sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE),
                Duration.ofMillis(80));
        assertThatThrownBy(() -> longDefaultClient.complete(shortOverride, route))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.retryable()).isTrue();
                    assertThat(llmEx.getCause()).isInstanceOf(HttpTimeoutException.class);
                });

        OpenAiCompletionsLlmClient shortDefaultClient =
                new OpenAiCompletionsLlmClient(http, JSON_MAPPER, Duration.ofMillis(80));
        LlmRequest nullTimeout = sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE);
        assertThatThrownBy(() -> shortDefaultClient.complete(nullTimeout, route))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(ex.getCause()).isInstanceOf(HttpTimeoutException.class));

        LlmRequest longOverride = withRequestTimeout(nullTimeout, Duration.ofSeconds(5));
        LlmResponse response = shortDefaultClient.complete(longOverride, route);
        assertThat(response.textContent()).isEqualTo("ok");
    }

    @Test
    void anthropicClientEnforcesPerRequestTimeoutOverrideAndFallsBackToClientDefaultWhenNull() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse()
                        .withFixedDelay(350)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "msg-timeout-1",
                                  "model": "claude-sonnet-5.5",
                                  "stop_reason": "end_turn",
                                  "content": [{ "type": "text", "text": "ok" }],
                                  "usage": { "input_tokens": 10, "output_tokens": 2 }
                                }
                                """)));

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        AnthropicMessagesLlmClient longDefaultClient =
                new AnthropicMessagesLlmClient(http, JSON_MAPPER, Duration.ofSeconds(5));
        ResolvedLlmRoute route = router.resolveRoute("anthropic:claude-sonnet-5.5");

        LlmRequest shortOverride = withRequestTimeout(
                sampleRequest("anthropic:claude-sonnet-5.5", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE),
                Duration.ofMillis(80));
        assertThatThrownBy(() -> longDefaultClient.complete(shortOverride, route))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.retryable()).isTrue();
                    assertThat(llmEx.getCause()).isInstanceOf(HttpTimeoutException.class);
                });

        AnthropicMessagesLlmClient shortDefaultClient =
                new AnthropicMessagesLlmClient(http, JSON_MAPPER, Duration.ofMillis(80));
        LlmRequest nullTimeout = sampleRequest("anthropic:claude-sonnet-5.5", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE);
        assertThatThrownBy(() -> shortDefaultClient.complete(nullTimeout, route))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(ex.getCause()).isInstanceOf(HttpTimeoutException.class));

        LlmRequest longOverride = withRequestTimeout(nullTimeout, Duration.ofSeconds(5));
        LlmResponse response = shortDefaultClient.complete(longOverride, route);
        assertThat(response.textContent()).isEqualTo("ok");
    }

    @Test
    void mapsReasoningEffortPerOpenAiCompatPresetAcrossAllLevels() throws Exception {
        stubOkChat("/openrouter/v1/chat/completions");
        stubOkChat("/moonshot/v1/chat/completions");
        stubOkChat("/aitunnel/v1/chat/completions");

        // OpenRouter: unified `reasoning` object, never top-level `reasoning_effort` or `thinking`.
        for (ReasoningEffort effort : ReasoningEffort.values()) {
            wireMock.resetRequests();
            router.complete(sampleRequest("openrouter:google/gemini-3-flash", CacheTtl.FIVE_MINUTES, effort));
            JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
            assertThat(req.has("reasoning_effort")).isFalse();
            assertThat(req.has("thinking")).isFalse();
            assertThat(req.has("reasoning")).isTrue();
            if (effort == ReasoningEffort.NONE) {
                assertThat(req.get("reasoning").get("enabled").asBoolean()).isFalse();
                assertThat(req.get("reasoning").has("effort")).isFalse();
            } else {
                assertThat(req.get("reasoning").get("effort").asString()).isEqualTo(effort.yamlValue());
                assertThat(req.get("reasoning").has("enabled")).isFalse();
            }
        }

        // Moonshot: mutually exclusive `thinking: {type: disabled}` on NONE vs `reasoning_effort` (`low`|`high`) on non-NONE.
        for (ReasoningEffort effort : ReasoningEffort.values()) {
            wireMock.resetRequests();
            router.complete(sampleRequest("moonshot:kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, effort));
            JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
            assertThat(req.has("reasoning")).isFalse();
            if (effort == ReasoningEffort.NONE) {
                assertThat(req.get("thinking").get("type").asString()).isEqualTo("disabled");
                assertThat(req.has("reasoning_effort")).isFalse();
            } else {
                String expected = effort == ReasoningEffort.LOW ? "low" : "high";
                assertThat(req.get("reasoning_effort").asString()).isEqualTo(expected);
                assertThat(req.has("thinking")).isFalse();
            }
        }

        // AI Tunnel: omit `reasoning_effort` on NONE, pass `low|medium|high` on non-NONE.
        for (ReasoningEffort effort : ReasoningEffort.values()) {
            wireMock.resetRequests();
            router.complete(sampleRequest("aitunnel:claude-sonnet-5.5", CacheTtl.FIVE_MINUTES, effort));
            JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
            assertThat(req.has("reasoning")).isFalse();
            assertThat(req.has("thinking")).isFalse();
            if (effort == ReasoningEffort.NONE) {
                assertThat(req.has("reasoning_effort")).isFalse();
            } else {
                assertThat(req.get("reasoning_effort").asString()).isEqualTo(effort.yamlValue());
            }
        }
    }

    @Test
    void keepsUserMessagesAsTypedArraysWhenCacheControlEnabledAndStringsWhenDisabled() throws Exception {
        stubOkChat("/openrouter/v1/chat/completions");
        stubOkChat("/aitunnel/v1/chat/completions");
        stubOkChat("/moonshot/v1/chat/completions");

        LlmMessage priorUser = LlmMessage.userText("Turn 1 history");
        LlmMessage assistantToolCall = new LlmMessage(
                LlmMessage.Role.ASSISTANT,
                List.of(LlmFixtures.toolUse("c1", "noop", Map.of())),
                false,
                null, List.of());
        LlmMessage toolResult = new LlmMessage(
                LlmMessage.Role.TOOL_RESULT,
                List.of(new LlmContentPart.ToolResultPart("c1", "noop", "{}", false)),
                false,
                null, List.of());
        LlmMessage newUser = LlmMessage.userText("Turn 2 delta");
        LlmMessage block4Suffix = LlmMessage.userText("<turn_state>now</turn_state>");

        // When useCacheControl is true (OPENROUTER, AITUNNEL), moving Breakpoint 3 from priorUser -> newUser
        // preserves array shape on priorUser (removing only cache_control).
        for (String model : List.of("openrouter:moonshotai/kimi-k3.1-pro", "aitunnel:claude-sonnet-5.5")) {
            wireMock.resetRequests();
            LlmRequest turn1 = LlmFixtures.request(
                    42L,
                    "tg-chat-42",
                    model,
                    CacheTtl.FIVE_MINUTES,
                    ReasoningEffort.NONE,
                    sampleTools(),
                    List.of(new PromptBlock("Block 1", true)),
                    List.of(priorUser.withCacheBreakpoint(true), block4Suffix),
                    512);
            router.complete(turn1);
            JsonNode req1 = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());

            wireMock.resetRequests();
            LlmRequest turn2 = LlmFixtures.request(
                    42L,
                    "tg-chat-42",
                    model,
                    CacheTtl.FIVE_MINUTES,
                    ReasoningEffort.NONE,
                    sampleTools(),
                    List.of(new PromptBlock("Block 1", true)),
                    List.of(
                            priorUser.withCacheBreakpoint(false),
                            assistantToolCall,
                            toolResult,
                            newUser.withCacheBreakpoint(true),
                            block4Suffix),
                    512);
            router.complete(turn2);
            JsonNode req2 = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());

            JsonNode turn1UserContent = req1.get("messages").get(1).get("content");
            JsonNode turn2PriorUserContent = req2.get("messages").get(1).get("content");
            assertThat(turn1UserContent.isArray()).isTrue();
            assertThat(turn1UserContent.get(0).has("cache_control")).isTrue();
            assertThat(turn2PriorUserContent.isArray()).isTrue();
            assertThat(turn2PriorUserContent).hasSize(1);
            assertThat(turn2PriorUserContent.get(0).get("type").asString()).isEqualTo("text");
            assertThat(turn2PriorUserContent.get(0).get("text")).isEqualTo(turn1UserContent.get(0).get("text"));
            assertThat(turn2PriorUserContent.get(0).has("cache_control")).isFalse();

            JsonNode turn2NewUserContent = req2.get("messages").get(4).get("content");
            assertThat(turn2NewUserContent.isArray()).isTrue();
            assertThat(turn2NewUserContent.get(0).get("cache_control").get("ttl").asString()).isEqualTo("5m");

            JsonNode turn2Block4Content = req2.get("messages").get(5).get("content");
            assertThat(turn2Block4Content.isArray()).isTrue();
            assertThat(turn2Block4Content.get(0).has("cache_control")).isFalse();
        }

        // When useCacheControl is false (MOONSHOT), non-multimodal USER messages serialize as plain strings.
        String model = "moonshot:kimi-k3.1-pro";
        {
            wireMock.resetRequests();
            LlmMessage multiTextUser = new LlmMessage(
                    LlmMessage.Role.USER,
                    List.of(new LlmContentPart.TextPart("part A"), new LlmContentPart.TextPart("part B")),
                    false,
                    null, List.of());
            LlmRequest req = LlmFixtures.request(
                    42L,
                    "tg-chat-42",
                    model,
                    CacheTtl.FIVE_MINUTES,
                    ReasoningEffort.NONE,
                    sampleTools(),
                    List.of(new PromptBlock("Block 1", true)),
                    List.of(priorUser.withCacheBreakpoint(true), multiTextUser, block4Suffix),
                    512);
            router.complete(req);
            JsonNode body = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
            assertThat(body.get("messages").get(1).get("content").isString()).isTrue();
            assertThat(body.get("messages").get(1).get("content").asString()).isEqualTo("Turn 1 history");
            assertThat(body.get("messages").get(2).get("content").isString()).isTrue();
            assertThat(body.get("messages").get(2).get("content").asString()).isEqualTo("part A\n\npart B");
            assertThat(body.get("messages").get(3).get("content").isString()).isTrue();
        }
    }

    @Test
    void extractsOpenRouterCostUsdAndReasoningTokensWithNullSafeDefaults() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-cost-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "done" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 1500,
                                    "completion_tokens": 60,
                                    "cache_creation_input_tokens": 300,
                                    "cache_read_input_tokens": 1200,
                                    "cost": 0.00425,
                                    "completion_tokens_details": {
                                      "reasoning_tokens": 27
                                    }
                                  }
                                }
                                """)));

        LlmResponse withCostAndReasoning = router.complete(
                sampleRequest("openrouter:moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW));
        assertThat(withCostAndReasoning.usage().costUsd()).isEqualTo(0.00425);
        assertThat(withCostAndReasoning.usage().costRub()).isNull();
        assertThat(withCostAndReasoning.usage().reasoningTokens()).isEqualTo(27);

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-cost-2",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "done" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 500,
                                    "completion_tokens": 10
                                  }
                                }
                                """)));

        LlmResponse withoutCostOrDetails = router.complete(
                sampleRequest("openrouter:moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(withoutCostOrDetails.usage().costUsd()).isNull();
        assertThat(withoutCostOrDetails.usage().reasoningTokens()).isZero();
    }

    private static void stubOkChat(String path) {
        wireMock.stubFor(post(urlEqualTo(path))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "ok-1",
                                  "model": "test-model",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": { "prompt_tokens": 10, "completion_tokens": 2 }
                                }
                                """)));
    }

    @Test
    void openAiWireAdapterPreservesCatalogToolSchemaPropertyInsertionOrder() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-order-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "send_message:0",
                                        "type": "function",
                                        "function": {
                                          "name": "send_message",
                                          "arguments": "{\\"bubbles\\":[{\\"text\\":\\"ok\\",\\"reply_to_msg_id\\":862321}]}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {"prompt_tokens": 100, "completion_tokens": 20}
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<LlmToolDefinition> tools = catalog.resolve(List.of("escalate_to_owner", "send_message"));
        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "moonshotai/kimi-k3.1-pro",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                tools,
                List.of(new PromptBlock("Block 1", true)),
                List.of(LlmMessage.userText("hi")),
                1024);

        LlmResponse resp = router.complete(req);
        assertThat(resp.toolCalls()).hasSize(1);
        assertThat(resp.toolCalls().getFirst().arguments()).containsKey("bubbles");

        String sentBody = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(sentBody);
        JsonNode escalateProps = root.path("tools").get(0).path("function").path("parameters").path("properties");
        assertThat(escalateProps.propertyNames())
                .containsExactly("reason", "summary", "suggested_reply", "soft_stall_bubbles");
        JsonNode sendProps = root.path("tools").get(1).path("function").path("parameters").path("properties");
        assertThat(sendProps.propertyNames())
                .containsExactly("bubbles", "mark_read");
        JsonNode bubbleItemProps = sendProps.path("bubbles").path("items").path("properties");
        assertThat(bubbleItemProps.propertyNames())
                .containsExactly("text", "reply_to_msg_id");
    }

    @Test
    void openAiCompatRoundTripsExtraContentGoogleThoughtSignature() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-sig-1",
                                  "model": "google/gemini-3-flash",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "tool_calls": [{
                                        "id": "call_sig_1",
                                        "type": "function",
                                        "function": {
                                          "name": "search_chat_history",
                                          "arguments": "{\\"query\\":\\"dinner\\"}"
                                        },
                                        "extra_content": {
                                          "google": {
                                            "thought_signature": "sig_or_round1_xyz"
                                          }
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": { "prompt_tokens": 100, "completion_tokens": 15 }
                                }
                                """)));

        LlmResponse round1 = router.complete(sampleRequest("openrouter:google/gemini-3-flash", CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW));
        assertThat(round1.toolCalls()).hasSize(1);
        LlmToolCall call1 = round1.toolCalls().getFirst();
        assertThat(call1.thoughtSignature()).isEqualTo("sig_or_round1_xyz");

        wireMock.resetRequests();
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-sig-2",
                                  "model": "google/gemini-3-flash",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "done" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": { "prompt_tokens": 140, "completion_tokens": 8 }
                                }
                                """)));

        LlmRequest round2 = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "openrouter:google/gemini-3-flash",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                sampleTools(),
                List.of(new PromptBlock("Block 1", true)),
                List.of(
                        LlmMessage.userText("Where did we eat?"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(
                                        LlmFixtures.toolUse(
                                                call1.id(), call1.name(), call1.arguments(), call1.thoughtSignature()),
                                        LlmFixtures.toolUse("call_nosig", "noop", Map.of())),
                                false,
                                null, List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(
                                        new LlmContentPart.ToolResultPart(call1.id(), call1.name(), "{\"matches\":[]}", false),
                                        new LlmContentPart.ToolResultPart("call_nosig", "noop", "{\"ok\":true}", false)),
                                false,
                                null, List.of())),
                1024);

        router.complete(round2);
        String sentBody = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(sentBody);
        JsonNode sentToolCalls = root.path("messages").get(2).path("tool_calls");
        assertThat(sentToolCalls).hasSize(2);
        assertThat(sentToolCalls.get(0).path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("sig_or_round1_xyz");
        assertThat(sentToolCalls.get(1).has("extra_content")).isFalse();
    }

    @Test
    void openAiAndAnthropicProjectSymmetricJsonSchemaForAllCatalogTools() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-schema",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": null, "tool_calls": [{ "id": "c1", "type": "function", "function": { "name": "noop", "arguments": "{}" } }] },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {"prompt_tokens": 50, "completion_tokens": 5}
                                }
                                """)));
        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "msg-schema",
                                  "model": "claude-sonnet-5-5",
                                  "stop_reason": "tool_use",
                                  "content": [{ "type": "tool_use", "id": "t1", "name": "noop", "input": {} }],
                                  "usage": { "input_tokens": 50, "output_tokens": 5 }
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<LlmToolDefinition> tools = catalog.resolve(List.of("list_jailed_docs", "noop", "record_directive_outcome", "send_message"));

        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "moonshotai/kimi-k3.1-pro",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                tools,
                List.of(new PromptBlock("Rules", true)),
                List.of(LlmMessage.userText("hi")),
                256));
        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "anthropic:claude-sonnet-5-5",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                tools,
                List.of(new PromptBlock("Rules", true)),
                List.of(LlmMessage.userText("hi")),
                256));

        var events = wireMock.getAllServeEvents();
        JsonNode anthropicReq = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());
        JsonNode openAiReq = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());

        JsonNode openAiTools = openAiReq.path("tools");
        JsonNode anthropicTools = anthropicReq.path("tools");
        assertThat(openAiTools).hasSize(4);
        assertThat(anthropicTools).hasSize(4);

        for (int i = 0; i < 4; i++) {
            JsonNode oaParams = openAiTools.get(i).path("function").path("parameters");
            JsonNode anSchema = anthropicTools.get(i).path("input_schema");
            assertThat(oaParams).isEqualTo(anSchema);
            assertThat(oaParams.path("additionalProperties").asBoolean()).isFalse();
        }

        // Zero-property tool list_jailed_docs emits properties: {}, additionalProperties: false, and omits required
        JsonNode listDocsOa = openAiTools.get(0).path("function").path("parameters");
        assertThat(listDocsOa.path("properties").isObject()).isTrue();
        assertThat(listDocsOa.path("properties").size()).isZero();
        assertThat(listDocsOa.has("required")).isFalse();

        // Optional-only tool noop omits required
        JsonNode noopOa = openAiTools.get(1).path("function").path("parameters");
        assertThat(noopOa.has("required")).isFalse();

        // record_directive_outcome has required-first property order
        JsonNode directiveProps = openAiTools.get(2).path("function").path("parameters").path("properties");
        assertThat(directiveProps.propertyNames())
                .containsExactly("status", "summary", "directive_id", "evidence_msg_id", "evidence_quote");

        // send_message nested bubbles.items has additionalProperties: false and property order [text, reply_to_msg_id]
        JsonNode sendItems = openAiTools.get(3).path("function").path("parameters").path("properties")
                .path("bubbles").path("items");
        assertThat(sendItems.path("additionalProperties").asBoolean()).isFalse();
        assertThat(sendItems.path("properties").propertyNames()).containsExactly("text", "reply_to_msg_id");
    }

    @Test
    void openAiUsageComputesUncachedInputTokensWithClampAndFallbackToInputTokens() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-clamp",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 100,
                                    "completion_tokens": 5,
                                    "prompt_tokens_details": { "cached_tokens": 150 }
                                  }
                                }
                                """)));
        LlmResponse clamped = router.complete(sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(clamped.usage().inputTokens()).isZero();
        assertThat(clamped.usage().cacheReadInputTokens()).isEqualTo(150);

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-input-tokens",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "input_tokens": 321,
                                    "output_tokens": 12,
                                    "cache_read_input_tokens": 500
                                  }
                                }
                                """)));
        LlmResponse direct = router.complete(sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(direct.usage().inputTokens()).isEqualTo(321);
        assertThat(direct.usage().cacheReadInputTokens()).isEqualTo(500);
        assertThat(direct.usage().totalInputTokens()).isEqualTo(821);
    }

    @Test
    void openRouterUsageDeduplicatesOverlappingGeminiCacheWriteAndReadWhilePreservingDisjointWrites() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-gem-overlap",
                                  "model": "google/gemini-2.5-flash",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 2526,
                                    "completion_tokens": 14,
                                    "prompt_tokens_details": {
                                      "cache_write_tokens": 1910,
                                      "cached_tokens": 1910
                                    }
                                  }
                                }
                                """)));

        LlmResponse overlap = router.complete(sampleRequest("google/gemini-2.5-flash", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(overlap.usage().cacheCreationInputTokens()).isEqualTo(1910);
        assertThat(overlap.usage().cacheReadInputTokens()).isZero();
        assertThat(overlap.usage().inputTokens()).isEqualTo(616);
        assertThat(overlap.usage().totalInputTokens()).isEqualTo(2526);

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-disjoint",
                                  "model": "anthropic/claude-sonnet-4",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 2526,
                                    "completion_tokens": 14,
                                    "prompt_tokens_details": {
                                      "cache_write_tokens": 300,
                                      "cached_tokens": 1610
                                    }
                                  }
                                }
                                """)));

        LlmResponse disjoint = router.complete(sampleRequest("anthropic/claude-sonnet-4", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(disjoint.usage().cacheCreationInputTokens()).isEqualTo(300);
        assertThat(disjoint.usage().cacheReadInputTokens()).isEqualTo(1610);
        assertThat(disjoint.usage().inputTokens()).isEqualTo(616);
        assertThat(disjoint.usage().totalInputTokens()).isEqualTo(2526);

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-top-level",
                                  "model": "anthropic/claude-sonnet-4",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "ok" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 200,
                                    "completion_tokens": 14,
                                    "cache_creation_input_tokens": 150,
                                    "cache_read_input_tokens": 1100
                                  }
                                }
                                """)));

        LlmResponse topLevelPreserved = router.complete(sampleRequest("anthropic/claude-sonnet-4", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE));
        assertThat(topLevelPreserved.usage().cacheCreationInputTokens()).isEqualTo(150);
        assertThat(topLevelPreserved.usage().cacheReadInputTokens()).isEqualTo(1100);
        assertThat(topLevelPreserved.usage().inputTokens()).isZero();
        assertThat(topLevelPreserved.usage().totalInputTokens()).isEqualTo(1250);
    }

    @Test
    void openAiAndAnthropicTruncateErrorBodiesAt1200Chars() {
        String longBody = "X".repeat(1500);
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse().withStatus(400).withBody(longBody)));
        assertThatThrownBy(() -> router.complete(sampleRequest("moonshotai/kimi-k3.1-pro", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("X".repeat(1200));
                    assertThat(ex.getMessage()).doesNotContain("X".repeat(1201));
                    assertThat(ex.getMessage()).endsWith("...");
                });

        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse().withStatus(400).withBody(longBody)));
        assertThatThrownBy(() -> router.complete(sampleRequest("anthropic:claude-sonnet-5-5", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("X".repeat(1200));
                    assertThat(ex.getMessage()).doesNotContain("X".repeat(1201));
                    assertThat(ex.getMessage()).endsWith("...");
                });
    }

    @Test
    void openAiClientEmitsSyntheticThoughtSignatureOnlyOnGeminiRoutesAndNeverLeaksToOtherProviders()
            throws Exception {
        String okBody = """
                {
                  "id": "gen-ok",
                  "model": "test",
                  "choices": [{
                    "message": { "role": "assistant", "content": "ok" },
                    "finish_reason": "stop"
                  }],
                  "usage": { "prompt_tokens": 50, "completion_tokens": 5 }
                }
                """;
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(okBody)));
        wireMock.stubFor(post(urlEqualTo("/moonshot/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(okBody)));

        List<LlmMessage> historyWithSyntheticAndRealCalls = List.of(
                LlmMessage.userText("Turn 0"),
                new LlmMessage(
                        LlmMessage.Role.ASSISTANT,
                        List.of(
                                new LlmContentPart.ToolUsePart(
                                        "c_synth", "send_message", Map.of("text", List.of("hi")), null, true),
                                new LlmContentPart.ToolUsePart(
                                        "c_prod_nosig", "noop", Map.of(), null, false),
                                new LlmContentPart.ToolUsePart(
                                        "c_real_sig", "noop", Map.of(), "sig_real_abc", false)),
                        false,
                        null, List.of()),
                new LlmMessage(
                        LlmMessage.Role.TOOL_RESULT,
                        List.of(
                                new LlmContentPart.ToolResultPart("c_synth", "send_message", "{\"status\":\"queued\"}", false),
                                new LlmContentPart.ToolResultPart("c_prod_nosig", "noop", "{\"status\":\"ok\"}", false),
                                new LlmContentPart.ToolResultPart("c_real_sig", "noop", "{\"status\":\"ok\"}", false)),
                        false,
                        null, List.of()),
                LlmMessage.userText("Turn 1"));

        // 1. OpenRouter Google/Gemini-* (case-insensitive) -> emits sentinel ONLY for synthetic && null signature
        router.complete(LlmFixtures.request(
                42L, "tg-chat-42", "openrouter:Google/Gemini-4-Hydrogen",
                CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW, sampleTools(),
                List.of(new PromptBlock("Rules", true)), historyWithSyntheticAndRealCalls, 256));

        // 2. OpenRouter bare gemini-* target model -> emits sentinel ONLY for synthetic && null signature
        router.complete(LlmFixtures.request(
                42L, "tg-chat-42", "openrouter:gemini-3-flash",
                CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW, sampleTools(),
                List.of(new PromptBlock("Rules", true)), historyWithSyntheticAndRealCalls, 256));

        // 3. OpenRouter non-Gemini routes (MiniMax M4, Claude 5.5, Moonshot) -> NEVER emit extra_content.google on synthetic calls
        for (String nonGeminiModel : List.of(
                "openrouter:minimax/minimax-m4",
                "openrouter:anthropic/claude-sonnet-5.5",
                "moonshotai/kimi-k3.1-pro",
                "moonshot:kimi-k3.1-pro")) {
            router.complete(LlmFixtures.request(
                    42L, "tg-chat-42", nonGeminiModel,
                    CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW, sampleTools(),
                    List.of(new PromptBlock("Rules", true)),
                    List.of(
                            LlmMessage.userText("Turn 0"),
                            new LlmMessage(
                                    LlmMessage.Role.ASSISTANT,
                                    List.of(new LlmContentPart.ToolUsePart(
                                            "c_synth", "send_message", Map.of("text", List.of("hi")), null, true)),
                                    false,
                                    null, List.of()),
                            new LlmMessage(
                                    LlmMessage.Role.TOOL_RESULT,
                                    List.of(new LlmContentPart.ToolResultPart(
                                            "c_synth", "send_message", "{\"status\":\"queued\"}", false)),
                                    false,
                                    null, List.of()),
                            LlmMessage.userText("Turn 1")),
                    256));
        }

        var events = wireMock.getAllServeEvents();
        assertThat(events).hasSize(6);

        // ServeEvents are returned newest-first by WireMock
        JsonNode geminiSlashReq = JSON_MAPPER.readTree(events.get(5).getRequest().getBodyAsString());
        JsonNode geminiSlashCalls = geminiSlashReq.path("messages").get(2).path("tool_calls");
        assertThat(geminiSlashCalls.get(0).path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("skip_thought_signature_validator");
        assertThat(geminiSlashCalls.get(1).has("extra_content")).isFalse();
        assertThat(geminiSlashCalls.get(2).path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("sig_real_abc");

        JsonNode geminiBareReq = JSON_MAPPER.readTree(events.get(4).getRequest().getBodyAsString());
        JsonNode geminiBareCalls = geminiBareReq.path("messages").get(2).path("tool_calls");
        assertThat(geminiBareCalls.get(0).path("extra_content").path("google").path("thought_signature").asString())
                .isEqualTo("skip_thought_signature_validator");
        assertThat(geminiBareCalls.get(1).has("extra_content")).isFalse();

        for (int i = 0; i <= 3; i++) {
            String nonGeminiRaw = events.get(i).getRequest().getBodyAsString();
            assertThat(nonGeminiRaw).doesNotContain("extra_content");
            assertThat(nonGeminiRaw).doesNotContain("thought_signature");
        }
    }

    @Test
    void openRouterRetriesOnceWithLowEffortAndTokenFloorOnMandatoryReasoningHttp400() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("or-mandatory-reasoning")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory for this endpoint and cannot be disabled.\",\"code\":400}}"))
                .willSetStateTo("retried"));

        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("or-mandatory-reasoning")
                .whenScenarioStateIs("retried")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-retry",
                                  "model": "openai/gpt-5-mini",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "concise summary" },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 120,
                                    "completion_tokens": 180,
                                    "completion_tokens_details": { "reasoning_tokens": 150 }
                                  }
                                }
                                """)));

        LlmRequest compactNoneRequest = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "openrouter:openai/gpt-5-mini",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Summarize", false)),
                List.of(LlmMessage.userText("Describe image")),
                256);

        LlmResponse response = router.complete(compactNoneRequest);

        assertThat(response.id()).isEqualTo("gen-or-retry");
        assertThat(response.textContent()).isEqualTo("concise summary");
        assertThat(response.usage().reasoningTokens()).isEqualTo(150);

        wireMock.verify(2, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
        var events = wireMock.getAllServeEvents();
        JsonNode firstReq = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());
        assertThat(firstReq.path("reasoning").path("enabled").asBoolean()).isFalse();
        assertThat(firstReq.path("reasoning").has("effort")).isFalse();
        assertThat(firstReq.path("max_tokens").asInt()).isEqualTo(256);

        JsonNode retryReq = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());
        assertThat(retryReq.path("reasoning").path("effort").asString()).isEqualTo("low");
        assertThat(retryReq.path("reasoning").has("enabled")).isFalse();
        assertThat(retryReq.path("max_tokens").asInt()).isEqualTo(1024);

        // Higher caller maxTokens (> 1024) must be preserved on mandatory-reasoning retry.
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("or-mandatory-high-cap")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"Reasoning cannot be disabled for this model.\"}}"))
                .willSetStateTo("retried"));
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .inScenario("or-mandatory-high-cap")
                .whenScenarioStateIs("retried")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"gen-or-2048\",\"model\":\"openai/gpt-5-mini\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")));

        LlmRequest highCapRequest = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "openrouter:openai/gpt-5-mini",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Rules", false)),
                List.of(LlmMessage.userText("Hi")),
                2048);

        assertThat(router.complete(highCapRequest).textContent()).isEqualTo("ok");
        JsonNode highRetryReq = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(highRetryReq.path("max_tokens").asInt()).isEqualTo(2048);
        assertThat(highRetryReq.path("reasoning").path("effort").asString()).isEqualTo("low");
    }

    @Test
    void doesNotRetryNonMandatory400Non400NonNoneOrNonOpenRouterAndCapsAtSingleRetry() {
        // 1. Unrelated HTTP 400 on OpenRouter with ReasoningEffort.NONE fails immediately (1 request).
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withBody("{\"error\":{\"message\":\"Invalid parameter: reasoning.effort unsupported\"}}")));
        assertThatThrownBy(() -> router.complete(sampleRequest("openrouter:openai/gpt-5-mini", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).statusCode()).isEqualTo(400));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));

        // 2. Non-400 status (e.g. 500) mentioning mandatory reasoning fails immediately (1 request).
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(500)
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory\"}}")));
        assertThatThrownBy(() -> router.complete(sampleRequest("openrouter:openai/gpt-5-mini", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).statusCode()).isEqualTo(500));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));

        // 3. Request already sent with ReasoningEffort.LOW fails immediately even on 400 mandatory reasoning (1 request).
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory and cannot be disabled.\"}}")));
        assertThatThrownBy(() -> router.complete(sampleRequest("openrouter:openai/gpt-5-mini", CacheTtl.FIVE_MINUTES, ReasoningEffort.LOW)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).statusCode()).isEqualTo(400));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));

        // 4. Non-OpenRouter endpoint (AI Tunnel) fails immediately without retry (1 request).
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/aitunnel/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory and cannot be disabled.\"}}")));
        assertThatThrownBy(() -> router.complete(sampleRequest("aitunnel:claude-sonnet-5.5", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).statusCode()).isEqualTo(400));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/aitunnel/v1/chat/completions")));

        // 5. Persistent 400 mandatory reasoning on OpenRouter retries at most once (2 requests total, no loop).
        wireMock.resetAll();
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory and cannot be disabled.\"}}")));
        assertThatThrownBy(() -> router.complete(sampleRequest("openrouter:openai/gpt-5-mini", CacheTtl.FIVE_MINUTES, ReasoningEffort.NONE)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).statusCode()).isEqualTo(400));
        wireMock.verify(2, postRequestedFor(urlEqualTo("/openrouter/v1/chat/completions")));
    }

    @Test
    void googleEnforcesMaxOutputTokensFloorOnlyOnMandatoryThinkingNoneUpgrades() throws Exception {
        wireMock.stubFor(post(com.github.tomakehurst.wiremock.client.WireMock.urlMatching(
                        "/google/v1beta/models/.*:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "gem-floor",
                                  "modelVersion": "gemini",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "concise" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        // Mandatory-thinking Gemini 3/3.1 Pro models on ReasoningEffort.NONE upgrade to thinkingLevel="low"
        // and enforce the 1024 maxOutputTokens floor on compact utility caps (e.g., 256).
        for (String proModel : List.of("google:gemini-3-pro", "google:gemini-3.1-pro")) {
            wireMock.resetRequests();
            router.complete(compactGoogleRequest(proModel, ReasoningEffort.NONE, 256));
            JsonNode genCfg = JSON_MAPPER.readTree(
                            wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                    .path("generationConfig");
            assertThat(genCfg.path("maxOutputTokens").asInt()).isEqualTo(1024);
            assertThat(genCfg.path("thinkingConfig").path("thinkingLevel").asString()).isEqualTo("low");
        }

        // Mandatory-thinking Gemini 2.5 Pro on ReasoningEffort.NONE upgrades to thinkingBudget=128 and enforces 1024.
        wireMock.resetRequests();
        router.complete(compactGoogleRequest("google:gemini-2.5-pro", ReasoningEffort.NONE, 256));
        JsonNode gem25ProCfg = JSON_MAPPER.readTree(
                        wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig");
        assertThat(gem25ProCfg.path("maxOutputTokens").asInt()).isEqualTo(1024);
        assertThat(gem25ProCfg.path("thinkingConfig").path("thinkingBudget").asInt()).isEqualTo(128);

        // Models allowing disabled/minimal thinking preserve compact caller maxTokens = 256.
        for (String lightModel : List.of(
                "google:gemini-1.5-pro",
                "google:gemini-2.0-flash",
                "google:gemini-2.5-flash",
                "google:gemini-2.5-flash-lite",
                "google:gemini-3-flash",
                "google:gemini-3-flash-lite")) {
            wireMock.resetRequests();
            router.complete(compactGoogleRequest(lightModel, ReasoningEffort.NONE, 256));
            JsonNode genCfg = JSON_MAPPER.readTree(
                            wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                    .path("generationConfig");
            assertThat(genCfg.path("maxOutputTokens").asInt())
                    .as("maxOutputTokens for %s", lightModel)
                    .isEqualTo(256);
        }

        // Larger caller budget (2048) is preserved on gemini-3.1-pro.
        wireMock.resetRequests();
        router.complete(compactGoogleRequest("google:gemini-3.1-pro", ReasoningEffort.NONE, 2048));
        JsonNode highCapCfg = JSON_MAPPER.readTree(
                        wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig");
        assertThat(highCapCfg.path("maxOutputTokens").asInt()).isEqualTo(2048);

        // Explicit non-NONE ReasoningEffort preserves caller maxTokens verbatim.
        wireMock.resetRequests();
        router.complete(compactGoogleRequest("google:gemini-3.1-pro", ReasoningEffort.LOW, 256));
        JsonNode explicitLowCfg = JSON_MAPPER.readTree(
                        wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig");
        assertThat(explicitLowCfg.path("maxOutputTokens").asInt()).isEqualTo(256);
        assertThat(explicitLowCfg.path("thinkingConfig").path("thinkingLevel").asString()).isEqualTo("low");

        // Uncapped request (maxTokens <= 0) keeps maxOutputTokens omitted.
        wireMock.resetRequests();
        router.complete(compactGoogleRequest("google:gemini-3.1-pro", ReasoningEffort.NONE, 0));
        JsonNode uncappedCfg = JSON_MAPPER.readTree(
                        wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig");
        assertThat(uncappedCfg.has("maxOutputTokens")).isFalse();
        assertThat(uncappedCfg.path("thinkingConfig").path("thinkingLevel").asString()).isEqualTo("low");
    }

    private static LlmRequest compactGoogleRequest(String model, ReasoningEffort effort, int maxTokens) {
        return LlmFixtures.request(
                42L,
                "tg-chat-42",
                model,
                CacheTtl.FIVE_MINUTES,
                effort,
                List.of(),
                List.of(new PromptBlock("Summarize", false)),
                List.of(LlmMessage.userText("Describe image")),
                maxTokens);
    }

    @Test
    void openRouterParsesReasoningAndRoundTripsReasoningDetailsAcrossToolRounds() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/openrouter/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "gen-or-r1",
                                  "model": "anthropic/claude-sonnet-5.5",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": null,
                                      "reasoning": "Peer is sick with a fever, respond warmly.",
                                      "reasoning_details": [{
                                        "type": "reasoning.text",
                                        "text": "Peer is sick with a fever, respond warmly.",
                                        "signature": "sig_anthropic_abc123",
                                        "format": "anthropic-claude-v1"
                                      }],
                                      "tool_calls": [{
                                        "id": "call_r1",
                                        "type": "function",
                                        "function": {
                                          "name": "noop",
                                          "arguments": "{}"
                                        }
                                      }]
                                    },
                                    "finish_reason": "tool_calls"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 100,
                                    "completion_tokens": 40,
                                    "completion_tokens_details": { "reasoning_tokens": 25 }
                                  }
                                }
                                """)));

        LlmResponse round1 = router.complete(
                sampleRequest("openrouter:anthropic/claude-sonnet-5.5", CacheTtl.ONE_HOUR, ReasoningEffort.XHIGH));
        assertThat(round1.reasoningContent()).isEqualTo("Peer is sick with a fever, respond warmly.");
        assertThat(round1.reasoningDetails()).hasSize(1);
        assertThat(round1.reasoningDetails().getFirst()).containsEntry("signature", "sig_anthropic_abc123");

        JsonNode req1 = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(req1.path("reasoning").path("effort").asString()).isEqualTo("xhigh");

        wireMock.resetRequests();
        stubOkChat("/openrouter/v1/chat/completions");

        LlmRequest round2Req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "openrouter:anthropic/claude-sonnet-5.5",
                CacheTtl.ONE_HOUR,
                ReasoningEffort.MAX,
                sampleTools(),
                List.of(new PromptBlock("Block 1", true)),
                List.of(
                        LlmMessage.userText("hi"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(LlmFixtures.toolUse("call_r1", "noop", Map.of())),
                                false,
                                round1.reasoningContent(),
                                round1.reasoningDetails()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart("call_r1", "noop", "{\"ok\":true}", false)),
                                false,
                                null,
                                List.of())),
                1024);
        router.complete(round2Req);

        JsonNode req2 = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(req2.path("reasoning").path("effort").asString()).isEqualTo("max");
        JsonNode assistantWire = req2.path("messages").get(2);
        assertThat(assistantWire.path("role").asString()).isEqualTo("assistant");
        assertThat(assistantWire.path("reasoning_details")).hasSize(1);
        assertThat(assistantWire.path("reasoning_details").get(0).path("signature").asString())
                .isEqualTo("sig_anthropic_abc123");
        assertThat(assistantWire.has("reasoning_content")).isFalse();
    }

    @Test
    void nullCacheTtlDisablesCacheControlAndPromptCacheKeyOnOpenRouterAndAnthropic() throws Exception {
        stubOkChat("/openrouter/v1/chat/completions");
        router.complete(sampleRequest("openrouter:anthropic/claude-sonnet-5.5", null, ReasoningEffort.NONE));

        JsonNode orBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(orBody.has("prompt_cache_key")).isFalse();
        assertThat(orBody.toString()).doesNotContain("cache_control");

        wireMock.resetRequests();
        wireMock.stubFor(post(urlEqualTo("/anthropic/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "msg_nocache",
                                  "model": "claude-sonnet-5.5",
                                  "content": [{ "type": "text", "text": "ok" }],
                                  "stop_reason": "end_turn",
                                  "usage": { "input_tokens": 10, "output_tokens": 2 }
                                }
                                """)));
        router.complete(sampleRequest("anthropic:claude-sonnet-5.5", null, ReasoningEffort.NONE));

        JsonNode antBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(antBody.toString()).doesNotContain("cache_control");
    }

    private static LlmRequest withRequestTimeout(LlmRequest base, Duration timeout) {
        return new LlmRequest(
                base.chatId(),
                base.stickySessionId(),
                base.model(),
                base.cacheTtl(),
                base.reasoningEffort(),
                base.tools(),
                base.systemBlocks(),
                base.messages(),
                base.maxTokens(),
                timeout);
    }

    private static LlmProperties.ProviderConfig provider(LlmPreset preset, String baseUrl, String apiKey) {
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(preset);
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey(apiKey);
        cfg.setMaxTokens(1024);
        return cfg;
    }

    private static LlmRequest sampleRequest(String model, CacheTtl ttl, ReasoningEffort effort) {
        return LlmFixtures.request(
                42L,
                "tg-chat-42",
                model,
                ttl,
                effort,
                sampleTools(),
                List.of(
                        new PromptBlock("Block 1 static runtime rules", true),
                        new PromptBlock("Block 2 frozen style profile", true)),
                List.of(
                        LlmMessage.userText("<conversation_history>\n[#1] peer: yo\n</conversation_history>").withCacheBreakpoint(true),
                        LlmMessage.userText("<turn_state>\ncurrent_local_time: Saturday\n</turn_state>")),
                1024);
    }

    private static List<LlmToolDefinition> sampleTools() {
        return List.of(
                new LlmToolDefinition(
                        "noop",
                        "Stay silent",
                        LlmParameterSchema.ObjectSchema.EMPTY),
                new LlmToolDefinition(
                        "send_message",
                        "Send bubbles",
                        LlmFixtures.objectSchema(
                                Map.of("text", new LlmParameterSchema.ArraySchema(
                                        "Message bubbles",
                                        LlmFixtures.stringSchema())),
                                List.of("text"))));
    }
}
