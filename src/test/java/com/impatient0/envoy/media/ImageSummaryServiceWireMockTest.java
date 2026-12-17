package com.impatient0.envoy.media;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.state.MediaArtifact;
import com.impatient0.envoy.state.MediaArtifactRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.MediaFixtures;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ImageSummaryServiceWireMockTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;
    private MediaArtifactRepository artifactRepo;
    private LlmProperties llmProps;
    private ImageSummaryService summaryService;
    private ResolvedPolicy friendPolicy;

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("summary-test.db"));
        hc.setDriverClassName("org.sqlite.JDBC");
        hc.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(hc);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        StateConfiguration stateConfig = new StateConfiguration();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        artifactRepo = stateConfig.mediaArtifactRepository(jdbi);

        PolicyCatalog catalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        friendPolicy = PolicyResolver.forStaticCatalog(catalog).resolve(101L, List.of("friend"));

        llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(LlmPreset.OPENROUTER);
        cfg.setBaseUrl(wireMock.baseUrl() + "/v1");
        cfg.setApiKey("test-key");
        cfg.setMaxTokens(512);
        llmProps.getProviders().put("openrouter", cfg);

        LlmRouter router = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        MediaProperties mediaProps = new MediaProperties();
        mediaProps.getVisionSummary().setContextMessageCount(6);
        summaryService = MediaFixtures.imageSummaryService(
                router, artifactRepo, mediaProps, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void generatesContextAwareSummaryOnVirtualThreadPreservesExistingTranscriptAndSkipsIfCached()
            throws Exception {
        // Pre-seed existing video transcript on (101, 50) to verify summary upsert preserves transcript.
        artifactRepo.upsert(new MediaArtifact(
                101L, 50L, "video", "video/mp4", 1024L, 5.0,
                "check out this coffee machine", "enthusiastic", null, null, "google/gemini-3-flash", NOW, NOW));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "sum-1",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "Silver espresso machine pulling a double shot on a wooden counter." },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        AtomicBoolean ranOnVirtualThread = new AtomicBoolean(false);
        MediaProperties mediaProps = new MediaProperties();
        mediaProps.getVisionSummary().setContextMessageCount(6);
        LlmRouter router = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        ImageSummaryService vtCheckedService = new ImageSummaryService(
                router,
                artifactRepo,
                mediaProps,
                Clock.fixed(NOW, ZoneOffset.UTC),
                task -> Thread.ofVirtual().start(() -> {
                    ranOnVirtualThread.set(Thread.currentThread().isVirtual());
                    task.run();
                }));

        Optional<String> result = vtCheckedService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                101L,
                50L,
                "video",
                "image/jpeg",
                1024L,
                5.0,
                "look at this setup",
                friendPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of("[#48] peer: thinking about upgrading my kitchen", "[#49] owner: nice! send a pic"))).join();

        assertThat(ranOnVirtualThread).isTrue();
        assertThat(result).contains("Silver espresso machine pulling a double shot on a wooden counter.");

        MediaArtifact stored = artifactRepo.findByChatIdAndMsgId(101L, 50L).orElseThrow();
        assertThat(stored.summaryText()).isEqualTo("Silver espresso machine pulling a double shot on a wooden counter.");
        assertThat(stored.transcript()).isEqualTo("check out this coffee machine");
        assertThat(stored.toneNote()).isEqualTo("enthusiastic");

        JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(req.get("model").asString()).isEqualTo(friendPolicy.model());
        assertThat(req.has("prompt_cache_key")).isFalse();
        assertThat(req.get("messages").get(0).get("content").asString())
                .isEqualTo(PromptResourceLoader.loadClasspathResource(ImageSummaryService.SYSTEM_PROMPT_CLASSPATH));
        assertThat(req.get("messages").get(1).get("content").get(0).get("text").asString())
                .contains("thinking about upgrading my kitchen")
                .contains("look at this setup");

        // Second call when summary_text already exists must hit cache without calling LLM.
        wireMock.resetRequests();
        Optional<String> cached = summaryService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                101L,
                50L,
                "video",
                "image/jpeg",
                1024L,
                5.0,
                "look at this setup",
                friendPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of())).join();
        assertThat(cached).contains("Silver espresso machine pulling a double shot on a wooden counter.");
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void handlesFailureGracefullyWithoutThrowingAndUsesExplicitVisionSummaryModel() {
        ResolvedPolicy customSummaryPolicy = PolicyFixtures.resolvedPolicyBuilder(friendPolicy)
                .chatId(102L)
                .chatOverrideApplied(false)
                .visionSummaryModel("google/gemini-3-flash")
                .build();

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(500).withBody("upstream error")));

        Optional<String> result = summaryService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                102L,
                88L,
                "photo",
                "image/jpeg",
                500L,
                null,
                null,
                customSummaryPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of())).join();

        assertThat(result).isEmpty();
        assertThat(artifactRepo.findByChatIdAndMsgId(102L, 88L)).isEmpty();
        JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        assertThat(req.get("model").asString()).isEqualTo("google/gemini-3-flash");
    }

    @Test
    void propagatesVisionSummaryTimeoutOnLlmRequestAndEnforcesItIndependentlyOfClientTimeout() {
        MediaProperties mediaProps = new MediaProperties();
        mediaProps.getVisionSummary().setTimeout(Duration.ofMillis(80));

        AtomicReference<LlmRequest> captured = new AtomicReference<>();
        LlmRouter capturingRouter = LlmFixtures.interceptingRouter(
                llmProps,
                Duration.ofSeconds(10),
                (request, delegate) -> {
                    captured.set(request);
                    return new LlmResponse("sum-cap", request.model(), "Espresso cup on wood.", null, List.of(), List.of(), "stop", LlmUsage.ZERO, 1L);
                });

        ImageSummaryService capturingService = new ImageSummaryService(
                capturingRouter, artifactRepo, mediaProps, Clock.fixed(NOW, ZoneOffset.UTC), Runnable::run);

        Optional<String> capturedResult = capturingService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                103L,
                91L,
                "photo",
                "image/jpeg",
                256L,
                null,
                null,
                friendPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of())).join();

        assertThat(capturedResult).contains("Espresso cup on wood.");
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().requestTimeout()).isEqualTo(Duration.ofMillis(80));

        // Verify end-to-end HTTP enforcement against WireMock when client default (10s) > vision summary timeout (80ms).
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withFixedDelay(350)
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"late\",\"model\":\"x\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"late\"}}]}")));

        LlmRouter wireRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        ImageSummaryService wireService = new ImageSummaryService(
                wireRouter, artifactRepo, mediaProps, Clock.fixed(NOW, ZoneOffset.UTC), Runnable::run);

        Optional<String> timedOutResult = wireService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                104L,
                92L,
                "photo",
                "image/jpeg",
                256L,
                null,
                null,
                friendPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of())).join();

        assertThat(timedOutResult).isEmpty();
        assertThat(artifactRepo.findByChatIdAndMsgId(104L, 92L)).isEmpty();
    }

    @Test
    void succeedsWhenMandatoryReasoningOpenRouterModelRejectsDisabledReasoningWithVisionSummaryModelSame()
            throws Exception {
        ResolvedPolicy sameModelPolicy = PolicyFixtures.resolvedPolicyBuilder(friendPolicy)
                .chatId(105L)
                .chatOverrideApplied(false)
                .model("openai/gpt-5-mini")
                .visionSummaryModel("same")
                .build();

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("summary-mandatory-reasoning")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"Reasoning is mandatory for this endpoint and cannot be disabled.\",\"code\":400}}"))
                .willSetStateTo("retried"));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("summary-mandatory-reasoning")
                .whenScenarioStateIs("retried")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "sum-retry-1",
                                  "model": "openai/gpt-5-mini",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "Two iced lattes and a paper receipt on a wooden cafe table."
                                    },
                                    "finish_reason": "stop"
                                  }],
                                  "usage": {
                                    "prompt_tokens": 210,
                                    "completion_tokens": 195,
                                    "completion_tokens_details": { "reasoning_tokens": 170 }
                                  }
                                }
                                """)));

        Optional<String> result = summaryService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                105L,
                93L,
                "photo",
                "image/jpeg",
                1024L,
                null,
                "coffee break",
                sameModelPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of("[#92] peer: grabbed coffee"))).join();

        assertThat(result).contains("Two iced lattes and a paper receipt on a wooden cafe table.");
        MediaArtifact stored = artifactRepo.findByChatIdAndMsgId(105L, 93L).orElseThrow();
        assertThat(stored.summaryText()).isEqualTo("Two iced lattes and a paper receipt on a wooden cafe table.");

        wireMock.verify(2, postRequestedFor(urlEqualTo("/v1/chat/completions")));
        var events = wireMock.getAllServeEvents();
        JsonNode initialReq = JSON_MAPPER.readTree(events.get(1).getRequest().getBodyAsString());
        assertThat(initialReq.path("model").asString()).isEqualTo("openai/gpt-5-mini");
        assertThat(initialReq.path("reasoning").path("enabled").asBoolean()).isFalse();
        assertThat(initialReq.path("max_tokens").asInt()).isEqualTo(256);

        JsonNode retryReq = JSON_MAPPER.readTree(events.get(0).getRequest().getBodyAsString());
        assertThat(retryReq.path("model").asString()).isEqualTo("openai/gpt-5-mini");
        assertThat(retryReq.path("reasoning").path("effort").asString()).isEqualTo("low");
        assertThat(retryReq.path("reasoning").has("enabled")).isFalse();
        assertThat(retryReq.path("max_tokens").asInt()).isGreaterThanOrEqualTo(1024);
    }

    @Test
    void enforcesMaxOutputTokensFloorForMandatoryThinkingNativeGoogleGeminiProWithVisionSummaryModelSame()
            throws Exception {
        LlmProperties.ProviderConfig googleCfg = new LlmProperties.ProviderConfig();
        googleCfg.setPreset(LlmPreset.GOOGLE);
        googleCfg.setBaseUrl(wireMock.baseUrl() + "/google/v1beta");
        googleCfg.setApiKey("gem-test-key");
        googleCfg.setMaxTokens(512);
        llmProps.getProviders().put("google", googleCfg);

        LlmRouter googleRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        MediaProperties mediaProps = new MediaProperties();
        mediaProps.getVisionSummary().setContextMessageCount(6);
        ImageSummaryService googleSummaryService = new ImageSummaryService(
                googleRouter, artifactRepo, mediaProps, Clock.fixed(NOW, ZoneOffset.UTC), Runnable::run);

        ResolvedPolicy sameGeminiProPolicy = PolicyFixtures.resolvedPolicyBuilder(friendPolicy)
                .chatId(106L)
                .chatOverrideApplied(false)
                .model("google:gemini-3.1-pro")
                .visionSummaryModel("same")
                .build();

        wireMock.stubFor(post(urlEqualTo("/google/v1beta/models/gemini-3.1-pro:generateContent"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "responseId": "gem-sum-1",
                                  "modelVersion": "gemini-3.1-pro",
                                  "candidates": [{
                                    "content": {
                                      "role": "model",
                                      "parts": [{ "text": "Two iced lattes and a paper receipt on a wooden cafe table." }]
                                    },
                                    "finishReason": "STOP"
                                  }],
                                  "usageMetadata": {
                                    "promptTokenCount": 210,
                                    "candidatesTokenCount": 18,
                                    "thoughtsTokenCount": 140
                                  }
                                }
                                """)));

        Optional<String> result = googleSummaryService.summarizeAsync(new ImageSummaryService.SummaryRequest(
                106L,
                94L,
                "photo",
                "image/jpeg",
                1024L,
                null,
                "coffee break",
                sameGeminiProPolicy,
                List.of(new LlmContentPart.ImagePart("image/jpeg", "AQID")),
                List.of("[#93] peer: grabbed coffee"))).join();

        assertThat(result).contains("Two iced lattes and a paper receipt on a wooden cafe table.");
        MediaArtifact stored = artifactRepo.findByChatIdAndMsgId(106L, 94L).orElseThrow();
        assertThat(stored.summaryText()).isEqualTo("Two iced lattes and a paper receipt on a wooden cafe table.");

        wireMock.verify(1, postRequestedFor(urlEqualTo("/google/v1beta/models/gemini-3.1-pro:generateContent")));
        JsonNode req = JSON_MAPPER.readTree(wireMock.getAllServeEvents().getFirst().getRequest().getBodyAsString());
        JsonNode genCfg = req.path("generationConfig");
        assertThat(genCfg.path("maxOutputTokens").asInt()).isGreaterThanOrEqualTo(1024);
        assertThat(genCfg.path("thinkingConfig").path("thinkingLevel").asString()).isEqualTo("low");
    }
}
