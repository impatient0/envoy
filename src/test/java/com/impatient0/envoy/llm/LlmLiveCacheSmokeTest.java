package com.impatient0.envoy.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in live 2-turn prompt-cache hit smoke test (excluded from default offline {@code ./mvnw test}).
 * Run manually with:
 * {@code ENVOY_LIVE_LLM_PROVIDER=openrouter ENVOY_LIVE_LLM_API_KEY=... ENVOY_LIVE_LLM_MODEL=anthropic/claude-haiku-5.5 ./mvnw test -Dgroups=live -DexcludedGroups=}
 */
@Tag("live")
class LlmLiveCacheSmokeTest {

    @Test
    void twoTurnPromptCacheHitSmokeTest() throws Exception {
        String providerName = System.getenv("ENVOY_LIVE_LLM_PROVIDER");
        String apiKey = System.getenv("ENVOY_LIVE_LLM_API_KEY");
        String model = System.getenv("ENVOY_LIVE_LLM_MODEL");
        assumeTrue(
                providerName != null && !providerName.isBlank()
                        && apiKey != null && !apiKey.isBlank()
                        && model != null && !model.isBlank(),
                "Set ENVOY_LIVE_LLM_PROVIDER, ENVOY_LIVE_LLM_API_KEY, and ENVOY_LIVE_LLM_MODEL to run live cache test");

        LlmPreset preset = LlmPreset.fromString(providerName);
        String baseUrl = System.getenv("ENVOY_LIVE_LLM_BASE_URL");
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = switch (preset) {
                case OPENROUTER -> "https://openrouter.ai/api/v1";
                case ANTHROPIC -> "https://api.anthropic.com";
                case GOOGLE -> "https://generativelanguage.googleapis.com/v1beta";
                case MOONSHOT -> "https://api.moonshot.ai/v1";
                case AITUNNEL -> "https://api.aitunnel.ru/v1";
            };
        }

        LlmProperties props = new LlmProperties();
        props.setDefaultProvider(preset.configValue());
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        cfg.setPreset(preset);
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey(apiKey);
        cfg.setMaxTokens(512);
        String openRouterOrder = System.getenv("ENVOY_LIVE_OPENROUTER_ORDER");
        if (preset == LlmPreset.OPENROUTER && openRouterOrder != null && !openRouterOrder.isBlank()) {
            List<String> order = java.util.Arrays.stream(openRouterOrder.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            String allowFallbacksEnv = System.getenv("ENVOY_LIVE_OPENROUTER_ALLOW_FALLBACKS");
            boolean allowFallbacks = allowFallbacksEnv == null || allowFallbacksEnv.isBlank()
                    || Boolean.parseBoolean(allowFallbacksEnv.trim());
            cfg.setOpenrouterProvider(new OpenRouterProviderRouting(
                    order, List.of(), List.of(), allowFallbacks, null, null, null));
        }
        props.getProviders().put(preset.configValue(), cfg);

        JsonMapper mapper = JsonMapper.builder()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        LlmRouter router = new LlmRouter(
                props,
                new OpenAiCompletionsLlmClient(httpClient, mapper, Duration.ofSeconds(60)),
                new AnthropicMessagesLlmClient(httpClient, mapper, Duration.ofSeconds(60)),
                new GoogleGeminiLlmClient(httpClient, mapper, Duration.ofSeconds(60)));

        // Pad Block 1 above provider minimum cacheable prefix thresholds (> 2,048 tokens).
        String paddedPrefix = "Envoy DM protocol rule reference paragraph for prefix caching verification.\n".repeat(260);
        List<PromptBlock> systemBlocks = List.of(
                new PromptBlock(paddedPrefix, true),
                new PromptBlock("Chat context: live cache smoke test contact.", true));
        List<LlmToolDefinition> tools = List.of(new LlmToolDefinition(
                "noop",
                "Terminal action to stay silent.",
                Map.of("type", "object", "properties", Map.of("reason", Map.of("type", "string")))));

        LlmRequest turn1 = new LlmRequest(
                999999L,
                "tg-chat-live-smoke",
                model,
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                tools,
                systemBlocks,
                List.of(
                        LlmMessage.userText("Turn 1: Call noop with reason 'turn1'.").withCacheBreakpoint(true),
                        LlmMessage.userText("<turn_state>turn=1</turn_state>")),
                512);
        LlmResponse resp1 = router.complete(turn1);
        System.out.printf(
                "[LIVE-SMOKE] provider=%s model=%s turn=1 input=%d output=%d cache_create=%d cache_read=%d cost_rub=%s latency_ms=%d tools=%s%n",
                preset.configValue(),
                model,
                resp1.usage().inputTokens(),
                resp1.usage().outputTokens(),
                resp1.usage().cacheCreationInputTokens(),
                resp1.usage().cacheReadInputTokens(),
                resp1.usage().costRub(),
                resp1.latencyMs(),
                resp1.toolCalls().stream().map(LlmToolCall::name).toList());
        assertThat(resp1.usage().inputTokens() + resp1.usage().cacheCreationInputTokens() + resp1.usage().cacheReadInputTokens())
                .isPositive();

        LlmRequest turn2 = new LlmRequest(
                999999L,
                "tg-chat-live-smoke",
                model,
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.LOW,
                tools,
                systemBlocks,
                List.of(
                        LlmMessage.userText("Turn 1: Call noop with reason 'turn1'.").withCacheBreakpoint(true),
                        LlmMessage.userText("<turn_state>turn=2</turn_state>")),
                512);
        LlmResponse resp2 = router.complete(turn2);
        System.out.printf(
                "[LIVE-SMOKE] provider=%s model=%s turn=2 input=%d output=%d cache_create=%d cache_read=%d cost_rub=%s latency_ms=%d tools=%s%n",
                preset.configValue(),
                model,
                resp2.usage().inputTokens(),
                resp2.usage().outputTokens(),
                resp2.usage().cacheCreationInputTokens(),
                resp2.usage().cacheReadInputTokens(),
                resp2.usage().costRub(),
                resp2.latencyMs(),
                resp2.toolCalls().stream().map(LlmToolCall::name).toList());
        assertThat(resp2.usage().cacheReadInputTokens()).isPositive();
    }
}
