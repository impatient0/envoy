package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.mcp.InboxStatusQuery;
import com.impatient0.envoy.mcp.InboxStatusResponse;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalogProvider.ReloadResult;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationResult;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.StateConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

class StyleProfileCuratorServiceTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private WireMockServer wireMock;
    private DataSource dataSource;
    private ChatStyleProfileRepository repo;
    private CacheSessionStore sessionStore;
    private MutableClock clock;
    private PolicyCatalog baseCatalog;
    private AtomicReference<PolicyCatalog> catalogRef;
    private PolicyCatalogProvider catalogProvider;
    private LlmRouter llmRouter;

    @BeforeEach
    void setUp() throws Exception {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();

        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("curator-test.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "curator-test");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        repo = stateConfig.chatStyleProfileRepository(jdbi);
        sessionStore = new CacheSessionStore();
        clock = new MutableClock(Instant.parse("2026-12-08T12:00:00Z"));

        baseCatalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        catalogRef = new AtomicReference<>(withCuratorModel(baseCatalog, "curator-teacher"));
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

        LlmProperties llmProps = new LlmProperties();
        llmProps.setDefaultProvider("openrouter");
        llmProps.setConnectTimeout(Duration.ofSeconds(5));
        llmProps.setRequestTimeout(Duration.ofSeconds(10));
        LlmProperties.ProviderConfig providerConfig = new LlmProperties.ProviderConfig();
        providerConfig.setPreset(LlmPreset.OPENROUTER);
        providerConfig.setBaseUrl("http://127.0.0.1:" + wireMock.port() + "/v1");
        providerConfig.setApiKey("test-key");
        llmProps.setProviders(Map.of("openrouter", providerConfig));

        HttpClient httpClient = HttpClient.newHttpClient();
        llmRouter = new LlmRouter(
                llmProps,
                new OpenAiCompletionsLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(10)),
                new AnthropicMessagesLlmClient(httpClient, JSON_MAPPER, Duration.ofSeconds(10)));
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
    void validatesAgainstRawCandidatesRejectsHallucinationsAndReconstructsVerbatimExcerpts() {
        StyleProfile raw = sampleRawProfile(30, 106L);
        String llmOutput = """
                ```json
                {
                  "pragmatic_notes": [
                    "- Splits thoughts across 2 short lowercase bubbles",
                    "Uses quote-replies when reacting to specific points"
                  ],
                  "excerpts": [
                    {
                      "snippet_id": "unknown_snippet",
                      "msg_ids": [101, 102],
                      "slot": "multi_bubble_reply",
                      "why": "fabricated snippet",
                      "preview": "fake"
                    },
                    {
                      "snippet_id": "s1",
                      "msg_ids": [99999, 201],
                      "slot": "multi_bubble_reply",
                      "why": "unknown + out-of-snippet msg_id only",
                      "preview": "invalid"
                    },
                    {
                      "snippet_id": "s1",
                      "msg_ids": [101, 102, 103, 99999, 201],
                      "slot": "multi_bubble_reply",
                      "why": "2-bubble lowercase reply",
                      "preview": "LLM smoothed spelling that MUST BE IGNORED"
                    },
                    {
                      "snippet_id": "s2",
                      "msg_ids": [201, 202],
                      "slot": "quote_reply",
                      "why": "quote-reply with reaction",
                      "preview": "smoothed"
                    }
                  ]
                }
                ```
                """;

        CuratedStyleProfile curated = StyleProfileCuratorService
                .validateAndReconstruct(llmOutput, raw, 8, JSON_MAPPER)
                .orElseThrow();

        assertThat(curated.pragmaticNotes()).containsExactly(
                "Splits thoughts across 2 short lowercase bubbles",
                "Uses quote-replies when reacting to specific points");
        assertThat(curated.excerpts()).hasSize(2);

        CuratedStyleExcerpt first = curated.excerpts().getFirst();
        assertThat(first.snippetId()).isEqualTo("s1");
        assertThat(first.slot()).isEqualTo("multi_bubble_reply");
        // Verbatim raw texts (slang, typos, casing) and no unknown 99999 or out-of-snippet 201!
        assertThat(first.messages()).extracting(StyleCandidateMessage::msgId)
                .containsExactly(101L, 102L, 103L);
        assertThat(first.messages().get(1).text()).isEqualTo("tehcnically yes lol");
        assertThat(first.messages().get(2).text()).isEqualTo("wbu??");

        CuratedStyleExcerpt second = curated.excerpts().get(1);
        assertThat(second.snippetId()).isEqualTo("s2");
        assertThat(second.slot()).isEqualTo("quote_reply");
        assertThat(second.messages().get(1).replyToMsgId()).isEqualTo(201L);
        assertThat(second.messages().get(1).reactions())
                .containsExactly(new MessageReaction("🔥", 2, false));
    }

    @Test
    void coldWakeCuratesInBackgroundCoalescesConcurrentCallsAndEvictsFallbackSessionOnly() throws Exception {
        StyleProfile raw = sampleRawProfile(30, 106L);
        AtomicInteger roCalls = new AtomicInteger();
        CountDownLatch llmEntered = new CountDownLatch(1);
        CountDownLatch releaseLlm = new CountDownLatch(1);

        TgCadenceReadOnlyOperations ro = new StubRoClient(raw, roCalls);
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-1",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"keeps typos verbatim\\",\\"multi-bubble banter\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[101,102,103],\\"slot\\":\\"multi_bubble_reply\\",\\"why\\":\\"classic\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        long chatId = 7001L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        sessionStore.put(dummySession(chatId, friendPolicy));

        // Coalescing check: slow LLM mock via custom LlmRouter wrapper or simultaneous cold wakes.
        HttpClient blockingHttp = HttpClient.newHttpClient();
        LlmRouter blockingRouter = new LlmRouter(
                new LlmProperties(),
                new OpenAiCompletionsLlmClient(blockingHttp, JSON_MAPPER, Duration.ofSeconds(10)),
                new AnthropicMessagesLlmClient(blockingHttp, JSON_MAPPER, Duration.ofSeconds(10))) {
            @Override
            public com.impatient0.envoy.llm.LlmResponse complete(com.impatient0.envoy.llm.LlmRequest request)
                    throws InterruptedException {
                llmEntered.countDown();
                releaseLlm.await(5, TimeUnit.SECONDS);
                return llmRouter.complete(request);
            }
        };

        StyleProfileCuratorService curator = new StyleProfileCuratorService(
                repo, ro, blockingRouter, catalogProvider, sessionStore, JSON_MAPPER, clock);

        CompletableFuture<CurationResult> f1 = curator
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, raw)
                .orElseThrow();
        assertThat(llmEntered.await(3, TimeUnit.SECONDS)).isTrue();
        // Second concurrent cold wake coalesces onto the same in-flight task!
        CompletableFuture<CurationResult> f2 = curator
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, raw)
                .orElseThrow();
        assertThat(f2).isSameAs(f1);

        releaseLlm.countDown();
        CurationResult res = f1.get(5, TimeUnit.SECONDS);
        assertThat(res.outcome()).isEqualTo(CurationOutcome.READY);
        // Fallback -> first curated upgrade MUST evict active CacheSession immediately!
        assertThat(res.sessionEvicted()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        assertThat(roCalls.get()).isZero(); // used supplied initialProfileOrNull without redundant RPC
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        ChatStyleProfile saved = repo.findByChatId(chatId).orElseThrow();
        assertThat(saved.status()).isEqualTo("ready");
        assertThat(saved.sourceSampleTurns()).isEqualTo(30);
        assertThat(saved.sourceLatestMsgId()).isEqualTo(106L);
        assertThat(curator.resolveCuratedForBlock2(chatId)).isPresent()
                .get()
                .satisfies(resolved -> {
                    assertThat(resolved.curated()).isTrue();
                    assertThat(resolved.excerpts()).hasSize(1);
                });

        // Within 14d refresh interval: cold wake does NOT trigger curation.
        clock.advance(Duration.ofDays(5));
        assertThat(curator.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, null)).isEmpty();

        // After 14d refresh interval, if < 25 new turns and same latest_owner_msg_id: fetches once & SKIPS LLM.
        clock.advance(Duration.ofDays(10));
        CurationResult skipped = curator
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, null)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(skipped.outcome()).isEqualTo(CurationOutcome.SKIPPED);
        assertThat(roCalls.get()).isEqualTo(1);
        wireMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // Now simulate >= 25 new turns on tg-cadence + active CacheSession present.
        sessionStore.put(dummySession(chatId, friendPolicy));
        StyleProfile v2Raw = sampleRawProfile(60, 299L);
        TgCadenceReadOnlyOperations roV2 = new StubRoClient(v2Raw, roCalls);
        StyleProfileCuratorService curatorV2 = new StyleProfileCuratorService(
                repo, roV2, llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock);
        CurationResult routineRefresh = curatorV2
                .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, null)
                .orElseThrow()
                .get(5, TimeUnit.SECONDS);
        assertThat(routineRefresh.outcome()).isEqualTo(CurationOutcome.READY);
        // Routine staleness refresh (curated_v1 -> curated_v2) MUST NOT evict active CacheSession!
        assertThat(routineRefresh.sessionEvicted()).isFalse();
        assertThat(sessionStore.peek(chatId)).isPresent();
        wireMock.verify(2, postRequestedFor(urlEqualTo("/v1/chat/completions")));

        // Manual refresh MUST evict active CacheSession immediately even when already curated!
        CurationResult manualRefresh = curatorV2
                .triggerManualRefresh(chatId, friendPolicy)
                .get(5, TimeUnit.SECONDS);
        assertThat(manualRefresh.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(manualRefresh.sessionEvicted()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();
        wireMock.verify(3, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void failsOpenWithoutOverwritingPriorReadyProfileAndHonorsPinnedAndSameModel() throws Exception {
        long chatId = 7002L;
        StyleProfile raw = sampleRawProfile(30, 106L);
        TgCadenceReadOnlyOperations ro = new StubRoClient(raw, new AtomicInteger());

        // Set model: "same" so it inherits friend's moonshotai/kimi-k3.1-pro.
        catalogRef.set(withCuratorModel(baseCatalog, "same"));
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-ok",
                                  "model": "moonshotai/kimi-k3.1-pro",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"note one\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[101,102],\\"slot\\":\\"multi_bubble_reply\\",\\"why\\":\\"ok\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        StyleProfileCuratorService curator = new StyleProfileCuratorService(
                repo, ro, llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock);

        CurationResult initial = curator.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(initial.outcome()).isEqualTo(CurationOutcome.READY);
        ChatStyleProfile priorReady = repo.findByChatId(chatId).orElseThrow();
        assertThat(priorReady.curatedModel()).isEqualTo("moonshotai/kimi-k3.1-pro");

        // Verify the request actually sent moonshotai/kimi-k3.1-pro!
        JsonNode llmReq = JSON_MAPPER.readTree(
                wireMock.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).getFirst().getBodyAsString());
        assertThat(llmReq.path("model").asString()).isEqualTo("moonshotai/kimi-k3.1-pro");

        // Now LLM returns 500 or all-hallucinated msg_ids on manual refresh -> fail open!
        sessionStore.put(dummySession(chatId, friendPolicy));
        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(500).withBody("{\"error\":\"boom\"}")));

        CurationResult failed = curator.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(failed.outcome()).isEqualTo(CurationOutcome.FAILED);
        assertThat(failed.sessionEvicted()).isFalse();
        assertThat(sessionStore.peek(chatId)).isPresent();

        ChatStyleProfile afterFail = repo.findByChatId(chatId).orElseThrow();
        assertThat(afterFail.status()).isEqualTo("failed");
        assertThat(afterFail.curatedJson()).isEqualTo(priorReady.curatedJson());
        assertThat(curator.resolveCuratedForBlock2(chatId)).isPresent();

        // Pinned guard: when pinned == true, cold wake must NOT trigger automatic background curation.
        repo.upsert(new ChatStyleProfile(
                chatId,
                priorReady.curatedJson(),
                priorReady.metricsJson(),
                "ready",
                priorReady.sourceSampleTurns(),
                priorReady.sourceLatestMsgId(),
                priorReady.curatedModel(),
                priorReady.curatedAt(),
                true,
                clock.instant()));
        clock.advance(Duration.ofDays(30));
        assertThat(curator.maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, null)).isEmpty();

        // Disabled model ("") rejects manual refresh and returns empty Block 2 curated view.
        catalogRef.set(withCuratorModel(baseCatalog, ""));
        assertThat(curator.resolveCuratedForBlock2(chatId)).isEmpty();
        assertThatThrownBy(() -> curator.triggerManualRefresh(chatId, friendPolicy))
                .isInstanceOf(IllegalStateException.class);
    }

    private static PolicyCatalog withCuratorModel(PolicyCatalog source, String model) {
        PolicyCatalog.Defaults.StyleCurator next = new PolicyCatalog.Defaults.StyleCurator(
                model,
                ReasoningEffort.LOW,
                Duration.ofSeconds(10),
                40,
                1800,
                8,
                25,
                Duration.ofDays(14));
        return new PolicyCatalog(
                source.defaults().withStyleCurator(next),
                source.toolpacks(),
                source.primaryProfiles(),
                source.modifiers(),
                source.chatOverrides());
    }

    private static StyleProfile sampleRawProfile(int sampleTurns, long latestOwnerMsgId) {
        return new StyleProfile(
                sampleTurns,
                latestOwnerMsgId,
                List.of("😂"),
                List.of("🔥", "👍"),
                new StyleMetrics(2.2, 18, 0.88, 0.04, 0.08, 0.02, 0.19),
                List.of(
                        new StyleCandidateSnippet(
                                "s1",
                                "reply",
                                List.of(
                                        new StyleCandidateMessage(101L, "peer", 1_764_320_000L, "you coming?", null, null, null, List.of()),
                                        new StyleCandidateMessage(102L, "owner", 1_764_320_010L, "tehcnically yes lol", null, null, null, List.of()),
                                        new StyleCandidateMessage(103L, "owner", 1_764_320_012L, "wbu??", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s2",
                                "quote_reply",
                                List.of(
                                        new StyleCandidateMessage(201L, "peer", 1_764_321_000L, "bring snacks", null, null, null, List.of()),
                                        new StyleCandidateMessage(202L, "owner", 1_764_321_015L, "already packed", 201L, null, null, List.of(new MessageReaction("🔥", 2, false)))))));
    }

    private CacheSession dummySession(long chatId, ResolvedPolicy policy) {
        return new CacheSession(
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
        private final StyleProfile profile;
        private final AtomicInteger calls;

        StubRoClient(StyleProfile profile, AtomicInteger calls) {
            this.profile = profile;
            this.calls = calls;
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
        public Optional<StyleProfile> getStyleProfile(
                long chatId, Integer lookbackDays, Integer maxCandidates, Integer maxPromptGapSec) {
            calls.incrementAndGet();
            return Optional.ofNullable(profile);
        }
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
