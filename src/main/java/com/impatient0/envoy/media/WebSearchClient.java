package com.impatient0.envoy.media;

import java.util.List;

/**
 * SPI for read-only web search tool execution behind {@code envoy.tools.web-search.*} (ADR 0004 §1).
 */
public interface WebSearchClient {

    /**
     * Returns {@code true} when web search is explicitly enabled and configured with credentials.
     */
    boolean isAvailable();

    /**
     * Executes a read-only search and returns structured results alongside delimiter-wrapped formatted text.
     */
    WebSearchResponse search(String query);

    static WebSearchClient disabled() {
        return DisabledWebSearchClient.INSTANCE;
    }

    record WebSearchResult(
            String title,
            String url,
            String content,
            Double score) {}

    record WebSearchResponse(
            String query,
            List<WebSearchResult> results,
            String formattedOutput,
            boolean truncated) {

        public WebSearchResponse {
            results = results == null ? List.of() : List.copyOf(results);
            formattedOutput = formattedOutput == null ? "" : formattedOutput;
        }
    }

    final class DisabledWebSearchClient implements WebSearchClient {

        private static final DisabledWebSearchClient INSTANCE = new DisabledWebSearchClient();

        private DisabledWebSearchClient() {}

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public WebSearchResponse search(String query) {
            throw new WebSearchException("web_search is disabled or not configured");
        }
    }
}
