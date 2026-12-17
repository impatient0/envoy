package com.impatient0.envoy.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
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
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit native Google Gemini {@code generateContent} wire adapter ({@code POST /models/{model}:generateContent})
 * supporting deterministic tool schema order, multimodal {@code inlineData}, {@code thinkingConfig},
 * {@code thoughtsTokenCount}/{@code cachedContentTokenCount} telemetry, and multi-round {@code thoughtSignature}
 * round-tripping (ADR 0002 §2, ADR 0003 §1–2).
 */
public final class GoogleGeminiLlmClient implements LlmClient {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    static final String SYNTHETIC_THOUGHT_SIGNATURE_SENTINEL = "skip_thought_signature_validator";
    static final int MANDATORY_REASONING_MIN_MAX_TOKENS = 1024;

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Duration requestTimeout;

    public GoogleGeminiLlmClient(HttpClient httpClient, JsonMapper jsonMapper, Duration requestTimeout) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
    }

    @Override
    public LlmResponse complete(LlmRequest request, ResolvedLlmRoute route) throws InterruptedException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(route, "route must not be null");
        LlmProperties.ProviderConfig config = route.providerConfig();
        if (config.getPreset() != LlmPreset.GOOGLE) {
            throw new IllegalArgumentException("Preset " + config.getPreset() + " is not Google Gemini");
        }
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new LlmException(
                    route.providerName(), 0, false, "API key is not configured for provider '" + route.providerName() + "'");
        }

        Map<String, Object> payload = buildRequestBody(request, route);
        String jsonBody;
        try {
            jsonBody = jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new LlmException(route.providerName(), 0, false, "Failed to serialize Google Gemini request", ex);
        }

        // ADR 0002 §2, ADR 0004 §2: allow per-request HTTP timeout overrides (e.g., 20s vision summary vs. 60s dialog turns).
        Duration effectiveTimeout = request.requestTimeout() != null ? request.requestTimeout() : this.requestTimeout;

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(resolveEndpoint(config.getBaseUrl(), route.targetModel()))
                .timeout(effectiveTimeout)
                .header("x-goog-api-key", config.getApiKey().trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new LlmException(
                    route.providerName(),
                    0,
                    true,
                    "Transport error calling Google Gemini provider '" + route.providerName() + "': " + ex.getMessage(),
                    ex);
        }
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            boolean retryable = status == 429 || status >= 500;
            throw new LlmException(
                    route.providerName(),
                    status,
                    retryable,
                    "Google Gemini provider '" + route.providerName() + "' returned HTTP " + status + ": "
                            + truncateError(response.body()));
        }

        return parseResponse(response.body(), route.providerName(), latencyMs);
    }

    Map<String, Object> buildRequestBody(LlmRequest request, ResolvedLlmRoute route) {
        LlmProperties.ProviderConfig config = route.providerConfig();
        Map<String, Object> body = new LinkedHashMap<>();

        if (!request.systemBlocks().isEmpty()) {
            List<Map<String, Object>> systemParts = new ArrayList<>(request.systemBlocks().size());
            for (PromptBlock block : request.systemBlocks()) {
                Map<String, Object> part = new LinkedHashMap<>();
                part.put("text", block.text());
                systemParts.add(part);
            }
            Map<String, Object> systemInstruction = new LinkedHashMap<>();
            systemInstruction.put("parts", systemParts);
            body.put("systemInstruction", systemInstruction);
        }

        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> declarations = new ArrayList<>(request.tools().size());
            for (LlmToolDefinition tool : request.tools()) {
                Map<String, Object> decl = new LinkedHashMap<>();
                decl.put("name", tool.name());
                decl.put("description", tool.description());
                if (!tool.parameters().properties().isEmpty()) {
                    decl.put("parameters", LlmSchemaWireFormats.toGeminiSchema(tool.parameters()));
                }
                declarations.add(decl);
            }
            Map<String, Object> toolEntry = new LinkedHashMap<>();
            toolEntry.put("functionDeclarations", declarations);
            body.put("tools", List.of(toolEntry));

            // ADR 0003 §2, ADR 0004 §1: tool-enabled dialog turns forbid raw prose delivery, so force function calling.
            Map<String, Object> functionCallingConfig = new LinkedHashMap<>();
            functionCallingConfig.put("mode", "ANY");
            Map<String, Object> toolConfig = new LinkedHashMap<>();
            toolConfig.put("functionCallingConfig", functionCallingConfig);
            body.put("toolConfig", toolConfig);
        }

        List<Map<String, Object>> contents = new ArrayList<>(request.messages().size());
        for (LlmMessage msg : request.messages()) {
            appendContentEntry(contents, msg);
        }
        body.put("contents", contents);

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        int maxTokens = resolveEffectiveMaxOutputTokens(
                request.maxTokens() != null ? request.maxTokens() : config.getMaxTokens(),
                route.targetModel(),
                request.reasoningEffort());
        if (maxTokens > 0) {
            generationConfig.put("maxOutputTokens", maxTokens);
        }
        Map<String, Object> thinkingConfig = buildThinkingConfig(route.targetModel(), request.reasoningEffort());
        if (thinkingConfig != null) {
            generationConfig.put("thinkingConfig", thinkingConfig);
        }
        if (!generationConfig.isEmpty()) {
            body.put("generationConfig", generationConfig);
        }
        if (!request.isCachingEnabled()) {
            // Opt one-shot utility calls out of Gemini implicit cache writes (avoids 1.25x write surcharge).
            body.put("cacheControl", Map.of("mode", "OFF"));
        }

        return body;
    }

    private void appendContentEntry(List<Map<String, Object>> contents, LlmMessage msg) {
        List<Map<String, Object>> parts = new ArrayList<>(msg.parts().size());
        String role;
        switch (msg.role()) {
            case USER -> {
                role = "user";
                for (LlmContentPart part : msg.parts()) {
                    if (part instanceof LlmContentPart.TextPart tp) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("text", tp.text());
                        parts.add(p);
                    } else if (part instanceof LlmContentPart.ImagePart ip) {
                        Map<String, Object> inlineData = new LinkedHashMap<>();
                        inlineData.put("mimeType", ip.mimeType());
                        inlineData.put("data", ip.base64Data());
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("inlineData", inlineData);
                        parts.add(p);
                    } else if (part instanceof LlmContentPart.AudioPart ap) {
                        Map<String, Object> inlineData = new LinkedHashMap<>();
                        inlineData.put("mimeType", audioMimeType(ap.format()));
                        inlineData.put("data", ap.base64Data());
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("inlineData", inlineData);
                        parts.add(p);
                    }
                }
            }
            case ASSISTANT -> {
                role = "model";
                for (LlmContentPart part : msg.parts()) {
                    if (part instanceof LlmContentPart.TextPart tp) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("text", tp.text());
                        parts.add(p);
                    } else if (part instanceof LlmContentPart.ToolUsePart tu) {
                        Map<String, Object> functionCall = new LinkedHashMap<>();
                        functionCall.put("name", tu.name());
                        functionCall.put("args", tu.input());
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("functionCall", functionCall);
                        // ADR 0014 §2: emit Gemini's validator bypass ONLY for synthetic replay/history tool calls without a real signature.
                        if (tu.thoughtSignature() != null) {
                            p.put("thoughtSignature", tu.thoughtSignature());
                        } else if (tu.synthetic()) {
                            p.put("thoughtSignature", SYNTHETIC_THOUGHT_SIGNATURE_SENTINEL);
                        }
                        parts.add(p);
                    }
                }
            }
            case TOOL_RESULT -> {
                role = "user";
                for (LlmContentPart part : msg.parts()) {
                    if (part instanceof LlmContentPart.ToolResultPart tr) {
                        Map<String, Object> functionResponse = new LinkedHashMap<>();
                        functionResponse.put("name", tr.toolName());
                        functionResponse.put("response", buildFunctionResponsePayload(tr));
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("functionResponse", functionResponse);
                        parts.add(p);
                    }
                }
            }
            default -> throw new IllegalStateException("Unexpected LlmMessage.Role: " + msg.role());
        }

        if (!parts.isEmpty()) {
            // Gemini generateContent requires strictly alternating user/model turns; coalesce adjacent same-role entries.
            if (!contents.isEmpty() && role.equals(contents.getLast().get("role"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> existingParts =
                        (List<Map<String, Object>>) contents.getLast().get("parts");
                existingParts.addAll(parts);
            } else {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("role", role);
                entry.put("parts", new ArrayList<>(parts));
                contents.add(entry);
            }
        }
    }

    private Map<String, Object> buildFunctionResponsePayload(LlmContentPart.ToolResultPart tr) {
        String content = tr.content();
        if (content != null) {
            String trimmed = content.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                try {
                    Map<String, Object> parsed = jsonMapper.readValue(trimmed, MAP_TYPE);
                    if (parsed != null) {
                        return parsed;
                    }
                } catch (JacksonException ignored) {
                    // Fall back to wrapping plain-text or non-object content in a JSON object.
                }
            }
        }
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put(tr.isError() ? "error" : "result", content == null ? "" : content);
        return wrapper;
    }

    private LlmResponse parseResponse(String rawBody, String providerName, long latencyMs) {
        GeminiResponse parsed;
        try {
            parsed = jsonMapper.readValue(rawBody, GeminiResponse.class);
        } catch (JacksonException ex) {
            throw new LlmException(providerName, 200, false, "Malformed Google Gemini JSON response", ex);
        }
        if (parsed == null || parsed.candidates() == null || parsed.candidates().isEmpty()) {
            String blockReason = (parsed != null && parsed.promptFeedback() != null)
                    ? parsed.promptFeedback().blockReason()
                    : null;
            String detail = (blockReason != null && !blockReason.isBlank())
                    ? " (promptFeedback.blockReason=" + blockReason + ")"
                    : "";
            throw new LlmException(
                    providerName, 200, false, "Provider '" + providerName + "' returned zero candidates" + detail);
        }

        GeminiCandidate candidate = parsed.candidates().getFirst();
        StringBuilder text = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        List<LlmToolCall> toolCalls = new ArrayList<>();

        if (candidate.content() != null && candidate.content().parts() != null) {
            for (GeminiPart part : candidate.content().parts()) {
                if (part == null) {
                    continue;
                }
                if (part.text() != null) {
                    if (Boolean.TRUE.equals(part.thought())) {
                        if (!thinking.isEmpty()) {
                            thinking.append("\n");
                        }
                        thinking.append(part.text());
                    } else {
                        if (!text.isEmpty()) {
                            text.append("\n");
                        }
                        text.append(part.text());
                    }
                }
                if (part.functionCall() != null && part.functionCall().name() != null) {
                    GeminiFunctionCall fc = part.functionCall();
                    String callId = (fc.id() == null || fc.id().isBlank())
                            ? "call_" + toolCalls.size()
                            : fc.id();
                    Map<String, Object> args = fc.args() == null ? Map.of() : fc.args();
                    toolCalls.add(new LlmToolCall(callId, fc.name(), args, part.thoughtSignature()));
                }
            }
        }

        LlmUsage usage = extractUsage(parsed.usageMetadata());
        return new LlmResponse(
                parsed.responseId(),
                parsed.modelVersion(),
                text.isEmpty() ? null : text.toString(),
                thinking.isEmpty() ? null : thinking.toString(),
                List.of(),
                toolCalls,
                candidate.finishReason(),
                usage,
                latencyMs);
    }

    private static LlmUsage extractUsage(GeminiUsageMetadata u) {
        if (u == null) {
            return LlmUsage.ZERO;
        }
        int promptTokens = u.promptTokenCount() == null ? 0 : u.promptTokenCount();
        int cachedTokens = u.cachedContentTokenCount() == null ? 0 : u.cachedContentTokenCount();
        // Canonically store uncached input tokens (promptTokenCount includes cachedContentTokenCount on Gemini).
        int uncachedInputTokens = Math.max(0, promptTokens - cachedTokens);
        return new LlmUsage(
                uncachedInputTokens,
                u.candidatesTokenCount() == null ? 0 : u.candidatesTokenCount(),
                0,
                cachedTokens,
                null,
                null,
                u.thoughtsTokenCount() == null ? 0 : u.thoughtsTokenCount());
    }

    static int resolveEffectiveMaxOutputTokens(
            int requestedMaxTokens, String targetModel, ReasoningEffort effort) {
        if (requestedMaxTokens <= 0) {
            return requestedMaxTokens;
        }
        ReasoningEffort effective = effort == null ? ReasoningEffort.NONE : effort;
        if (effective == ReasoningEffort.NONE && isMandatoryThinkingOnNone(targetModel)) {
            // ADR 0003 §2, ADR 0004 §2: when NONE is upgraded to mandatory thinking (thinkingLevel="low" or
            // thinkingBudget=128), enforce a reasoning-safe floor so thinking tokens do not starve textContent.
            return Math.max(requestedMaxTokens, MANDATORY_REASONING_MIN_MAX_TOKENS);
        }
        return requestedMaxTokens;
    }

    static boolean isMandatoryThinkingOnNone(String targetModel) {
        String slug = normalizeModelSlug(targetModel);
        if (slug.startsWith("gemini-1.") || slug.startsWith("gemini-2.0")) {
            return false;
        }
        return !isFlashOrLite(slug);
    }

    private static boolean isFlashOrLite(String normalizedSlug) {
        return normalizedSlug.contains("flash") || normalizedSlug.contains("lite");
    }

    static Map<String, Object> buildThinkingConfig(String targetModel, ReasoningEffort effort) {
        String slug = normalizeModelSlug(targetModel);
        if (slug.startsWith("gemini-1.") || slug.startsWith("gemini-2.0")) {
            return null;
        }
        ReasoningEffort effective = effort == null ? ReasoningEffort.NONE : effort;
        boolean isFlashOrLite = isFlashOrLite(slug);
        Map<String, Object> thinkingConfig = new LinkedHashMap<>();
        if (slug.startsWith("gemini-2.5")) {
            int budget = switch (effective) {
                case NONE -> isFlashOrLite ? 0 : 128;
                case LOW -> 1024;
                case MEDIUM -> 4096;
                case HIGH -> 8192;
                case XHIGH -> 16384;
                case MAX -> 24576;
            };
            thinkingConfig.put("thinkingBudget", budget);
            thinkingConfig.put("includeThoughts", effective != ReasoningEffort.NONE);
            return thinkingConfig;
        }
        String level;
        if (effective == ReasoningEffort.NONE) {
            level = isFlashOrLite ? "minimal" : "low";
        } else if (effective == ReasoningEffort.MEDIUM
                && (slug.startsWith("gemini-3-pro") || slug.startsWith("gemini-3.0-pro"))) {
            // Legacy gemini-3-pro* models (non-gemini-3.1-*) reject "medium"; clamp to "low".
            level = "low";
        } else if (effective == ReasoningEffort.XHIGH || effective == ReasoningEffort.MAX) {
            // Gemini thinkingLevel caps at "high"; clamp higher cross-provider tiers cleanly.
            level = "high";
        } else {
            level = effective.yamlValue();
        }
        thinkingConfig.put("thinkingLevel", level);
        thinkingConfig.put("includeThoughts", effective != ReasoningEffort.NONE);
        return thinkingConfig;
    }

    private static String normalizeModelSlug(String targetModel) {
        String model = targetModel == null ? "" : targetModel.trim().toLowerCase(Locale.ROOT);
        if (model.startsWith("models/")) {
            model = model.substring("models/".length());
        }
        return model;
    }

    static URI resolveEndpoint(String baseUrl, String targetModel) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Google Gemini base-url must not be blank");
        }
        if (targetModel == null || targetModel.isBlank()) {
            throw new IllegalArgumentException("Google Gemini targetModel must not be blank");
        }
        String trimmed = stripTrailingSlashes(baseUrl.trim());
        // Gracefully tolerate legacy OpenAI-compat GOOGLE_GEMINI_BASE_URL values ending in /openai.
        if (trimmed.endsWith("/openai")) {
            trimmed = stripTrailingSlashes(trimmed.substring(0, trimmed.length() - "/openai".length()));
        }
        String model = targetModel.trim();
        if (model.startsWith("models/")) {
            model = model.substring("models/".length());
        }
        return URI.create(trimmed + "/models/" + model + ":generateContent");
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String audioMimeType(String format) {
        String normalized = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("/")) {
            return normalized;
        }
        return switch (normalized) {
            case "mp3", "mpeg" -> "audio/mpeg";
            case "m4a", "mp4" -> "audio/mp4";
            case "wav" -> "audio/wav";
            case "ogg", "opus", "oga" -> "audio/ogg";
            case "flac" -> "audio/flac";
            case "aac" -> "audio/aac";
            case "webm" -> "audio/webm";
            default -> "audio/" + normalized;
        };
    }

    private static String truncateError(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replace('\n', ' ').trim();
        return compact.length() <= 1200 ? compact : compact.substring(0, 1200) + "...";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiResponse(
            @JsonProperty("responseId") String responseId,
            @JsonProperty("modelVersion") String modelVersion,
            @JsonProperty("candidates") List<GeminiCandidate> candidates,
            @JsonProperty("promptFeedback") GeminiPromptFeedback promptFeedback,
            @JsonProperty("usageMetadata") GeminiUsageMetadata usageMetadata) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiPromptFeedback(
            @JsonProperty("blockReason") String blockReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiCandidate(
            @JsonProperty("content") GeminiContent content,
            @JsonProperty("finishReason") String finishReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiContent(
            @JsonProperty("role") String role,
            @JsonProperty("parts") List<GeminiPart> parts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiPart(
            @JsonProperty("text") String text,
            @JsonProperty("thought") Boolean thought,
            @JsonProperty("thoughtSignature") String thoughtSignature,
            @JsonProperty("functionCall") GeminiFunctionCall functionCall) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiFunctionCall(
            @JsonProperty("id") String id,
            @JsonProperty("name") String name,
            @JsonProperty("args") Map<String, Object> args) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeminiUsageMetadata(
            @JsonProperty("promptTokenCount") Integer promptTokenCount,
            @JsonProperty("candidatesTokenCount") Integer candidatesTokenCount,
            @JsonProperty("cachedContentTokenCount") Integer cachedContentTokenCount,
            @JsonProperty("thoughtsTokenCount") Integer thoughtsTokenCount) {}
}
