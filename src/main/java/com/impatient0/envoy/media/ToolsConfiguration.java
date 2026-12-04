package com.impatient0.envoy.media;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring configuration wiring Envoy's optional jailed reference document store and web search SPIs (ADR 0004 §1).
 */
@Configuration
@EnableConfigurationProperties(ToolsProperties.class)
public class ToolsConfiguration {

    @Bean
    public JailedDocContentExtractor plainTextJailedDocExtractor() {
        return new PlainTextJailedDocExtractor();
    }

    @Bean
    public PdfJailedDocExtractor pdfJailedDocExtractor() {
        return new PdfJailedDocExtractor();
    }

    @Bean
    public OfficeJailedDocExtractor officeJailedDocExtractor() {
        return new OfficeJailedDocExtractor();
    }

    @Bean
    @ConditionalOnMissingBean(PeerDocumentExtractor.class)
    public PeerDocumentExtractor peerDocumentExtractor(
            ToolsProperties properties,
            PdfJailedDocExtractor pdfExtractor,
            OfficeJailedDocExtractor officeExtractor) {
        return new PeerDocumentExtractor(
                pdfExtractor, officeExtractor, properties.getDocsJail().getMaxReadBytes());
    }

    @Bean
    @ConditionalOnMissingBean(JailedDocumentStore.class)
    public JailedDocumentStore jailedDocumentStore(
            ToolsProperties properties, List<JailedDocContentExtractor> extractors) {
        return new JailedDocumentStore(properties.getDocsJail(), extractors);
    }

    @Bean
    @ConditionalOnMissingBean(WebSearchClient.class)
    public WebSearchClient webSearchClient(ToolsProperties properties, JsonMapper jsonMapper) {
        ToolsProperties.WebSearch webSearch = properties.getWebSearch();
        if (!webSearch.isEnabled() || !webSearch.hasApiKey()) {
            return WebSearchClient.disabled();
        }
        String provider = webSearch.getProvider().toLowerCase(Locale.ROOT);
        if (!"tavily".equals(provider)) {
            throw new IllegalStateException("Unsupported envoy.tools.web-search.provider: " + webSearch.getProvider());
        }
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(webSearch.getConnectTimeout())
                .build();
        return new TavilyWebSearchClient(httpClient, jsonMapper, webSearch);
    }
}
