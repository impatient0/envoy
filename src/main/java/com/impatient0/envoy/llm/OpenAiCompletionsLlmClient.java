package com.impatient0.envoy.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit OpenAI Chat Completions wire adapter covering OpenRouter, Google Gemini OpenAI-compat,
 * Moonshot Kimi direct, and AI Tunnel presets with deterministic block serialization (ADR 0002 §2, ADR 0003 §1–2).
 */
public final class OpenAiCompletionsLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompletionsLlmClient.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    static final String SYNTHETIC_THOUGHT_SIGNATURE_SENTINEL = "skip_thought_signature_validator";
    static final int MANDATORY_REASONING_MIN_MAX_TOKENS = 1024;

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Duration requestTimeout;

    public OpenAiCompletionsLlmClient(HttpClient httpClient, JsonMapper jsonMapper, Duration requestTimeout) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
    }

    @Override
    public LlmResponse complete(LlmRequest request, ResolvedLlmRoute route) throws InterruptedException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(route, "route must not be null");
        LlmProperties.ProviderConfig config = route.providerConfig();
        LlmPreset preset = Objects.requireNonNull(config.getPreset(), "provider preset must not be null");
        if (preset.protocol() != LlmPreset.Protocol.OPENAI_COMPLETIONS) {
            throw new IllegalArgumentException("Preset " + preset + " is not an OpenAI Chat Completions preset");
        }
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new LlmException(
                    route.providerName(), 0, false, "API key is not configured for provider '" + route.providerName() + "'");
        }

        ReasoningEffort requestedEffort =
                request.reasoningEffort() == null ? ReasoningEffort.NONE : request.reasoningEffort();
        int requestedMaxTokens = request.maxTokens() != null ? request.maxTokens() : config.getMaxTokens();
        // ADR 0002 §2, ADR 0004 §2: allow per-request HTTP timeout overrides (e.g., 20s vision summary vs. 60s dialog turns).
        Duration effectiveTimeout = request.requestTimeout() != null ? request.requestTimeout() : this.requestTimeout;

        long startNanos = System.nanoTime();
        HttpResponse<String> response = sendAttempt(
                request, route, preset, requestedEffort, requestedMaxTokens, effectiveTimeout);
        int status = response.statusCode();

        // ADR 0003 §2: some OpenRouter reasoning models reject `reasoning: {"enabled": false}` with HTTP 400.
        // Retry once with `effort: "low"` and a reasoning-safe output token floor so compact utility calls are not starved.
        if (shouldRetryMandatoryReasoning(preset, requestedEffort, status, response.body())) {
            int retryMaxTokens = requestedMaxTokens > 0
                    ? Math.max(requestedMaxTokens, MANDATORY_REASONING_MIN_MAX_TOKENS)
                    : requestedMaxTokens;
            log.debug(
                    "OpenRouter rejected disabled reasoning for provider='{}' model='{}'; retrying once with effort=low and max_tokens={}",
                    route.providerName(),
                    route.targetModel(),
                    retryMaxTokens);
            response = sendAttempt(
                    request, route, preset, ReasoningEffort.LOW, retryMaxTokens, effectiveTimeout);
            status = response.statusCode();
        }

        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        if (status < 200 || status >= 300) {
            boolean retryable = status == 429 || status >= 500;
            throw new LlmException(
                    route.providerName(),
                    status,
                    retryable,
                    "Provider '" + route.providerName() + "' returned HTTP " + status + ": " + truncateError(response.body()));
        }

        return parseResponse(response.body(), route.providerName(), latencyMs);
    }

    private HttpResponse<String> sendAttempt(
            LlmRequest request,
            ResolvedLlmRoute route,
            LlmPreset preset,
            ReasoningEffort effectiveEffort,
            int maxTokens,
            Duration effectiveTimeout)
            throws InterruptedException {
        LlmProperties.ProviderConfig config = route.providerConfig();
        Map<String, Object> payload = buildRequestBody(request, route, preset, effectiveEffort, maxTokens);
        String jsonBody;
        try {
            jsonBody = jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new LlmException(route.providerName(), 0, false, "Failed to serialize LLM request", ex);
        }

        HttpRequest.Builder httpBuilder = HttpRequest.newBuilder()
                .uri(resolveEndpoint(config.getBaseUrl()))
                .timeout(effectiveTimeout)
                .header("Authorization", "Bearer " + config.getApiKey().trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));

        if (preset == LlmPreset.AITUNNEL) {
            // ADR 0003 §2: send both body session_id and x-session-id header for AI Tunnel sticky KV routing.
            httpBuilder.header("x-session-id", request.stickySessionId());
        } else if (preset == LlmPreset.OPENROUTER) {
            if (config.getAppReferer() != null && !config.getAppReferer().isBlank()) {
                httpBuilder.header("HTTP-Referer", config.getAppReferer().trim());
            }
            if (config.getAppTitle() != null && !config.getAppTitle().isBlank()) {
                httpBuilder.header("X-Title", config.getAppTitle().trim());
            }
        }

        try {
            return httpClient.send(httpBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new LlmException(
                    route.providerName(), 0, true, "Transport error calling provider '" + route.providerName() + "': " + ex.getMessage(), ex);
        }
    }

    Map<String, Object> buildRequestBody(
            LlmRequest request,
            ResolvedLlmRoute route,
            LlmPreset preset,
            ReasoningEffort effectiveEffort,
            int maxTokens) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", route.targetModel());

        if (maxTokens > 0) {
            body.put("max_tokens", maxTokens);
        }

        // Sticky routing & prefix-cache affinity per preset (ADR 0003 §2).
        boolean cachingEnabled = request.isCachingEnabled();
        switch (preset) {
            case AITUNNEL, OPENROUTER -> {
                body.put("session_id", request.stickySessionId());
                if (cachingEnabled) {
                    body.put("prompt_cache_key", request.stickySessionId());
                }
            }
            case MOONSHOT -> {
                if (cachingEnabled) {
                    body.put("prompt_cache_key", request.stickySessionId());
                }
            }
            case ANTHROPIC, GOOGLE -> throw new IllegalStateException("Unexpected non-OpenAI preset: " + preset);
        }

        // ADR 0003 §2: preset-aware reasoning control (OpenRouter unified `reasoning`, Moonshot mutually exclusive
        // `thinking` vs `reasoning_effort`, Google/AI Tunnel `reasoning_effort` omitted when NONE).
        applyReasoningEffort(body, preset, effectiveEffort);

        if (preset == LlmPreset.OPENROUTER
                && route.openRouterRouting() != null
                && !route.openRouterRouting().isEmpty()) {
            body.put("provider", route.openRouterRouting().toWireMap());
        }

        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> wireTools = new ArrayList<>(request.tools().size());
            for (LlmToolDefinition tool : request.tools()) {
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", tool.name());
                fn.put("description", tool.description());
                fn.put("parameters", LlmSchemaWireFormats.toJsonSchema(tool.parameters()));
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("type", "function");
                wrapper.put("function", fn);
                wireTools.add(wrapper);
            }
            body.put("tools", wireTools);
        }

        List<Map<String, Object>> wireMessages = new ArrayList<>();
        boolean useCacheControl = cachingEnabled && preset.supportsExplicitCacheControl();
        Map<String, Object> cacheControl = useCacheControl ? cacheControlObject(request.cacheTtl()) : null;

        if (!request.systemBlocks().isEmpty()) {
            if (useCacheControl) {
                List<Map<String, Object>> systemParts = new ArrayList<>(request.systemBlocks().size());
                for (PromptBlock block : request.systemBlocks()) {
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("type", "text");
                    part.put("text", block.text());
                    if (block.cacheable()) {
                        part.put("cache_control", cacheControl);
                    }
                    systemParts.add(part);
                }
                Map<String, Object> systemMsg = new LinkedHashMap<>();
                systemMsg.put("role", "system");
                systemMsg.put("content", systemParts);
                wireMessages.add(systemMsg);
            } else {
                StringBuilder combined = new StringBuilder();
                for (PromptBlock block : request.systemBlocks()) {
                    if (!combined.isEmpty()) {
                        combined.append("\n\n");
                    }
                    combined.append(block.text());
                }
                Map<String, Object> systemMsg = new LinkedHashMap<>();
                systemMsg.put("role", "system");
                systemMsg.put("content", combined.toString());
                wireMessages.add(systemMsg);
            }
        }

        boolean geminiTargetModel = isGeminiTargetModel(route.targetModel());
        for (LlmMessage msg : request.messages()) {
            appendWireMessages(wireMessages, msg, useCacheControl, cacheControl, preset, geminiTargetModel);
        }
        body.put("messages", wireMessages);
        return body;
    }

    private void appendWireMessages(
            List<Map<String, Object>> target,
            LlmMessage msg,
            boolean useCacheControl,
            Map<String, Object> cacheControl,
            LlmPreset preset,
            boolean geminiTargetModel) {
        switch (msg.role()) {
            case USER -> {
                Map<String, Object> userMsg = new LinkedHashMap<>();
                userMsg.put("role", "user");
                boolean hasMultimodal = msg.parts().stream()
                        .anyMatch(p -> p instanceof LlmContentPart.ImagePart || p instanceof LlmContentPart.AudioPart);
                // ADR 0003 §2: when useCacheControl is enabled, always serialize USER messages as typed content-part
                // arrays so advancing Breakpoint 3 across turns never flips prior turns between array and string shapes.
                if (hasMultimodal || useCacheControl) {
                    List<Map<String, Object>> parts = new ArrayList<>(msg.parts().size());
                    for (LlmContentPart part : msg.parts()) {
                        if (part instanceof LlmContentPart.TextPart tp) {
                            Map<String, Object> block = new LinkedHashMap<>();
                            block.put("type", "text");
                            block.put("text", tp.text());
                            parts.add(block);
                        } else if (part instanceof LlmContentPart.ImagePart ip) {
                            Map<String, Object> imageUrl = new LinkedHashMap<>();
                            imageUrl.put("url", "data:" + ip.mimeType() + ";base64," + ip.base64Data());
                            Map<String, Object> block = new LinkedHashMap<>();
                            block.put("type", "image_url");
                            block.put("image_url", imageUrl);
                            parts.add(block);
                        } else if (part instanceof LlmContentPart.AudioPart ap) {
                            Map<String, Object> inputAudio = new LinkedHashMap<>();
                            inputAudio.put("data", ap.base64Data());
                            inputAudio.put("format", ap.format());
                            Map<String, Object> block = new LinkedHashMap<>();
                            block.put("type", "input_audio");
                            block.put("input_audio", inputAudio);
                            parts.add(block);
                        }
                    }
                    if (useCacheControl && msg.cacheBreakpoint() && !parts.isEmpty()) {
                        parts.getLast().put("cache_control", cacheControl);
                    }
                    userMsg.put("content", parts);
                } else {
                    String joined = msg.parts().stream()
                            .filter(LlmContentPart.TextPart.class::isInstance)
                            .map(LlmContentPart.TextPart.class::cast)
                            .map(LlmContentPart.TextPart::text)
                            .reduce((a, b) -> a + "\n\n" + b)
                            .orElse("");
                    userMsg.put("content", joined);
                }
                target.add(userMsg);
            }
            case ASSISTANT -> {
                Map<String, Object> assistantMsg = new LinkedHashMap<>();
                assistantMsg.put("role", "assistant");
                StringBuilder text = new StringBuilder();
                List<Map<String, Object>> toolCalls = new ArrayList<>();
                for (LlmContentPart part : msg.parts()) {
                    if (part instanceof LlmContentPart.TextPart tp) {
                        if (!text.isEmpty()) {
                            text.append("\n");
                        }
                        text.append(tp.text());
                    } else if (part instanceof LlmContentPart.ToolUsePart tu) {
                        Map<String, Object> fn = new LinkedHashMap<>();
                        fn.put("name", tu.name());
                        fn.put("arguments", serializeArguments(tu.input()));
                        Map<String, Object> tc = new LinkedHashMap<>();
                        tc.put("id", tu.id());
                        tc.put("type", "function");
                        tc.put("function", fn);
                        // ADR 0014 §2: scope Gemini's validator bypass strictly to synthetic null-signature calls on Gemini routes.
                        String effectiveThoughtSignature = tu.thoughtSignature();
                        if (effectiveThoughtSignature == null && tu.synthetic() && geminiTargetModel) {
                            effectiveThoughtSignature = SYNTHETIC_THOUGHT_SIGNATURE_SENTINEL;
                        }
                        if (effectiveThoughtSignature != null) {
                            Map<String, Object> googleExtra = new LinkedHashMap<>();
                            googleExtra.put("thought_signature", effectiveThoughtSignature);
                            Map<String, Object> extraContent = new LinkedHashMap<>();
                            extraContent.put("google", googleExtra);
                            tc.put("extra_content", extraContent);
                        }
                        toolCalls.add(tc);
                    }
                }
                if (useCacheControl && msg.cacheBreakpoint() && !text.isEmpty()) {
                    Map<String, Object> textBlock = new LinkedHashMap<>();
                    textBlock.put("type", "text");
                    textBlock.put("text", text.toString());
                    textBlock.put("cache_control", cacheControl);
                    assistantMsg.put("content", List.of(textBlock));
                } else {
                    assistantMsg.put("content", text.isEmpty() ? null : text.toString());
                }
                if (!toolCalls.isEmpty()) {
                    assistantMsg.put("tool_calls", toolCalls);
                }
                if (preset == LlmPreset.MOONSHOT
                        && msg.reasoningContent() != null
                        && !msg.reasoningContent().isBlank()) {
                    assistantMsg.put("reasoning_content", msg.reasoningContent());
                }
                if (preset == LlmPreset.OPENROUTER && !msg.reasoningDetails().isEmpty()) {
                    // OpenRouter preserves Anthropic signed thinking blocks across multi-round tool calls via `reasoning_details`.
                    assistantMsg.put("reasoning_details", msg.reasoningDetails());
                }
                target.add(assistantMsg);
            }
            case TOOL_RESULT -> {
                List<LlmContentPart.ToolResultPart> results = msg.parts().stream()
                        .filter(LlmContentPart.ToolResultPart.class::isInstance)
                        .map(LlmContentPart.ToolResultPart.class::cast)
                        .toList();
                for (int i = 0; i < results.size(); i++) {
                    LlmContentPart.ToolResultPart tr = results.get(i);
                    Map<String, Object> toolMsg = new LinkedHashMap<>();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", tr.toolUseId());
                    toolMsg.put("name", tr.toolName());
                    if (useCacheControl && msg.cacheBreakpoint() && i == results.size() - 1) {
                        Map<String, Object> contentPart = new LinkedHashMap<>();
                        contentPart.put("type", "text");
                        contentPart.put("text", tr.content());
                        contentPart.put("cache_control", cacheControl);
                        toolMsg.put("content", List.of(contentPart));
                    } else {
                        toolMsg.put("content", tr.content());
                    }
                    target.add(toolMsg);
                }
            }
        }
    }

    private String serializeArguments(Map<String, Object> input) {
        try {
            return jsonMapper.writeValueAsString(input == null ? Map.of() : input);
        } catch (JacksonException ex) {
            return "{}";
        }
    }

    private LlmResponse parseResponse(String rawBody, String providerName, long latencyMs) {
        ChatCompletionResponse parsed;
        try {
            parsed = jsonMapper.readValue(rawBody, ChatCompletionResponse.class);
        } catch (JacksonException ex) {
            throw new LlmException(providerName, 200, false, "Malformed OpenAI-compatible JSON response", ex);
        }
        if (parsed == null || parsed.choices() == null || parsed.choices().isEmpty()) {
            throw new LlmException(providerName, 200, false, "Provider '" + providerName + "' returned zero choices");
        }
        ChatChoice choice = parsed.choices().getFirst();
        ChatMessage message = choice.message();
        String textContent = message != null ? message.content() : null;
        String reasoningContent = message == null
                ? null
                : firstNonBlank(message.reasoningContent(), message.reasoning());
        List<Map<String, Object>> reasoningDetails =
                message != null && message.reasoningDetails() != null ? message.reasoningDetails() : List.of();

        List<LlmToolCall> toolCalls = new ArrayList<>();
        if (message != null && message.toolCalls() != null) {
            for (WireToolCall tc : message.toolCalls()) {
                if (tc == null || tc.function() == null || tc.function().name() == null) {
                    continue;
                }
                Map<String, Object> args = parseToolArguments(tc.function().arguments(), providerName, tc.function().name());
                String callId = (tc.id() == null || tc.id().isBlank()) ? "call_" + toolCalls.size() : tc.id();
                String thoughtSignature = (tc.extraContent() != null && tc.extraContent().google() != null)
                        ? tc.extraContent().google().thoughtSignature()
                        : null;
                toolCalls.add(new LlmToolCall(callId, tc.function().name(), args, thoughtSignature));
            }
        }

        LlmUsage usage = extractUsage(parsed.usage());
        return new LlmResponse(
                parsed.id(),
                parsed.model(),
                textContent,
                reasoningContent,
                reasoningDetails,
                toolCalls,
                choice.finishReason(),
                usage,
                latencyMs);
    }

    private Map<String, Object> parseToolArguments(String rawArgs, String providerName, String toolName) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = jsonMapper.readValue(rawArgs, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (JacksonException ex) {
            throw new LlmException(
                    providerName,
                    200,
                    false,
                    "Malformed tool arguments JSON for tool '" + toolName + "'",
                    ex);
        }
    }

    private static LlmUsage extractUsage(WireUsage usage) {
        if (usage == null) {
            return LlmUsage.ZERO;
        }
        int outputTokens = usage.completionTokens() != null
                ? usage.completionTokens()
                : (usage.outputTokens() != null ? usage.outputTokens() : 0);
        int cacheCreation = usage.cacheCreationInputTokens() != null
                ? usage.cacheCreationInputTokens()
                : (usage.promptTokensDetails() != null && usage.promptTokensDetails().cacheWriteTokens() != null
                        ? usage.promptTokensDetails().cacheWriteTokens()
                        : 0);
        int cacheRead = usage.cacheReadInputTokens() != null
                ? usage.cacheReadInputTokens()
                : (usage.promptTokensDetails() != null && usage.promptTokensDetails().cachedTokens() != null
                        ? usage.promptTokensDetails().cachedTokens()
                        : 0);
        // ADR 0003 §2: OpenRouter+Gemini creates cachedContents and immediately reads from it in the same turn,
        // overlapping prompt_tokens_details.cache_write_tokens and cached_tokens under a single-pass prompt_tokens total.
        // Leave top-level cache_creation_input_tokens / cache_read_input_tokens (Anthropic-compat gateways) untouched.
        if (usage.cacheCreationInputTokens() == null
                && usage.cacheReadInputTokens() == null
                && usage.promptTokens() != null
                && cacheCreation > 0
                && cacheRead > 0
                && (long) cacheCreation + cacheRead > usage.promptTokens()) {
            cacheRead = Math.max(0, cacheRead - cacheCreation);
        }
        // Canonically store uncached input tokens (total prompt tokens minus cached write/read).
        int inputTokens = usage.promptTokens() != null
                ? Math.max(0, usage.promptTokens() - cacheCreation - cacheRead)
                : (usage.inputTokens() != null ? usage.inputTokens() : 0);
        // ADR 0003 §2: capture OpenRouter `usage.cost` (USD) and `completion_tokens_details.reasoning_tokens`.
        int reasoningTokens = usage.completionTokensDetails() != null
                && usage.completionTokensDetails().reasoningTokens() != null
                ? usage.completionTokensDetails().reasoningTokens()
                : 0;
        return new LlmUsage(
                inputTokens,
                outputTokens,
                cacheCreation,
                cacheRead,
                usage.costRub(),
                usage.cost(),
                reasoningTokens);
    }

    static boolean isGeminiTargetModel(String targetModel) {
        if (targetModel == null) {
            return false;
        }
        String normalized = targetModel.trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith("gemini-") || normalized.startsWith("google/gemini-");
    }

    private static Map<String, Object> cacheControlObject(CacheTtl ttl) {
        Map<String, Object> cc = new LinkedHashMap<>();
        cc.put("type", "ephemeral");
        cc.put("ttl", ttl.yamlValue());
        return cc;
    }

    private static boolean shouldRetryMandatoryReasoning(
            LlmPreset preset,
            ReasoningEffort requestedEffort,
            int status,
            String responseBody) {
        return preset == LlmPreset.OPENROUTER
                && requestedEffort == ReasoningEffort.NONE
                && status == 400
                && isMandatoryReasoningError(responseBody);
    }

    static boolean isMandatoryReasoningError(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return false;
        }
        String lower = responseBody.toLowerCase(Locale.ROOT);
        return lower.contains("reasoning")
                && (lower.contains("mandatory")
                        || lower.contains("cannot be disabled")
                        || lower.contains("cannot disable")
                        || lower.contains("is required"));
    }

    private static void applyReasoningEffort(
            Map<String, Object> body, LlmPreset preset, ReasoningEffort effort) {
        ReasoningEffort effective = effort == null ? ReasoningEffort.NONE : effort;
        switch (preset) {
            case OPENROUTER -> {
                // ADR 0003 §2: OpenRouter uses unified `reasoning` object and never top-level `reasoning_effort`.
                if (effective == ReasoningEffort.NONE) {
                    body.put("reasoning", Map.of("enabled", false));
                } else {
                    body.put("reasoning", Map.of("effort", effective.yamlValue()));
                }
            }
            case MOONSHOT -> {
                // ADR 0003 §2: Moonshot rejects payloads combining `thinking` and `reasoning_effort`.
                if (effective == ReasoningEffort.NONE) {
                    body.put("thinking", Map.of("type", "disabled"));
                } else {
                    String mapped = effective == ReasoningEffort.LOW ? "low" : "high";
                    body.put("reasoning_effort", mapped);
                }
            }
            case AITUNNEL -> {
                // ADR 0003 §2: AI Tunnel rejects "none"; omit `reasoning_effort` on NONE.
                if (effective != ReasoningEffort.NONE) {
                    body.put("reasoning_effort", effective.yamlValue());
                }
            }
            case ANTHROPIC, GOOGLE -> throw new IllegalStateException("Unexpected non-OpenAI preset: " + preset);
        }
    }

    private static URI resolveEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Provider base-url must not be blank");
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/chat/completions")) {
            return URI.create(trimmed);
        }
        return URI.create(trimmed + "/chat/completions");
    }

    private static String truncateError(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replace('\n', ' ').trim();
        return compact.length() <= 1200 ? compact : compact.substring(0, 1200) + "...";
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return (fallback != null && !fallback.isBlank()) ? fallback : null;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ChatCompletionResponse(
            @JsonProperty("id") String id,
            @JsonProperty("model") String model,
            @JsonProperty("choices") List<ChatChoice> choices,
            @JsonProperty("usage") WireUsage usage) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ChatChoice(
            @JsonProperty("message") ChatMessage message,
            @JsonProperty("finish_reason") String finishReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ChatMessage(
            @JsonProperty("role") String role,
            @JsonProperty("content") String content,
            @JsonProperty("reasoning_content") String reasoningContent,
            @JsonProperty("reasoning") String reasoning,
            @JsonProperty("reasoning_details") List<Map<String, Object>> reasoningDetails,
            @JsonProperty("tool_calls") List<WireToolCall> toolCalls) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WireToolCall(
            @JsonProperty("id") String id,
            @JsonProperty("type") String type,
            @JsonProperty("function") WireFunctionCall function,
            @JsonProperty("extra_content") WireExtraContent extraContent) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WireExtraContent(
            @JsonProperty("google") WireGoogleExtra google) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WireGoogleExtra(
            @JsonProperty("thought_signature") String thoughtSignature) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WireFunctionCall(
            @JsonProperty("name") String name,
            @JsonProperty("arguments") String arguments) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record WireUsage(
            @JsonProperty("prompt_tokens") Integer promptTokens,
            @JsonProperty("completion_tokens") Integer completionTokens,
            @JsonProperty("input_tokens") Integer inputTokens,
            @JsonProperty("output_tokens") Integer outputTokens,
            @JsonProperty("cache_creation_input_tokens") Integer cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") Integer cacheReadInputTokens,
            @JsonProperty("prompt_tokens_details") PromptTokensDetails promptTokensDetails,
            @JsonProperty("completion_tokens_details") CompletionTokensDetails completionTokensDetails,
            @JsonProperty("cost_rub") Double costRub,
            @JsonProperty("cost") Double cost) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PromptTokensDetails(
            @JsonProperty("cached_tokens") Integer cachedTokens,
            @JsonProperty("cache_write_tokens") Integer cacheWriteTokens) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record CompletionTokensDetails(
            @JsonProperty("reasoning_tokens") Integer reasoningTokens) {}
}
