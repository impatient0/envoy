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
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LlmUrgencyClassifierWireMockTest {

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
        cfg.setMaxTokens(2048);
        llmProps.getProviders().put("openrouter", cfg);

        HttpClient httpClient = HttpClient.newHttpClient();
        llmRouter = new LlmRouter(
                llmProps,
                new OpenAiCompletionsLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)),
                new AnthropicMessagesLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(5)));
    }

    @Test
    void classifiesNormalUrgentAndEmergencyWithReasoningEffortNone() throws Exception {
        PolicyCatalog catalog = withClassifier(baseCatalog, true, "google/gemini-3-flash", Duration.ofSeconds(3), 32);
        LlmUrgencyClassifier classifier = new LlmUrgencyClassifier(llmRouter, catalog);
        assertThat(classifier.isAvailable()).isTrue();

        List<WebhookBurstMessage> burst = List.of(
                new WebhookBurstMessage(1L, "locked out of the apartment!!", null, null, null, null, false, null));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("EMERGENCY")));
        assertThat(classifier.classify(10L, burst)).isEqualTo(WakeUrgency.EMERGENCY);

        String rawRequest = wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString();
        JsonNode req = JSON_MAPPER.readTree(rawRequest);
        assertThat(req.get("max_tokens").asInt()).isEqualTo(32);
        assertThat(req.has("reasoning_effort")).isFalse();
        assertThat(req.get("reasoning").get("enabled").asBoolean()).isFalse();
        assertThat(rawRequest)
                .contains("sarcastic banter")
                .contains("dark humor")
                .contains("memes/stickers")
                .contains("hyperbole");
        assertThat(req.get("messages").get(0).get("content").get(0).get("text").asString())
                .isEqualTo(PromptResourceLoader.loadClasspathResource(LlmUrgencyClassifier.SYSTEM_PROMPT_CLASSPATH));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("urgent")));
        assertThat(classifier.classify(10L, burst)).isEqualTo(WakeUrgency.URGENT);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("NORMAL")));
        assertThat(classifier.classify(10L, burst)).isEqualTo(WakeUrgency.NORMAL);
    }

    @Test
    void failsOpenToNormalOnErrorTimeoutOrUnconfiguredClassifier() {
        List<WebhookBurstMessage> burst = List.of(
                new WebhookBurstMessage(1L, "help asap", null, null, null, null, false, null));

        // 1. Disabled / blank model
        assertThat(new LlmUrgencyClassifier(llmRouter, baseCatalog).isAvailable()).isFalse();
        assertThat(new LlmUrgencyClassifier(llmRouter, baseCatalog).classify(10L, burst))
                .isEqualTo(WakeUrgency.NORMAL);

        // 2. HTTP 500 error -> fails open to NORMAL
        PolicyCatalog enabled = withClassifier(baseCatalog, true, "google/gemini-3-flash", Duration.ofMillis(200), 32);
        LlmUrgencyClassifier classifier = new LlmUrgencyClassifier(llmRouter, enabled);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(500).withBody("boom")));
        assertThat(classifier.classify(10L, burst)).isEqualTo(WakeUrgency.NORMAL);

        // 3. Timeout -> fails open to NORMAL
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("EMERGENCY").withFixedDelay(800)));
        assertThat(classifier.classify(10L, burst)).isEqualTo(WakeUrgency.NORMAL);
    }

    @Test
    void togglesAvailabilityDynamicallyWhenPolicyCatalogReloads() {
        AtomicReference<PolicyCatalog> ref = new AtomicReference<>(baseCatalog);
        PolicyCatalogProvider provider = new PolicyCatalogProvider() {
            @Override
            public PolicyCatalog current() {
                return ref.get();
            }

            @Override
            public ReloadResult reload() {
                return ReloadResult.success(false, ref.get(), Instant.now());
            }
        };
        LlmUrgencyClassifier classifier = new LlmUrgencyClassifier(llmRouter, provider);
        assertThat(classifier.isAvailable()).isFalse();

        ref.set(withClassifier(baseCatalog, true, "google/gemini-3-flash", Duration.ofSeconds(3), 32));
        assertThat(classifier.isAvailable()).isTrue();
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(chatResponse("URGENT")));
        assertThat(classifier.classify(10L, List.of(
                new WebhookBurstMessage(1L, "meeting moved up 30 mins", null, null, null, null, false, null))))
                .isEqualTo(WakeUrgency.URGENT);
    }

    private static PolicyCatalog withClassifier(
            PolicyCatalog base, boolean enabled, String model, Duration timeout, int maxTokens) {
        PolicyCatalog.Defaults d = base.defaults();
        PolicyCatalog.Defaults.SemanticClassifier sc = d.semanticClassifier();
        PolicyCatalog.Defaults updated = d.withSemanticClassifier(
                new PolicyCatalog.Defaults.SemanticClassifier(
                        model,
                        timeout,
                        maxTokens,
                        enabled,
                        sc.pacingEnabled(),
                        sc.pacingTimeout(),
                        sc.dwellBoosts(),
                        sc.patienceValues()));
        return new PolicyCatalog(
                updated, base.toolpacks(), base.primaryProfiles(), base.modifiers(), base.chatOverrides());
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder chatResponse(String text) {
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
                          "usage": { "prompt_tokens": 50, "completion_tokens": 1 }
                        }
                        """.formatted(text));
    }
}
