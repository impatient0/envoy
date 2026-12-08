package com.impatient0.envoy.llm;

import java.net.http.HttpClient;
import java.util.Objects;

/**
 * Routes explicit {@link LlmRequest} calls across configured providers (OpenRouter, Anthropic, Google, Moonshot, AI Tunnel)
 * while keeping provider logistics in {@code application.yaml} rather than {@code config/policies.yaml}.
 */
public class LlmRouter {

    private final LlmProperties properties;
    private final OpenAiCompletionsLlmClient openAiClient;
    private final AnthropicMessagesLlmClient anthropicClient;
    private final GoogleGeminiLlmClient googleGeminiClient;

    public LlmRouter(
            LlmProperties properties,
            OpenAiCompletionsLlmClient openAiClient,
            AnthropicMessagesLlmClient anthropicClient) {
        this(
                properties,
                openAiClient,
                anthropicClient,
                new GoogleGeminiLlmClient(
                        HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).build(),
                        LlmConfiguration.deterministicJsonMapper(),
                        properties.getRequestTimeout()));
    }

    public LlmRouter(
            LlmProperties properties,
            OpenAiCompletionsLlmClient openAiClient,
            AnthropicMessagesLlmClient anthropicClient,
            GoogleGeminiLlmClient googleGeminiClient) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.openAiClient = Objects.requireNonNull(openAiClient, "openAiClient must not be null");
        this.anthropicClient = Objects.requireNonNull(anthropicClient, "anthropicClient must not be null");
        this.googleGeminiClient = Objects.requireNonNull(googleGeminiClient, "googleGeminiClient must not be null");
    }

    public LlmResponse complete(LlmRequest request) throws InterruptedException {
        Objects.requireNonNull(request, "request must not be null");
        ResolvedLlmRoute route = resolveRoute(request.model());
        LlmPreset preset = route.providerConfig().getPreset();
        if (preset == null) {
            throw new LlmException(
                    route.providerName(), 0, false, "No preset configured for LLM provider '" + route.providerName() + "'");
        }
        return switch (preset.protocol()) {
            case OPENAI_COMPLETIONS -> openAiClient.complete(request, route);
            case ANTHROPIC_MESSAGES -> anthropicClient.complete(request, route);
            case GOOGLE_GEMINI -> googleGeminiClient.complete(request, route);
        };
    }

    /**
     * Resolves a policy model identifier to a configured provider, target model slug, and optional OpenRouter host routing.
     * Supports explicit {@code <provider>:<model>} prefix syntax, per-model {@code envoy.llm.model-routes}, and {@code default-provider}.
     */
    public ResolvedLlmRoute resolveRoute(String requestedModel) {
        if (requestedModel == null || requestedModel.isBlank()) {
            throw new IllegalArgumentException("Requested model must not be blank");
        }
        String trimmed = requestedModel.trim();

        // 1. Explicit "<provider>:<model>" override if prefix matches a configured provider name.
        int colonIdx = trimmed.indexOf(':');
        if (colonIdx > 0 && colonIdx < trimmed.length() - 1) {
            String candidateProvider = trimmed.substring(0, colonIdx).trim();
            LlmProperties.ProviderConfig prefixedConfig = properties.getProviders().get(candidateProvider);
            if (prefixedConfig != null) {
                String modelId = trimmed.substring(colonIdx + 1).trim();
                LlmProperties.ModelRouteConfig routeOverride = properties.getModelRoutes().get(trimmed);
                if (routeOverride == null) {
                    routeOverride = properties.getModelRoutes().get(modelId);
                }
                OpenRouterProviderRouting routing = resolveOpenRouterRouting(prefixedConfig, routeOverride);
                boolean supportsVision = resolveSupportsVision(routeOverride);
                return new ResolvedLlmRoute(candidateProvider, prefixedConfig, modelId, routing, supportsVision);
            }
        }

        // 2. Per-model route table in envoy.llm.model-routes.
        LlmProperties.ModelRouteConfig modelRoute = properties.getModelRoutes().get(trimmed);
        String providerName = (modelRoute != null && modelRoute.getProvider() != null && !modelRoute.getProvider().isBlank())
                ? modelRoute.getProvider().trim()
                : properties.getDefaultProvider();
        if (providerName == null || providerName.isBlank()) {
            throw new LlmException("router", 0, false, "No default LLM provider configured");
        }

        LlmProperties.ProviderConfig providerConfig = properties.getProviders().get(providerName);
        if (providerConfig == null) {
            throw new LlmException(
                    providerName, 0, false, "Unknown LLM provider '" + providerName + "' for model '" + trimmed + "'");
        }

        String targetModel = (modelRoute != null && modelRoute.getTargetModel() != null && !modelRoute.getTargetModel().isBlank())
                ? modelRoute.getTargetModel().trim()
                : trimmed;
        OpenRouterProviderRouting routing = resolveOpenRouterRouting(providerConfig, modelRoute);
        boolean supportsVision = resolveSupportsVision(modelRoute);
        return new ResolvedLlmRoute(providerName, providerConfig, targetModel, routing, supportsVision);
    }

    private static boolean resolveSupportsVision(LlmProperties.ModelRouteConfig modelRoute) {
        // ADR 0004 §1: model capability flag supports-vision defaults to true when omitted.
        return modelRoute == null || modelRoute.getSupportsVision() == null || modelRoute.getSupportsVision();
    }

    private static OpenRouterProviderRouting resolveOpenRouterRouting(
            LlmProperties.ProviderConfig providerConfig,
            LlmProperties.ModelRouteConfig modelRoute) {
        if (modelRoute != null
                && modelRoute.getOpenrouterProvider() != null
                && !modelRoute.getOpenrouterProvider().isEmpty()) {
            return modelRoute.getOpenrouterProvider();
        }
        if (providerConfig.getOpenrouterProvider() != null
                && !providerConfig.getOpenrouterProvider().isEmpty()) {
            return providerConfig.getOpenrouterProvider();
        }
        return null;
    }
}
