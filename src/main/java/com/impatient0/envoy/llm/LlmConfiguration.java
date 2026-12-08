package com.impatient0.envoy.llm;

import java.net.http.HttpClient;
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
        return new OpenAiCompletionsLlmClient(
                buildHttpClient(properties), deterministicJsonMapper(), properties.getRequestTimeout());
    }

    @Bean
    public AnthropicMessagesLlmClient anthropicMessagesLlmClient(LlmProperties properties) {
        return new AnthropicMessagesLlmClient(
                buildHttpClient(properties), deterministicJsonMapper(), properties.getRequestTimeout());
    }

    @Bean
    public GoogleGeminiLlmClient googleGeminiLlmClient(LlmProperties properties) {
        return new GoogleGeminiLlmClient(
                buildHttpClient(properties), deterministicJsonMapper(), properties.getRequestTimeout());
    }

    @Bean
    public LlmRouter llmRouter(
            LlmProperties properties,
            OpenAiCompletionsLlmClient openAiClient,
            AnthropicMessagesLlmClient anthropicClient,
            GoogleGeminiLlmClient googleGeminiClient) {
        return new LlmRouter(properties, openAiClient, anthropicClient, googleGeminiClient);
    }

    private static HttpClient buildHttpClient(LlmProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
    }

    /**
     * Produces byte-stable JSON preserving {@code LinkedHashMap} insertion order so Block 1 tool schemas
     * never drift across restarts while keeping authored required-first {@code properties} order intact for
     * schema-order constrained decoders (ADR 0003 §1).
     */
    static JsonMapper deterministicJsonMapper() {
        return JsonMapper.builder().build();
    }
}
