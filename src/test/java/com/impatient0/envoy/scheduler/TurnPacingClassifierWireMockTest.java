package com.impatient0.envoy.scheduler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.PromptResourceLoader;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class TurnPacingClassifierWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private LlmRouter llmRouter;
    private PolicyCatalog baseCatalog;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        baseCatalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(1024);
        llmProps.getProviders().put("openrouter", cfg);

        HttpClient httpClient = HttpClient.newHttpClient();
        llmRouter = new LlmRouter(
                llmProps,
                new OpenAiCompletionsLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)),
                new AnthropicMessagesLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)));
    }

    @Test
    void deterministicBaselineDistinguishesQuestionsClosingsAndNormalTurns() {
        var question = TurnPacingClassifier.deterministicBaseline(List.of("are you free tonight?"));
        assertThat(question.dwell()).isEqualTo(TurnPacingClassifier.Level.HIGH);
        assertThat(question.patience()).isEqualTo(TurnPacingClassifier.Level.NORMAL);
        assertThat(question.llmClassified()).isFalse();

        var closingEn = TurnPacingClassifier.deterministicBaseline(List.of("ok!"));
        assertThat(closingEn.dwell()).isEqualTo(TurnPacingClassifier.Level.LOW);

        var closingRu = TurnPacingClassifier.deterministicBaseline(List.of("хорошо."));
        assertThat(closingRu.dwell()).isEqualTo(TurnPacingClassifier.Level.LOW);

        var normal = TurnPacingClassifier.deterministicBaseline(List.of("I will check the contract tomorrow morning"));
        assertThat(normal.dwell()).isEqualTo(TurnPacingClassifier.Level.NORMAL);

        var mixedQuestionAndSticker = TurnPacingClassifier.deterministicBaseline(
                List.of("[reaction: 👍]", "are you free tonight?", "[sticker: grinning cat]"));
        assertThat(mixedQuestionAndSticker.dwell()).isEqualTo(TurnPacingClassifier.Level.HIGH);

        var mixedClosingAndSticker = TurnPacingClassifier.deterministicBaseline(
                List.of("ok!", "[sticker: wave]"));
        assertThat(mixedClosingAndSticker.dwell()).isEqualTo(TurnPacingClassifier.Level.LOW);

        var markerOnly = TurnPacingClassifier.deterministicBaseline(List.of("[sticker: wave]"));
        assertThat(markerOnly.dwell()).isEqualTo(TurnPacingClassifier.Level.NORMAL);
    }

    @Test
    void classifiesViaSharedSemanticClassifierAndMapsDwellAndPatience() throws Exception {
        PolicyCatalog enabled = withPacingClassifier(baseCatalog, true, "google/gemini-3-flash", Duration.ofSeconds(2));
        TurnPacingClassifier classifier = new TurnPacingClassifier(llmRouter, enabled, JSON_MAPPER);
        assertThat(classifier.isAvailable()).isTrue();

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("```json\n{\"dwell\": \"high\", \"patience\": \"low\"}\n```")));

        TurnPacingClassifier.PacingDecision decision = classifier.classify(
                10L,
                List.of(new TurnPacingClassifier.TurnContextLine("peer", "heading out now")),
                List.of("wait grab the keys too"));
        assertThat(decision.llmClassified()).isTrue();
        assertThat(decision.dwell()).isEqualTo(TurnPacingClassifier.Level.HIGH);
        assertThat(decision.patience()).isEqualTo(TurnPacingClassifier.Level.LOW);

        JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(req.get("messages").get(0).get("content").get(0).get("text").asString())
                .isEqualTo(PromptResourceLoader.loadClasspathResource(TurnPacingClassifier.SYSTEM_PROMPT_CLASSPATH));

        assertThat(classifier.resolveDwellBoost(TurnPacingClassifier.Level.HIGH)).isEqualTo(0.60);
        assertThat(classifier.resolvePatience(TurnPacingClassifier.Level.LOW, 0.72)).isEqualTo(0.25);
        assertThat(classifier.resolvePatience(TurnPacingClassifier.Level.NORMAL, 0.72)).isEqualTo(0.72);
        assertThat(classifier.resolvePatience(TurnPacingClassifier.Level.HIGH, 0.72)).isEqualTo(0.90);
    }

    @Test
    void failsOpenToDeterministicBaselineOnTimeoutErrorOrInvalidJson() {
        PolicyCatalog enabled = withPacingClassifier(baseCatalog, true, "google/gemini-3-flash", Duration.ofMillis(200));
        TurnPacingClassifier classifier = new TurnPacingClassifier(llmRouter, enabled, JSON_MAPPER);

        // Timeout -> deterministic baseline (question -> HIGH)
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("{\"dwell\":\"low\",\"patience\":\"low\"}").withFixedDelay(700)));
        var timedOut = classifier.classify(10L, List.of(), List.of("still coming?"));
        assertThat(timedOut.llmClassified()).isFalse();
        assertThat(timedOut.dwell()).isEqualTo(TurnPacingClassifier.Level.HIGH);

        // Malformed JSON -> deterministic baseline (closing -> LOW)
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("not json at all")));
        var malformed = classifier.classify(10L, List.of(), List.of("ok"));
        assertThat(malformed.llmClassified()).isFalse();
        assertThat(malformed.dwell()).isEqualTo(TurnPacingClassifier.Level.LOW);
    }

    private static PolicyCatalog withPacingClassifier(
            PolicyCatalog base, boolean enabled, String model, Duration pacingTimeout) {
        PolicyCatalog.Defaults d = base.defaults();
        PolicyCatalog.Defaults.SemanticClassifier sc = d.semanticClassifier();
        return new PolicyCatalog(
                d.withSemanticClassifier(new PolicyCatalog.Defaults.SemanticClassifier(
                        model,
                        sc.timeout(),
                        sc.maxTokens(),
                        sc.urgencyEnabled(),
                        enabled,
                        pacingTimeout,
                        sc.dwellBoosts(),
                        sc.patienceValues())),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder chatResponse(String text) {
        String escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {
                          "id": "resp-1",
                          "model": "test-model",
                          "choices": [{
                            "message": { "role": "assistant", "content": "%s" },
                            "finish_reason": "stop"
                          }],
                          "usage": { "prompt_tokens": 40, "completion_tokens": 12 }
                        }
                        """.formatted(escaped));
    }
}
