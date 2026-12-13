package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.llm.ResolvedLlmRoute;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.EmojiContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ReactionContextEntry;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.mcp.TgCadenceReadOnlyOperations;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractRequest;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractionPreview;
import com.impatient0.envoy.runner.StyleProfileExtractorService.FetchedChatStyle;
import com.impatient0.envoy.runner.StyleProfileExtractorService.PooledSnippet;
import com.impatient0.envoy.runner.StyleProfileExtractorService.RedactionHighlight;
import com.impatient0.envoy.runner.StyleProfileExtractorService.StyleExtractionException;
import com.impatient0.envoy.state.ChatPragmaticsProfileRepository;
import com.impatient0.envoy.state.ChatSettingsRepository;
import com.impatient0.envoy.state.StateConfiguration;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.testsupport.McpFixtures;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StyleProfileExtractorServiceTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-13T12:00:00Z");

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private ChatSettingsRepository chatSettingsRepo;
    private StickerVisualCacheRepository visualCacheRepo;
    private TgCadenceReadOnlyOperations readOnlyOps;
    private TgCadenceMediaClient mediaClient;
    private LlmRouter llmRouter;
    private StickerEmojiPragmaticsService pragmaticsService;
    private PolicyCatalog catalogWithModel;
    private PolicyCatalogProvider catalogProvider;
    private PolicyResolver policyResolver;
    private StyleProfileExtractorService service;

    @BeforeEach
    void setUp() {
        String jdbcUrl = "jdbc:sqlite:" + tempDir.resolve("extractor-test.db");
        StateConfiguration stateConfig = new StateConfiguration();
        dataSource = stateConfig.dataSource(jdbcUrl, 4, "extractor-test");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        Jdbi jdbi = stateConfig.jdbi(dataSource);
        chatSettingsRepo = stateConfig.chatSettingsRepository(jdbi);
        visualCacheRepo = stateConfig.stickerVisualCacheRepository(jdbi);
        ChatPragmaticsProfileRepository pragmaticsRepo = stateConfig.chatPragmaticsProfileRepository(jdbi);

        readOnlyOps = mock(TgCadenceReadOnlyOperations.class);
        mediaClient = mock(TgCadenceMediaClient.class);
        llmRouter = mock(LlmRouter.class);
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);

        String yaml = PolicyFixtures.baselineDefaultsYaml()
                .replace("model: \"\"", "model: \"openai/gpt-curator\"")
                .replace("vision_summary_model: openai/gpt-vision", "vision_summary_model: openai/gpt-vision")
                + """
                toolpacks:
                  none: { tools: [] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: openai/gpt-main
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                """;
        catalogWithModel = new PolicyLoader().loadYaml(yaml);
        catalogProvider = PolicyCatalogProvider.staticCatalog(catalogWithModel);
        policyResolver = new PolicyResolver(catalogProvider);

        pragmaticsService = new StickerEmojiPragmaticsService(
                visualCacheRepo,
                pragmaticsRepo,
                readOnlyOps,
                (chatId, mode, ttl) -> new MintedDialogTokenResponse(
                        chatId, mode, T0.plusSeconds(ttl).getEpochSecond(), "http://127.0.0.1:8765/mcp/dialog", "tok-" + chatId),
                mediaClient,
                null,
                llmRouter,
                catalogProvider,
                new CacheSessionStore(),
                JSON_MAPPER,
                clock,
                Duration.ofSeconds(10),
                4096,
                10,
                Duration.ofSeconds(10),
                300,
                StickerEmojiPragmaticsService.defaultContractPrompt(),
                StickerEmojiPragmaticsService.defaultVisionSystemPrompt());

        service = new StyleProfileExtractorService(
                readOnlyOps,
                llmRouter,
                catalogProvider,
                policyResolver,
                chatSettingsRepo,
                pragmaticsService,
                JSON_MAPPER,
                clock,
                Duration.ofSeconds(10),
                4096,
                StyleProfileExtractorService.defaultStyleContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt(),
                StyleProfileExtractorService.defaultPragmaticsContractPrompt());
    }

    @AfterEach
    void tearDown() {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void extractsWeightedMetricsPoolsWithoutChatIdLeakageRedactsAndRenumbersSequentially() throws Exception {
        long chatA = 900111L;
        long chatB = 900222L;

        // Deliberately use colliding raw msg_ids (501, 502) across both chats plus a dangling external replyToMsgId (499).
        StyleProfile profileA = new StyleProfile(
                30,
                502L,
                List.of("👍", "🔥"),
                List.of("🔥"),
                new StyleMetrics(2.0, 20.0, 0.5, 0.2, 0.1, 0.0, 0.2),
                List.of(new StyleCandidateSnippet(
                        "raw_a1",
                        "reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(501L, "peer", 1000L, "Hey Alex, Alex free at 5?", null, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(502L, "owner", 1010L, "yep Alex, ping me at Acme!", 501L, null, null, List.of())))));

        StyleProfile profileB = new StyleProfile(
                10,
                502L,
                List.of("🔥", "😂"),
                List.of("❤️"),
                new StyleMetrics(1.0, 40.0, 0.1, 0.6, 0.5, 0.4, 0.2),
                List.of(new StyleCandidateSnippet(
                        "raw_b1",
                        "reply",
                        List.of(
                                McpFixtures.styleCandidateMessage(501L, "peer", 2000L, "Can Sam join Orion?", 499L, null, null, List.of()),
                                McpFixtures.styleCandidateMessage(502L, "owner", 2010L, "sure, works for me", 501L, null, null, List.of())))));

        when(readOnlyOps.getStyleProfile(eq(chatA), eq(90), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(profileA));
        when(readOnlyOps.getStyleProfile(eq(chatB), eq(90), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(profileB));

        when(readOnlyOps.getStickerEmojiContext(eq(chatA), eq(90), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(new StickerEmojiContextResponse(
                        chatA,
                        1,
                        1,
                        502L,
                        List.of(new StickerContextEntry("stk_ignored", "pack", "😄", false, 5, 502L, List.of())),
                        List.of(new EmojiContextEntry("🔥", 2, List.of(new ContextWindow(List.of(
                                McpFixtures.styleCandidateMessage(502L, "owner", 1010L, "fire 🔥", null, null, null, List.of())))))),
                        List.of(new ReactionContextEntry("❤️", 3, List.of(new ContextWindow(List.of(
                                McpFixtures.styleCandidateMessage(501L, "peer", 1000L, "deal", null, null, null, List.of(new MessageReaction("❤️", 1, true))))))))));
        when(readOnlyOps.getStickerEmojiContext(eq(chatB), eq(90), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(new StickerEmojiContextResponse(
                        chatB,
                        0,
                        1,
                        502L,
                        List.of(),
                        List.of(new EmojiContextEntry("🔥", 4, List.of())),
                        List.of(new ReactionContextEntry("❤️", 2, List.of()))));

        String run1Response = """
                {
                  "pragmatic_notes": [
                    "Uses short lowercase confirmations and concise punctuation"
                  ],
                  "excerpts": [
                    {
                      "snippet_id": "c1_s1",
                      "msg_ids": [501, 502],
                      "slot": "quote_reply",
                      "why": "Shows direct quote-reply cadence",
                      "redactions": [
                        { "msg_id": 501, "target": "Alex", "replacement": "[Name]" },
                        { "msg_id": 502, "target": "Alex", "replacement": "[Name]" },
                        { "msg_id": 502, "target": "Acme", "replacement": "[Company]" }
                      ]
                    },
                    {
                      "snippet_id": "c2_s1",
                      "msg_ids": [501, 502],
                      "slot": "multi_bubble_reply",
                      "why": "Shows concise scheduling confirmation",
                      "redactions": [
                        { "msg_id": 501, "target": "Sam", "replacement": "[Name]" },
                        { "msg_id": 501, "target": "Orion", "replacement": "[Project]" }
                      ]
                    }
                  ]
                }
                """;
        String run2Response = """
                {
                  "stickers": [
                    { "sticker_id": "stk_ignored", "when_to_use": "should be skipped", "tone": "warm" }
                  ],
                  "emojis": [
                    { "emoji": "🔥", "meaning_and_register": "Expresses approval or excitement" }
                  ],
                  "reactions": [
                    { "emoji": "❤️", "when_to_use": "Warm acknowledgment of agreed plans" }
                  ]
                }
                """;

        when(llmRouter.complete(any()))
                .thenReturn(
                        new LlmResponse("id-1", "openai/gpt-curator", run1Response, null, List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-2", "openai/gpt-curator", run2Response, null, List.of(), "stop", LlmUsage.ZERO, 5L));

        ExtractionPreview preview = service.extractPreview(new ExtractRequest(
                List.of(chatA, chatB), 90, true, true, false, "Keep neutral tone for clients"));

        // Verify weighted average metrics (weights 30 and 10 -> 0.75 * A + 0.25 * B).
        assertThat(preview.metrics().meanBubbles()).isCloseTo(1.75, within(1e-6));
        assertThat(preview.metrics().medianBubbleChars()).isCloseTo(25.0, within(1e-6));
        assertThat(preview.metrics().lowercaseFrac()).isCloseTo(0.4, within(1e-6));
        assertThat(preview.metrics().trailingPeriodFrac()).isCloseTo(0.3, within(1e-6));

        // Verify zero raw chat_ids leaked to any LLM request.
        ArgumentCaptor<LlmRequest> reqCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llmRouter, org.mockito.Mockito.times(2)).complete(reqCaptor.capture());
        for (LlmRequest captured : reqCaptor.getAllValues()) {
            assertThat(captured.chatId()).isZero();
            String allPromptText = captured.systemBlocks().toString() + captured.messages().toString();
            assertThat(allPromptText).doesNotContain(String.valueOf(chatA));
            assertThat(allPromptText).doesNotContain(String.valueOf(chatB));
        }
        assertThat(reqCaptor.getAllValues().getFirst().systemBlocks().getFirst().text())
                .contains("Keep neutral tone for clients");

        // Verify deterministic redaction + sequential 1..4 msg_id renumbering + internal reply_to remapping.
        assertThat(preview.curated().excerpts()).hasSize(2);
        var ex1 = preview.curated().excerpts().get(0);
        assertThat(ex1.snippetId()).isEqualTo("c1_s1");
        assertThat(ex1.messages().get(0).msgId()).isEqualTo(1L);
        assertThat(ex1.messages().get(0).text()).isEqualTo("Hey [Name], [Name] free at 5?");
        assertThat(ex1.messages().get(1).msgId()).isEqualTo(2L);
        assertThat(ex1.messages().get(1).replyToMsgId()).isEqualTo(1L);
        assertThat(ex1.messages().get(1).text()).isEqualTo("yep [Name], ping me at [Company]!");

        var ex2 = preview.curated().excerpts().get(1);
        assertThat(ex2.snippetId()).isEqualTo("c2_s1");
        assertThat(ex2.messages().get(0).msgId()).isEqualTo(3L);
        assertThat(ex2.messages().get(0).replyToMsgId()).isNull(); // Dangling external 499 cleared!
        assertThat(ex2.messages().get(0).text()).isEqualTo("Can [Name] join [Project]?");
        assertThat(ex2.messages().get(1).msgId()).isEqualTo(4L);
        assertThat(ex2.messages().get(1).replyToMsgId()).isEqualTo(3L);

        // Verify highlight spans align with sanitized strings.
        assertThat(preview.redactions()).hasSize(6);
        for (RedactionHighlight span : preview.redactions()) {
            StyleCandidateMessage targetMsg = preview.curated().excerpts().stream()
                    .flatMap(e -> e.messages().stream())
                    .filter(m -> m.msgId() == span.msgId())
                    .findFirst()
                    .orElseThrow();
            assertThat(targetMsg.text().substring(span.start(), span.end()))
                    .isEqualTo(span.replacement());
        }

        // Verify aggregated pragmatics counts & sticker skipping when include_stickers=false.
        assertThat(preview.pragmatics().stickers()).isEmpty();
        assertThat(preview.pragmatics().emojis()).hasSize(1);
        assertThat(preview.pragmatics().emojis().getFirst().ownerSendCount()).isEqualTo(6);
        assertThat(preview.pragmatics().reactions()).hasSize(1);
        assertThat(preview.pragmatics().reactions().getFirst().ownerReactionCount()).isEqualTo(5);
        verify(mediaClient, never()).download(any(), any(), anyLong(), anyBoolean());

        // Verify source_meta contains advisory provenance without chat_ids.
        JsonNode meta = preview.sourceMeta();
        assertThat(meta.get("source_chat_count").asInt()).isEqualTo(2);
        assertThat(meta.get("sample_size_turns").asInt()).isEqualTo(40);
        assertThat(meta.toString()).doesNotContain(String.valueOf(chatA));
        assertThat(meta.toString()).doesNotContain(String.valueOf(chatB));
    }

    @Test
    void rejectsNonMatchingOrOverlappingRedactionTargetsFailClosed() {
        List<PooledSnippet> pooled = List.of(new PooledSnippet(
                0,
                "c1_s1",
                "reply",
                List.of(
                        McpFixtures.styleCandidateMessage(10L, "peer", 100L, "Hi Alice", null, null, null, List.of()),
                        McpFixtures.styleCandidateMessage(11L, "owner", 110L, "Hi Bob", 10L, null, null, List.of()))));

        String nonMatchingTargetJson = """
                {
                  "pragmatic_notes": ["Direct"],
                  "excerpts": [
                    {
                      "snippet_id": "c1_s1",
                      "msg_ids": [10, 11],
                      "slot": "reply",
                      "redactions": [
                        { "msg_id": 10, "target": "ALICE_WRONG_CASE", "replacement": "[Name]" }
                      ]
                    }
                  ]
                }
                """;
        assertThat(StyleProfileExtractorService.validateAndReconstructRun1(
                nonMatchingTargetJson, pooled, List.of(), List.of(), 4, true, false, JSON_MAPPER))
                .isEmpty();

        String overlappingTargetsJson = """
                {
                  "pragmatic_notes": ["Direct"],
                  "excerpts": [
                    {
                      "snippet_id": "c1_s1",
                      "msg_ids": [10, 11],
                      "slot": "reply",
                      "redactions": [
                        { "msg_id": 10, "target": "Hi Alice", "replacement": "[Greeting]" },
                        { "msg_id": 10, "target": "Alice", "replacement": "[Name]" }
                      ]
                    }
                  ]
                }
                """;
        assertThat(StyleProfileExtractorService.validateAndReconstructRun1(
                overlappingTargetsJson, pooled, List.of(), List.of(), 4, true, false, JSON_MAPPER))
                .isEmpty();
    }

    @Test
    void poolsCandidatesProportionallyUpToCap() {
        List<StyleCandidateSnippet> c1Snips = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            c1Snips.add(new StyleCandidateSnippet("a" + i, "reply", List.of(
                    McpFixtures.styleCandidateMessage(i, "owner", 100L + i, "a" + i, null, null, null, List.of()))));
        }
        List<StyleCandidateSnippet> c2Snips = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            c2Snips.add(new StyleCandidateSnippet("b" + i, "reply", List.of(
                    McpFixtures.styleCandidateMessage(i, "owner", 200L + i, "b" + i, null, null, null, List.of()))));
        }

        List<PooledSnippet> pooled = StyleProfileExtractorService.poolCandidatesProportionally(
                List.of(
                        new FetchedChatStyle(0, 100L, new StyleProfile(80, 10L, List.of(), List.of(), null, c1Snips)),
                        new FetchedChatStyle(1, 200L, new StyleProfile(20, 10L, List.of(), List.of(), null, c2Snips))),
                10);

        assertThat(pooled).hasSize(10);
        assertThat(pooled.stream().filter(s -> s.syntheticSnippetId().startsWith("c1_")).count()).isEqualTo(8);
        assertThat(pooled.stream().filter(s -> s.syntheticSnippetId().startsWith("c2_")).count()).isEqualTo(2);
    }

    @Test
    void populatesStickerVisualCacheWhenIncludeStickersAndIncludePragmaticsTrue() throws Exception {
        long chatId = 777L;
        when(readOnlyOps.getStyleProfile(eq(chatId), eq(180), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(new StyleProfile(5, 1L, List.of(), List.of(), null, List.of(
                        new StyleCandidateSnippet("s1", "reply", List.of(
                                McpFixtures.styleCandidateMessage(1L, "owner", 100L, "yo", null, null, null, List.of())))))));
        when(readOnlyOps.getStickerEmojiContext(eq(chatId), eq(180), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(new StickerEmojiContextResponse(
                        chatId,
                        2,
                        0,
                        10L,
                        List.of(new StickerContextEntry("stk_new", "coolpack", "😎", false, 3, 10L, List.of())),
                        List.of(),
                        List.of()));
        when(llmRouter.resolveRoute("openai/gpt-vision"))
                .thenReturn(new ResolvedLlmRoute(
                        "openrouter",
                        new LlmProperties.ProviderConfig(),
                        "openai/gpt-vision",
                        null,
                        true));
        when(mediaClient.download("http://127.0.0.1:8765/mcp/dialog", "tok-" + chatId, 10L, false))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {1, 2, 3, 4}, "image/webp", "sticker", "sticker.webp", false));
        when(llmRouter.complete(any()))
                .thenReturn(
                        new LlmResponse("id-1", "openai/gpt-curator", "{\"pragmatic_notes\":[\"Casual\"],\"excerpts\":[]}", null, List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-2", "openai/gpt-vision", "Cool sunglasses cat sticker", null, List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-3", "openai/gpt-curator", "{\"stickers\":[{\"sticker_id\":\"stk_new\",\"when_to_use\":\"Playful sign-off\",\"tone\":\"playful\"}],\"emojis\":[],\"reactions\":[]}", null, List.of(), "stop", LlmUsage.ZERO, 5L));

        ExtractionPreview preview = service.extractPreview(
                new ExtractRequest(List.of(chatId), null, false, true, true, null));

        assertThat(preview.curated().excerpts()).isEmpty();
        assertThat(preview.curated().pragmaticNotes()).containsExactly("Casual");
        assertThat(preview.pragmatics().stickers()).hasSize(1);
        assertThat(preview.pragmatics().stickers().getFirst().stickerId()).isEqualTo("stk_new");

        Optional<StickerVisualEntry> cached = visualCacheRepo.findByStickerIds(List.of("stk_new"))
                .stream().findFirst();
        assertThat(cached).isPresent();
        assertThat(cached.get().visualSummary()).isEqualTo("Cool sunglasses cat sticker");
    }

    @Test
    void skipsRun2WhenIncludePragmaticsFalseAndFailsClearlyWhenModelUnconfigured() throws Exception {
        long chatId = 555L;
        when(readOnlyOps.getStyleProfile(eq(chatId), eq(180), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of(new StyleProfile(3, 1L, List.of(), List.of(), null, List.of(
                        new StyleCandidateSnippet("s1", "reply", List.of(
                                McpFixtures.styleCandidateMessage(1L, "owner", 100L, "sounds good", null, null, null, List.of())))))));
        when(llmRouter.complete(any()))
                .thenReturn(new LlmResponse("id-1", "openai/gpt-curator", """
                        {
                          "pragmatic_notes": ["Concise"],
                          "excerpts": [{ "snippet_id": "c1_s1", "msg_ids": [1], "slot": "owner_opener" }]
                        }
                        """, null, List.of(), "stop", LlmUsage.ZERO, 5L));

        ExtractionPreview preview = service.extractPreview(
                new ExtractRequest(List.of(chatId), null, true, false, false, null));
        assertThat(preview.pragmatics()).isNull();
        verify(readOnlyOps, never()).getStickerEmojiContext(anyLong(), anyInt(), anyInt(), anyInt(), any(), any(), any());

        // Blank model -> 409 StyleExtractionException("style_curator_unconfigured")
        PolicyCatalog unconfigured = new PolicyLoader().loadYaml(
                PolicyFixtures.baselineDefaultsYaml() + """
                toolpacks: { none: { tools: [] } }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                """);
        StyleProfileExtractorService unconfiguredSvc = new StyleProfileExtractorService(
                readOnlyOps,
                llmRouter,
                PolicyCatalogProvider.staticCatalog(unconfigured),
                policyResolver,
                chatSettingsRepo,
                pragmaticsService,
                JSON_MAPPER,
                Clock.fixed(T0, ZoneOffset.UTC),
                Duration.ofSeconds(10),
                4096,
                StyleProfileExtractorService.defaultStyleContractPrompt(),
                StyleProfileCuratorService.defaultInstructionsPrompt(),
                StyleProfileExtractorService.defaultPragmaticsContractPrompt());

        assertThatThrownBy(() -> unconfiguredSvc.extractPreview(
                new ExtractRequest(List.of(1L), null, true, true, false, null)))
                .isInstanceOf(StyleExtractionException.class)
                .hasMessageContaining("defaults.style_curator.model");

        // Request bounds -> IllegalArgumentException
        assertThatThrownBy(() -> service.extractPreview(
                new ExtractRequest(List.of(), null, true, true, false, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.extractPreview(
                new ExtractRequest(List.of(1L, 2L, 3L, 4L, 5L, 6L), null, true, true, false, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.extractPreview(
                new ExtractRequest(List.of(1L), 366, true, true, false, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
