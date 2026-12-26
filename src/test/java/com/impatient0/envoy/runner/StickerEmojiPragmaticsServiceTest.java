package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ReactionContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.policy.PolicyCatalogProvider.ReloadResult;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.StickerEmojiPragmaticsService.PragmaticsCurationResult;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import com.impatient0.envoy.state.ChatPragmaticsProfile;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedReactionEntry;
import com.impatient0.envoy.state.CuratedStickerEntry;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StickerEmojiPragmaticsServiceTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private WireMockServer wireMock;
    private DataSource dataSource;
    private StickerVisualCacheRepository visualRepo;
    private ChatPragmaticsProfileRepository pragmaticsRepo;
    private CacheSessionStore sessionStore;
    private MutableClock clock;
    private PolicyCatalog baseCatalog;
    private AtomicReference<PolicyCatalog> catalogRef;
    private PolicyCatalogProvider catalogProvider;
    private LlmProperties llmProps;
    private LlmRouter llmRouter;
    private TgCadenceMediaClient mediaClient;

    @BeforeEach
    void setUp() throws Exception {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();

        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("pragmatics-test.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "pragmatics-test");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        visualRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        pragmaticsRepo = stateConfig.chatPragmaticsProfileRepository(jdbi);
        sessionStore = new CacheSessionStore();
        clock = new MutableClock(Instant.parse("2026-12-09T12:00:00Z"));

        baseCatalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        catalogRef = new AtomicReference<>(withStyleCurator(baseCatalog, "curator-teacher", true, 12, 8));
        catalogProvider = new PolicyCatalogProvider() {
            @Override
            public PolicyCatalog current() {
                return catalogRef.get();
            }

            @Override
            public ReloadResult reload() {
                return ReloadResult.success(false, catalogRef.get(), clock.instant());
            }
        };

        llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        llmProps.setConnectTimeout(Duration.ofSeconds(5));
        llmProps.setRequestTimeout(Duration.ofSeconds(10));
        LlmProperties.ProviderConfig providerConfig = new LlmProperties.ProviderConfig();
        providerConfig.setPreset(LlmPreset.OPENROUTER);
        providerConfig.setBaseUrl("http://127.0.0.1:" + wireMock.port() + "/v1");
        providerConfig.setApiKey("test-key");
        llmProps.setProviders(Map.of("openrouter", providerConfig));

        HttpClient httpClient = HttpClient.newHttpClient();
        llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
        mediaClient = new TgCadenceMediaClient(
                httpClient,
                JSON_MAPPER,
                "http://127.0.0.1:" + wireMock.port(),
                Duration.ofSeconds(5),
                1_048_576L);
    }

    @AfterEach
    void tearDown() {
        if (wireMock != null) {
            wireMock.stop();
        }
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void hybridThreeFormatVisionCachesOnceAndCuratesWithCoalescingAndSelectiveEviction() throws Exception {
        long chatId = 9001L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        sessionStore.put(dummySession(chatId, friendPolicy));

        StickerEmojiContextResponse rawContext = McpFixtures.stickerEmojiContext(
                chatId,
                20,
                505L,
                List.of(
                        stickerEntry("stk_cached", "cached_pack", "😎", false, 6, 100L),
                        stickerEntry("stk_webp", "doge_pack", "🐶", false, 5, 201L),
                        stickerEntry("stk_webm", "cat_vid_pack", "💀", true, 4, 202L),
                        stickerEntry("stk_tgs", "lottie_pack", "😭", true, 3, 203L),
                        stickerEntry("stk_tgs_missing", "broken_pack", "🫠", true, 2, 204L)),
                List.of(new EmojiContextEntry("✨", 9, List.of(sampleWindow(301L, "✨", "love that for us ✨")))));

        // Pre-seed global visual cache for stk_cached (must NOT be re-downloaded or re-summarized!).
        visualRepo.upsert(new StickerVisualEntry(
                "stk_cached",
                "cached_pack",
                "😎",
                false,
                "Shiba wearing sunglasses",
                "preseeded",
                clock.instant(),
                clock.instant()));

        // Stub media endpoints:
        // 1. Static .webp (thumbOnly=false)
        wireMock.stubFor(get(urlEqualTo("/media/dialog/201"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/webp")
                        .withBody("webp-bytes".getBytes(StandardCharsets.UTF_8))));
        // 2. Video .webm (thumbOnly=false)
        wireMock.stubFor(get(urlEqualTo("/media/dialog/202"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "video/webm")
                        .withHeader("Content-Disposition", "attachment; filename=\"sticker.webm\"")
                        .withBody("webm-bytes".getBytes(StandardCharsets.UTF_8))));
        // 3. Animated .tgs: full download returns application/x-tgsticker, fallback thumb_only=true returns JPEG
        wireMock.stubFor(get(urlEqualTo("/media/dialog/203"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/x-tgsticker")
                        .withHeader("Content-Disposition", "attachment; filename=\"sticker.tgs\"")
                        .withBody("tgs-gzip".getBytes(StandardCharsets.UTF_8))));
        wireMock.stubFor(get(urlEqualTo("/media/dialog/203?thumb_only=true"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/jpeg")
                        .withHeader("X-Tg-Cadence-Thumb", "true")
                        .withBody("tgs-thumb-jpeg".getBytes(StandardCharsets.UTF_8))));
        // 4. Animated .tgs with unavailable full download (415) and unavailable thumbnail (404) -> graceful fallback!
        wireMock.stubFor(get(urlEqualTo("/media/dialog/204"))
                .willReturn(aResponse().withStatus(415).withBody("{\"error\":\"unsupported_media\"}")));
        wireMock.stubFor(get(urlEqualTo("/media/dialog/204?thumb_only=true"))
                .willReturn(aResponse().withStatus(404).withBody("{\"error\":\"media_unavailable\"}")));

        VideoMediaProcessor stubVideoProcessor = new VideoMediaProcessor() {
            @Override
            public Optional<ExtractedAudio> extractAudio(byte[] mediaBytes, String inputExt) {
                return Optional.empty();
            }

            @Override
            public List<byte[]> extractKeyframes(byte[] mediaBytes, String inputExt, Double durationSec) {
                assertThat(inputExt).isEqualTo(".webm");
                // Return 4 frames; service caps to <= 3 keyframes for .webm stickers.
                return List.of(
                        "f1".getBytes(StandardCharsets.UTF_8),
                        "f2".getBytes(StandardCharsets.UTF_8),
                        "f3".getBytes(StandardCharsets.UTF_8),
                        "f4".getBytes(StandardCharsets.UTF_8));
            }
        };

        AtomicInteger tokenMints = new AtomicInteger();
        DialogTurnRunner.DialogTokenMinter minter = (cid, mode, ttl) -> {
            assertThat(mode).isEqualTo("ro");
            tokenMints.incrementAndGet();
            return new MintedDialogTokenResponse(
                    cid, mode, clock.instant().getEpochSecond() + ttl,
                    "http://127.0.0.1:" + wireMock.port() + "/mcp/dialog",
                    "ro-tok-" + cid);
        };

        CountDownLatch llmGateEntered = new CountDownLatch(1);
        CountDownLatch llmGateRelease = new CountDownLatch(1);
        AtomicInteger visionCalls = new AtomicInteger();
        AtomicInteger pragmaticsCalls = new AtomicInteger();

        // WireMock LLM endpoint distinguishes vision calls (contains image_url parts) from pragmatics curator call.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "llm-resp",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[{\\"sticker_id\\":\\"stk_cached\\",\\"when_to_use\\":\\"flexing or winning\\",\\"tone\\":\\"smug\\"},{\\"sticker_id\\":\\"stk_webp\\",\\"when_to_use\\":\\"wholesome hype\\",\\"tone\\":\\"warm\\"},{\\"sticker_id\\":\\"stk_webm\\",\\"when_to_use\\":\\"when prod breaks\\",\\"tone\\":\\"deadpan\\"},{\\"sticker_id\\":\\"stk_tgs\\",\\"when_to_use\\":\\"dramatic despair\\",\\"tone\\":\\"playful\\"},{\\"sticker_id\\":\\"stk_tgs_missing\\",\\"when_to_use\\":\\"awkward silence\\",\\"tone\\":\\"dry\\"}],\\"emojis\\":[{\\"emoji\\":\\"✨\\",\\"meaning_and_register\\":\\"ironic sparkle on disasters\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        LlmRouter inspectingRouter = LlmFixtures.interceptingRouter(
                llmProps,
                Duration.ofSeconds(10),
                (request, delegate) -> {
                    if (request.stickySessionId().startsWith("sticker-vision-")) {
                        int n = visionCalls.incrementAndGet();
                        long imageCount = request.messages().getFirst().parts().stream()
                                .filter(p -> p instanceof com.impatient0.envoy.llm.LlmContentPart.ImagePart)
                                .count();
                        if (request.stickySessionId().equals("sticker-vision-stk_webm")) {
                            assertThat(imageCount).isEqualTo(3L);
                        } else {
                            assertThat(imageCount).isEqualTo(1L);
                        }
                        return new com.impatient0.envoy.llm.LlmResponse(
                                "vis-" + n,
                                request.model(),
                                "Visual summary for " + request.stickySessionId(),
                                null,
                                List.of(),
                                List.of(),
                                "stop",
                                null,
                                5L);
                    }
                    pragmaticsCalls.incrementAndGet();
                    llmGateEntered.countDown();
                    llmGateRelease.await(5, TimeUnit.SECONDS);
                    return llmRouter.complete(request);
                });

        AtomicInteger roCalls = new AtomicInteger();
        TgCadenceReadOnlyOperations ro = new StubRoClient(rawContext, roCalls);

        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                ro,
                minter,
                mediaClient,
                stubVideoProcessor,
                inspectingRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        CompletableFuture<PragmaticsCurationResult> f1 = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow();
        assertThat(llmGateEntered.await(3, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<PragmaticsCurationResult> f2 = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow();
        assertThat(f2).isSameAs(f1);

        llmGateRelease.countDown();
        PragmaticsCurationResult res = f1.get(5, TimeUnit.SECONDS);
        assertThat(res.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(res.visionSummariesAdded()).isEqualTo(3); // webp + webm + tgs (cached skipped, tgs_missing failed gracefully)
        assertThat(res.sessionEvicted()).isTrue(); // first-ever population evicts active CacheSession!
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(tokenMints.get()).isEqualTo(1);
        assertThat(visionCalls.get()).isEqualTo(3);
        assertThat(pragmaticsCalls.get()).isEqualTo(1);
        wireMock.verify(0, getRequestedFor(urlEqualTo("/media/dialog/100")));

        // Verify global visual cache entries & Block 2 non-blocking resolution.
        Map<String, String> summaries = service.findVisualSummaries(
                List.of("stk_cached", "stk_webp", "stk_webm", "stk_tgs", "stk_tgs_missing"));
        assertThat(summaries).containsOnlyKeys("stk_cached", "stk_webp", "stk_webm", "stk_tgs");
        assertThat(summaries.get("stk_cached")).isEqualTo("Shiba wearing sunglasses");

        assertThat(service.hasGroundedStickerCatalog(chatId)).isTrue();
        ResolvedPragmaticsProfile block2 = service.resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(block2.stickers()).hasSize(5);
        assertThat(block2.stickers().get(0).visualSummary()).isEqualTo("Shiba wearing sunglasses");
        assertThat(block2.stickers().get(4).visualSummary()).isNull(); // stk_tgs_missing degraded gracefully
        assertThat(block2.emojis()).containsExactly(
                new CuratedEmojiEntry("✨", 9, "ironic sparkle on disasters", false));

        // Verify pragmatics LLM payload contained cached + newly generated visual summaries.
        JsonNode pragReq = JSON_MAPPER.readTree(
                wireMock.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).getFirst().getBodyAsString());
        assertThat(pragReq.path("max_tokens").asInt()).isEqualTo(8192);
        String userPayloadText = pragReq.path("messages").get(1).path("content").isString()
                ? pragReq.path("messages").get(1).path("content").asString()
                : pragReq.path("messages").get(1).path("content").get(0).path("text").asString();
        JsonNode userPayloadJson = JSON_MAPPER.readTree(userPayloadText);
        assertThat(userPayloadJson.path("stickers").get(0).path("visual_summary").asString())
                .isEqualTo("Shiba wearing sunglasses");
        assertThat(userPayloadJson.path("stickers").get(1).path("visual_summary").asString())
                .isEqualTo("Visual summary for sticker-vision-stk_webp");

        // Within 14d refresh interval: cold wake skips completely.
        clock.advance(Duration.ofDays(5));
        assertThat(service.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)).isEmpty();

        // After 14d, if sample_size_sticker_msgs delta < 25 and latest_owner_msg_id unchanged -> SKIPPED.
        clock.advance(Duration.ofDays(10));
        PragmaticsCurationResult skipped = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(skipped.outcome()).isEqualTo(CurationOutcome.SKIPPED);
        assertThat(pragmaticsCalls.get()).isEqualTo(1);
    }

    @Test
    void fallsBackToThumbWhenWebmKeyframesFailAndEnforcesVisionCapAndSupportsVisionFalse() throws Exception {
        long chatId = 9002L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));

        StickerEmojiContextResponse rawContext = McpFixtures.stickerEmojiContext(
                chatId,
                10,
                602L,
                List.of(
                        stickerEntry("stk_webm_fail", "pack", "🤡", true, 5, 301L),
                        stickerEntry("stk_second", "pack", "🔥", false, 4, 302L)),
                List.of());

        wireMock.stubFor(get(urlEqualTo("/media/dialog/301"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "video/webm")
                        .withBody("bad-webm".getBytes(StandardCharsets.UTF_8))));
        wireMock.stubFor(get(urlEqualTo("/media/dialog/301?thumb_only=true"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "image/jpeg")
                        .withBody("fallback-thumb".getBytes(StandardCharsets.UTF_8))));

        VideoMediaProcessor failingVideoProcessor = new VideoMediaProcessor() {
            @Override
            public Optional<ExtractedAudio> extractAudio(byte[] mediaBytes, String inputExt) {
                return Optional.empty();
            }

            @Override
            public List<byte[]> extractKeyframes(byte[] mediaBytes, String inputExt, Double durationSec) {
                throw new MediaProcessingException("ffmpeg failed");
            }
        };

        AtomicInteger tokenMints = new AtomicInteger();
        DialogTurnRunner.DialogTokenMinter minter = (cid, mode, ttl) -> {
            tokenMints.incrementAndGet();
            return new MintedDialogTokenResponse(
                    cid, mode, clock.instant().getEpochSecond() + ttl,
                    "http://127.0.0.1:" + wireMock.port() + "/mcp/dialog",
                    "tok");
        };

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-cap",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[{\\"sticker_id\\":\\"stk_webm_fail\\",\\"when_to_use\\":\\"clown moment\\",\\"tone\\":\\"sarcastic\\"},{\\"sticker_id\\":\\"stk_second\\",\\"when_to_use\\":\\"fire\\",\\"tone\\":\\"hype\\"}],\\"emojis\\":[]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        // Vision cap = 1: only stk_webm_fail is summarized (via thumb fallback), stk_second is never downloaded.
        StickerEmojiPragmaticsService cappedService = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(rawContext, new AtomicInteger()),
                minter,
                mediaClient,
                failingVideoProcessor,
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock,
                Duration.ofSeconds(10),
                8192,
                1,
                Duration.ofSeconds(10));

        PragmaticsCurationResult capRes = cappedService.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(capRes.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(capRes.visionSummariesAdded()).isEqualTo(1);
        wireMock.verify(1, getRequestedFor(urlEqualTo("/media/dialog/301?thumb_only=true")));
        wireMock.verify(0, getRequestedFor(urlEqualTo("/media/dialog/302")));

        // When vision_summary_model has supportsVision=false, zero tokens are minted and no media downloaded.
        LlmProperties.ModelRouteConfig textOnlyRoute = new LlmProperties.ModelRouteConfig();
        textOnlyRoute.setSupportsVision(false);
        llmProps.setModelRoutes(Map.of("moonshotai/kimi-k3.1-pro", textOnlyRoute));
        tokenMints.set(0);

        StickerEmojiPragmaticsService noVisionService = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(rawContext, new AtomicInteger()),
                minter,
                mediaClient,
                failingVideoProcessor,
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);
        // Delete stk_second and clear stk_webm_fail check via fresh chat 9003L.
        PragmaticsCurationResult noVisRes = noVisionService.triggerManualRefresh(9003L, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(noVisRes.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(noVisRes.visionSummariesAdded()).isZero();
        assertThat(tokenMints.get()).isZero();
    }

    @Test
    void validatesAntiHallucinationPreservesDisabledFlagsFailsOpenAndHandlesOperatorEdits() throws Exception {
        long chatId = 9004L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));

        StickerEmojiContextResponse rawContext = McpFixtures.stickerEmojiContext(
                chatId,
                12,
                701L,
                List.of(
                        stickerEntry("stk_a", "pack_a", "😂", false, 5, 401L),
                        stickerEntry("stk_b", "pack_a", "💀", false, 4, 402L),
                        stickerEntry("stk_c", "pack_a", "🔥", false, 3, 403L)),
                List.of(
                        new EmojiContextEntry("✨", 8, List.of()),
                        new EmojiContextEntry("💀", 5, List.of())));

        // Cap stickers=2, emojis=1 -> rejects hallucinated IDs/emojis and respects caps + prior disabled flag.
        String llmJson = """
                {
                  "stickers": [
                    { "sticker_id": "hallucinated_id", "when_to_use": "fake", "tone": "fake" },
                    { "sticker_id": "stk_a", "when_to_use": "laughing hard", "tone": "chaotic" },
                    { "sticker_id": "stk_b", "when_to_use": "cringe", "tone": "deadpan" },
                    { "sticker_id": "stk_c", "when_to_use": "over cap", "tone": "hype" }
                  ],
                  "emojis": [
                    { "emoji": "🚀", "meaning_and_register": "hallucinated emoji" },
                    { "emoji": "✨", "meaning_and_register": "ironic sparkle" },
                    { "emoji": "💀", "meaning_and_register": "over cap" }
                  ]
                }
                """;
        CuratedPragmaticsProfile validated = StickerEmojiPragmaticsService
                .validateAndBuild(
                        llmJson,
                        rawContext,
                        new StickerEmojiPragmaticsService.PriorDisabledFlags(Set.of("stk_b"), Set.of(), Set.of()),
                        2,
                        1,
                        PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_REACTIONS_PER_CHAT,
                        JSON_MAPPER)
                .orElseThrow();
        assertThat(validated.stickers()).extracting(CuratedStickerEntry::stickerId)
                .containsExactly("stk_a", "stk_b");
        assertThat(validated.stickers().get(0).disabled()).isFalse();
        assertThat(validated.stickers().get(1).disabled()).isTrue();
        assertThat(validated.emojis()).extracting(CuratedEmojiEntry::emoji)
                .containsExactly("✨");

        // Operator toggle + pin + delete + fail-open flow.
        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(rawContext, new AtomicInteger()),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-op",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[{\\"sticker_id\\":\\"stk_a\\",\\"when_to_use\\":\\"laughing\\",\\"tone\\":\\"warm\\"},{\\"sticker_id\\":\\"stk_b\\",\\"when_to_use\\":\\"deadpan\\",\\"tone\\":\\"dry\\"}],\\"emojis\\":[{\\"emoji\\":\\"✨\\",\\"meaning_and_register\\":\\"ironic\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        assertThat(service.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS).outcome())
                .isEqualTo(CurationOutcome.READY);

        // Disable stk_a via PUT/updatePersistedProfile: evicts active session without auto-pinning; idempotent repeat does NOT evict.
        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatPragmaticsProfile disabledA = service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk_a", null, null, true)),
                null,
                null,
                null);
        assertThat(disabledA.pinned()).isFalse();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().stickers())
                .extracting(ResolvedPragmaticsProfile.ResolvedSticker::stickerId)
                .containsExactly("stk_b");
        assertThat(service.hasGroundedStickerCatalog(chatId)).isTrue();

        sessionStore.put(dummySession(chatId, friendPolicy));
        service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk_a", null, null, true)),
                null,
                null,
                null);
        assertThat(sessionStore.peek(chatId)).isPresent();

        // Disabling remaining sticker leaves emojis in Block 2 but hasGroundedStickerCatalog == false.
        service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk_b", null, null, true)),
                null,
                null,
                null);
        assertThat(service.hasGroundedStickerCatalog(chatId)).isFalse();
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().emojis()).hasSize(1);

        // Re-enable stk_a before testing manual refresh preserving stk_b disabled flag.
        service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk_a", null, null, false)),
                null,
                null,
                null);
        assertThat(disabledA.pinned()).isFalse();

        // Pinning does NOT evict active session and skips background cold-wake refresh.
        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatPragmaticsProfile pinned = service.updatePersistedProfile(chatId, null, null, null, true);
        assertThat(pinned.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isPresent();
        clock.advance(Duration.ofDays(30));
        assertThat(service.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)).isEmpty();

        // Manual refresh bypasses pinned, preserves stk_b's disabled=true, and evicts session.
        PragmaticsCurationResult manualAfterDisable =
                service.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(manualAfterDisable.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(manualAfterDisable.sessionEvicted()).isTrue();
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().stickers())
                .extracting(ResolvedPragmaticsProfile.ResolvedSticker::stickerId)
                .containsExactly("stk_a");

        // Fail-open: when LLM returns invalid/hallucinated output, status becomes failed while prior ready data stays usable.
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-bad",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": { "role": "assistant", "content": "{\\"stickers\\":[{\\"sticker_id\\":\\"fake\\",\\"when_to_use\\":\\"x\\"}],\\"emojis\\":[]}" },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));
        PragmaticsCurationResult failed = service.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(failed.outcome()).isEqualTo(CurationOutcome.FAILED);
        assertThat(pragmaticsRepo.findByChatId(chatId).orElseThrow().status()).isEqualTo("failed");
        assertThat(service.resolvePragmaticsForBlock2(chatId)).isPresent();

        // Delete removes row and evicts active session only when row existed.
        sessionStore.put(dummySession(chatId, friendPolicy));
        assertThat(service.deletePersistedProfile(chatId)).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(service.deletePersistedProfile(chatId)).isFalse();
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk_a", null, null, true)),
                        null,
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void skipsLlmOnEmptyContextAndWhenPragmaticsDisabled() throws Exception {
        long chatId = 9005L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        AtomicInteger roCalls = new AtomicInteger();

        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(StickerEmojiContextResponse.empty(chatId), roCalls),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        PragmaticsCurationResult emptyRes = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(emptyRes.outcome()).isEqualTo(CurationOutcome.SKIPPED);
        ResolvedPragmaticsProfile resolvedEmpty = service.resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(resolvedEmpty.isEmpty()).isTrue();
        assertThat(resolvedEmpty.reactionsCurated()).isTrue();
        assertThat(service.hasGroundedStickerCatalog(chatId)).isFalse();
        wireMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // Subsequent cold wake within 14d does not even call tg-cadence RPC.
        assertThat(service.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)).isEmpty();
        assertThat(roCalls.get()).isEqualTo(1);

        // When pragmatics_enabled = false, cold-wake skips immediately and manual refresh throws.
        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", false, 12, 8));
        assertThat(service.maybeTriggerBackgroundCurationOnColdWake(9006L, friendPolicy)).isEmpty();
        assertThatThrownBy(() -> service.triggerManualRefresh(9006L, friendPolicy))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void updatePersistedProfileEditsHintsAutoPinsEvictsSessionAndRejectsUnknownIds() throws Exception {
        long chatId = 9007L;
        PolicyCatalog enabledCatalog = withStyleCurator(baseCatalog, "test/curator", true, 12, 8);
        PolicyResolver resolver = new PolicyResolver(PolicyCatalogProvider.staticCatalog(enabledCatalog));
        ResolvedPolicy friendPolicy = resolver.resolve(chatId, List.of("friend"));

        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(null, new AtomicInteger()),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                mock(LlmRouter.class),
                PolicyCatalogProvider.staticCatalog(enabledCatalog),
                sessionStore,
                JSON_MAPPER,
                clock);

        Instant t0 = clock.instant();
        pragmaticsRepo.saveReady(
                chatId,
                JSON_MAPPER.writeValueAsString(List.of(
                        new CuratedStickerEntry("stk-1", "PackA", "🐶", false, 5, "original trigger", "playful", false))),
                JSON_MAPPER.writeValueAsString(List.of(
                        new CuratedEmojiEntry("✨", 9, "original irony", false))), null,
                14,
                500L,
                "test/curator",
                t0,
                t0);
        sessionStore.put(dummySession(chatId, friendPolicy));

        ChatPragmaticsProfile updated = service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk-1", "updated trigger", "warm", null)),
                List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("✨", "updated deadpan irony", null)),
                null,
                null);

        assertThat(updated.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        CuratedPragmaticsProfile parsed = service.parsePersistedProfile(updated).orElseThrow();
        assertThat(parsed.stickers().get(0).whenToUse()).isEqualTo("updated trigger");
        assertThat(parsed.stickers().get(0).tone()).isEqualTo("warm");
        assertThat(parsed.emojis().get(0).meaningAndRegister()).isEqualTo("updated deadpan irony");

        // Rejects unknown sticker_id, unknown emoji, blank text, and empty entries fail-closed.
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("unknown-stk", "x", null, null)),
                        null,
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown sticker_id");
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        null,
                        List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("🎉", "x", null)),
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown emoji");
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk-1", "   ", null, null)),
                        null,
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("when_to_use must not be blank");
    }

    @Test
    void curatesReactionOnlyChatStoresCombinedSampleCountAndValidatesStrictly() throws Exception {
        long chatId = 9008L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        ReactionContextEntry fireReaction = new ReactionContextEntry(
                "🔥",
                6,
                List.of(new ContextWindow(List.of(
                        McpFixtures.styleCandidateMessage(
                                862714L,
                                "peer",
                                1_796_679_500L,
                                "booked the ramen place for 8pm",
                                null,
                                null,
                                null,
                                List.of(new MessageReaction("🔥", 1, true)))))));
        ReactionContextEntry thumbsReaction = new ReactionContextEntry(
                "👍",
                4,
                List.of(new ContextWindow(List.of(
                        McpFixtures.styleCandidateMessage(
                                862720L,
                                "peer",
                                1_796_679_600L,
                                "omw",
                                null,
                                null,
                                null,
                                List.of(new MessageReaction("👍", 1, true)))))));
        StickerEmojiContextResponse reactionOnlyContext = new StickerEmojiContextResponse(
                chatId,
                3,
                14,
                862710L,
                List.of(),
                List.of(),
                List.of(fireReaction, thumbsReaction));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-react",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[],\\"emojis\\":[],\\"reactions\\":[{\\"emoji\\":\\"🔥\\",\\"when_to_use\\":\\"Genuine hype on dinner or travel plans\\"},{\\"emoji\\":\\"🦄\\",\\"when_to_use\\":\\"Hallucinated emoji\\"},{\\"emoji\\":\\"🔥\\",\\"when_to_use\\":\\"Duplicate\\"},{\\"emoji\\":\\"👍\\",\\"when_to_use\\":\\"Quick logistics ack\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", true, 12, 8, 1));
        AtomicInteger roCalls = new AtomicInteger();
        StubRoClient roClient = new StubRoClient(reactionOnlyContext, roCalls);
        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                roClient,
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        PragmaticsCurationResult result = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(result.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(roClient.lastMaxReactions()).isNull();

        // Cap of 1 kept only 🔥 and discarded hallucinated 🦄, duplicate 🔥, and overflow 👍.
        ChatPragmaticsProfile persisted = pragmaticsRepo.findByChatId(chatId).orElseThrow();
        assertThat(persisted.sourceSampleMsgs()).isEqualTo(17); // 3 + 14
        assertThat(persisted.stickersJson()).isEqualTo("[]");
        assertThat(persisted.emojisJson()).isEqualTo("[]");
        assertThat(persisted.reactionsJson()).contains("🔥").doesNotContain("🦄").doesNotContain("👍");

        ResolvedPragmaticsProfile block2 = service.resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(block2.reactionsCurated()).isTrue();
        assertThat(block2.reactions())
                .singleElement()
                .satisfies(r -> {
                    assertThat(r.emoji()).isEqualTo("🔥");
                    assertThat(r.ownerReactionCount()).isEqualTo(6);
                    assertThat(r.whenToUse()).isEqualTo("Genuine hype on dinner or travel plans");
                });

        // Verify Run 2 LLM prompt payload contained max_reactions, sample_size_reaction_msgs, and reactions[].
        String llmBody = wireMock.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions")))
                .getFirst()
                .getBodyAsString();
        assertThat(llmBody)
                .contains("max_reactions")
                .contains("sample_size_reaction_msgs")
                .contains("booked the ramen place for 8pm");
    }

    @Test
    void passiveV9UpgradeDoesNotBurstRefreshOnColdWakeButBackfillsAfterIntervalBypassingMinTurns() throws Exception {
        long chatId = 9009L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        // Seed a V9 row (reactions_json = null) curated 1 day ago with source_sample_msgs = 20.
        Instant oneDayAgo = clock.instant().minus(Duration.ofDays(1));
        pragmaticsRepo.saveReady(
                chatId,
                "[]",
                "[{\"emoji\":\"✨\",\"owner_send_count\":5,\"meaning_and_register\":\"ironic\"}]", null,
                20,
                862710L,
                "curator-v9",
                oneDayAgo,
                oneDayAgo);

        StickerEmojiContextResponse v19Context = new StickerEmojiContextResponse(
                chatId,
                5,
                15, // sum = 20, deltaMsgs = 0 (< refresh_min_new_turns = 25), latest_owner_msg_id unchanged!
                862710L,
                List.of(),
                List.of(new EmojiContextEntry("✨", 5, List.of(sampleWindow(862710L, null, "great ✨")))),
                List.of(new ReactionContextEntry("🔥", 6, List.of(sampleWindow(862711L, null, "nice")))));

        // 1. Even with max_stickers_per_chat = 20 (>15) and max_reactions_per_chat = 8 (<=10), max_reactions is NOT sent.
        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", true, 20, 8, 8));
        AtomicInteger roCalls = new AtomicInteger();
        StubRoClient roClient = new StubRoClient(v19Context, roCalls);
        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                roClient,
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        // Passive V9 upgrade: within 14d refresh_interval, cold wake must NOT trigger an upgrade burst.
        assertThat(service.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)).isEmpty();
        assertThat(roCalls.get()).isZero();
        // Block 2 reports reactionsCurated = false while reactions_json IS NULL.
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().reactionsCurated()).isFalse();

        // 2. Advance past 14d refresh_interval and raise max_reactions_per_chat = 16 (>10).
        clock.advance(Duration.ofDays(14));
        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", true, 20, 8, 16));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-backfill",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[],\\"emojis\\":[{\\"emoji\\":\\"✨\\",\\"meaning_and_register\\":\\"ironic\\"}],\\"reactions\\":[{\\"emoji\\":\\"🔥\\",\\"when_to_use\\":\\"Hype reaction\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        // Even though deltaMsgs = 0 < 25 and latest_owner_msg_id is unchanged, null reactions_json bypasses skip guard.
        PragmaticsCurationResult backfill = service
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(backfill.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(roClient.lastMaxReactions()).isEqualTo(16);

        ChatPragmaticsProfile afterBackfill = pragmaticsRepo.findByChatId(chatId).orElseThrow();
        assertThat(afterBackfill.reactionsJson()).contains("🔥").contains("Hype reaction");
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().reactionsCurated()).isTrue();
    }

    @Test
    void updatePersistedProfileEditsReactionHintsPreservesReactionsOnStickerToggleAndRejectsUnknown() {
        long chatId = 9010L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        StickerEmojiPragmaticsService service = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(StickerEmojiContextResponse.empty(chatId), new AtomicInteger()),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        Instant t0 = clock.instant();
        pragmaticsRepo.saveReady(
                chatId,
                "[{\"sticker_id\":\"stk-1\",\"sticker_set_name\":\"cats\",\"sticker_emoji\":\"💀\",\"animated\":false,\"owner_send_count\":3,\"when_to_use\":\"deadpan\",\"tone\":\"dry\",\"disabled\":false}]",
                "[]",
                "[{\"emoji\":\"🔥\",\"owner_reaction_count\":5,\"when_to_use\":\"old trigger\"}]",
                10,
                500L,
                "curator-model",
                t0,
                t0);

        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatPragmaticsProfile edited = service.updatePersistedProfile(
                chatId,
                null,
                null,
                List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("🔥", "Sincere hype for plans", null)),
                null);
        assertThat(edited.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(service.resolvePragmaticsForBlock2(chatId).orElseThrow().reactions())
                .containsExactly(new CuratedReactionEntry("🔥", 5, "Sincere hype for plans", false));

        // Toggling sticker disabled via updatePersistedProfile must preserve reactions_json losslessly.
        ChatPragmaticsProfile toggled = service.updatePersistedProfile(
                chatId,
                List.of(new StickerEmojiPragmaticsService.StickerHintUpdate("stk-1", null, null, true)),
                null,
                null,
                null);
        assertThat(toggled.reactionsJson()).contains("Sincere hype for plans");

        // Fail-closed rejections.
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        null,
                        null,
                        List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("🥳", "unknown", null)),
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown reaction emoji");
        assertThatThrownBy(() -> service.updatePersistedProfile(
                        chatId,
                        null,
                        null,
                        List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("🔥", "   ", null)),
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("when_to_use must not be blank");
    }

    @Test
    void filtersDisabledEmojisAndReactionsBeforeCapsPreservesAcrossRefreshAndDistinguishesToggleOnlyVsTextEdits()
            throws Exception {
        long chatId = 9011L;
        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", true, 2, 1, 1));
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));

        // Legacy JSON lacking "disabled" deserializes as false; disabled items are filtered BEFORE per-chat caps.
        Instant t0 = clock.instant();
        pragmaticsRepo.saveReady(
                chatId,
                "[]",
                JSON_MAPPER.writeValueAsString(List.of(
                        new CuratedEmojiEntry("✨", 10, "first ironic", true),
                        new CuratedEmojiEntry("😭", 7, "second dramatic", false))),
                JSON_MAPPER.writeValueAsString(List.of(
                        new CuratedReactionEntry("🔥", 9, "first hype", true),
                        new CuratedReactionEntry("👍", 5, "second ack", false))),
                12,
                600L,
                "curator-teacher",
                t0,
                t0);

        ResolvedPragmaticsProfile resolved = serviceOrDefault(chatId).resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(resolved.emojis())
                .containsExactly(new CuratedEmojiEntry("😭", 7, "second dramatic", false));
        assertThat(resolved.reactions())
                .containsExactly(new CuratedReactionEntry("👍", 5, "second ack", false));
        assertThat(resolved.reactionsCurated()).isTrue();

        // Toggle-only edits on emoji + reaction do NOT auto-pin, persist once, and evict session once.
        StickerEmojiPragmaticsService svc = RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(
                        new StickerEmojiContextResponse(
                                chatId,
                                2,
                                5,
                                601L,
                                List.of(),
                                List.of(
                                        new EmojiContextEntry("✨", 10, List.of(sampleWindow(601L, null, "✨"))),
                                        new EmojiContextEntry("😭", 7, List.of(sampleWindow(602L, null, "😭")))),
                                List.of(
                                        new ReactionContextEntry("🔥", 9, List.of(sampleWindow(603L, null, "yo"))),
                                        new ReactionContextEntry("👍", 5, List.of(sampleWindow(604L, null, "ok"))))),
                        new AtomicInteger()),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatPragmaticsProfile toggleOnly = svc.updatePersistedProfile(
                chatId,
                null,
                List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("😭", null, true)),
                List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("👍", null, true)),
                null);
        assertThat(toggleOnly.pinned()).isFalse();
        assertThat(sessionStore.peek(chatId)).isEmpty();

        // When all emojis and reactions are disabled, reactionsCurated remains true so Block 2 does not re-enable Top reactions:.
        ResolvedPragmaticsProfile allDisabled = svc.resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(allDisabled.emojis()).isEmpty();
        assertThat(allDisabled.reactions()).isEmpty();
        assertThat(allDisabled.reactionsCurated()).isTrue();

        // Rejects update entries that provide neither text nor disabled, and rejects blank text even when disabled != null.
        assertThatThrownBy(() -> svc.updatePersistedProfile(
                        chatId,
                        null,
                        List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("😭", null, null)),
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meaning_and_register or disabled");
        assertThatThrownBy(() -> svc.updatePersistedProfile(
                        chatId,
                        null,
                        null,
                        List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("👍", null, null)),
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("when_to_use or disabled");
        assertThatThrownBy(() -> svc.updatePersistedProfile(
                        chatId,
                        null,
                        List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("😭", "   ", false)),
                        null,
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("meaning_and_register must not be blank");

        // Manual refresh preserves prior disabled flags on emojis and reactions!
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "p-preserve",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"stickers\\":[],\\"emojis\\":[{\\"emoji\\":\\"✨\\",\\"meaning_and_register\\":\\"refreshed irony\\"},{\\"emoji\\":\\"😭\\",\\"meaning_and_register\\":\\"refreshed crying\\"}],\\"reactions\\":[{\\"emoji\\":\\"🔥\\",\\"when_to_use\\":\\"refreshed hype\\"},{\\"emoji\\":\\"👍\\",\\"when_to_use\\":\\"refreshed ack\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));
        catalogRef.set(withStyleCurator(baseCatalog, "curator-teacher", true, 8, 8, 8));
        PragmaticsCurationResult refreshed = svc.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(refreshed.outcome()).isEqualTo(CurationOutcome.READY);
        CuratedPragmaticsProfile afterRefresh = svc.parsePersistedProfile(
                pragmaticsRepo.findByChatId(chatId).orElseThrow()).orElseThrow();
        assertThat(afterRefresh.emojis()).containsExactly(
                new CuratedEmojiEntry("✨", 10, "refreshed irony", true),
                new CuratedEmojiEntry("😭", 7, "refreshed crying", true));
        assertThat(afterRefresh.reactions()).containsExactly(
                new CuratedReactionEntry("🔥", 9, "refreshed hype", true),
                new CuratedReactionEntry("👍", 5, "refreshed ack", true));

        // Combined batch edit: text + toggle in one call auto-pins and evicts once.
        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatPragmaticsProfile batchEdited = svc.updatePersistedProfile(
                chatId,
                null,
                List.of(new StickerEmojiPragmaticsService.EmojiHintUpdate("✨", "batch irony", false)),
                List.of(new StickerEmojiPragmaticsService.ReactionHintUpdate("🔥", null, false)),
                null);
        assertThat(batchEdited.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        ResolvedPragmaticsProfile afterBatch = svc.resolvePragmaticsForBlock2(chatId).orElseThrow();
        assertThat(afterBatch.emojis()).containsExactly(new CuratedEmojiEntry("✨", 10, "batch irony", false));
        assertThat(afterBatch.reactions()).containsExactly(new CuratedReactionEntry("🔥", 9, "refreshed hype", false));
    }

    private StickerEmojiPragmaticsService serviceOrDefault(long chatId) {
        return RunnerFixtures.stickerEmojiPragmaticsService(
                visualRepo,
                pragmaticsRepo,
                new StubRoClient(StickerEmojiContextResponse.empty(chatId), new AtomicInteger()),
                mock(DialogTurnRunner.DialogTokenMinter.class),
                mock(TgCadenceMediaClient.class),
                mock(VideoMediaProcessor.class),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);
    }

    private static StickerContextEntry stickerEntry(
            String id, String setName, String emoji, boolean animated, int count, long sampleMsgId) {
        return new StickerContextEntry(
                id,
                setName,
                emoji,
                animated,
                count,
                sampleMsgId,
                List.of(sampleWindow(sampleMsgId, emoji, null)));
    }

    private static ContextWindow sampleWindow(long ownerMsgId, String stickerEmoji, String ownerText) {
        return new ContextWindow(List.of(
                McpFixtures.styleCandidateMessage(ownerMsgId - 1, "peer", 1_796_678_000L, "you good?", null, null, null, List.of()),
                McpFixtures.styleCandidateMessage(
                        ownerMsgId,
                        "owner",
                        1_796_678_010L,
                        ownerText,
                        null,
                        ownerText == null ? "sticker" : null,
                        ownerText == null ? stickerEmoji : null,
                        List.of())));
    }

    private static PolicyCatalog withStyleCurator(
            PolicyCatalog source,
            String model,
            boolean pragmaticsEnabled,
            int maxStickersPerChat,
            int maxEmojisPerChat) {
        return withStyleCurator(source, model, pragmaticsEnabled, maxStickersPerChat, maxEmojisPerChat, 8);
    }

    private static PolicyCatalog withStyleCurator(
            PolicyCatalog source,
            String model,
            boolean pragmaticsEnabled,
            int maxStickersPerChat,
            int maxEmojisPerChat,
            int maxReactionsPerChat) {
        PolicyCatalog.Defaults.StyleCurator next = PolicyFixtures.styleCuratorBuilder(source.defaults().styleCurator())
                .model(model)
                .reasoningEffort(ReasoningEffort.LOW)
                .maxCandidateSnippets(40)
                .maxPromptGap(Duration.ofMinutes(30))
                .targetExcerpts(8)
                .refreshMinNewTurns(25)
                .refreshInterval(Duration.ofDays(14))
                .maxExchangeTurns(6)
                .pragmaticsEnabled(pragmaticsEnabled)
                .maxStickersPerChat(maxStickersPerChat)
                .maxEmojisPerChat(maxEmojisPerChat)
                .maxReactionsPerChat(maxReactionsPerChat)
                .build();
        return new PolicyCatalog(
                source.defaults().withStyleCurator(next),
                source.toolpacks(),
                source.primaryProfiles(),
                source.modifiers(),
                source.chatOverrides());
    }

    private CacheSession dummySession(long chatId, ResolvedPolicy policy) {
        return RunnerFixtures.cacheSession(
                chatId,
                "sess-" + chatId,
                "sticky-" + chatId,
                CacheSession.SessionFingerprint.of(policy, List.of()),
                null,
                "block1",
                "block2",
                1L,
                10L,
                1_764_320_000L,
                Map.of(),
                List.of(LlmMessage.userText("hi")),
                clock.instant());
    }

    private static final class StubRoClient implements TgCadenceReadOnlyOperations {
        private final StickerEmojiContextResponse response;
        private final AtomicInteger calls;
        private volatile Integer lastMaxReactions;

        StubRoClient(StickerEmojiContextResponse response, AtomicInteger calls) {
            this.response = response;
            this.calls = calls;
        }

        Integer lastMaxReactions() {
            return lastMaxReactions;
        }

        @Override
        public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ReadChatResponse readChat(long chatId, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StickerEmojiContextResponse getStickerEmojiContext(
                long chatId,
                Integer lookbackDays,
                Integer maxStickers,
                Integer maxEmojis,
                Integer maxReactions,
                Integer samplesPerItem,
                Integer contextMessagesBefore) {
            calls.incrementAndGet();
            lastMaxReactions = maxReactions;
            return response;
        }
    }

    @Test
    void noopPortDisablesCurationAndConstructorRejectsNullDependencies() {
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(9099L, List.of("friend"));
        PragmaticsPort noop = PragmaticsPort.noop();

        assertThat(noop.isEnabledFor(friendPolicy)).isFalse();
        assertThat(noop.resolvePragmaticsForBlock2(9099L)).isEmpty();
        assertThat(noop.maybeTriggerBackgroundCurationOnColdWake(9099L, friendPolicy)).isEmpty();
        assertThat(noop.findVisualSummaries(List.of("stk_1"))).isEmpty();

        TgCadenceReadOnlyOperations ro = new StubRoClient(StickerEmojiContextResponse.empty(9099L), new AtomicInteger());
        DialogTurnRunner.DialogTokenMinter minter = mock(DialogTurnRunner.DialogTokenMinter.class);
        TgCadenceMediaClient media = mock(TgCadenceMediaClient.class);
        VideoMediaProcessor video = mock(VideoMediaProcessor.class);
        Duration timeout = Duration.ofSeconds(10);
        String contract = StickerEmojiPragmaticsService.defaultContractPrompt();
        String visionPrompt = StickerEmojiPragmaticsService.defaultVisionSystemPrompt();

        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, null, minter, media, video, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("tgCadenceReadOnly");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, null, media, video, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("tokenMinter");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, null, video, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("mediaClient");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, media, null, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("videoMediaProcessor");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, media, video, null, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("llmRouter");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, media, video, llmRouter, catalogProvider,
                        null, JSON_MAPPER, clock, timeout, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("sessionStore");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, media, video, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, null, 4096, 1, timeout, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("requestTimeout");
        assertThatThrownBy(() -> new StickerEmojiPragmaticsService(
                        visualRepo, pragmaticsRepo, ro, minter, media, video, llmRouter, catalogProvider,
                        sessionStore, JSON_MAPPER, clock, timeout, 4096, 1, null, 300, contract, visionPrompt))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("visionSummaryTimeout");
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
