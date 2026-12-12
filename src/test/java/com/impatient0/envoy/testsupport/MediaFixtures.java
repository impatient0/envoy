package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.media.ImageSummaryService;
import com.impatient0.envoy.media.JailedDocumentStore;
import com.impatient0.envoy.media.MediaProperties;
import com.impatient0.envoy.media.OfficeJailedDocExtractor;
import com.impatient0.envoy.media.PdfJailedDocExtractor;
import com.impatient0.envoy.media.PeerDocumentExtractor;
import com.impatient0.envoy.media.PlainTextJailedDocExtractor;
import com.impatient0.envoy.media.TavilyWebSearchClient;
import com.impatient0.envoy.media.ToolsProperties;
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
}
