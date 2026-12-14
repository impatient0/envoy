package com.impatient0.envoy.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogEntryView;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogProviderStatus;
import com.impatient0.envoy.llm.ModelCatalogService.ModelCatalogResponse;
import com.impatient0.envoy.llm.ModelCatalogService.RefreshModelsResponse;
import com.impatient0.envoy.state.ModelCatalogRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class ModelCatalogServiceIntegrationTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private Jdbi jdbi;
    private ModelCatalogRepository repository;
    private LlmProperties llmProperties;
    private MutableClock clock;
    private ModelCatalogService service;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("catalog-service-test.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "catalog-service-test");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbi = stateConfig.jdbi(dataSource);
        repository = jdbi.onDemand(ModelCatalogRepository.class);

        llmProperties = new LlmProperties();
        llmProperties.setDefaultProvider("openrouter");
        llmProperties.getProviders().put("openrouter",
                provider(LlmPreset.OPENROUTER, wireMock.baseUrl() + "/openrouter/v1", ""));
        llmProperties.getProviders().put("anthropic",
                provider(LlmPreset.ANTHROPIC, wireMock.baseUrl() + "/anthropic", "an-key"));
        llmProperties.getProviders().put("google",
                provider(LlmPreset.GOOGLE, wireMock.baseUrl() + "/google/v1beta", "gg-key"));
        llmProperties.getProviders().put("moonshot",
                provider(LlmPreset.MOONSHOT, wireMock.baseUrl() + "/moonshot/v1", "ms-key"));
        llmProperties.getProviders().put("aitunnel",
                provider(LlmPreset.AITUNNEL, wireMock.baseUrl() + "/aitunnel/v1", ""));

        LlmProperties.ModelRouteConfig kimiRoute = new LlmProperties.ModelRouteConfig();
        kimiRoute.setProvider("openrouter");
        llmProperties.getModelRoutes().put("moonshotai/kimi-k3.1-pro", kimiRoute);

        LlmProperties.ModelRouteConfig textOnlyRoute = new LlmProperties.ModelRouteConfig();
        textOnlyRoute.setProvider("openrouter");
        textOnlyRoute.setSupportsVision(false);
        llmProperties.getModelRoutes().put("text-only-route", textOnlyRoute);

        LlmProperties.ModelRouteConfig unannotatedRoute = new LlmProperties.ModelRouteConfig();
        unannotatedRoute.setProvider("google");
        unannotatedRoute.setTargetModel("gemini-2.5-flash");
        llmProperties.getModelRoutes().put("fast-gemini", unannotatedRoute);

        clock = new MutableClock(Instant.parse("2026-12-14T00:00:00Z"));
        service = createService(Duration.ofSeconds(2));
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void zeroStartupNetworkCallsAndColdCachePopulatesAllEligiblePresets() {
        // Creating the service must perform zero outbound HTTP calls.
        assertThat(wireMock.getAllServeEvents()).isEmpty();

        stubAllFiveProvidersSuccess();

        ModelCatalogResponse response = service.queryModels(null, null, null, null);
        assertThat(response.defaultProvider()).isEqualTo("openrouter");
        assertThat(response.refreshing()).isFalse();

        // aitunnel has blank api-key -> unconfigured, never called over HTTP
        wireMock.verify(0, getRequestedFor(urlEqualTo("/aitunnel/v1/models")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/openrouter/v1/models")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/anthropic/v1/models?limit=1000")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/google/v1beta/models?pageSize=1000")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/moonshot/v1/models")));

        assertThat(response.providers())
                .extracting(
                        ModelCatalogProviderStatus::provider,
                        ModelCatalogProviderStatus::configured,
                        ModelCatalogProviderStatus::status,
                        ModelCatalogProviderStatus::modelCount)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("openrouter", true, "ok", 3),
                        org.assertj.core.groups.Tuple.tuple("anthropic", true, "ok", 1),
                        org.assertj.core.groups.Tuple.tuple("google", true, "ok", 1),
                        org.assertj.core.groups.Tuple.tuple("moonshot", true, "ok", 1),
                        org.assertj.core.groups.Tuple.tuple("aitunnel", false, "unconfigured", 0));

        // Verify exact LlmRouter policy_value formatting + model-route aliases
        assertThat(response.models())
                .extracting(
                        ModelCatalogEntryView::policyValue,
                        ModelCatalogEntryView::provider,
                        ModelCatalogEntryView::isRouteAlias)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("google/gemini-3-flash-preview", "openrouter", false),
                        org.assertj.core.groups.Tuple.tuple("anthropic/claude-text-only", "openrouter", false),
                        org.assertj.core.groups.Tuple.tuple("moonshotai/kimi-k3.1-pro", "openrouter", true),
                        org.assertj.core.groups.Tuple.tuple("text-only-route", "openrouter", true),
                        org.assertj.core.groups.Tuple.tuple("fast-gemini", "google", true),
                        org.assertj.core.groups.Tuple.tuple("anthropic:claude-sonnet-4-5", "anthropic", false),
                        org.assertj.core.groups.Tuple.tuple("google:gemini-2.5-flash", "google", false),
                        org.assertj.core.groups.Tuple.tuple("moonshot:kimi-k2", "moonshot", false));

        // Subsequent query within TTL makes zero outbound HTTP calls
        wireMock.resetRequests();
        ModelCatalogResponse cached = service.queryModels("gemini", null, null, 10);
        assertThat(cached.refreshing()).isFalse();
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    void softCapabilityFilteringRankingAndQueryMatching() {
        stubAllFiveProvidersSuccess();
        service.refresh(null);

        // audio: requires confirmed audio support ("supported"); excludes unsupported and unknown models.
        ModelCatalogResponse audio = service.queryModels(null, "audio", null, null);
        assertThat(audio.models())
                .extracting(ModelCatalogEntryView::policyValue, ModelCatalogEntryView::capabilityMatch)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("google/gemini-3-flash-preview", "supported"));

        // vision: requires confirmed vision support ("supported"); excludes supports-vision=false,
        // text-only, and unknown-modality models.
        ModelCatalogResponse vision = service.queryModels("gemini", "vision", null, null);
        assertThat(vision.models())
                .extracting(ModelCatalogEntryView::policyValue, ModelCatalogEntryView::capabilityMatch)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("google/gemini-3-flash-preview", "supported"));

        // Omitting capability ("Show all") returns unknown and unsupported models as well.
        ModelCatalogResponse allGemini = service.queryModels("gemini", null, null, null);
        assertThat(allGemini.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .contains("google/gemini-3-flash-preview", "fast-gemini", "google:gemini-2.5-flash");

        // Prefix query match on unannotated vs supported when capability is omitted
        ModelCatalogResponse allTextOnly = service.queryModels("text-only-route", null, null, null);
        assertThat(allTextOnly.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .containsExactly("text-only-route");
    }

    @Test
    void crossReferencesMissingNonPricingMetadataByExactIdThenStrictVendorLeaf() {
        wireMock.stubFor(get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    {
                                      "id": "google/gemini-3-flash-preview",
                                      "name": "OpenRouter: Gemini 3 Flash",
                                      "context_length": 1000000,
                                      "architecture": {
                                        "input_modalities": ["text", "image", "audio"],
                                        "output_modalities": ["text"]
                                      },
                                      "pricing": { "prompt": "0.00000015", "completion": "0.0000006" }
                                    },
                                    {
                                      "id": "anthropic/claude-haiku-4.5",
                                      "name": "Anthropic: Claude Haiku 4.5",
                                      "context_length": 200000,
                                      "architecture": {
                                        "input_modalities": ["text", "image"],
                                        "output_modalities": ["text"]
                                      },
                                      "pricing": { "prompt": "0.0000008", "completion": "0.000004" }
                                    }
                                  ]
                                }
                                """)));
        wireMock.stubFor(get(urlEqualTo("/google/v1beta/models?pageSize=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "models": [
                                    {
                                      "name": "models/gemini-3-flash-preview",
                                      "displayName": "Gemini 3 Flash Direct",
                                      "inputTokenLimit": 1048576,
                                      "supportedGenerationMethods": ["generateContent"]
                                    }
                                  ]
                                }
                                """)));
        // Moonshot (OpenAI-compat) exposes bare IDs with zero metadata
        wireMock.stubFor(get(urlEqualTo("/moonshot/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "claude-haiku-4.5" },
                                    { "id": "google/gemini-3-flash-preview" },
                                    { "id": "mystery-model" }
                                  ]
                                }
                                """)));
        stubAnthropicEmpty();

        service.refresh(null);

        // 1. Google direct keeps its own displayName + contextLength, inherits modalities via <vendor>/<leaf> <-> <leaf>,
        //    and NEVER copies OpenRouter pricing.
        ModelCatalogResponse googleAudio = service.queryModels("gemini-3-flash", "audio", null, null);
        assertThat(googleAudio.models())
                .filteredOn(m -> "google:gemini-3-flash-preview".equals(m.policyValue()))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.displayName()).isEqualTo("Gemini 3 Flash Direct");
                    assertThat(m.contextLength()).isEqualTo(1048576);
                    assertThat(m.inputModalities()).containsExactlyInAnyOrder("text", "image", "audio");
                    assertThat(m.outputModalities()).containsExactly("text");
                    assertThat(m.promptPricePerMillion()).isNull();
                    assertThat(m.completionPricePerMillion()).isNull();
                    assertThat(m.capabilityMatch()).isEqualTo("supported");
                });

        // 2. Exact model_id match on moonshot inherits all non-pricing metadata, never pricing.
        assertThat(googleAudio.models())
                .filteredOn(m -> "moonshot:google/gemini-3-flash-preview".equals(m.policyValue()))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.displayName()).isEqualTo("OpenRouter: Gemini 3 Flash");
                    assertThat(m.contextLength()).isEqualTo(1000000);
                    assertThat(m.inputModalities()).containsExactlyInAnyOrder("text", "image", "audio");
                    assertThat(m.promptPricePerMillion()).isNull();
                    assertThat(m.completionPricePerMillion()).isNull();
                });

        // 3. Bare claude-haiku-4.5 on moonshot inherits text+image from openrouter, so it is EXCLUDED from audio
        //    and INCLUDED in vision (while mystery-model with unknown modalities is excluded from both).
        assertThat(googleAudio.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .doesNotContain("moonshot:claude-haiku-4.5", "moonshot:mystery-model");

        ModelCatalogResponse vision = service.queryModels("haiku", "vision", null, null);
        assertThat(vision.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .containsExactlyInAnyOrder("anthropic/claude-haiku-4.5", "moonshot:claude-haiku-4.5");
        assertThat(vision.models())
                .filteredOn(m -> "moonshot:claude-haiku-4.5".equals(m.policyValue()))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.displayName()).isEqualTo("Anthropic: Claude Haiku 4.5");
                    assertThat(m.contextLength()).isEqualTo(200000);
                    assertThat(m.promptPricePerMillion()).isNull();
                });
    }

    @Test
    void coldCacheBoundedWaitReturnsPromptlyWithRefreshingTrueWhenSlow() {
        service = createService(Duration.ofMillis(120));
        wireMock.stubFor(get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse()
                        .withFixedDelay(450)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                { "data": [{ "id": "google/gemini-3-flash-preview", "name": "Gemini 3 Flash" }] }
                                """)));
        stubAnthropicEmpty();
        stubGoogleEmpty();
        stubMoonshotEmpty();

        ModelCatalogResponse coldTimedOut = service.queryModels(null, null, null, null);
        assertThat(coldTimedOut.refreshing()).isTrue();

        // Wait for background virtual thread to finish and confirm cache populated
        awaitCondition(() -> !service.queryModels(null, null, null, null).refreshing());
        ModelCatalogResponse populated = service.queryModels(null, null, null, null);
        assertThat(populated.refreshing()).isFalse();
        assertThat(populated.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .contains("google/gemini-3-flash-preview");
    }

    @Test
    void warmStaleTtlCoalescesConcurrentRefreshesAndIsolatesPartialProviderFailures() throws Exception {
        stubAllFiveProvidersSuccess();
        service.refresh(null);

        // Advance clock past 24h TTL and make anthropic fail with HTTP 500 while openrouter gets a new model.
        clock.advance(Duration.ofHours(25));
        wireMock.resetAll();
        wireMock.stubFor(get(urlEqualTo("/openrouter/v1/models"))
                .willReturn(aResponse()
                        .withFixedDelay(150)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "openai/gpt-5", "name": "GPT-5" }
                                  ]
                                }
                                """)));
        wireMock.stubFor(get(urlEqualTo("/anthropic/v1/models?limit=1000"))
                .willReturn(aResponse().withStatus(500).withBody("upstream down")));
        stubGoogleEmpty();
        stubMoonshotEmpty();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<ModelCatalogResponse>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> service.queryModels(null, null, null, null));
            }
            List<Future<ModelCatalogResponse>> futures = pool.invokeAll(calls);
            for (Future<ModelCatalogResponse> f : futures) {
                ModelCatalogResponse r = f.get();
                // Warm cache returns pre-refresh entries immediately while background refresh runs
                assertThat(r.refreshing()).isTrue();
                assertThat(r.models())
                        .extracting(ModelCatalogEntryView::policyValue)
                        .contains("google/gemini-3-flash-preview");
            }
        } finally {
            pool.shutdownNow();
        }

        // Wait for background refresh completion
        awaitCondition(() -> {
            ModelCatalogResponse current = service.queryModels(null, null, null, null);
            return !current.refreshing()
                    && current.models().stream().anyMatch(m -> "openai/gpt-5".equals(m.policyValue()));
        });

        // Coalesced single-flight: exactly 1 request per eligible provider despite 4 concurrent callers
        wireMock.verify(1, getRequestedFor(urlEqualTo("/openrouter/v1/models")));
        wireMock.verify(1, getRequestedFor(urlEqualTo("/anthropic/v1/models?limit=1000")));

        // Partial failure isolation: anthropic status is "error", yet its last known good row is retained!
        ModelCatalogResponse after = service.queryModels(null, null, null, null);
        assertThat(after.providers())
                .filteredOn(p -> "anthropic".equals(p.provider()))
                .singleElement()
                .satisfies(p -> {
                    assertThat(p.status()).isEqualTo("error");
                    assertThat(p.error()).contains("HTTP 500");
                    assertThat(p.modelCount()).isEqualTo(1);
                    assertThat(p.fetchedAt()).isEqualTo(Instant.parse("2026-12-14T00:00:00Z"));
                });
        assertThat(after.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .contains("openai/gpt-5", "anthropic:claude-sonnet-4-5");
    }

    @Test
    void dynamicProviderAddRemoveReconciliationAndDefaultProviderPrefixSwitching() {
        stubAllFiveProvidersSuccess();
        service.refresh(null);

        // Switch default provider to anthropic -> anthropic models become bare, openrouter models get prefix
        llmProperties.setDefaultProvider("anthropic");
        ModelCatalogResponse switched = service.queryModels(null, null, null, null);
        assertThat(switched.defaultProvider()).isEqualTo("anthropic");
        assertThat(switched.models())
                .extracting(ModelCatalogEntryView::policyValue)
                .contains("claude-sonnet-4-5", "openrouter:google/gemini-3-flash-preview");

        // Remove moonshot and add a new dynamic custom provider
        llmProperties.getProviders().remove("moonshot");
        llmProperties.getProviders().put(
                "local-vllm", provider(LlmPreset.AITUNNEL, wireMock.baseUrl() + "/vllm/v1", "vllm-key"));
        wireMock.stubFor(get(urlEqualTo("/vllm/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                { "data": [{ "id": "qwen3-32b", "name": "Qwen 3 32B" }] }
                                """)));

        // Removed provider is excluded from query results immediately even before refresh prunes SQLite
        ModelCatalogResponse immediate = service.queryModels(null, null, null, null);
        assertThat(immediate.providers())
                .extracting(ModelCatalogProviderStatus::provider)
                .doesNotContain("moonshot")
                .contains("local-vllm");
        assertThat(immediate.models())
                .extracting(ModelCatalogEntryView::provider)
                .doesNotContain("moonshot");

        // Explicit refresh prunes moonshot from SQLite and populates local-vllm
        RefreshModelsResponse refreshed = service.refresh(null);
        assertThat(refreshed.providers())
                .filteredOn(p -> "local-vllm".equals(p.provider()))
                .singleElement()
                .satisfies(p -> {
                    assertThat(p.status()).isEqualTo("ok");
                    assertThat(p.modelCount()).isEqualTo(1);
                });
        assertThat(repository.findProvider("moonshot")).isEmpty();
        assertThat(repository.findEntriesByProvider("moonshot")).isEmpty();
    }

    @Test
    void validatesCapabilityLimitAndUnknownRefreshProvider() {
        assertThatThrownBy(() -> service.queryModels(null, "video", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid capability");
        assertThatThrownBy(() -> service.queryModels(null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit must be between 1 and 200");
        assertThatThrownBy(() -> service.queryModels(null, null, null, 201))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit must be between 1 and 200");
        assertThatThrownBy(() -> service.refresh("nonexistent"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown LLM provider");
    }

    private ModelCatalogService createService(Duration coldStartWait) {
        ModelCatalogProperties catalogProps = new ModelCatalogProperties(
                Duration.ofHours(24), Duration.ofSeconds(5), 5, coldStartWait);
        ModelCatalogFetcher fetcher = new ModelCatalogFetcher(
                HttpClient.newHttpClient(), LlmConfiguration.deterministicJsonMapper(), catalogProps);
        return new ModelCatalogService(
                llmProperties,
                catalogProps,
                repository,
                fetcher,
                LlmConfiguration.deterministicJsonMapper(),
                jdbi,
                clock);
    }

    private void stubAllFiveProvidersSuccess() {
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
                                      "pricing": { "prompt": "0.00000015", "completion": "0.00000060" }
                                    },
                                    {
                                      "id": "moonshotai/kimi-k3.1-pro",
                                      "name": "MoonshotAI: Kimi K3.1 Pro",
                                      "context_length": 128000,
                                      "architecture": {
                                        "input_modalities": ["text", "image"],
                                        "output_modalities": ["text"]
                                      }
                                    },
                                    {
                                      "id": "anthropic/claude-text-only",
                                      "name": "Claude Text Only",
                                      "architecture": {
                                        "input_modalities": ["text"],
                                        "output_modalities": ["text"]
                                      }
                                    }
                                  ]
                                }
                                """)));
        wireMock.stubFor(get(urlEqualTo("/anthropic/v1/models?limit=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "claude-sonnet-4-5", "display_name": "Claude Sonnet 4.5" }
                                  ],
                                  "has_more": false
                                }
                                """)));
        wireMock.stubFor(get(urlEqualTo("/google/v1beta/models?pageSize=1000"))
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
                                      "supportedGenerationMethods": ["generateContent"]
                                    }
                                  ]
                                }
                                """)));
        wireMock.stubFor(get(urlEqualTo("/moonshot/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "data": [
                                    { "id": "kimi-k2" }
                                  ]
                                }
                                """)));
    }

    private void stubAnthropicEmpty() {
        wireMock.stubFor(get(urlEqualTo("/anthropic/v1/models?limit=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"data\":[],\"has_more\":false}")));
    }

    private void stubGoogleEmpty() {
        wireMock.stubFor(get(urlEqualTo("/google/v1beta/models?pageSize=1000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"models\":[]}")));
    }

    private void stubMoonshotEmpty() {
        wireMock.stubFor(get(urlEqualTo("/moonshot/v1/models"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"data\":[]}")));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting", ex);
            }
        }
        throw new AssertionError("Condition not met within timeout");
    }

    private static LlmProperties.ProviderConfig provider(
            LlmPreset preset, String baseUrl, String apiKey) {
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(preset);
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey(apiKey);
        return cfg;
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
