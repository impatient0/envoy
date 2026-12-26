package com.impatient0.envoy.runner;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.testsupport.LlmFixtures;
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
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.runner.StyleProfileCuratorService.ExcerptSelection;
import com.impatient0.envoy.state.ChatStyleProfile;
import com.impatient0.envoy.state.ChatStyleProfileRepository;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpClient;
import java.nio.file.Files;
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

        llmRouter = LlmFixtures.router(llmProps, Duration.ofSeconds(10));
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
        LlmRouter blockingRouter = LlmFixtures.stubRouter(request -> {
            llmEntered.countDown();
            releaseLlm.await(5, TimeUnit.SECONDS);
            return llmRouter.complete(request);
        });

        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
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
        StyleProfileCuratorService curatorV2 = RunnerFixtures.styleProfileCuratorService(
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

        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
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

    @Test
    void assemblesExternalizedCuratorPromptsWithDefaultFallbackCustomInstructionsAndCapabilities() throws Exception {
        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
                repo,
                new StubRoClient(sampleRawProfile(30, 106L), new AtomicInteger()),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(7003L, List.of("friend"));
        ResolvedPolicy colleaguePolicy = new PolicyResolver(catalogProvider).resolve(7004L, List.of("colleague"));

        // Seeded config/policies.yaml instructions stay in sync with prompts/style-curator-instructions.md
        // and appear in assembled system prompt alongside contract + toolpack capabilities.
        String resourceInstructions = Files.readString(
                Path.of("src/main/resources/prompts/style-curator-instructions.md")).trim();
        assertThat(catalogProvider.current().defaults().styleCurator().instructions().trim())
                .isEqualTo(resourceInstructions);

        String seededPrompt = curator.buildSystemPrompt(catalogProvider.current().defaults().styleCurator(), friendPolicy);
        assertThat(seededPrompt)
                .contains("# Envoy Style Curator Output Contract")
                .contains("## Curation Instructions")
                .contains("2–4 rich multi-turn back-and-forth exchanges")
                .contains("self-contained peer context")
                .contains("reply_to_msg_id")
                .contains("distinct conversations, topics, and time periods")
                .contains("1–2 `reaction` slot examples")
                .contains("dedicated sticker, emoji & reaction pragmatics pass")
                .contains("do NOT restate numeric percentages")
                .contains("Toolpack: `personal`")
                .contains("Available outbound capabilities:")
                .contains("- `send_message`:")
                .contains("- `send_reaction`:")
                .contains("- `send_sticker`:");
        String colleaguePrompt = curator.buildSystemPrompt(catalogProvider.current().defaults().styleCurator(), colleaguePolicy);
        assertThat(colleaguePrompt)
                .contains("Toolpack: `colleague`")
                .contains("Unavailable outbound capabilities (do NOT teach or rely on these):\n- `send_sticker`:");

        // When defaults.style_curator.instructions is blank, falls back cleanly to prompts/style-curator-instructions.md.
        PolicyCatalog.Defaults.StyleCurator emptyInstructionsConfig = PolicyFixtures.styleCuratorBuilder()
                .model("curator-teacher")
                .reasoningEffort(ReasoningEffort.LOW)
                .instructions("")
                .build();
        String fallbackPrompt = curator.buildSystemPrompt(emptyInstructionsConfig, friendPolicy);
        assertThat(fallbackPrompt)
                .contains("# Envoy Style Curator Output Contract")
                .contains("## Curation Instructions")
                .contains("2–4 rich multi-turn back-and-forth exchanges")
                .contains("self-contained peer context")
                .contains("distinct conversations, topics, and time periods")
                .contains("do NOT restate numeric percentages");

        // Custom instructions override + custom toolpack with send_sticker and without send_reaction.
        Map<String, List<String>> customToolpacks = new java.util.LinkedHashMap<>(baseCatalog.toolpacks());
        customToolpacks.put("personal", List.of("read_chat", "send_message", "send_sticker"));
        PolicyCatalog customCatalog = new PolicyCatalog(
                baseCatalog.defaults().withStyleCurator(PolicyFixtures.styleCuratorBuilder()
                        .model("curator-teacher")
                        .reasoningEffort(ReasoningEffort.LOW)
                        .instructions("Focus strictly on dry wit")
                        .build()),
                customToolpacks,
                baseCatalog.primaryProfiles(),
                baseCatalog.modifiers(),
                baseCatalog.chatOverrides());
        catalogRef.set(customCatalog);
        ResolvedPolicy customFriend = new PolicyResolver(catalogProvider).resolve(7003L, List.of("friend"));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-cap",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"note 1\\",\\"note 2\\",\\"note 3\\",\\"note 4\\",\\"note 5\\",\\"note 6\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[101,102],\\"slot\\":\\"multi_bubble_reply\\",\\"why\\":\\"ok\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        CurationResult res = curator.triggerManualRefresh(7003L, customFriend).get(5, TimeUnit.SECONDS);
        assertThat(res.outcome()).isEqualTo(CurationOutcome.READY);

        // LLM curation keeps max 5 pragmatic notes.
        CuratedStyleProfile saved = JSON_MAPPER.readValue(
                repo.findByChatId(7003L).orElseThrow().curatedJson(),
                CuratedStyleProfile.class);
        assertThat(saved.pragmaticNotes()).hasSize(5);

        JsonNode llmReq = JSON_MAPPER.readTree(
                wireMock.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).getFirst().getBodyAsString());
        JsonNode contentNode = llmReq.path("messages").get(0).path("content");
        String sentSystemPrompt = contentNode.isString()
                ? contentNode.asString()
                : contentNode.get(0).path("text").asString();
        assertThat(sentSystemPrompt)
                .contains("Focus strictly on dry wit")
                .contains("Available outbound capabilities:\n- `send_message`:")
                .contains("- `send_sticker`: Sending Telegram stickers")
                .contains("Unavailable outbound capabilities (do NOT teach or rely on these):\n- `send_reaction`:");
    }

    @Test
    void validateAndReconstructFiltersStickerOnlyOwnerExcerptsWhenSendStickerUnavailable() {
        StyleProfile rawWithSticker = new StyleProfile(
                20,
                302L,
                List.of("😂"),
                List.of("👍"),
                new StyleMetrics(1.5, 10, 0.8, 0.0, 0.05, 0.2, 0.1),
                List.of(
                        new StyleCandidateSnippet(
                                "s_sticker",
                                "reaction_or_short",
                                List.of(
                                        McpFixtures.styleCandidateMessage(301L, "peer", 1_764_320_000L, "send a meme", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(302L, "owner", 1_764_320_010L, "", null, "sticker", "😂", List.of()))),
                        new StyleCandidateSnippet(
                                "s_mixed",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(401L, "peer", 1_764_320_100L, "down?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(402L, "owner", 1_764_320_110L, "bet", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(403L, "owner", 1_764_320_112L, "", null, "sticker", "🔥", List.of())))));

        String llmJson = """
                {
                  "pragmatic_notes": ["Drops stickers for punchlines"],
                  "excerpts": [
                    { "snippet_id": "s_sticker", "msg_ids": [301, 302], "slot": "concise_or_reaction", "why": "sticker reply", "preview": "😂" },
                    { "snippet_id": "s_mixed", "msg_ids": [401, 402, 403], "slot": "multi_bubble_reply", "why": "text + sticker", "preview": "bet" }
                  ]
                }
                """;

        CuratedStyleProfile withoutSticker = StyleProfileCuratorService
                .validateAndReconstruct(llmJson, rawWithSticker, 8, Set.of("read_chat", "send_message"), JSON_MAPPER)
                .orElseThrow();
        assertThat(withoutSticker.excerpts())
                .extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s_mixed");

        CuratedStyleProfile withSticker = StyleProfileCuratorService
                .validateAndReconstruct(
                        llmJson,
                        rawWithSticker,
                        8,
                        Set.of("read_chat", "send_message", "send_sticker"),
                        JSON_MAPPER)
                .orElseThrow();
        assertThat(withSticker.excerpts())
                .extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s_sticker", "s_mixed");
    }

    @Test
    void updatesPersistedProfileWithValidationPinSemanticsSelectiveEvictionAndDeletesCleanly() throws Exception {
        long chatId = 7004L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
                repo,
                new StubRoClient(sampleRawProfile(30, 106L), new AtomicInteger()),
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock);

        // Missing profile rejected with IllegalArgumentException.
        assertThatThrownBy(() -> curator.updatePersistedProfile(chatId, List.of("x"), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(0L, List.of("x"), null, null))
                .isInstanceOf(IllegalArgumentException.class);

        CuratedStyleProfile initialCurated = new CuratedStyleProfile(
                List.of("Old note 1", "Old note 2"),
                List.of(
                        new CuratedStyleExcerpt(
                                "s1",
                                "multi_bubble_reply",
                                "read-only rationale s1",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "you coming?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "tehcnically yes lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(103L, "owner", 1_764_320_012L, "wbu??", null, null, null, List.of()))),
                        new CuratedStyleExcerpt(
                                "s2",
                                "quote_reply",
                                "read-only rationale s2",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "peer", 1_764_321_000L, "bring snacks", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(202L, "owner", 1_764_321_015L, "already packed", 201L, null, null, List.of(new MessageReaction("🔥", 2, false)))))),
                List.of("😂"),
                List.of("🔥"));
        repo.upsert(new ChatStyleProfile(
                chatId,
                JSON_MAPPER.writeValueAsString(initialCurated),
                JSON_MAPPER.writeValueAsString(new StyleMetrics(2.2, 18, 0.88, 0.04, 0.08, 0.02, 0.19)),
                "ready",
                30,
                202L,
                "curator-teacher",
                clock.instant(),
                false,
                clock.instant()));

        // Validation rejections on PUT.
        assertThatThrownBy(() -> curator.updatePersistedProfile(chatId, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(chatId, null, List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(
                        chatId, null, List.of(new ExcerptSelection("unknown", List.of(101L))), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(
                        chatId,
                        null,
                        List.of(
                                new ExcerptSelection("s1", List.of(101L, 102L)),
                                new ExcerptSelection("s1", List.of(102L))),
                        null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(
                        chatId, null, List.of(new ExcerptSelection("s1", List.of(101L, 999L))), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> curator.updatePersistedProfile(
                        chatId, null, List.of(new ExcerptSelection("s1", List.of(101L))), null))
                .isInstanceOf(IllegalArgumentException.class);

        // Pure pinned-only toggle MUST NOT evict active CacheSession!
        sessionStore.put(dummySession(chatId, friendPolicy));
        ChatStyleProfile pinOnly = curator.updatePersistedProfile(chatId, null, null, true);
        assertThat(pinOnly.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isPresent();

        // Explicit unpin + content edit: respects explicit pinned=false, caps manual notes at 8 (trimmed/deduped),
        // reorders s2 before s1, trims bubble 103 from s1 while keeping chronological order and read-only slot/why,
        // and evicts active CacheSession immediately.
        clock.advance(Duration.ofMinutes(5));
        List<String> rawManualNotes = List.of(
                "  - Keeps lowercase  ",
                "",
                "   ",
                "keeps lowercase",
                "* Note 2",
                "Note 3",
                "Note 4",
                "Note 5",
                "Note 6",
                "Note 7",
                "Note 8",
                "Note 9 should be capped");
        ChatStyleProfile editedUnpinned = curator.updatePersistedProfile(
                chatId,
                rawManualNotes,
                List.of(
                        new ExcerptSelection("s2", List.of(202L, 201L)),
                        new ExcerptSelection("s1", List.of(101L, 102L))),
                false);
        assertThat(editedUnpinned.pinned()).isFalse();
        assertThat(sessionStore.peek(chatId)).isEmpty();

        CuratedStyleProfile parsedAfterEdit = JSON_MAPPER.readValue(
                editedUnpinned.curatedJson(), CuratedStyleProfile.class);
        assertThat(parsedAfterEdit.pragmaticNotes()).containsExactly(
                "Keeps lowercase", "Note 2", "Note 3", "Note 4", "Note 5", "Note 6", "Note 7", "Note 8");
        assertThat(parsedAfterEdit.excerpts()).hasSize(2);
        assertThat(parsedAfterEdit.excerpts().get(0).snippetId()).isEqualTo("s2");
        assertThat(parsedAfterEdit.excerpts().get(0).slot()).isEqualTo("quote_reply");
        assertThat(parsedAfterEdit.excerpts().get(0).why()).isEqualTo("read-only rationale s2");
        // Chronological order preserved (201 before 202 even though caller passed [202, 201]).
        assertThat(parsedAfterEdit.excerpts().get(0).messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(201L, 202L);
        assertThat(parsedAfterEdit.excerpts().get(1).snippetId()).isEqualTo("s1");
        assertThat(parsedAfterEdit.excerpts().get(1).messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(101L, 102L);

        // Omitting pinned when content changes auto-sets pinned=true and evicts CacheSession.
        sessionStore.put(dummySession(chatId, friendPolicy));
        clock.advance(Duration.ofMinutes(1));
        ChatStyleProfile autoPinned = curator.updatePersistedProfile(
                chatId,
                List.of("Updated note only"),
                null,
                null);
        assertThat(autoPinned.pinned()).isTrue();
        assertThat(sessionStore.peek(chatId)).isEmpty();

        // DELETE removes row (clearing pinned) and evicts active CacheSession only when row existed.
        sessionStore.put(dummySession(chatId, friendPolicy));
        assertThat(curator.deletePersistedProfile(chatId)).isTrue();
        assertThat(repo.findByChatId(chatId)).isEmpty();
        assertThat(sessionStore.peek(chatId)).isEmpty();

        // Idempotent second DELETE returns false and does not evict an unrelated active session.
        sessionStore.put(dummySession(chatId, friendPolicy));
        assertThat(curator.deletePersistedProfile(chatId)).isFalse();
        assertThat(sessionStore.peek(chatId)).isPresent();
    }

    @Test
    void passesMaxExchangeTurnsConfigurableMaxOutputTokensAndDeduplicatesOverlappingOwnerMsgIds() throws Exception {
        StyleProfile overlapping = new StyleProfile(
                40,
                105L,
                List.of("😂"),
                List.of("🔥"),
                new StyleMetrics(2.0, 16, 0.85, 0.02, 0.05, 0.0, 0.1),
                List.of(
                        new StyleCandidateSnippet(
                                "s1",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "yo", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "sup", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(103L, "owner", 1_764_320_012L, "ready?", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s2_sticker_only",
                                "reaction_or_short",
                                List.of(
                                        McpFixtures.styleCandidateMessage(104L, "peer", 1_764_320_020L, "lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(105L, "owner", 1_764_320_030L, "", null, "sticker", "🔥", List.of()))),
                        new StyleCandidateSnippet(
                                "s3_dup_only",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "yo", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "sup", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s4_partial_overlap",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "yo", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "sup", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(104L, "peer", 1_764_320_020L, "lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(105L, "owner", 1_764_320_030L, "", null, "sticker", "🔥", List.of()),
                                        McpFixtures.styleCandidateMessage(106L, "owner", 1_764_320_040L, "always", null, null, null, List.of())))));

        // If s2_sticker_only is filtered out due to missing send_sticker, owner 105 MUST NOT be marked seen;
        // s3_dup_only (owner 102 already seen in s1) is dropped; s4_partial_overlap deduplicates 102 and keeps 105+106.
        String rawLlm = """
                {
                  "pragmatic_notes": ["multi-turn banter"],
                  "excerpts": [
                    { "snippet_id": "s1", "msg_ids": [101, 102, 103], "slot": "multi_bubble_reply", "why": "first", "preview": "x" },
                    { "snippet_id": "s2_sticker_only", "msg_ids": [104, 105], "slot": "concise_or_reaction", "why": "filtered", "preview": "x" },
                    { "snippet_id": "s3_dup_only", "msg_ids": [101, 102], "slot": "multi_bubble_reply", "why": "dup", "preview": "x" },
                    { "snippet_id": "s4_partial_overlap", "msg_ids": [101, 102, 104, 105, 106], "slot": "multi_bubble_reply", "why": "partial", "preview": "x" }
                  ]
                }
                """;

        CuratedStyleProfile deduped = StyleProfileCuratorService
                .validateAndReconstruct(rawLlm, overlapping, 8, Set.of("read_chat", "send_message"), JSON_MAPPER)
                .orElseThrow();
        assertThat(deduped.excerpts()).extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s1", "s4_partial_overlap");
        assertThat(deduped.excerpts().get(1).messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(101L, 104L, 105L, 106L);

        // Verify max_exchange_turns and configurable maxOutputTokens (e.g. 8192) on live curator run.
        AtomicReference<Integer> capturedMaxExchangeTurns = new AtomicReference<>();
        TgCadenceReadOnlyOperations roWithCapture = new TgCadenceReadOnlyOperations() {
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
                    long chatId,
                    Integer lookbackDays,
                    Integer maxCandidates,
                    Integer maxPromptGapSec,
                    Integer maxExchangeTurns) {
                capturedMaxExchangeTurns.set(maxExchangeTurns);
                return Optional.of(sampleRawProfile(30, 106L));
            }
        };

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-8192",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"note\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[101,102],\\"slot\\":\\"multi_bubble_reply\\",\\"why\\":\\"ok\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        PolicyCatalog.Defaults.StyleCurator customCfg = PolicyFixtures.styleCuratorBuilder()
                .model("curator-teacher")
                .reasoningEffort(ReasoningEffort.LOW)
                .maxExchangeTurns(9)
                .build();
        catalogRef.set(new PolicyCatalog(
                baseCatalog.defaults().withStyleCurator(customCfg),
                baseCatalog.toolpacks(),
                baseCatalog.primaryProfiles(),
                baseCatalog.modifiers(),
                baseCatalog.chatOverrides()));

        long chatId = 7010L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));
        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
                repo,
                roWithCapture,
                llmRouter,
                catalogProvider,
                sessionStore,
                JSON_MAPPER,
                clock,
                Duration.ofSeconds(10),
                8192);
        CurationResult res = curator.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(res.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(capturedMaxExchangeTurns.get()).isEqualTo(9);

        JsonNode reqBody = JSON_MAPPER.readTree(
                wireMock.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).getFirst().getBodyAsString());
        assertThat(reqBody.path("max_tokens").asInt()).isEqualTo(8192);
    }

    private static PolicyCatalog withCuratorModel(PolicyCatalog source, String model) {
        PolicyCatalog.Defaults.StyleCurator next = PolicyFixtures.styleCuratorBuilder(source.defaults().styleCurator())
                .model(model)
                .reasoningEffort(ReasoningEffort.LOW)
                .maxCandidateSnippets(40)
                .maxPromptGap(Duration.ofMinutes(30))
                .targetExcerpts(8)
                .refreshMinNewTurns(25)
                .refreshInterval(Duration.ofDays(14))
                .build();
        return PolicyFixtures.withDefaults(source, source.defaults().withStyleCurator(next));
    }

    @Test
    void manualRefreshImmediatelyAfterBackgroundRefreshNeverCoalescesOntoCompletedRun() throws Exception {
        long chatId = 7011L;
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(chatId, List.of("friend"));

        wireMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": "cur-race",
                                  "model": "curator-teacher",
                                  "choices": [{
                                    "message": {
                                      "role": "assistant",
                                      "content": "{\\"pragmatic_notes\\":[\\"concise\\"],\\"excerpts\\":[{\\"snippet_id\\":\\"s1\\",\\"msg_ids\\":[101,102],\\"slot\\":\\"multi_bubble_reply\\",\\"why\\":\\"ok\\",\\"preview\\":\\"x\\"}]}"
                                    },
                                    "finish_reason": "stop"
                                  }]
                                }
                                """)));

        AtomicInteger roCalls = new AtomicInteger();
        AtomicReference<StyleProfile> liveProfile = new AtomicReference<>(sampleRawProfile(30, 106L));
        TgCadenceReadOnlyOperations ro = new TgCadenceReadOnlyOperations() {
            @Override
            public InboxStatusResponse getInboxStatus(InboxStatusQuery query) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ReadChatResponse readChat(
                    long id, Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<StyleProfile> getStyleProfile(
                    long id,
                    Integer lookbackDays,
                    Integer maxCandidates,
                    Integer maxPromptGapSec,
                    Integer maxExchangeTurns) {
                roCalls.incrementAndGet();
                return Optional.ofNullable(liveProfile.get());
            }
        };

        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
                repo, ro, llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock);

        // Seed initial curated profile.
        CurationResult initial = curator.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
        assertThat(initial.outcome()).isEqualTo(CurationOutcome.READY);

        // Hammer back-to-back routine refresh -> immediate manual refresh to ensure
        // inFlightByChat.remove(chatId, run) always happens-before future completion.
        int iterations = 10;
        for (int i = 1; i <= iterations; i++) {
            clock.advance(Duration.ofDays(15));
            liveProfile.set(sampleRawProfile(30 + (i * 30), 106L + i));
            sessionStore.put(dummySession(chatId, friendPolicy));

            CurationResult routine = curator
                    .maybeTriggerBackgroundCurationOnColdWake(chatId, friendPolicy, null)
                    .orElseThrow()
                    .get(5, TimeUnit.SECONDS);
            assertThat(routine.outcome()).isEqualTo(CurationOutcome.READY);
            assertThat(routine.sessionEvicted()).isFalse();
            assertThat(sessionStore.peek(chatId)).isPresent();

            CurationResult manual = curator.triggerManualRefresh(chatId, friendPolicy).get(5, TimeUnit.SECONDS);
            assertThat(manual.outcome()).isEqualTo(CurationOutcome.READY);
            assertThat(manual.sessionEvicted()).isTrue();
            assertThat(sessionStore.peek(chatId)).isEmpty();
        }

        wireMock.verify(1 + (iterations * 2), postRequestedFor(urlEqualTo("/v1/chat/completions")));
        assertThat(roCalls.get()).isEqualTo(1 + (iterations * 2));
    }

    @Test
    void validateAndReconstructDropsDanglingQuoteRepliesWhenValidExcerptsExistAndPreservesValidQuoteReplies() {
        StyleProfile raw = new StyleProfile(
                35,
                505L,
                List.of("😂"),
                List.of("🔥"),
                new StyleMetrics(2.1, 14, 0.85, 0.05, 0.1, 0.0, 0.2),
                List.of(
                        new StyleCandidateSnippet(
                                "s_peerless_quote",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "owner", 1_764_320_000L, "still thinking about that", 99L, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s_out_of_excerpt_quote",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "peer", 1_764_320_100L, "wait what time?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(202L, "owner", 1_764_320_110L, "oh that part lol", 150L, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(203L, "owner", 1_764_320_112L, "prob 8ish", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s_valid_quote",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(301L, "peer", 1_764_320_200L, "bring snacks", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(302L, "owner", 1_764_320_210L, "already packed", 301L, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s_multi_turn",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(401L, "peer", 1_764_320_300L, "did it deploy?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(402L, "owner", 1_764_320_310L, "yeah clean", null, null, null, List.of())))));

        // Also verifies dangling quote_reply does not consume target_excerpts cap when cap == 2.
        String llmJson = """
                {
                  "pragmatic_notes": ["uses quote replies for callbacks"],
                  "excerpts": [
                    { "snippet_id": "s_peerless_quote", "msg_ids": [101], "slot": "quote_reply", "why": "peerless", "preview": "x" },
                    { "snippet_id": "s_out_of_excerpt_quote", "msg_ids": [201, 202, 203], "slot": "quote_reply", "why": "missing target", "preview": "x" },
                    { "snippet_id": "s_valid_quote", "msg_ids": [301, 302], "slot": "quote_reply", "why": "valid quote", "preview": "x" },
                    { "snippet_id": "s_multi_turn", "msg_ids": [401, 402], "slot": "multi_bubble_reply", "why": "reply", "preview": "x" }
                  ]
                }
                """;

        CuratedStyleProfile curated = StyleProfileCuratorService
                .validateAndReconstruct(llmJson, raw, 2, Set.of("read_chat", "send_message"), JSON_MAPPER)
                .orElseThrow();

        assertThat(curated.excerpts())
                .extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s_valid_quote", "s_multi_turn");
        assertThat(curated.excerpts().getFirst().messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(301L, 302L);
    }

    @Test
    void validateAndReconstructFallsBackFailOpenWhenOnlyDanglingQuoteRepliesExist() {
        StyleProfile raw = new StyleProfile(
                15,
                202L,
                List.of(),
                List.of(),
                new StyleMetrics(1.4, 12, 0.5, 0.0, 0.2, 0.0, 0.1),
                List.of(
                        new StyleCandidateSnippet(
                                "s_peerless_quote",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "owner", 1_764_320_000L, "btw forgot to mention", 88L, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s_missing_target_quote",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "peer", 1_764_320_100L, "sounds good", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(202L, "owner", 1_764_320_110L, "yeah for sure", 150L, null, null, List.of())))));

        String llmJson = """
                {
                  "pragmatic_notes": ["references earlier thread messages"],
                  "excerpts": [
                    { "snippet_id": "s_peerless_quote", "msg_ids": [101], "slot": "quote_reply", "why": "only available", "preview": "x" },
                    { "snippet_id": "s_missing_target_quote", "msg_ids": [201, 202], "slot": "quote_reply", "why": "missing target", "preview": "x" }
                  ]
                }
                """;

        CuratedStyleProfile curated = StyleProfileCuratorService
                .validateAndReconstruct(llmJson, raw, 8, Set.of("read_chat", "send_message"), JSON_MAPPER)
                .orElseThrow();

        assertThat(curated.excerpts())
                .extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s_peerless_quote", "s_missing_target_quote");
    }

    @Test
    void validateAndReconstructDoesNotLetDroppedDanglingQuoteReplyBlockSharedOwnerMsgId() {
        StyleProfile raw = new StyleProfile(
                20,
                102L,
                List.of(),
                List.of(),
                new StyleMetrics(1.8, 12, 0.7, 0.0, 0.1, 0.0, 0.1),
                List.of(
                        new StyleCandidateSnippet(
                                "s_dangling",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "fr", 99L, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s_clean",
                                "reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "fr", 99L, null, null, List.of())))));

        String llmJson = """
                {
                  "pragmatic_notes": ["short agreements"],
                  "excerpts": [
                    { "snippet_id": "s_dangling", "msg_ids": [101, 102], "slot": "quote_reply", "why": "dangling", "preview": "x" },
                    { "snippet_id": "s_clean", "msg_ids": [101, 102], "slot": "concise_or_reaction", "why": "clean", "preview": "x" }
                  ]
                }
                """;

        CuratedStyleProfile curated = StyleProfileCuratorService
                .validateAndReconstruct(llmJson, raw, 8, Set.of("read_chat", "send_message"), JSON_MAPPER)
                .orElseThrow();

        assertThat(curated.excerpts())
                .extracting(CuratedStyleExcerpt::snippetId)
                .containsExactly("s_clean");
        assertThat(curated.excerpts().getFirst().messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(101L, 102L);
    }

    @Test
    void validateAndReconstructSupportsPureReactionOnlyExcerptsDeduplicationAndManualTrimming() throws Exception {
        StyleProfile raw = new StyleProfile(
                20,
                502L,
                List.of(),
                List.of("🔥", "👍"),
                new StyleMetrics(1.6, 14, 0.9, 0.05, 0.05, 0.0, 0.4),
                List.of(
                        new StyleCandidateSnippet(
                                "r1",
                                "reaction",
                                List.of(
                                        McpFixtures.styleCandidateMessage(501L, "peer", 1_764_320_000L, "landed the interview", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(502L, "peer", 1_764_320_005L, "it's next Tuesday", null, null, null, List.of(new MessageReaction("🔥", 1, true))))),
                        new StyleCandidateSnippet(
                                "r1_dup",
                                "reaction",
                                List.of(
                                        McpFixtures.styleCandidateMessage(502L, "peer", 1_764_320_005L, "it's next Tuesday", null, null, null, List.of(new MessageReaction("🔥", 1, true))))),
                        new StyleCandidateSnippet(
                                "r_unchosen",
                                "reaction",
                                List.of(
                                        McpFixtures.styleCandidateMessage(503L, "peer", 1_764_320_010L, "peer reacted only", null, null, null, List.of(new MessageReaction("👍", 1, false)))))));

        String llmJson = """
                {
                  "pragmatic_notes": ["reacts silently with 🔥 on wins"],
                  "excerpts": [
                    { "snippet_id": "r1", "msg_ids": [501, 502], "slot": "reaction", "why": "pure reaction", "preview": "x" },
                    { "snippet_id": "r1_dup", "msg_ids": [502], "slot": "reaction", "why": "duplicate target", "preview": "x" },
                    { "snippet_id": "r_unchosen", "msg_ids": [503], "slot": "reaction", "why": "not chosen by owner", "preview": "x" }
                  ]
                }
                """;

        // Without send_reaction: pure reaction-only excerpts are rejected.
        assertThat(StyleProfileCuratorService.validateAndReconstruct(
                        llmJson, raw, 8, java.util.Set.of("read_chat", "send_message"), JSON_MAPPER))
                .isEmpty();

        // With send_reaction: accepts r1, deduplicates r1_dup on target msg_id=502, rejects r_unchosen.
        CuratedStyleProfile curated = StyleProfileCuratorService
                .validateAndReconstruct(
                        llmJson, raw, 8, java.util.Set.of("read_chat", "send_message", "send_reaction"), JSON_MAPPER)
                .orElseThrow();
        assertThat(curated.excerpts()).hasSize(1);
        assertThat(curated.excerpts().getFirst().snippetId()).isEqualTo("r1");
        assertThat(curated.excerpts().getFirst().slot()).isEqualTo("reaction");
        assertThat(curated.excerpts().getFirst().messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(501L, 502L);

        // Kind fallback normalization: kind="reaction" -> slot="reaction" when LLM emits unknown slot.
        String unknownSlotJson = """
                {
                  "pragmatic_notes": ["reacts silently"],
                  "excerpts": [
                    { "snippet_id": "r1", "msg_ids": [501, 502], "slot": "unknown_slot", "why": "test", "preview": "x" }
                  ]
                }
                """;
        CuratedStyleProfile normalized = StyleProfileCuratorService
                .validateAndReconstruct(
                        unknownSlotJson, raw, 8, java.util.Set.of("send_reaction"), JSON_MAPPER)
                .orElseThrow();
        assertThat(normalized.excerpts().getFirst().slot()).isEqualTo("reaction");

        // Manual trimming: retaining chosen-reaction peer message [502] succeeds; trimming to [501] (no owner, no chosen reaction) fails.
        long chatId = 7099L;
        repo.saveReady(
                chatId,
                JSON_MAPPER.writeValueAsString(curated),
                null,
                20,
                502L,
                "curator-model",
                clock.instant(),
                clock.instant());
        StyleProfileCuratorService curator = RunnerFixtures.styleProfileCuratorService(
                repo, new StubRoClient(raw, new AtomicInteger()), llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock);

        assertThatThrownBy(() -> curator.updatePersistedProfile(
                        chatId,
                        null,
                        List.of(new StyleProfileCuratorService.ExcerptSelection("r1", List.of(501L))),
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must retain at least 1 owner message");

        ChatStyleProfile trimmed = curator.updatePersistedProfile(
                chatId,
                null,
                List.of(new StyleProfileCuratorService.ExcerptSelection("r1", List.of(502L))),
                null);
        CuratedStyleProfile persistedAfterTrim = JSON_MAPPER.readValue(trimmed.curatedJson(), CuratedStyleProfile.class);
        assertThat(persistedAfterTrim.excerpts().getFirst().messages())
                .extracting(StyleCandidateMessage::msgId)
                .containsExactly(502L);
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
                                        McpFixtures.styleCandidateMessage(101L, "peer", 1_764_320_000L, "you coming?", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(102L, "owner", 1_764_320_010L, "tehcnically yes lol", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(103L, "owner", 1_764_320_012L, "wbu??", null, null, null, List.of()))),
                        new StyleCandidateSnippet(
                                "s2",
                                "quote_reply",
                                List.of(
                                        McpFixtures.styleCandidateMessage(201L, "peer", 1_764_321_000L, "bring snacks", null, null, null, List.of()),
                                        McpFixtures.styleCandidateMessage(202L, "owner", 1_764_321_015L, "already packed", 201L, null, null, List.of(new MessageReaction("🔥", 2, false)))))));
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
                long chatId,
                Integer lookbackDays,
                Integer maxCandidates,
                Integer maxPromptGapSec,
                Integer maxExchangeTurns) {
            calls.incrementAndGet();
            return Optional.ofNullable(profile);
        }
    }

    @Test
    void noopPortDisablesCurationAndConstructorRejectsNullDependencies() {
        ResolvedPolicy friendPolicy = new PolicyResolver(catalogProvider).resolve(7099L, List.of("friend"));
        StyleCurationPort noop = StyleCurationPort.noop();

        assertThat(noop.isEnabledFor(friendPolicy)).isFalse();
        assertThat(noop.resolveCuratedForBlock2(7099L)).isEmpty();
        assertThat(noop.maybeTriggerBackgroundCurationOnColdWake(7099L, friendPolicy, null)).isEmpty();

        TgCadenceReadOnlyOperations ro = new StubRoClient(sampleRawProfile(30, 106L), new AtomicInteger());
        Duration timeout = Duration.ofSeconds(10);
        String contract = StyleProfileCuratorService.defaultContractPrompt();
        String instructions = StyleProfileCuratorService.defaultInstructionsPrompt();

        assertThatThrownBy(() -> new StyleProfileCuratorService(
                        repo, null, llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock,
                        timeout, 4096, contract, instructions))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("tgCadenceReadOnly");
        assertThatThrownBy(() -> new StyleProfileCuratorService(
                        repo, ro, null, catalogProvider, sessionStore, JSON_MAPPER, clock,
                        timeout, 4096, contract, instructions))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("llmRouter");
        assertThatThrownBy(() -> new StyleProfileCuratorService(
                        repo, ro, llmRouter, catalogProvider, null, JSON_MAPPER, clock,
                        timeout, 4096, contract, instructions))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("sessionStore");
        assertThatThrownBy(() -> new StyleProfileCuratorService(
                        repo, ro, llmRouter, catalogProvider, sessionStore, JSON_MAPPER, clock,
                        null, 4096, contract, instructions))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("requestTimeout");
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
