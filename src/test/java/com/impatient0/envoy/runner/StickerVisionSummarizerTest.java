package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.llm.ResolvedLlmRoute;
import com.impatient0.envoy.mcp.MintedDialogTokenResponse;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.ContextWindow;
import com.impatient0.envoy.mcp.StickerEmojiContextResponse.StickerContextEntry;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.runner.StickerVisionSummarizer.StickerVisionCandidate;
import com.impatient0.envoy.runner.StickerVisionSummarizer.VisionPopulationResult;
import com.impatient0.envoy.state.StickerVisualCacheRepository;
import com.impatient0.envoy.state.StickerVisualEntry;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class StickerVisionSummarizerTest {

    private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    @Test
    void findVisualSummariesFiltersBlanksAndStripsValues() {
        StickerVisualCacheRepository repo = mock(StickerVisualCacheRepository.class);
        when(repo.findByStickerIds(List.of("s1", "s2", "s3")))
                .thenReturn(List.of(
                        new StickerVisualEntry("s1", "pack", "😂", false, "  laughing cat  ", "m", T0, T0),
                        new StickerVisualEntry("s2", "pack", "👍", false, "   ", "m", T0, T0)));

        assertThat(StickerVisionSummarizer.findVisualSummaries(repo, null)).isEmpty();
        assertThat(StickerVisionSummarizer.findVisualSummaries(repo, List.of())).isEmpty();
        assertThat(StickerVisionSummarizer.findVisualSummaries(repo, List.of("s1", "s2", "s3")))
                .containsExactly(Map.entry("s1", "laughing cat"));
    }

    @Test
    void populateMissingGroupsByChatRespectsCapAndHandlesAllThreeFormats() throws Exception {
        StickerVisualCacheRepository repo = mock(StickerVisualCacheRepository.class);
        DialogTurnRunner.DialogTokenMinter minter = mock(DialogTurnRunner.DialogTokenMinter.class);
        TgCadenceMediaClient media = mock(TgCadenceMediaClient.class);
        VideoMediaProcessor video = mock(VideoMediaProcessor.class);
        LlmRouter router = mock(LlmRouter.class);

        when(repo.findByStickerIds(any())).thenReturn(List.of(
                new StickerVisualEntry("cached", "pack", "🙂", false, "already cached", "v", T0, T0)));
        LlmProperties.ProviderConfig providerConfig = new LlmProperties.ProviderConfig();
        when(router.resolveRoute("vision-ok"))
                .thenReturn(new ResolvedLlmRoute("openai", providerConfig, "gpt-4o-mini", null, true));
        when(router.resolveRoute("no-vision"))
                .thenReturn(new ResolvedLlmRoute("openai", providerConfig, "text-only", null, false));
        when(minter.mintDialogToken(101L, "ro", 300))
                .thenReturn(new MintedDialogTokenResponse(101L, "ro", 9999L, "http://cadence/mcp", "tok-101"));
        when(minter.mintDialogToken(202L, "ro", 300))
                .thenReturn(new MintedDialogTokenResponse(202L, "ro", 9999L, "http://cadence/mcp", "tok-202"));

        // Chat 101: static webp + video webm (falls back to thumb when keyframes empty)
        when(media.download("http://cadence/mcp", "tok-101", 11L, false))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {1, 2}, "image/webp", "sticker", "s.webp", false));
        when(media.download("http://cadence/mcp", "tok-101", 12L, false))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {3, 4}, "video/webm", "sticker", "clip.webm", false));
        when(video.extractKeyframes(eq(new byte[] {3, 4}), eq(".webm"), any())).thenReturn(List.of());
        when(media.download("http://cadence/mcp", "tok-101", 12L, true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {5, 6}, "image/jpeg", "sticker", "thumb.jpg", true));

        // Chat 202: animated tgs -> thumbnail fallback
        when(media.download("http://cadence/mcp", "tok-202", 21L, false))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {7, 8}, "application/x-tgsticker", "sticker", "anim.tgs", false));
        when(media.download("http://cadence/mcp", "tok-202", 21L, true))
                .thenReturn(new TgCadenceMediaClient.DownloadedMedia(
                        new byte[] {9, 10}, "image/jpeg", "sticker", "anim.jpg", true));

        AtomicInteger llmSeq = new AtomicInteger();
        when(router.complete(any(LlmRequest.class)))
                .thenAnswer(inv -> new LlmResponse(
                        "resp-" + llmSeq.get(),
                        "gpt-4o-mini",
                        "summary-" + llmSeq.incrementAndGet(),
                        null,
                        List.of(),
                        List.of(),
                        "stop",
                        new LlmUsage(10, 5, 0, 0, null, null, 0),
                        1L));

        StickerVisionSummarizer summarizer = new StickerVisionSummarizer(
                repo, minter, media, video, router, CLOCK, 3, Duration.ofSeconds(5), 300, "Describe.");

        List<StickerVisionCandidate> candidates = List.of(
                new StickerVisionCandidate(101L, sticker("cached", 10L, false)),
                new StickerVisionCandidate(0L, sticker("bad-chat", 9L, false)),
                new StickerVisionCandidate(101L, sticker("no-msg", 0L, false)),
                new StickerVisionCandidate(101L, sticker("stk-webp", 11L, false)),
                new StickerVisionCandidate(101L, sticker("stk-webp", 11L, false)), // duplicate
                new StickerVisionCandidate(101L, sticker("stk-webm", 12L, true)),
                new StickerVisionCandidate(202L, sticker("stk-tgs", 21L, true)),
                new StickerVisionCandidate(303L, sticker("over-cap", 31L, false)));

        VisionPopulationResult result = summarizer.populateMissing(
                candidates, chatId -> chatId == 404L ? "no-vision" : "vision-ok");

        assertThat(result.addedCount()).isEqualTo(3);
        assertThat(result.summariesByStickerId())
                .containsEntry("cached", "already cached")
                .containsKeys("stk-webp", "stk-webm", "stk-tgs")
                .doesNotContainKeys("bad-chat", "no-msg", "over-cap");
        verify(minter, times(1)).mintDialogToken(101L, "ro", 300);
        verify(minter, times(1)).mintDialogToken(202L, "ro", 300);
        verify(minter, times(0)).mintDialogToken(eq(303L), anyString(), anyInt());

        ArgumentCaptor<StickerVisualEntry> upserted = ArgumentCaptor.forClass(StickerVisualEntry.class);
        verify(repo, times(3)).upsert(upserted.capture());
        assertThat(upserted.getAllValues())
                .extracting(StickerVisualEntry::stickerId)
                .containsExactly("stk-webp", "stk-webm", "stk-tgs");

        // Non-vision model skips minting and downloading completely.
        VisionPopulationResult skipped = summarizer.populateMissing(
                List.of(new StickerVisionCandidate(404L, sticker("text-only-stk", 41L, false))),
                ignored -> "no-vision");
        assertThat(skipped.addedCount()).isZero();
        verify(minter, times(0)).mintDialogToken(eq(404L), anyString(), anyInt());
    }

    @Test
    void populateForChatWithNullPolicyReturnsCachedSummariesWithoutExternalCalls() {
        StickerVisualCacheRepository repo = mock(StickerVisualCacheRepository.class);
        DialogTurnRunner.DialogTokenMinter minter = mock(DialogTurnRunner.DialogTokenMinter.class);
        TgCadenceMediaClient media = mock(TgCadenceMediaClient.class);
        VideoMediaProcessor video = mock(VideoMediaProcessor.class);
        LlmRouter router = mock(LlmRouter.class);

        when(repo.findByStickerIds(any())).thenReturn(List.of(
                new StickerVisualEntry("stk-1", "pack", "🔥", false, "fire sticker", "v", T0, T0)));

        StickerVisionSummarizer summarizer = new StickerVisionSummarizer(
                repo, minter, media, video, router, CLOCK, 5, Duration.ofSeconds(5), 300, "Describe.");

        VisionPopulationResult result =
                summarizer.populateForChat(55L, null, List.of(sticker("stk-1", 1L, false)));

        assertThat(result.addedCount()).isZero();
        assertThat(result.summariesByStickerId()).containsExactly(Map.entry("stk-1", "fire sticker"));
        verifyNoInteractions(minter, media, video, router);
    }

    @Test
    void populateMissingStopsAndRestoresInterruptFlagWhenInterrupted() throws Exception {
        StickerVisualCacheRepository repo = mock(StickerVisualCacheRepository.class);
        DialogTurnRunner.DialogTokenMinter minter = mock(DialogTurnRunner.DialogTokenMinter.class);
        TgCadenceMediaClient media = mock(TgCadenceMediaClient.class);
        VideoMediaProcessor video = mock(VideoMediaProcessor.class);
        LlmRouter router = mock(LlmRouter.class);

        when(repo.findByStickerIds(any())).thenReturn(List.of());
        when(router.resolveRoute("vision-ok"))
                .thenReturn(new ResolvedLlmRoute(
                        "openai", new LlmProperties.ProviderConfig(), "gpt-4o-mini", null, true));
        when(minter.mintDialogToken(anyLong(), eq("ro"), eq(300)))
                .thenReturn(new MintedDialogTokenResponse(10L, "ro", 9999L, "http://cadence/mcp", "tok"));
        when(media.download("http://cadence/mcp", "tok", 1L, false)).thenThrow(new InterruptedException("stop"));

        StickerVisionSummarizer summarizer = new StickerVisionSummarizer(
                repo, minter, media, video, router, CLOCK, 5, Duration.ofSeconds(5), 300, "Describe.");

        try {
            VisionPopulationResult result = summarizer.populateMissing(
                    List.of(
                            new StickerVisionCandidate(10L, sticker("s1", 1L, false)),
                            new StickerVisionCandidate(20L, sticker("s2", 2L, false))),
                    ignored -> "vision-ok");
            assertThat(result.addedCount()).isZero();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(minter, times(1)).mintDialogToken(10L, "ro", 300);
        } finally {
            Thread.interrupted();
        }
    }

    private static StickerContextEntry sticker(String id, long sampleMsgId, boolean animated) {
        StyleCandidateMessage msg = McpFixtures.styleCandidateMessage(
                sampleMsgId, "peer", T0.getEpochSecond(), "hey", null, null, null, List.of());
        return new StickerContextEntry(
                id,
                "pack",
                "🙂",
                animated,
                3,
                sampleMsgId,
                List.of(new ContextWindow(List.of(msg))));
    }
}
