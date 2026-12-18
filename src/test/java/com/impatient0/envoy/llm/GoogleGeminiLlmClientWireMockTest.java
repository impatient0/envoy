package com.impatient0.envoy.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.testsupport.LlmFixtures;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GoogleGeminiLlmClientWireMockTest {

    private static final JsonMapper JSON_MAPPER = LlmConfiguration.deterministicJsonMapper();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private LlmProperties properties;
    private LlmRouter router;
    private GoogleGeminiLlmClient geminiClient;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        properties = new LlmProperties();
        properties.setDefaultProvider("google");
        properties.setConnectTimeout(Duration.ofSeconds(5));
        properties.setRequestTimeout(Duration.ofSeconds(10));

        LlmProperties.ProviderConfig googleCfg = new LlmProperties.ProviderConfig();
        googleCfg.setPreset(LlmPreset.GOOGLE);
        googleCfg.setBaseUrl(wireMock.baseUrl() + "/v1beta");
        googleCfg.setApiKey("gem-secret-key");
        googleCfg.setMaxTokens(1024);
        properties.getProviders().put("google", googleCfg);

        LlmProperties.ProviderConfig legacyGoogleCfg = new LlmProperties.ProviderConfig();
        legacyGoogleCfg.setPreset(LlmPreset.GOOGLE);
        legacyGoogleCfg.setBaseUrl(wireMock.baseUrl() + "/legacy/v1beta/openai/");
        legacyGoogleCfg.setApiKey("gem-legacy-key");
        legacyGoogleCfg.setMaxTokens(1024);
        properties.getProviders().put("google-legacy", legacyGoogleCfg);

        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        geminiClient = new GoogleGeminiLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(10));
        router = LlmFixtures.routerWithGemini(properties, geminiClient, Duration.ofSeconds(10));
    }

    @Test
    void resolvesNativeEndpointsAndStripsLegacyOpenAiSuffixGracefully() throws Exception {
        assertThat(GoogleGeminiLlmClient.resolveEndpoint(
                        "https://generativelanguage.googleapis.com/v1beta", "gemini-4-hydrogen"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent"));
        assertThat(GoogleGeminiLlmClient.resolveEndpoint(
                        "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent"));
        assertThat(GoogleGeminiLlmClient.resolveEndpoint(
                        "https://generativelanguage.googleapis.com/v1beta/openai/", "models/gemini-4-hydrogen"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent"));

        wireMock.stubFor(post(urlEqualTo("/legacy/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-legacy-1",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": { "promptTokenCount": 10, "candidatesTokenCount": 2 }
                                }
                                """)));

        LlmResponse response = router.complete(basicRequest("google-legacy:gemini-4-hydrogen", ReasoningEffort.NONE));
        assertThat(response.textContent()).isEqualTo("ok");

        wireMock.verify(postRequestedFor(urlEqualTo("/legacy/v1beta/models/gemini-4-hydrogen:generateContent"))
                .withHeader("x-goog-api-key", equalTo("gem-legacy-key"))
                .withHeader("Content-Type", equalTo("application/json")));
    }

    @Test
    void serializesSystemInstructionToolSchemaOrderMultimodalPartsAndParsesUsageAndThoughts() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-mm-1",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [
                                        { "thought": true, "text": "Analyzing photo and voice note" },
                                        { "thought": true, "text": "Checking tone before reply" },
                                        { "text": "Draft note" },
                                        {
                                          "functionCall": {
                                            "name": "send_message",
                                            "args": { "bubbles": [{ "text": "nice shot!", "reply_to_msg_id": 862321 }] }
                                          },
                                          "thoughtSignature": "sig_part_0_xyz"
                                        }
                                      ]
                                    },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": {
                                    "promptTokenCount": 2400,
                                    "cachedContentTokenCount": 1900,
                                    "candidatesTokenCount": 55,
                                    "thoughtsTokenCount": 310
                                  }
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<LlmToolDefinition> tools = catalog.resolve(List.of("escalate_to_owner", "send_message"));

        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.MEDIUM,
                tools,
                List.of(
                        new PromptBlock("Block 1 static rules", true),
                        new PromptBlock("Block 2 persona profile", true)),
                List.of(new LlmMessage(
                        LlmMessage.Role.USER,
                        List.of(
                                new LlmContentPart.TextPart("See media"),
                                new LlmContentPart.ImagePart("image/jpeg", "AQID"),
                                new LlmContentPart.AudioPart("ogg", "BAUG"),
                                new LlmContentPart.AudioPart("mp3", "BwgJ")),
                        false,
                        null, List.of())),
                512);

        LlmResponse resp = router.complete(req);

        assertThat(resp.id()).isEqualTo("resp-mm-1");
        assertThat(resp.model()).isEqualTo("gemini-4-hydrogen");
        assertThat(resp.textContent()).isEqualTo("Draft note");
        assertThat(resp.reasoningContent()).isEqualTo("Analyzing photo and voice note\nChecking tone before reply");
        assertThat(resp.stopReason()).isEqualTo("STOP");

        assertThat(resp.usage().inputTokens()).isEqualTo(500);
        assertThat(resp.usage().outputTokens()).isEqualTo(55);
        assertThat(resp.usage().cacheReadInputTokens()).isEqualTo(1900);
        assertThat(resp.usage().totalInputTokens()).isEqualTo(2400);
        assertThat(resp.usage().reasoningTokens()).isEqualTo(310);
        assertThat(resp.usage().cacheCreationInputTokens()).isZero();

        assertThat(resp.toolCalls()).hasSize(1);
        LlmToolCall call = resp.toolCalls().getFirst();
        assertThat(call.id()).isEqualTo("call_0");
        assertThat(call.name()).isEqualTo("send_message");
        assertThat(call.thoughtSignature()).isEqualTo("sig_part_0_xyz");
        assertThat(call.arguments()).containsKey("bubbles");

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode root = JSON_MAPPER.readTree(rawReq);

        // systemInstruction.parts[]
        JsonNode sysParts = root.path("systemInstruction").path("parts");
        assertThat(sysParts).hasSize(2);
        assertThat(sysParts.get(0).path("text").asString()).isEqualTo("Block 1 static rules");
        assertThat(sysParts.get(1).path("text").asString()).isEqualTo("Block 2 persona profile");

        // tools[].functionDeclarations[].parameters preserves authored LinkedHashMap property order (ADR 0003 §1)
        JsonNode decls = root.path("tools").get(0).path("functionDeclarations");
        assertThat(decls).hasSize(2);
        assertThat(decls.get(0).path("parameters").path("properties").propertyNames())
                .containsExactly("reason", "summary", "suggested_reply", "soft_stall_bubbles");
        JsonNode sendProps = decls.get(1).path("parameters").path("properties");
        assertThat(sendProps.propertyNames()).containsExactly("bubbles", "mark_read");
        assertThat(sendProps.path("bubbles").path("items").path("properties").propertyNames())
                .containsExactly("text", "reply_to_msg_id");
        assertThat(root.path("toolConfig").path("functionCallingConfig").path("mode").asString())
                .isEqualTo("ANY");

        // USER multimodal inlineData parts
        JsonNode userContent = root.path("contents").get(0);
        assertThat(userContent.path("role").asString()).isEqualTo("user");
        JsonNode parts = userContent.path("parts");
        assertThat(parts).hasSize(4);
        assertThat(parts.get(0).path("text").asString()).isEqualTo("See media");
        assertThat(parts.get(1).path("inlineData").path("mimeType").asString()).isEqualTo("image/jpeg");
        assertThat(parts.get(1).path("inlineData").path("data").asString()).isEqualTo("AQID");
        assertThat(parts.get(2).path("inlineData").path("mimeType").asString()).isEqualTo("audio/ogg");
        assertThat(parts.get(2).path("inlineData").path("data").asString()).isEqualTo("BAUG");
        assertThat(parts.get(3).path("inlineData").path("mimeType").asString()).isEqualTo("audio/mpeg");
        assertThat(parts.get(3).path("inlineData").path("data").asString()).isEqualTo("BwgJ");

        // generationConfig
        assertThat(root.path("generationConfig").path("maxOutputTokens").asInt()).isEqualTo(512);
        assertThat(root.path("generationConfig").path("thinkingConfig").path("thinkingLevel").asString())
                .isEqualTo("medium");
        assertThat(root.path("generationConfig").path("thinkingConfig").path("includeThoughts").asBoolean())
                .isTrue();
    }

    @Test
    void projectsAll16CatalogToolsWithPropertyOrderingZeroAdditionalPropertiesAndOmitsEmptyParameters()
            throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-all-16",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<String> allToolNames = List.copyOf(catalog.toolNames());
        assertThat(allToolNames).hasSize(16);
        List<LlmToolDefinition> allTools = catalog.resolve(allToolNames);

        LlmRequest req = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                allTools,
                List.of(new PromptBlock("Rules", true)),
                List.of(LlmMessage.userText("hi")),
                512);
        router.complete(req);

        String rawReq = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        assertThat(rawReq).doesNotContain("additionalProperties");

        JsonNode decls = JSON_MAPPER.readTree(rawReq).path("tools").get(0).path("functionDeclarations");
        assertThat(decls).hasSize(16);

        Map<String, JsonNode> byName = new java.util.LinkedHashMap<>();
        for (JsonNode decl : decls) {
            byName.put(decl.path("name").asString(), decl);
        }

        // Zero-parameter tool omits "parameters" completely
        assertThat(byName.get("list_jailed_docs").has("parameters")).isFalse();

        // Non-empty tools emit propertyOrdering matching authored order, including nested objects
        JsonNode escalateParams = byName.get("escalate_to_owner").path("parameters");
        assertThat(escalateParams.path("propertyOrdering"))
                .extracting(JsonNode::asString)
                .containsExactly("reason", "summary", "suggested_reply", "soft_stall_bubbles");
        assertThat(escalateParams.path("required"))
                .extracting(JsonNode::asString)
                .containsExactly("reason", "summary");

        JsonNode directiveParams = byName.get("record_directive_outcome").path("parameters");
        assertThat(directiveParams.path("propertyOrdering"))
                .extracting(JsonNode::asString)
                .containsExactly("status", "summary", "directive_id", "evidence_msg_id", "evidence_quote");
        assertThat(directiveParams.path("required"))
                .extracting(JsonNode::asString)
                .containsExactly("status", "summary");

        JsonNode sendParams = byName.get("send_message").path("parameters");
        assertThat(sendParams.path("propertyOrdering"))
                .extracting(JsonNode::asString)
                .containsExactly("bubbles", "mark_read");
        JsonNode bubbleItemParams = sendParams.path("properties").path("bubbles").path("items");
        assertThat(bubbleItemParams.path("propertyOrdering"))
                .extracting(JsonNode::asString)
                .containsExactly("text", "reply_to_msg_id");
    }

    @Test
    void mapsModelAwareThinkingConfigAcrossGeminiFamilies() throws Exception {
        wireMock.stubFor(post(com.github.tomakehurst.wiremock.client.WireMock.urlMatching(
                        "/v1beta/models/.*:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-effort",
                                  "modelVersion": "gemini",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        // Legacy 1.x / 2.0 omit thinkingConfig
        for (String legacyModel : List.of("google:gemini-1.5-pro", "google:gemini-2.0-flash")) {
            wireMock.resetRequests();
            router.complete(basicRequest(legacyModel, ReasoningEffort.HIGH));
            JsonNode genCfg = JSON_MAPPER.readTree(
                    wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString()).path("generationConfig");
            assertThat(genCfg.has("thinkingConfig")).isFalse();
        }

        // Gemini 2.5 Flash/Lite vs Pro thinkingBudget + includeThoughts
        assertThinkingBudget("google:gemini-2.5-flash", ReasoningEffort.NONE, 0, false);
        assertThinkingBudget("google:gemini-2.5-flash-lite", ReasoningEffort.NONE, 0, false);
        assertThinkingBudget("google:gemini-2.5-pro", ReasoningEffort.NONE, 128, false);
        assertThinkingBudget("google:gemini-2.5-pro", ReasoningEffort.LOW, 1024, true);
        assertThinkingBudget("google:gemini-2.5-pro", ReasoningEffort.MEDIUM, 4096, true);
        assertThinkingBudget("google:gemini-2.5-pro", ReasoningEffort.HIGH, 8192, true);

        // Gemini 3 Pro legacy clamps MEDIUM -> low, whereas 3.1 Pro keeps medium
        assertThinkingLevel("google:gemini-3-pro-preview", ReasoningEffort.NONE, "low", false);
        assertThinkingLevel("google:gemini-3-pro-preview", ReasoningEffort.LOW, "low", true);
        assertThinkingLevel("google:gemini-3-pro-preview", ReasoningEffort.MEDIUM, "low", true);
        assertThinkingLevel("google:gemini-3-pro-preview", ReasoningEffort.HIGH, "high", true);
        assertThinkingLevel("google:gemini-3.1-pro-preview", ReasoningEffort.NONE, "low", false);
        assertThinkingLevel("google:gemini-3.1-pro-preview", ReasoningEffort.MEDIUM, "medium", true);

        // Gemini 3/4 Flash/Lite vs non-Flash on NONE -> minimal vs low
        assertThinkingLevel("google:gemini-3-flash-preview", ReasoningEffort.NONE, "minimal", false);
        assertThinkingLevel("google:gemini-3.1-flash-lite", ReasoningEffort.NONE, "minimal", false);
        assertThinkingLevel("google:gemini-3-flash-preview", ReasoningEffort.MEDIUM, "medium", true);
        assertThinkingLevel("google:gemini-4-hydrogen", ReasoningEffort.NONE, "low", false);
        assertThinkingLevel("google:gemini-4-hydrogen", ReasoningEffort.LOW, "low", true);
        assertThinkingLevel("google:gemini-4-hydrogen", ReasoningEffort.MEDIUM, "medium", true);
        assertThinkingLevel("google:gemini-4-hydrogen", ReasoningEffort.HIGH, "high", true);
    }

    @Test
    void coalescesAdjacentSameRoleContentsWhilePreservingFunctionResponseOrder() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-coalesce",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        // Case 1: [USER, USER(block4)] -> single user turn with 2 parts
        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                List.of(),
                List.of(new PromptBlock("System", true)),
                List.of(LlmMessage.userText("Block 3 msg"), LlmMessage.userText("Block 4 suffix")),
                512));
        JsonNode request1 = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(request1.has("toolConfig")).isFalse();
        JsonNode contents1 = request1.path("contents");
        assertThat(contents1).hasSize(1);
        assertThat(contents1.get(0).path("role").asString()).isEqualTo("user");
        assertThat(contents1.get(0).path("parts")).hasSize(2);
        assertThat(contents1.get(0).path("parts").get(0).path("text").asString()).isEqualTo("Block 3 msg");
        assertThat(contents1.get(0).path("parts").get(1).path("text").asString()).isEqualTo("Block 4 suffix");

        // Case 2: [USER, ASSISTANT(functionCall), TOOL_RESULT(functionResponse), USER(newBurst), USER(block4)]
        wireMock.resetRequests();
        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                List.of(),
                List.of(new PromptBlock("System", true)),
                List.of(
                        LlmMessage.userText("Initial burst"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(LlmFixtures.toolUse(
                                        "c0", "read_chat", Map.of("limit", 5), "sig_r1")),
                                false,
                                null, List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart(
                                        "c0", "read_chat", "{\"messages\":[]}", false)),
                                false,
                                null, List.of()),
                        LlmMessage.userText("Follow-up burst"),
                        LlmMessage.userText("Block 4 suffix")),
                512));
        JsonNode contents2 = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString()).path("contents");
        assertThat(contents2).hasSize(3);
        assertThat(contents2.get(0).path("role").asString()).isEqualTo("user");
        assertThat(contents2.get(1).path("role").asString()).isEqualTo("model");
        assertThat(contents2.get(2).path("role").asString()).isEqualTo("user");
        JsonNode trailingParts = contents2.get(2).path("parts");
        assertThat(trailingParts).hasSize(3);
        assertThat(trailingParts.get(0).has("functionResponse")).isTrue();
        assertThat(trailingParts.get(0).path("functionResponse").path("name").asString()).isEqualTo("read_chat");
        assertThat(trailingParts.get(1).path("text").asString()).isEqualTo("Follow-up burst");
        assertThat(trailingParts.get(2).path("text").asString()).isEqualTo("Block 4 suffix");
    }

    @Test
    void surfacesPromptFeedbackBlockReasonTruncatesErrorsAt1200AndClampsUncachedInputTokens() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "promptFeedback": { "blockReason": "SAFETY" },
                                  "candidates": []
                                }
                                """)));
        assertThatThrownBy(() -> router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.LOW)))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("zero candidates")
                .hasMessageContaining("SAFETY");

        String longError = "E".repeat(1500);
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse().withStatus(400).withBody(longError)));
        assertThatThrownBy(() -> router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.LOW)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("E".repeat(1200));
                    assertThat(ex.getMessage()).doesNotContain("E".repeat(1201));
                    assertThat(ex.getMessage()).endsWith("...");
                });

        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-clamp",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": {
                                    "promptTokenCount": 100,
                                    "cachedContentTokenCount": 120,
                                    "candidatesTokenCount": 5
                                  }
                                }
                                """)));
        LlmResponse clamped = router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.NONE));
        assertThat(clamped.usage().inputTokens()).isZero();
        assertThat(clamped.usage().cacheReadInputTokens()).isEqualTo(120);
    }

    private void assertThinkingBudget(
            String model, ReasoningEffort effort, int expectedBudget, boolean expectedIncludeThoughts)
            throws Exception {
        wireMock.resetRequests();
        router.complete(basicRequest(model, effort));
        JsonNode tc = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig").path("thinkingConfig");
        assertThat(tc.path("thinkingBudget").asInt()).isEqualTo(expectedBudget);
        assertThat(tc.path("includeThoughts").asBoolean()).isEqualTo(expectedIncludeThoughts);
        assertThat(tc.has("thinkingLevel")).isFalse();
    }

    private void assertThinkingLevel(
            String model, ReasoningEffort effort, String expectedLevel, boolean expectedIncludeThoughts)
            throws Exception {
        wireMock.resetRequests();
        router.complete(basicRequest(model, effort));
        JsonNode tc = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString())
                .path("generationConfig").path("thinkingConfig");
        assertThat(tc.path("thinkingLevel").asString()).isEqualTo(expectedLevel);
        assertThat(tc.path("includeThoughts").asBoolean()).isEqualTo(expectedIncludeThoughts);
        assertThat(tc.has("thinkingBudget")).isFalse();
    }

    @Test
    void roundTripsMultiRoundFunctionCallAndThoughtSignatureWithToolResults() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-r1",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [
                                        {
                                          "functionCall": {
                                            "name": "search_chat_history",
                                            "args": { "query": "dinner" }
                                          },
                                          "thoughtSignature": "sig_round1_token"
                                        },
                                        {
                                          "functionCall": {
                                            "id": "explicit_id_1",
                                            "name": "read_chat",
                                            "args": { "limit": 5 }
                                          }
                                        }
                                      ]
                                    },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": { "promptTokenCount": 100, "candidatesTokenCount": 20 }
                                }
                                """)));

        LlmResponse round1 = router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.HIGH));
        assertThat(round1.toolCalls()).hasSize(2);
        LlmToolCall c0 = round1.toolCalls().get(0);
        LlmToolCall c1 = round1.toolCalls().get(1);
        assertThat(c0.id()).isEqualTo("call_0");
        assertThat(c0.thoughtSignature()).isEqualTo("sig_round1_token");
        assertThat(c1.id()).isEqualTo("explicit_id_1");
        assertThat(c1.thoughtSignature()).isNull();

        wireMock.resetRequests();
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-r2",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "found it" }] },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": { "promptTokenCount": 180, "candidatesTokenCount": 8 }
                                }
                                """)));

        LlmRequest round2 = LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.HIGH,
                List.of(),
                List.of(new PromptBlock("System", true)),
                List.of(
                        LlmMessage.userText("When did we have dinner?"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(
                                        LlmFixtures.toolUse(c0.id(), c0.name(), c0.arguments(), c0.thoughtSignature()),
                                        LlmFixtures.toolUse(c1.id(), c1.name(), c1.arguments(), c1.thoughtSignature())),
                                false,
                                null, List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(
                                        new LlmContentPart.ToolResultPart(
                                                c0.id(), c0.name(), "{\"matches\":[{\"id\":12}]}", false),
                                        new LlmContentPart.ToolResultPart(
                                                c1.id(), c1.name(), "plain error text", true)),
                                false,
                                null, List.of())),
                1024);

        LlmResponse resp2 = router.complete(round2);
        assertThat(resp2.textContent()).isEqualTo("found it");

        JsonNode req2 = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode contents = req2.path("contents");
        assertThat(contents).hasSize(3);

        // Model turn preserves sibling thoughtSignature only when non-blank
        JsonNode modelTurn = contents.get(1);
        assertThat(modelTurn.path("role").asString()).isEqualTo("model");
        assertThat(modelTurn.path("parts").get(0).path("functionCall").path("name").asString())
                .isEqualTo("search_chat_history");
        assertThat(modelTurn.path("parts").get(0).path("functionCall").path("args").path("query").asString())
                .isEqualTo("dinner");
        assertThat(modelTurn.path("parts").get(0).path("thoughtSignature").asString())
                .isEqualTo("sig_round1_token");
        assertThat(modelTurn.path("parts").get(1).path("functionCall").path("name").asString())
                .isEqualTo("read_chat");
        assertThat(modelTurn.path("parts").get(1).has("thoughtSignature")).isFalse();

        // Tool results serialize as role="user" functionResponse objects
        JsonNode toolResultTurn = contents.get(2);
        assertThat(toolResultTurn.path("role").asString()).isEqualTo("user");
        assertThat(toolResultTurn.path("parts")).hasSize(2);
        assertThat(toolResultTurn.path("parts").get(0).path("functionResponse").path("name").asString())
                .isEqualTo("search_chat_history");
        assertThat(toolResultTurn.path("parts").get(0).path("functionResponse").path("response").path("matches").get(0).path("id").asInt())
                .isEqualTo(12);
        assertThat(toolResultTurn.path("parts").get(1).path("functionResponse").path("name").asString())
                .isEqualTo("read_chat");
        assertThat(toolResultTurn.path("parts").get(1).path("functionResponse").path("response").path("error").asString())
                .isEqualTo("plain error text");
    }

    @Test
    void classifiesHttpErrorsAndEnforcesPerRequestTimeout() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse().withStatus(429).withBody("{\"error\":\"quota exceeded\"}")));

        assertThatThrownBy(() -> router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.LOW)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.statusCode()).isEqualTo(429);
                    assertThat(llmEx.retryable()).isTrue();
                    assertThat(llmEx.getMessage()).doesNotContain("gem-secret-key");
                });

        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse().withStatus(400).withBody("{\"error\":\"bad request\"}")));

        assertThatThrownBy(() -> router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.LOW)))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.statusCode()).isEqualTo(400);
                    assertThat(llmEx.retryable()).isFalse();
                });

        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withFixedDelay(350)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-timeout",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        GoogleGeminiLlmClient longDefaultClient =
                new GoogleGeminiLlmClient(http, JSON_MAPPER, Duration.ofSeconds(5));
        ResolvedLlmRoute route = router.resolveRoute("google:gemini-4-hydrogen");

        LlmRequest shortOverride = withTimeout(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.NONE), Duration.ofMillis(80));
        assertThatThrownBy(() -> longDefaultClient.complete(shortOverride, route))
                .isInstanceOf(LlmException.class)
                .satisfies(ex -> {
                    LlmException llmEx = (LlmException) ex;
                    assertThat(llmEx.retryable()).isTrue();
                    assertThat(llmEx.getCause()).isInstanceOf(HttpTimeoutException.class);
                });

        LlmRequest longOverride = withTimeout(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.NONE), Duration.ofSeconds(5));
        GoogleGeminiLlmClient shortDefaultClient =
                new GoogleGeminiLlmClient(http, JSON_MAPPER, Duration.ofMillis(80));
        assertThat(shortDefaultClient.complete(longOverride, route).textContent()).isEqualTo("ok");
    }

    @Test
    void emitsToolConfigFunctionCallingModeAnyOnlyWhenToolsArePresent() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-tc",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [{
                                        "functionCall": {
                                          "name": "noop",
                                          "args": { "reason": "silence" }
                                        }
                                      }]
                                    },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<LlmToolDefinition> tools = catalog.resolve(List.of("noop", "send_message"));

        // Tool-enabled Turn 2 request (prior functionResponse + new peer message) must emit toolConfig.mode = ANY
        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                tools,
                List.of(new PromptBlock("System", true)),
                List.of(
                        LlmMessage.userText("Initial burst"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(LlmFixtures.toolUse("c0", "noop", Map.of("reason", "step1"), null)),
                                false,
                                null, List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(new LlmContentPart.ToolResultPart("c0", "noop", "{\"status\":\"ok\"}", false)),
                                false,
                                null, List.of()),
                        LlmMessage.userText("Follow-up burst")),
                512));

        JsonNode withToolsBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(withToolsBody.has("tools")).isTrue();
        assertThat(withToolsBody.path("toolConfig").path("functionCallingConfig").path("mode").asString())
                .isEqualTo("ANY");

        // Tool-less request (classifiers, vision/audio summaries, style curators) must omit toolConfig completely
        wireMock.resetRequests();
        router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.NONE));

        JsonNode withoutToolsBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(withoutToolsBody.has("tools")).isFalse();
        assertThat(withoutToolsBody.has("toolConfig")).isFalse();
    }

    @Test
    void emitsSyntheticThoughtSignatureSentinelOnlyForSyntheticNullSignatureToolCalls() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-synth-1",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        DialogToolCatalog catalog = DialogToolCatalog.loadDefault();
        List<LlmToolDefinition> tools = catalog.resolve(List.of("noop", "send_message"));

        router.complete(LlmFixtures.request(
                42L,
                "tg-chat-42",
                "google:gemini-4-hydrogen",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                tools,
                List.of(new PromptBlock("System", true)),
                List.of(
                        LlmMessage.userText("Turn 0"),
                        new LlmMessage(
                                LlmMessage.Role.ASSISTANT,
                                List.of(
                                        new LlmContentPart.ToolUsePart("c_synth", "send_message", Map.of("bubbles", List.of(Map.of("text", "hi"))), null, true),
                                        new LlmContentPart.ToolUsePart("c_prod_nosig", "noop", Map.of(), null, false),
                                        new LlmContentPart.ToolUsePart("c_synth_realsig", "noop", Map.of(), "real_sig_123", true)),
                                false,
                                null, List.of()),
                        new LlmMessage(
                                LlmMessage.Role.TOOL_RESULT,
                                List.of(
                                        new LlmContentPart.ToolResultPart("c_synth", "send_message", "{\"status\":\"queued\"}", false),
                                        new LlmContentPart.ToolResultPart("c_prod_nosig", "noop", "{\"status\":\"ok\"}", false),
                                        new LlmContentPart.ToolResultPart("c_synth_realsig", "noop", "{\"status\":\"ok\"}", false)),
                                false,
                                null, List.of()),
                        LlmMessage.userText("Turn 1")),
                512));

        JsonNode reqBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode modelParts = reqBody.path("contents").get(1).path("parts");
        assertThat(modelParts).hasSize(3);
        assertThat(modelParts.get(0).path("thoughtSignature").asString())
                .isEqualTo("skip_thought_signature_validator");
        assertThat(modelParts.get(1).has("thoughtSignature")).isFalse();
        assertThat(modelParts.get(2).path("thoughtSignature").asString()).isEqualTo("real_sig_123");
    }

    @Test
    void nullCacheTtlEmitsCacheControlModeOffAndNonNullOmitsIt() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/v1beta/models/gemini-4-hydrogen:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "resp-cc-1",
                                  "modelVersion": "gemini-4-hydrogen",
                                  "candidates": [{
                                    "content": { "role": "model", "parts": [{ "text": "ok" }] },
                                    "finishReason": "STOP"
                                  }]
                                }
                                """)));

        LlmRequest oneShot = LlmFixtures.request(
                42L,
                "pacing-42",
                "google:gemini-4-hydrogen",
                null,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("Classifier", false)),
                List.of(LlmMessage.userText("hi")),
                64);
        router.complete(oneShot);

        JsonNode oneShotBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(oneShotBody.path("cacheControl").path("mode").asString()).isEqualTo("OFF");

        wireMock.resetRequests();
        router.complete(basicRequest("google:gemini-4-hydrogen", ReasoningEffort.LOW));
        JsonNode cachedBody = JSON_MAPPER.readTree(
                wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(cachedBody.has("cacheControl")).isFalse();
    }

    @Test
    void xhighAndMaxEffortsMapCleanlyForGemini25BudgetsAndGemini4ThinkingLevel() {
        Map<String, Object> g25Xhigh = GoogleGeminiLlmClient.buildThinkingConfig("gemini-2.5-pro", ReasoningEffort.XHIGH);
        assertThat(g25Xhigh).containsEntry("thinkingBudget", 16384).containsEntry("includeThoughts", true);

        Map<String, Object> g25Max = GoogleGeminiLlmClient.buildThinkingConfig("gemini-2.5-pro", ReasoningEffort.MAX);
        assertThat(g25Max).containsEntry("thinkingBudget", 24576).containsEntry("includeThoughts", true);

        Map<String, Object> g4Xhigh = GoogleGeminiLlmClient.buildThinkingConfig("gemini-4-hydrogen", ReasoningEffort.XHIGH);
        assertThat(g4Xhigh).containsEntry("thinkingLevel", "high").containsEntry("includeThoughts", true);

        Map<String, Object> g4Max = GoogleGeminiLlmClient.buildThinkingConfig("gemini-4-hydrogen", ReasoningEffort.MAX);
        assertThat(g4Max).containsEntry("thinkingLevel", "high").containsEntry("includeThoughts", true);
    }

    private static LlmRequest basicRequest(String model, ReasoningEffort effort) {
        return LlmFixtures.request(
                42L,
                "tg-chat-42",
                model,
                CacheTtl.FIVE_MINUTES,
                effort,
                List.of(),
                List.of(new PromptBlock("System rules", true)),
                List.of(LlmMessage.userText("hello")),
                1024);
    }

    private static LlmRequest withTimeout(LlmRequest base, Duration timeout) {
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
}
