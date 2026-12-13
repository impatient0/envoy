package com.impatient0.envoy.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.ModelCatalogFetcher.FetchedModel;
import com.impatient0.envoy.llm.ModelCatalogFetcher.ModelCatalogFetchException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class ModelCatalogFetcherWireMockTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private ModelCatalogFetcher fetcher;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        ModelCatalogProperties catalogProps = new ModelCatalogProperties(
                Duration.ofHours(24), Duration.ofSeconds(5), 2, Duration.ofSeconds(2));
        fetcher = new ModelCatalogFetcher(
                HttpClient.newHttpClient(),
                LlmConfiguration.deterministicJsonMapper(),
                catalogProps);
    }

    @Test
    void openRouterAllowsBlankApiKeyAndParsesModalitiesAndPricing() throws Exception {
        LlmProperties.ProviderConfig publicOpenRouter = provider(
                LlmPreset.OPENROUTER, wireMock.baseUrl() + "/openrouter/v1", "");
        assertThat(ModelCatalogFetcher.isEligible(publicOpenRouter)).isTrue();

        wireMock.stubFor(get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    {
                                      "id": "google/gemini-3-flash-preview",
                                      "name": "Google: Gemini 3 Flash Preview",
                                      "context_length": 1048576,
                                      "architecture": {
                                        "input_modalities": ["text", "image", "audio"],
                                        "output_modalities": ["text"]
                                      },
                                      "pricing": {
                                        "prompt": "0.00000015",
                                        "completion": "0.0000006"
                                      }
                                    },
                                    {
                                      "id": "openrouter/auto",
                                      "name": "Auto Router",
                                      "context_length": 200000,
                                      "architecture": {
                                        "input_modalities": ["text"],
                                        "output_modalities": ["text"]
                                      },
                                      "pricing": {
                                        "prompt": "-1",
                                        "completion": "-1"
                                      }
                                    }
                                  ]
                                }
                                """)));

        List<FetchedModel> models = fetcher.fetch("openrouter", publicOpenRouter);
        assertThat(models).hasSize(2);

        FetchedModel gemini = models.get(0);
        assertThat(gemini.modelId()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(gemini.displayName()).isEqualTo("Google: Gemini 3 Flash Preview");
        assertThat(gemini.contextLength()).isEqualTo(1048576);
        assertThat(gemini.inputModalities()).containsExactly("text", "image", "audio");
        assertThat(gemini.outputModalities()).containsExactly("text");
        assertThat(gemini.promptPricePerMillion()).isEqualTo(0.15);
        assertThat(gemini.completionPricePerMillion()).isEqualTo(0.60);

        FetchedModel auto = models.get(1);
        assertThat(auto.promptPricePerMillion()).isNull();
        assertThat(auto.completionPricePerMillion()).isNull();

        wireMock.verify(getRequestedFor(urlEqualTo("/openrouter/v1/models"))
                .withHeader("Authorization", absent()));
    }

    @Test
    void moonshotAndAiTunnelRequireApiKeyAndParseMinimalOpenAiModels() throws Exception {
        assertThat(ModelCatalogFetcher.isEligible(
                provider(LlmPreset.MOONSHOT, wireMock.baseUrl() + "/moonshot/v1", ""))).isFalse();
        assertThat(ModelCatalogFetcher.isEligible(
                provider(LlmPreset.AITUNNEL, wireMock.baseUrl() + "/aitunnel/v1", null))).isFalse();

        LlmProperties.ProviderConfig moonshot = provider(
                LlmPreset.MOONSHOT, wireMock.baseUrl() + "/moonshot/v1", "ms-key");
        LlmProperties.ProviderConfig aitunnel = provider(
                LlmPreset.AITUNNEL, wireMock.baseUrl() + "/aitunnel/v1", "at-key");

        wireMock.stubFor(get(urlEqualTo("/moonshot/v1/models"))
                .withHeader("Authorization", equalTo("Bearer ms-key"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "kimi-k2-0711-preview" }
                                  ]
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/aitunnel/v1/models"))
                .withHeader("Authorization", equalTo("Bearer at-key"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "gpt-5", "name": "GPT-5" }
                                  ]
                                }
                                """)));

        List<FetchedModel> moonshotModels = fetcher.fetch("moonshot", moonshot);
        assertThat(moonshotModels).containsExactly(
                new FetchedModel("kimi-k2-0711-preview", null, null, null, null, null, null));

        List<FetchedModel> aiTunnelModels = fetcher.fetch("aitunnel", aitunnel);
        assertThat(aiTunnelModels).containsExactly(
                new FetchedModel("gpt-5", "GPT-5", null, null, null, null, null));
    }

    @Test
    void googleGeminiStripsLegacyOpenAiSuffixFollowsPaginationRespectsMaxPagesAndFiltersGenerateContent()
            throws Exception {
        assertThat(ModelCatalogFetcher.isEligible(
                provider(LlmPreset.GOOGLE, wireMock.baseUrl() + "/google/v1beta", ""))).isFalse();

        LlmProperties.ProviderConfig google = provider(
                LlmPreset.GOOGLE, wireMock.baseUrl() + "/google/v1beta/openai", "gg-key");

        wireMock.stubFor(get(urlEqualTo("/google/v1beta/models?pageSize=1000"))
                .withHeader("x-goog-api-key", equalTo("gg-key"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "models": [
                                    {
                                      "name": "models/gemini-2.5-flash",
                                      "displayName": "Gemini 2.5 Flash",
                                      "inputTokenLimit": 1048576,
                                      "supportedGenerationMethods": ["generateContent", "countTokens"]
                                    },
                                    {
                                      "name": "models/text-embedding-004",
                                      "displayName": "Text Embedding 004",
                                      "inputTokenLimit": 2048,
                                      "supportedGenerationMethods": ["embedContent"]
                                    }
                                  ],
                                  "nextPageToken": "page-2-token"
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/google/v1beta/models?pageSize=1000&pageToken=page-2-token"))
                .withHeader("x-goog-api-key", equalTo("gg-key"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "models": [
                                    {
                                      "name": "models/gemini-2.5-pro",
                                      "displayName": "Gemini 2.5 Pro",
                                      "inputTokenLimit": 2097152,
                                      "supportedGenerationMethods": ["generateContent"]
                                    }
                                  ],
                                  "nextPageToken": "page-3-should-not-be-fetched"
                                }
                                """)));

        List<FetchedModel> models = fetcher.fetch("google", google);
        assertThat(models).containsExactly(
                new FetchedModel("gemini-2.5-flash", "Gemini 2.5 Flash", 1048576, null, null, null, null),
                new FetchedModel("gemini-2.5-pro", "Gemini 2.5 Pro", 2097152, null, null, null, null));

        // maxPages=2 stops before fetching page 3
        wireMock.verify(0, getRequestedFor(urlEqualTo(
                "/google/v1beta/models?pageSize=1000&pageToken=page-3-should-not-be-fetched")));
    }

    @Test
    void anthropicHandlesBothRootAndV1BaseUrlsPaginatesAndSetsNativeModalities() throws Exception {
        assertThat(ModelCatalogFetcher.isEligible(
                provider(LlmPreset.ANTHROPIC, wireMock.baseUrl() + "/anthropic", ""))).isFalse();

        LlmProperties.ProviderConfig anthropicRoot = provider(
                LlmPreset.ANTHROPIC, wireMock.baseUrl() + "/anthropic", "an-key");
        anthropicRoot.setAnthropicVersion("2023-06-01");

        wireMock.stubFor(get(urlEqualTo("/anthropic/v1/models?limit=1000"))
                .withHeader("x-api-key", equalTo("an-key"))
                .withHeader("anthropic-version", equalTo("2023-06-01"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "claude-sonnet-4-5", "display_name": "Claude Sonnet 4.5" }
                                  ],
                                  "has_more": true,
                                  "last_id": "claude-sonnet-4-5"
                                }
                                """)));

        wireMock.stubFor(get(urlEqualTo("/anthropic/v1/models?limit=1000&after_id=claude-sonnet-4-5"))
                .withHeader("x-api-key", equalTo("an-key"))
                .withHeader("anthropic-version", equalTo("2023-06-01"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "claude-haiku-4-5", "display_name": "Claude Haiku 4.5" }
                                  ],
                                  "has_more": false,
                                  "last_id": "claude-haiku-4-5"
                                }
                                """)));

        List<FetchedModel> models = fetcher.fetch("anthropic", anthropicRoot);
        assertThat(models).containsExactly(
                new FetchedModel(
                        "claude-sonnet-4-5",
                        "Claude Sonnet 4.5",
                        null,
                        List.of("text", "image"),
                        List.of("text"),
                        null,
                        null),
                new FetchedModel(
                        "claude-haiku-4-5",
                        "Claude Haiku 4.5",
                        null,
                        List.of("text", "image"),
                        List.of("text"),
                        null,
                        null));

        // Base URL already ending with /v1 must not double /v1/v1
        LlmProperties.ProviderConfig anthropicV1 = provider(
                LlmPreset.ANTHROPIC, wireMock.baseUrl() + "/anthropic/v1", "an-key");
        assertThat(fetcher.fetch("anthropic", anthropicV1)).hasSize(2);
    }

    @Test
    void non2xxResponseThrowsModelCatalogFetchException() {
        LlmProperties.ProviderConfig openrouter = provider(
                LlmPreset.OPENROUTER, wireMock.baseUrl() + "/openrouter/v1", "or-key");
        wireMock.stubFor(get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse().withStatus(502).withBody("bad gateway")));

        assertThatThrownBy(() -> fetcher.fetch("openrouter", openrouter))
                .isInstanceOf(ModelCatalogFetchException.class)
                .hasMessageContaining("HTTP 502");
    }

    private static LlmProperties.ProviderConfig provider(
            LlmPreset preset, String baseUrl, String apiKey) {
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(preset);
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey(apiKey);
        return cfg;
    }
}
