package com.impatient0.envoy.llm;

import java.net.http.HttpClient;
import java.util.Objects;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires Envoy's explicit JDK 25 {@link HttpClient} LLM adapters and deterministic Jackson 3 {@link JsonMapper} (ADR 0002 §2).
 */
@Configuration
@EnableConfigurationProperties(LlmProperties.class)
public class LlmConfiguration {

    @Bean
    public OpenAiCompletionsLlmClient openAiCompletionsLlmClient(LlmProperties properties) {
        return createOpenAiClient(properties, buildHttpClient(properties), deterministicJsonMapper());
    }

    @Bean
    public AnthropicMessagesLlmClient anthropicMessagesLlmClient(LlmProperties properties) {
        return createAnthropicClient(properties, buildHttpClient(properties), deterministicJsonMapper());
    }

    @Bean
    public GoogleGeminiLlmClient googleGeminiLlmClient(LlmProperties properties) {
        return createGoogleGeminiClient(properties, buildHttpClient(properties), deterministicJsonMapper());
    }

    @Bean
    public LlmRouter llmRouter(
            LlmProperties properties,
            OpenAiCompletionsLlmClient openAiClient,
            AnthropicMessagesLlmClient anthropicClient,
            GoogleGeminiLlmClient googleGeminiClient) {
        return new LlmRouter(properties, openAiClient, anthropicClient, googleGeminiClient);
    }

    /**
     * Constructs an {@link LlmRouter} with shared {@link HttpClient} and deterministic {@link JsonMapper}
     * outside a Spring container (e.g., offline replay CLI).
     */
    public static LlmRouter createLlmRouter(LlmProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        JsonMapper jsonMapper = deterministicJsonMapper();
        HttpClient httpClient = buildHttpClient(properties);
        return new LlmRouter(
                properties,
                createOpenAiClient(properties, httpClient, jsonMapper),
                createAnthropicClient(properties, httpClient, jsonMapper),
                createGoogleGeminiClient(properties, httpClient, jsonMapper));
    }

    public static OpenAiCompletionsLlmClient createOpenAiClient(
            LlmProperties properties, HttpClient httpClient, JsonMapper jsonMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        return new OpenAiCompletionsLlmClient(httpClient, jsonMapper, properties.getRequestTimeout());
    }

    public static AnthropicMessagesLlmClient createAnthropicClient(
            LlmProperties properties, HttpClient httpClient, JsonMapper jsonMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        return new AnthropicMessagesLlmClient(httpClient, jsonMapper, properties.getRequestTimeout());
    }

    public static GoogleGeminiLlmClient createGoogleGeminiClient(
            LlmProperties properties, HttpClient httpClient, JsonMapper jsonMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        return new GoogleGeminiLlmClient(httpClient, jsonMapper, properties.getRequestTimeout());
    }

    public static HttpClient buildHttpClient(LlmProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        return HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
    }

    /**
     * Produces byte-stable JSON preserving {@code LinkedHashMap} insertion order so Block 1 tool schemas
     * never drift across restarts while keeping authored required-first {@code properties} order intact for
     * schema-order constrained decoders (ADR 0003 §1).
     */
    public static JsonMapper deterministicJsonMapper() {
        return JsonMapper.builder().build();
    }
}
