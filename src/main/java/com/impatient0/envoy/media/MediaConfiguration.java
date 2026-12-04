package com.impatient0.envoy.media;

import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.TgCadenceMcpProperties;
import com.impatient0.envoy.policy.MediaPolicyEvaluator;
import com.impatient0.envoy.state.MediaArtifactRepository;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring configuration wiring Envoy's M4.1b inbound media downloader, audio-LLM STT,
 * {@code ffmpeg} video/audio processor, async image summary service, and {@link InboundMediaPipeline}
 * (ADR 0004 §2).
 */
@Configuration
@EnableConfigurationProperties(MediaProperties.class)
public class MediaConfiguration {

    @Bean
    @ConditionalOnMissingBean(TgCadenceMediaClient.class)
    public TgCadenceMediaClient tgCadenceMediaClient(
            MediaProperties mediaProperties,
            ObjectProvider<TgCadenceMcpProperties> mcpPropertiesProvider,
            JsonMapper jsonMapper) {
        TgCadenceMcpProperties mcpProps = mcpPropertiesProvider.getIfAvailable();
        Duration connectTimeout = mcpProps != null ? mcpProps.connectTimeout() : Duration.ofSeconds(5);
        String fallbackBaseUrl = mcpProps != null ? mcpProps.baseUrl() : "http://127.0.0.1:8765";
        // Pin cleartext HTTP/1.1 so Python Uvicorn /media/dialog/{msg_id} never sees h2c Upgrade headers (ADR 0002 §2).
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();
        return new TgCadenceMediaClient(
                httpClient,
                jsonMapper,
                fallbackBaseUrl,
                mediaProperties.getDownloadTimeout(),
                mediaProperties.getDownloadMaxBytes());
    }

    @Bean
    @ConditionalOnMissingBean(SpeechToTextClient.class)
    public SpeechToTextClient speechToTextClient(LlmRouter llmRouter, JsonMapper jsonMapper) {
        return new LlmAudioSpeechToTextClient(llmRouter, jsonMapper);
    }

    @Bean
    @ConditionalOnMissingBean(VideoMediaProcessor.class)
    public VideoMediaProcessor videoMediaProcessor(MediaProperties mediaProperties) {
        return new FfmpegMediaProcessor(mediaProperties);
    }

    @Bean
    @ConditionalOnMissingBean(ImageSummaryService.class)
    public ImageSummaryService imageSummaryService(
            LlmRouter llmRouter,
            MediaArtifactRepository mediaArtifactRepository,
            MediaProperties mediaProperties,
            ObjectProvider<Clock> clockProvider) {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        return new ImageSummaryService(llmRouter, mediaArtifactRepository, mediaProperties, clock);
    }

    @Bean
    @ConditionalOnMissingBean(InboundMediaPipeline.class)
    public InboundMediaPipeline inboundMediaPipeline(
            MediaPolicyEvaluator mediaPolicyEvaluator,
            TgCadenceMediaClient mediaClient,
            SpeechToTextClient speechToTextClient,
            VideoMediaProcessor videoMediaProcessor,
            PeerDocumentExtractor peerDocumentExtractor,
            ImageSummaryService imageSummaryService,
            MediaArtifactRepository mediaArtifactRepository,
            MediaProperties mediaProperties,
            ObjectProvider<Clock> clockProvider) {
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        return new InboundMediaPipeline(
                mediaPolicyEvaluator,
                mediaClient,
                speechToTextClient,
                videoMediaProcessor,
                peerDocumentExtractor,
                imageSummaryService,
                mediaArtifactRepository,
                mediaProperties,
                clock);
    }
}
