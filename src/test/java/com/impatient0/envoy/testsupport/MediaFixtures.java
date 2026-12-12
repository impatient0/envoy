package com.impatient0.envoy.testsupport;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.media.InboundMediaPipeline;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.OfficeJailedDocExtractor;
import com.impatient0.envoy.media.PdfJailedDocExtractor;
import com.impatient0.envoy.media.PeerDocumentExtractor;
import com.impatient0.envoy.media.PlainTextJailedDocExtractor;
import com.impatient0.envoy.media.SpeechToTextClient;
import com.impatient0.envoy.media.TavilyWebSearchClient;
import com.impatient0.envoy.media.TgCadenceMediaClient;
import com.impatient0.envoy.media.ToolsProperties;
import com.impatient0.envoy.media.VideoMediaProcessor;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only constructors and defaults for media and tool services, keeping test convenience out of
 * {@code src/main} constructors.
 */
public final class MediaFixtures {

    private static final int DEFAULT_PEER_DOC_MAX_READ_BYTES = 65536;

    private MediaFixtures() {}

    public static ImageSummaryService imageSummaryService(
            LlmRouter llmRouter,
            MediaArtifactRepository mediaArtifactRepository,
            MediaProperties mediaProperties,
            Clock clock) {
        return new ImageSummaryService(
                llmRouter,
                mediaArtifactRepository,
                mediaProperties,
                clock,
                task -> Thread.ofVirtual().name("envoy-vision-summary").start(task));
    }

    public static JailedDocumentStore jailedDocumentStore(ToolsProperties.DocsJail config) {
        return new JailedDocumentStore(config, List.of(new PlainTextJailedDocExtractor()));
    }

    public static PeerDocumentExtractor peerDocumentExtractor() {
        return new PeerDocumentExtractor(
                new PdfJailedDocExtractor(), new OfficeJailedDocExtractor(), DEFAULT_PEER_DOC_MAX_READ_BYTES);
    }

    public static TavilyWebSearchClient tavilyWebSearchClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            boolean enabled,
            String baseUrl,
            String apiKey,
            int maxResults,
            Duration requestTimeout,
            int maxOutputBytes) {
        ToolsProperties.WebSearch config = new ToolsProperties.WebSearch();
        config.setEnabled(enabled);
        config.setBaseUrl(baseUrl);
        config.setApiKey(apiKey);
        config.setMaxResults(maxResults);
        config.setRequestTimeout(requestTimeout);
        config.setMaxOutputBytes(maxOutputBytes);
        return new TavilyWebSearchClient(httpClient, jsonMapper, config);
    }

    public static InboundMediaPipeline stubInboundMediaPipeline(Clock clock) {
        return stubInboundMediaPipeline(new MediaPolicyEvaluator(), new MediaProperties(), clock);
    }

    public static InboundMediaPipeline stubInboundMediaPipeline(
            MediaPolicyEvaluator evaluator, MediaProperties properties, Clock clock) {
        TgCadenceMediaClient mediaClient = mock(TgCadenceMediaClient.class);
        try {
            when(mediaClient.download(anyString(), anyString(), anyLong(), anyBoolean()))
                    .thenReturn(new TgCadenceMediaClient.DownloadedMedia(new byte[0], "image/jpeg", null, null, false));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
        return new InboundMediaPipeline(
                evaluator,
                mediaClient,
                mock(SpeechToTextClient.class),
                mock(VideoMediaProcessor.class),
                peerDocumentExtractor(),
                mock(ImageSummaryService.class),
                mock(MediaArtifactRepository.class),
                properties,
                clock);
    }
}
