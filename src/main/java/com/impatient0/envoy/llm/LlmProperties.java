package com.impatient0.envoy.llm;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized LLM provider and model routing configuration under {@code envoy.llm}.
 * Provider choice is logistical and stays in {@code application.yaml} rather than {@code config/policies.yaml}.
 */
@ConfigurationProperties(prefix = "envoy.llm")
public class LlmProperties {

    private String defaultProvider = "openrouter";
    private Duration connectTimeout = Duration.ofSeconds(10);
    private Duration requestTimeout = Duration.ofSeconds(60);
    private Map<String, ProviderConfig> providers = new LinkedHashMap<>();
    private Map<String, ModelRouteConfig> modelRoutes = new LinkedHashMap<>();

    public String getDefaultProvider() {
        return defaultProvider;
    }

    public void setDefaultProvider(String defaultProvider) {
        this.defaultProvider = defaultProvider;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    public Map<String, ProviderConfig> getProviders() {
        return providers;
    }

    public void setProviders(Map<String, ProviderConfig> providers) {
        this.providers = providers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(providers);
    }

    public Map<String, ModelRouteConfig> getModelRoutes() {
        return modelRoutes;
    }

    public void setModelRoutes(Map<String, ModelRouteConfig> modelRoutes) {
        this.modelRoutes = modelRoutes == null ? new LinkedHashMap<>() : new LinkedHashMap<>(modelRoutes);
    }

    public static class ProviderConfig {
        private LlmPreset preset;
        private String baseUrl;
        private String apiKey;
        private String anthropicVersion = "2023-06-01";
        private int maxTokens = 2048;
        private String appReferer;
        private String appTitle;
        private OpenRouterProviderRouting openrouterProvider;

        public LlmPreset getPreset() {
            return preset;
        }

        public void setPreset(LlmPreset preset) {
            this.preset = preset;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getAnthropicVersion() {
            return anthropicVersion;
        }

        public void setAnthropicVersion(String anthropicVersion) {
            this.anthropicVersion = anthropicVersion;
        }

        public int getMaxTokens() {
            return maxTokens;
        }

        public void setMaxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
        }

        public String getAppReferer() {
            return appReferer;
        }

        public void setAppReferer(String appReferer) {
            this.appReferer = appReferer;
        }

        public String getAppTitle() {
            return appTitle;
        }

        public void setAppTitle(String appTitle) {
            this.appTitle = appTitle;
        }

        public OpenRouterProviderRouting getOpenrouterProvider() {
            return openrouterProvider;
        }

        public void setOpenrouterProvider(OpenRouterProviderRouting openrouterProvider) {
            this.openrouterProvider = openrouterProvider;
        }

        @Override
        public String toString() {
            return "ProviderConfig[preset=" + preset
                    + ", baseUrl=" + baseUrl
                    + ", apiKey=[REDACTED]"
                    + ", maxTokens=" + maxTokens
                    + "]";
        }
    }

    public static class ModelRouteConfig {
        private String provider;
        private String targetModel;
        private OpenRouterProviderRouting openrouterProvider;
        private Boolean supportsVision;

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getTargetModel() {
            return targetModel;
        }

        public void setTargetModel(String targetModel) {
            this.targetModel = targetModel;
        }

        public OpenRouterProviderRouting getOpenrouterProvider() {
            return openrouterProvider;
        }

        public void setOpenrouterProvider(OpenRouterProviderRouting openrouterProvider) {
            this.openrouterProvider = openrouterProvider;
        }

        public Boolean getSupportsVision() {
            return supportsVision;
        }

        public void setSupportsVision(Boolean supportsVision) {
            this.supportsVision = supportsVision;
        }
    }
}
