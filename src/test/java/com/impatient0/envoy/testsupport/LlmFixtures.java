package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.llm.AnthropicMessagesLlmClient;
import com.impatient0.envoy.llm.GoogleGeminiLlmClient;
import com.impatient0.envoy.llm.LlmConfiguration;
import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.llm.LlmParameterSchema;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRequest;
import com.impatient0.envoy.llm.LlmResponse;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.LlmToolCall;
import com.impatient0.envoy.llm.LlmToolDefinition;
import com.impatient0.envoy.llm.OpenAiCompletionsLlmClient;
import com.impatient0.envoy.llm.PromptBlock;
import com.impatient0.envoy.llm.ResolvedLlmRoute;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only factories and defaults for {@link LlmRouter} and LLM request/schema/tool records,
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class LlmFixtures {

    private LlmFixtures() {}

    @FunctionalInterface
    public interface LlmCompleteFn {
        LlmResponse complete(LlmRequest request) throws InterruptedException;
    }

    @FunctionalInterface
    public interface LlmInterceptFn {
        LlmResponse complete(LlmRequest request, LlmCompleteFn delegate) throws InterruptedException;
    }

    public static LlmRouter router(LlmProperties properties) {
        return LlmConfiguration.createLlmRouter(properties);
    }

    public static LlmRouter router(LlmProperties properties, Duration requestTimeout) {
        Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();
        HttpClient httpClient = LlmConfiguration.buildHttpClient(properties);
        return new LlmRouter(
                properties,
                new OpenAiCompletionsLlmClient(httpClient, jsonMapper, requestTimeout),
                new AnthropicMessagesLlmClient(httpClient, jsonMapper, requestTimeout),
                new GoogleGeminiLlmClient(httpClient, jsonMapper, requestTimeout));
    }

    public static LlmRouter routerWithGemini(
            LlmProperties properties, GoogleGeminiLlmClient geminiClient, Duration requestTimeout) {
        Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(geminiClient, "geminiClient must not be null");
        Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();
        HttpClient httpClient = LlmConfiguration.buildHttpClient(properties);
        return new LlmRouter(
                properties,
                new OpenAiCompletionsLlmClient(httpClient, jsonMapper, requestTimeout),
                new AnthropicMessagesLlmClient(httpClient, jsonMapper, requestTimeout),
                geminiClient);
    }

    public static LlmRouter interceptingRouter(
            LlmProperties properties, Duration requestTimeout, LlmInterceptFn fn) {
        Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        Objects.requireNonNull(fn, "fn must not be null");
        JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();
        HttpClient httpClient = LlmConfiguration.buildHttpClient(properties);
        return new LlmRouter(
                properties,
                new OpenAiCompletionsLlmClient(httpClient, jsonMapper, requestTimeout),
                new AnthropicMessagesLlmClient(httpClient, jsonMapper, requestTimeout),
                new GoogleGeminiLlmClient(httpClient, jsonMapper, requestTimeout)) {
            @Override
            public LlmResponse complete(LlmRequest request) throws InterruptedException {
                return fn.complete(request, super::complete);
            }
        };
    }

    public static LlmRouter stubRouter(LlmCompleteFn fn) {
        return stubRouter("stub", new LlmProperties.ProviderConfig(), false, fn);
    }

    public static LlmRouter stubRouter(
            String providerName,
            LlmProperties.ProviderConfig providerConfig,
            boolean supportsVision,
            LlmCompleteFn fn) {
        Objects.requireNonNull(providerName, "providerName must not be null");
        Objects.requireNonNull(providerConfig, "providerConfig must not be null");
        Objects.requireNonNull(fn, "fn must not be null");
        LlmProperties properties = new LlmProperties();
        JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();
        HttpClient httpClient = HttpClient.newHttpClient();
        Duration timeout = Duration.ofSeconds(5);
        return new LlmRouter(
                properties,
                new OpenAiCompletionsLlmClient(httpClient, jsonMapper, timeout),
                new AnthropicMessagesLlmClient(httpClient, jsonMapper, timeout),
                new GoogleGeminiLlmClient(httpClient, jsonMapper, timeout)) {
            @Override
            public ResolvedLlmRoute resolveRoute(String requestedModel) {
                return new ResolvedLlmRoute(providerName, providerConfig, requestedModel, null, supportsVision);
            }

            @Override
            public LlmResponse complete(LlmRequest request) throws InterruptedException {
                return fn.complete(request);
            }
        };
    }

    public static LlmContentPart.ToolUsePart toolUse(String id, String name, Map<String, Object> input) {
        return new LlmContentPart.ToolUsePart(id, name, input, null, false);
    }

    public static LlmContentPart.ToolUsePart toolUse(
            String id, String name, Map<String, Object> input, String thoughtSignature) {
        return new LlmContentPart.ToolUsePart(id, name, input, thoughtSignature, false);
    }

    public static LlmToolCall toolCall(String id, String name, Map<String, Object> arguments) {
        return new LlmToolCall(id, name, arguments, null);
    }

    public static LlmRequest request(
            long chatId,
            String stickySessionId,
            String model,
            CacheTtl cacheTtl,
            ReasoningEffort reasoningEffort,
            List<LlmToolDefinition> tools,
            List<PromptBlock> systemBlocks,
            List<LlmMessage> messages,
            Integer maxTokens) {
        return new LlmRequest(
                chatId,
                stickySessionId,
                model,
                cacheTtl,
                reasoningEffort,
                tools,
                systemBlocks,
                messages,
                maxTokens,
                null);
    }

    public static LlmParameterSchema.ObjectSchema objectSchema(
            Map<String, LlmParameterSchema> properties, List<String> required) {
        return new LlmParameterSchema.ObjectSchema(null, properties, required);
    }

    public static LlmParameterSchema.ArraySchema arraySchema(LlmParameterSchema items) {
        return new LlmParameterSchema.ArraySchema(null, items);
    }

    public static LlmParameterSchema.StringSchema stringSchema() {
        return new LlmParameterSchema.StringSchema(null, List.of());
    }

    public static LlmParameterSchema.StringSchema stringSchema(String description) {
        return new LlmParameterSchema.StringSchema(description, List.of());
    }
}
