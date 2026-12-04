package com.impatient0.envoy.media;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for optional local reference document jail and web search tools under {@code envoy.tools}
 * (ADR 0004 §1).
 */
@ConfigurationProperties(prefix = "envoy.tools")
public class ToolsProperties {

    private DocsJail docsJail = new DocsJail();
    private WebSearch webSearch = new WebSearch();

    public DocsJail getDocsJail() {
        return docsJail;
    }

    public void setDocsJail(DocsJail docsJail) {
        this.docsJail = docsJail == null ? new DocsJail() : docsJail;
    }

    public WebSearch getWebSearch() {
        return webSearch;
    }

    public void setWebSearch(WebSearch webSearch) {
        this.webSearch = webSearch == null ? new WebSearch() : webSearch;
    }

    @Override
    public String toString() {
        return "ToolsProperties[docsJail=" + docsJail + ", webSearch=" + webSearch + "]";
    }

    public static class DocsJail {

        private String rootDir = "";
        private int maxDepth = 4;
        private int maxFiles = 200;
        private int maxReadBytes = 65536;

        public String getRootDir() {
            return rootDir;
        }

        public void setRootDir(String rootDir) {
            this.rootDir = rootDir == null ? "" : rootDir.strip();
        }

        public boolean hasRootDir() {
            return rootDir != null && !rootDir.isBlank();
        }

        public int getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(int maxDepth) {
            this.maxDepth = maxDepth <= 0 ? 4 : maxDepth;
        }

        public int getMaxFiles() {
            return maxFiles;
        }

        public void setMaxFiles(int maxFiles) {
            this.maxFiles = maxFiles <= 0 ? 200 : maxFiles;
        }

        public int getMaxReadBytes() {
            return maxReadBytes;
        }

        public void setMaxReadBytes(int maxReadBytes) {
            this.maxReadBytes = maxReadBytes <= 0 ? 65536 : maxReadBytes;
        }

        @Override
        public String toString() {
            return "DocsJail["
                    + "rootDir=" + (hasRootDir() ? rootDir : "<unset>")
                    + ", maxDepth=" + maxDepth
                    + ", maxFiles=" + maxFiles
                    + ", maxReadBytes=" + maxReadBytes
                    + "]";
        }
    }

    public static class WebSearch {

        private boolean enabled = false;
        private String provider = "tavily";
        private String baseUrl = "https://api.tavily.com";
        private String apiKey = "";
        private int maxResults = 5;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private int maxOutputBytes = 8192;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = (provider == null || provider.isBlank()) ? "tavily" : provider.strip();
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "https://api.tavily.com" : baseUrl.strip();
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey == null ? "" : apiKey.strip();
        }

        public boolean hasApiKey() {
            return apiKey != null && !apiKey.isBlank();
        }

        public int getMaxResults() {
            return maxResults;
        }

        public void setMaxResults(int maxResults) {
            this.maxResults = maxResults <= 0 ? 5 : maxResults;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        }

        public Duration getRequestTimeout() {
            return requestTimeout;
        }

        public void setRequestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
        }

        public int getMaxOutputBytes() {
            return maxOutputBytes;
        }

        public void setMaxOutputBytes(int maxOutputBytes) {
            this.maxOutputBytes = maxOutputBytes <= 0 ? 8192 : maxOutputBytes;
        }

        @Override
        public String toString() {
            return "WebSearch["
                    + "enabled=" + enabled
                    + ", provider=" + provider
                    + ", baseUrl=" + baseUrl
                    + ", apiKey=" + (hasApiKey() ? "[REDACTED]" : "<unset>")
                    + ", maxResults=" + maxResults
                    + ", connectTimeout=" + connectTimeout
                    + ", requestTimeout=" + requestTimeout
                    + ", maxOutputBytes=" + maxOutputBytes
                    + "]";
        }
    }
}
