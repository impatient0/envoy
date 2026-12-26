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
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractRequest;
import com.impatient0.envoy.runner.StyleProfileExtractorService.ExtractionPreview;
import com.impatient0.envoy.runner.StyleProfileExtractorService.FetchedChatStyle;
import com.impatient0.envoy.runner.StyleProfileExtractorService.PooledPragmatics;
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
                mock(VideoMediaProcessor.class),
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
                        new LlmResponse("id-1", "openai/gpt-curator", run1Response, null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-2", "openai/gpt-curator", run2Response, null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L));

        ExtractionPreview preview = service.extractPreview(new ExtractRequest(
                List.of(chatA, chatB), 90, true, true, false, "Keep neutral tone for clients"));

        // Verify sqrt(sample_size_turns)-damped weighted average metrics (weights sqrt(30) and sqrt(10)).
        double wA = Math.sqrt(30.0);
        double wB = Math.sqrt(10.0);
        double wTotal = wA + wB;
        assertThat(preview.metrics().meanBubbles()).isCloseTo((wA * 2.0 + wB * 1.0) / wTotal, within(1e-6));
        assertThat(preview.metrics().medianBubbleChars()).isCloseTo((wA * 20.0 + wB * 40.0) / wTotal, within(1e-6));
        assertThat(preview.metrics().lowercaseFrac()).isCloseTo((wA * 0.5 + wB * 0.1) / wTotal, within(1e-6));
        assertThat(preview.metrics().trailingPeriodFrac()).isCloseTo((wA * 0.2 + wB * 0.6) / wTotal, within(1e-6));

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
    void poolsCandidatesEquallyWithSparseChatRedistribution() {
        List<StyleCandidateSnippet> c1Snips = snippetSequence("a", "reply", 10, 100L);
        List<StyleCandidateSnippet> c2Snips = snippetSequence("b", "reply", 10, 200L);

        // Extreme sample_size_turns skew (800 vs 20) still yields equal 5/5 candidate quotas.
        List<PooledSnippet> equalSplit = StyleProfileExtractorService.poolCandidatesFairly(
                List.of(
                        new FetchedChatStyle(0, 100L, new StyleProfile(800, 10L, List.of(), List.of(), null, c1Snips)),
                        new FetchedChatStyle(1, 200L, new StyleProfile(20, 10L, List.of(), List.of(), null, c2Snips))),
                10);
        assertThat(equalSplit).hasSize(10);
        assertThat(equalSplit.stream().filter(s -> s.syntheticSnippetId().startsWith("c1_")).count()).isEqualTo(5);
        assertThat(equalSplit.stream().filter(s -> s.syntheticSnippetId().startsWith("c2_")).count()).isEqualTo(5);

        // 5 chats with sparse counts [2, 5, 20, 20, 20] under cap 40 -> [2, 5, 11, 11, 11].
        List<PooledSnippet> redistributed = StyleProfileExtractorService.poolCandidatesFairly(
                List.of(
                        new FetchedChatStyle(0, 1L, new StyleProfile(10, 1L, List.of(), List.of(), null, snippetSequence("c1", "reply", 2, 100L))),
                        new FetchedChatStyle(1, 2L, new StyleProfile(10, 1L, List.of(), List.of(), null, snippetSequence("c2", "reply", 5, 200L))),
                        new FetchedChatStyle(2, 3L, new StyleProfile(10, 1L, List.of(), List.of(), null, snippetSequence("c3", "reply", 20, 300L))),
                        new FetchedChatStyle(3, 4L, new StyleProfile(10, 1L, List.of(), List.of(), null, snippetSequence("c4", "reply", 20, 400L))),
                        new FetchedChatStyle(4, 5L, new StyleProfile(10, 1L, List.of(), List.of(), null, snippetSequence("c5", "reply", 20, 500L)))),
                40);
        assertThat(redistributed).hasSize(40);
        assertThat(redistributed.stream().filter(s -> s.syntheticSnippetId().startsWith("c1_")).count()).isEqualTo(2);
        assertThat(redistributed.stream().filter(s -> s.syntheticSnippetId().startsWith("c2_")).count()).isEqualTo(5);
        assertThat(redistributed.stream().filter(s -> s.syntheticSnippetId().startsWith("c3_")).count()).isEqualTo(11);
        assertThat(redistributed.stream().filter(s -> s.syntheticSnippetId().startsWith("c4_")).count()).isEqualTo(11);
        assertThat(redistributed.stream().filter(s -> s.syntheticSnippetId().startsWith("c5_")).count()).isEqualTo(11);
    }

    @Test
    void selectsStratifiedNonPrefixCandidatesAcrossPositionsAndKinds() {
        // Single kind: 10 chronological snippets capped to quota 4 should NOT take oldest prefix [t1..t4].
        List<StyleCandidateSnippet> chronoSnips = snippetSequence("m", "reply", 10, 1000L);
        List<PooledSnippet> strided = StyleProfileExtractorService.poolCandidatesFairly(
                List.of(new FetchedChatStyle(0, 100L, new StyleProfile(50, 10L, List.of(), List.of(), null, chronoSnips))),
                4);
        assertThat(strided).hasSize(4);
        List<String> selectedTexts = strided.stream()
                .map(s -> s.messages().getFirst().text())
                .toList();
        assertThat(selectedTexts).containsExactly("m2", "m4", "m7", "m9");

        // Multi-kind: 12 replies + 4 owner_initiated + 4 quote_reply capped to quota 6 -> preserves all 3 kinds.
        List<StyleCandidateSnippet> multiKind = new ArrayList<>();
        multiKind.addAll(snippetSequence("r", "reply", 12, 1000L));
        multiKind.addAll(snippetSequence("o", "owner_initiated", 4, 2000L));
        multiKind.addAll(snippetSequence("q", "quote_reply", 4, 3000L));
        List<PooledSnippet> stratifiedByKind = StyleProfileExtractorService.poolCandidatesFairly(
                List.of(new FetchedChatStyle(0, 100L, new StyleProfile(50, 20L, List.of(), List.of(), null, multiKind))),
                6);
        assertThat(stratifiedByKind).hasSize(6);
        assertThat(stratifiedByKind.stream().map(PooledSnippet::kind).distinct().toList())
                .containsExactlyInAnyOrder("reply", "owner_initiated", "quote_reply");
        // Verify replies span beyond the first 4 oldest entries.
        assertThat(stratifiedByKind.stream()
                .filter(s -> "reply".equals(s.kind()))
                .map(s -> s.messages().getFirst().text())
                .anyMatch(t -> t.equals("r8") || t.equals("r11"))).isTrue();
    }

    @Test
    void dampsWeightedMetricsAndRankedStringsWithSqrtSampleTurns() {
        // One high-volume chat (1000 turns) vs four peer chats (100 turns each):
        // linear weighting gives 1000 vs 400 (high-volume wins); sqrt gives 31.62 vs 40 (peers outweigh).
        FetchedChatStyle highVolume = new FetchedChatStyle(0, 1L, new StyleProfile(
                1000,
                10L,
                List.of("💀"),
                List.of("👎"),
                new StyleMetrics(5.0, 50.0, 0.0, 1.0, 1.0, 0.5, 0.5),
                List.of()));
        List<FetchedChatStyle> all = new ArrayList<>();
        all.add(highVolume);
        for (int i = 1; i <= 4; i++) {
            all.add(new FetchedChatStyle(i, i + 1L, new StyleProfile(
                    100,
                    10L,
                    List.of("❤️"),
                    List.of("🔥"),
                    new StyleMetrics(1.0, 10.0, 1.0, 0.0, 0.0, 0.0, 0.0),
                    List.of())));
        }

        StyleMetrics metrics = StyleProfileExtractorService.computeWeightedMetrics(all);
        double expectedMeanBubbles = (Math.sqrt(1000) * 5.0 + 4.0 * Math.sqrt(100) * 1.0)
                / (Math.sqrt(1000) + 4.0 * Math.sqrt(100));
        assertThat(metrics.meanBubbles()).isCloseTo(expectedMeanBubbles, within(1e-6));
        assertThat(metrics.meanBubbles()).isLessThan(3.0);

        List<String> topEmojis = StyleProfileExtractorService.aggregateRankedStrings(
                all, f -> f.profile().topEmojis(), 10);
        assertThat(topEmojis).containsExactly("❤️", "💀");

        List<String> topReactions = StyleProfileExtractorService.aggregateRankedStrings(
                all, f -> f.profile().topReactions(), 10);
        assertThat(topReactions).containsExactly("🔥", "👎");
    }

    @Test
    void interleavesRun2PragmaticsSamplesRoundRobinAcrossSourceChats() {
        List<StickerEmojiContextResponse> contexts = new ArrayList<>();
        for (int chatIdx = 1; chatIdx <= 3; chatIdx++) {
            long chatId = 1000L * chatIdx;
            List<ContextWindow> stickerSamples = new ArrayList<>();
            List<ContextWindow> emojiSamples = new ArrayList<>();
            List<ContextWindow> reactionSamples = new ArrayList<>();
            for (int s = 1; s <= 6; s++) {
                long msgId = chatId + s;
                stickerSamples.add(new ContextWindow(List.of(
                        McpFixtures.styleCandidateMessage(msgId, "owner", 100L + s, "c" + chatIdx + "_stk_" + s, null, "sticker", null, List.of()))));
                emojiSamples.add(new ContextWindow(List.of(
                        McpFixtures.styleCandidateMessage(msgId + 100, "owner", 200L + s, "c" + chatIdx + "_em_" + s, null, null, null, List.of()))));
                reactionSamples.add(new ContextWindow(List.of(
                        McpFixtures.styleCandidateMessage(msgId + 200, "peer", 300L + s, "c" + chatIdx + "_rx_" + s, null, null, null, List.of(new MessageReaction("❤️", 1, true))))));
            }
            contexts.add(new StickerEmojiContextResponse(
                    chatId,
                    6,
                    6,
                    chatId + 1,
                    List.of(new StickerContextEntry("stk_shared", "pack", "😎", false, 6, chatId + 1, stickerSamples)),
                    List.of(new EmojiContextEntry("🔥", 6, emojiSamples)),
                    List.of(new ReactionContextEntry("❤️", 6, reactionSamples))));
        }

        PooledPragmatics pooled = StyleProfileExtractorService.poolPragmatics(contexts, true);

        List<String> stickerSampleTexts = pooled.stickers().getFirst().samples().stream()
                .map(w -> w.messages().getFirst().text())
                .toList();
        assertThat(stickerSampleTexts).containsExactly(
                "c1_stk_1", "c2_stk_1", "c3_stk_1",
                "c1_stk_2", "c2_stk_2", "c3_stk_2",
                "c1_stk_3", "c2_stk_3");

        List<String> emojiSampleTexts = pooled.emojis().getFirst().samples().stream()
                .map(w -> w.messages().getFirst().text())
                .toList();
        assertThat(emojiSampleTexts).containsExactly(
                "c1_em_1", "c2_em_1", "c3_em_1",
                "c1_em_2", "c2_em_2", "c3_em_2",
                "c1_em_3", "c2_em_3");

        List<String> reactionSampleTexts = pooled.reactions().getFirst().samples().stream()
                .map(w -> w.messages().getFirst().text())
                .toList();
        assertThat(reactionSampleTexts).containsExactly(
                "c1_rx_1", "c2_rx_1", "c3_rx_1",
                "c1_rx_2", "c2_rx_2", "c3_rx_2",
                "c1_rx_3", "c2_rx_3");
    }

    @Test
    void styleContractPromptEnforcesPerChatExcerptDiversityCeiling() {
        String contract = StyleProfileExtractorService.defaultStyleContractPrompt();
        assertThat(contract).contains("max(2, ceil(target_excerpts / active_chats) + 1)");
        assertThat(contract).contains("cK_*");
    }

    private static List<StyleCandidateSnippet> snippetSequence(
            String prefix, String kind, int count, long baseTs) {
        List<StyleCandidateSnippet> out = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            out.add(new StyleCandidateSnippet(
                    prefix + i,
                    kind,
                    List.of(McpFixtures.styleCandidateMessage(
                            i, "owner", baseTs + i, prefix + i, null, null, null, List.of()))));
        }
        return out;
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
                        new LlmResponse("id-1", "openai/gpt-curator", "{\"pragmatic_notes\":[\"Casual\"],\"excerpts\":[]}", null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-2", "openai/gpt-vision", "Cool sunglasses cat sticker", null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L),
                        new LlmResponse("id-3", "openai/gpt-curator", "{\"stickers\":[{\"sticker_id\":\"stk_new\",\"when_to_use\":\"Playful sign-off\",\"tone\":\"playful\"}],\"emojis\":[],\"reactions\":[]}", null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L));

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
                        """, null, List.of(), List.of(), "stop", LlmUsage.ZERO, 5L));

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
