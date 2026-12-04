package com.impatient0.envoy.llm;

import java.util.Objects;

/**
 * Concrete upstream routing decision resolved by {@link LlmRouter} for a policy model identifier.
 */
public record ResolvedLlmRoute(
        String providerName,
        LlmProperties.ProviderConfig providerConfig,
        String targetModel,
        OpenRouterProviderRouting openRouterRouting,
        boolean supportsVision) {

    public ResolvedLlmRoute {
        Objects.requireNonNull(providerName, "providerName must not be null");
        Objects.requireNonNull(providerConfig, "providerConfig must not be null");
        Objects.requireNonNull(targetModel, "targetModel must not be null");
    }

    public ResolvedLlmRoute(
            String providerName,
            LlmProperties.ProviderConfig providerConfig,
            String targetModel,
            OpenRouterProviderRouting openRouterRouting) {
        this(providerName, providerConfig, targetModel, openRouterRouting, true);
    }
}
