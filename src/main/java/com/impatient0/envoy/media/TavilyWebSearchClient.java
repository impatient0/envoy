package com.impatient0.envoy.media;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDK 25 {@link HttpClient} + Jackson 3 implementation of {@link WebSearchClient} targeting Tavily {@code POST /search}
 * (ADR 0004 §1). Never logs or exposes {@code apiKey} in exceptions or {@code toString()}.
 */
public final class TavilyWebSearchClient implements WebSearchClient {

    private static final String SEARCH_DEPTH_BASIC = "basic";

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final int maxResults;
    private final Duration requestTimeout;
    private final int maxOutputBytes;

    public TavilyWebSearchClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            ToolsProperties.WebSearch config) {
        this(
                httpClient,
                jsonMapper,
                Objects.requireNonNull(config, "config must not be null").isEnabled(),
                config.getBaseUrl(),
                config.getApiKey(),
                config.getMaxResults(),
                config.getRequestTimeout(),
                config.getMaxOutputBytes());
    }

    public TavilyWebSearchClient(
            HttpClient httpClient,
            JsonMapper jsonMapper,
            boolean enabled,
            String baseUrl,
            String apiKey,
            int maxResults,
            Duration requestTimeout,
            int maxOutputBytes) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.enabled = enabled;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = (apiKey == null || apiKey.isBlank()) ? "" : apiKey.strip();
        this.maxResults = maxResults <= 0 ? 5 : maxResults;
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
        this.maxOutputBytes = maxOutputBytes <= 0 ? 8192 : maxOutputBytes;
    }

    @Override
    public boolean isAvailable() {
        return enabled && !apiKey.isBlank();
    }

    @Override
    public WebSearchResponse search(String query) {
        if (!isAvailable()) {
            throw new WebSearchException("web_search is disabled or not configured");
        }
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        String normalizedQuery = query.strip();

        TavilySearchRequest payload = new TavilySearchRequest(
                apiKey, normalizedQuery, maxResults, SEARCH_DEPTH_BASIC, false);
        String jsonBody;
        try {
            jsonBody = jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new WebSearchException(0, false, "Failed to serialize Tavily search request", ex);
        }

        URI uri = URI.create(baseUrl + "/search");
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            // Pin cleartext HTTP to HTTP/1.1 so WireMock and Python proxies never see h2c upgrade headers.
            builder.version(HttpClient.Version.HTTP_1_1);
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WebSearchException(0, false, "Interrupted calling Tavily web search", ex);
        } catch (IOException ex) {
            throw new WebSearchException(0, true, "Transport error calling Tavily web search: " + ex.getMessage(), ex);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            boolean retryable = status == 429 || status >= 500;
            throw new WebSearchException(
                    status,
                    retryable,
                    "Tavily search returned HTTP " + status + ": " + truncateError(response.body()));
        }

        TavilySearchResponse parsed;
        try {
            parsed = jsonMapper.readValue(response.body(), TavilySearchResponse.class);
        } catch (JacksonException ex) {
            throw new WebSearchException(0, false, "Failed to parse Tavily search response", ex);
        }

        List<TavilyResultItem> rawResults = parsed == null || parsed.results() == null ? List.of() : parsed.results();
        List<WebSearchResult> mapped = rawResults.stream()
                .limit(maxResults)
                .map(r -> new WebSearchResult(
                        nonNull(r.title()),
                        nonNull(r.url()),
                        nonNull(r.content()),
                        r.score()))
                .toList();

        FormattedOutput formatted = formatBoundedOutput(normalizedQuery, mapped, maxOutputBytes);
        return new WebSearchResponse(normalizedQuery, mapped, formatted.text(), formatted.truncated());
    }

    @Override
    public String toString() {
        return "TavilyWebSearchClient["
                + "enabled=" + enabled
                + ", baseUrl=" + baseUrl
                + ", apiKey=" + (apiKey.isBlank() ? "<unset>" : "[REDACTED]")
                + ", maxResults=" + maxResults
                + ", requestTimeout=" + requestTimeout
                + ", maxOutputBytes=" + maxOutputBytes
                + "]";
    }

    static FormattedOutput formatBoundedOutput(String query, List<WebSearchResult> results, int maxOutputBytes) {
        String openTag = "<untrusted_web_search_results query=\"" + escapeXmlAttr(query) + "\">\n";
        String closeTag = "\n</untrusted_web_search_results>";
        String truncatedCloseTag = "\n[TRUNCATED]\n</untrusted_web_search_results>";

        StringBuilder body = new StringBuilder();
        if (results.isEmpty()) {
            body.append("(No results found.)");
        } else {
            for (int i = 0; i < results.size(); i++) {
                WebSearchResult r = results.get(i);
                if (i > 0) {
                    body.append("\n\n");
                }
                body.append('[').append(i + 1).append("] ")
                        .append(r.title().isBlank() ? "(untitled)" : r.title().strip())
                        .append('\n');
                if (!r.url().isBlank()) {
                    body.append("URL: ").append(r.url().strip()).append('\n');
                }
                if (!r.content().isBlank()) {
                    body.append("Snippet: ").append(r.content().strip());
                }
            }
        }

        String full = openTag + body + closeTag;
        byte[] fullBytes = full.getBytes(StandardCharsets.UTF_8);
        if (fullBytes.length <= maxOutputBytes) {
            return new FormattedOutput(full, false);
        }

        byte[] openBytes = openTag.getBytes(StandardCharsets.UTF_8);
        byte[] truncCloseBytes = truncatedCloseTag.getBytes(StandardCharsets.UTF_8);
        int availableBodyBytes = maxOutputBytes - openBytes.length - truncCloseBytes.length;
        if (availableBodyBytes <= 0) {
            // Degenerate tiny maxOutputBytes: enforce strict UTF-8 byte ceiling.
            int cut = PlainTextJailedDocExtractor.trimIncompleteUtf8Tail(fullBytes, maxOutputBytes);
            return new FormattedOutput(new String(fullBytes, 0, cut, StandardCharsets.UTF_8), true);
        }

        byte[] bodyBytes = body.toString().getBytes(StandardCharsets.UTF_8);
        int cut = PlainTextJailedDocExtractor.trimIncompleteUtf8Tail(bodyBytes, availableBodyBytes);
        String truncatedBody = new String(bodyBytes, 0, cut, StandardCharsets.UTF_8);
        return new FormattedOutput(openTag + truncatedBody + truncatedCloseTag, true);
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "https://api.tavily.com";
        }
        String trimmed = raw.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String escapeXmlAttr(String raw) {
        return raw.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static String truncateError(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        return compact.length() <= 300 ? compact : compact.substring(0, 300) + "...";
    }

    record FormattedOutput(String text, boolean truncated) {}

    private record TavilySearchRequest(
            @JsonProperty("api_key") String apiKey,
            @JsonProperty("query") String query,
            @JsonProperty("max_results") int maxResults,
            @JsonProperty("search_depth") String searchDepth,
            @JsonProperty("include_answer") boolean includeAnswer) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record TavilySearchResponse(
            @JsonProperty("query") String query,
            @JsonProperty("results") List<TavilyResultItem> results) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record TavilyResultItem(
            @JsonProperty("title") String title,
            @JsonProperty("url") String url,
            @JsonProperty("content") String content,
            @JsonProperty("score") Double score) {}
}
