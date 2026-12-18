package com.impatient0.envoy.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.CacheTtl;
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
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit native Anthropic Messages API wire adapter ({@code POST /v1/messages}) with deterministic
 * 4-block ordering and explicit {@code cache_control} breakpoints ({@code 5m}/{@code 1h}) (ADR 0002 §2, ADR 0003 §1).
 */
public final class AnthropicMessagesLlmClient implements LlmClient {

    private static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Duration requestTimeout;

    public AnthropicMessagesLlmClient(HttpClient httpClient, JsonMapper jsonMapper, Duration requestTimeout) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
    }

    @Override
    public LlmResponse complete(LlmRequest request, ResolvedLlmRoute route) throws InterruptedException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(route, "route must not be null");
        LlmProperties.ProviderConfig config = route.providerConfig();
        if (config.getPreset() != LlmPreset.ANTHROPIC) {
            throw new IllegalArgumentException("Preset " + config.getPreset() + " is not Anthropic Messages");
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
            throw new LlmException(route.providerName(), 0, false, "Failed to serialize Anthropic request", ex);
        }

        String apiVersion = (config.getAnthropicVersion() == null || config.getAnthropicVersion().isBlank())
                ? DEFAULT_ANTHROPIC_VERSION
                : config.getAnthropicVersion().trim();

        // ADR 0002 §2, ADR 0004 §2: allow per-request HTTP timeout overrides (e.g., 20s vision summary vs. 60s dialog turns).
        Duration effectiveTimeout = request.requestTimeout() != null ? request.requestTimeout() : this.requestTimeout;

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(resolveEndpoint(config.getBaseUrl()))
                .timeout(effectiveTimeout)
                .header("x-api-key", config.getApiKey().trim())
                .header("anthropic-version", apiVersion)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        long startNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new LlmException(
                    route.providerName(), 0, true, "Transport error calling Anthropic provider '" + route.providerName() + "': " + ex.getMessage(), ex);
        }
        long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            boolean retryable = status == 429 || status == 529 || status >= 500;
            throw new LlmException(
                    route.providerName(),
                    status,
                    retryable,
                    "Anthropic provider '" + route.providerName() + "' returned HTTP " + status + ": " + truncateError(response.body()));
        }

        return parseResponse(response.body(), route.providerName(), latencyMs);
    }

    Map<String, Object> buildRequestBody(LlmRequest request, ResolvedLlmRoute route) {
        LlmProperties.ProviderConfig config = route.providerConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", route.targetModel());
        int maxTokens = request.maxTokens() != null ? request.maxTokens() : config.getMaxTokens();
        body.put("max_tokens", maxTokens > 0 ? maxTokens : 2048);

        Map<String, Object> cacheControl = request.isCachingEnabled()
                ? cacheControlObject(request.cacheTtl())
                : null;

        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> wireTools = new ArrayList<>(request.tools().size());
            for (LlmToolDefinition tool : request.tools()) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("name", tool.name());
                t.put("description", tool.description());
                t.put("input_schema", LlmSchemaWireFormats.toJsonSchema(tool.parameters()));
                wireTools.add(t);
            }
            body.put("tools", wireTools);
        }

        if (!request.systemBlocks().isEmpty()) {
            List<Map<String, Object>> systemBlocks = new ArrayList<>(request.systemBlocks().size());
            for (PromptBlock block : request.systemBlocks()) {
                Map<String, Object> sb = new LinkedHashMap<>();
                sb.put("type", "text");
                sb.put("text", block.text());
                if (cacheControl != null && block.cacheable()) {
                    sb.put("cache_control", cacheControl);
                }
                systemBlocks.add(sb);
            }
            body.put("system", systemBlocks);
        }

        List<Map<String, Object>> wireMessages = new ArrayList<>();
        for (LlmMessage msg : request.messages()) {
            String role = (msg.role() == LlmMessage.Role.ASSISTANT) ? "assistant" : "user";
            List<Map<String, Object>> contentBlocks = buildContentBlocks(msg, cacheControl, route.providerName());
            if (contentBlocks.isEmpty()) {
                continue;
            }
            // Anthropic Messages API requires alternating user/assistant turns; coalesce adjacent same-role blocks in order.
            if (!wireMessages.isEmpty() && role.equals(wireMessages.getLast().get("role"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> existing = (List<Map<String, Object>>) wireMessages.getLast().get("content");
                existing.addAll(contentBlocks);
            } else {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("role", role);
                entry.put("content", new ArrayList<>(contentBlocks));
                wireMessages.add(entry);
            }
        }
        body.put("messages", wireMessages);
        return body;
    }

    private List<Map<String, Object>> buildContentBlocks(
            LlmMessage msg, Map<String, Object> cacheControl, String providerName) {
        List<Map<String, Object>> blocks = new ArrayList<>(msg.parts().size());
        for (LlmContentPart part : msg.parts()) {
            if (part instanceof LlmContentPart.TextPart tp) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "text");
                b.put("text", tp.text());
                blocks.add(b);
            } else if (part instanceof LlmContentPart.ImagePart ip) {
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("type", "base64");
                source.put("media_type", ip.mimeType());
                source.put("data", ip.base64Data());
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "image");
                b.put("source", source);
                blocks.add(b);
            } else if (part instanceof LlmContentPart.AudioPart) {
                // Native Anthropic /v1/messages does not support input_audio blocks; fail fast non-retryably.
                throw new LlmException(
                        providerName,
                        0,
                        false,
                        "Anthropic Messages API does not support AudioPart / input_audio");
            } else if (part instanceof LlmContentPart.ToolUsePart tu) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "tool_use");
                b.put("id", tu.id());
                b.put("name", tu.name());
                b.put("input", tu.input());
                blocks.add(b);
            } else if (part instanceof LlmContentPart.ToolResultPart tr) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "tool_result");
                b.put("tool_use_id", tr.toolUseId());
                b.put("content", tr.content());
                if (tr.isError()) {
                    b.put("is_error", true);
                }
                blocks.add(b);
            }
        }
        if (cacheControl != null && msg.cacheBreakpoint() && !blocks.isEmpty()) {
            blocks.getLast().put("cache_control", cacheControl);
        }
        return blocks;
    }

    private LlmResponse parseResponse(String rawBody, String providerName, long latencyMs) {
        AnthropicResponse parsed;
        try {
            parsed = jsonMapper.readValue(rawBody, AnthropicResponse.class);
        } catch (JacksonException ex) {
            throw new LlmException(providerName, 200, false, "Malformed Anthropic JSON response", ex);
        }
        if (parsed == null) {
            throw new LlmException(providerName, 200, false, "Empty Anthropic response");
        }
        StringBuilder text = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        List<LlmToolCall> toolCalls = new ArrayList<>();
        if (parsed.content() != null) {
            for (AnthropicContentBlock block : parsed.content()) {
                if (block == null || block.type() == null) {
                    continue;
                }
                switch (block.type()) {
                    case "text" -> {
                        if (block.text() != null) {
                            if (!text.isEmpty()) {
                                text.append("\n");
                            }
                            text.append(block.text());
                        }
                    }
                    case "thinking" -> {
                        if (block.thinking() != null) {
                            if (!thinking.isEmpty()) {
                                thinking.append("\n");
                            }
                            thinking.append(block.thinking());
                        }
                    }
                    case "tool_use" -> {
                        if (block.name() != null) {
                            String id = (block.id() == null || block.id().isBlank())
                                    ? "toolu_" + toolCalls.size()
                                    : block.id();
                            toolCalls.add(new LlmToolCall(id, block.name(), block.input(), null));
                        }
                    }
                    default -> {
                        // Ignore unknown block types safely.
                    }
                }
            }
        }

        AnthropicUsage u = parsed.usage();
        LlmUsage usage = u == null
                ? LlmUsage.ZERO
                : new LlmUsage(
                        u.inputTokens() == null ? 0 : u.inputTokens(),
                        u.outputTokens() == null ? 0 : u.outputTokens(),
                        u.cacheCreationInputTokens() == null ? 0 : u.cacheCreationInputTokens(),
                        u.cacheReadInputTokens() == null ? 0 : u.cacheReadInputTokens(),
                        null,
                        null,
                        0);

        return new LlmResponse(
                parsed.id(),
                parsed.model(),
                text.isEmpty() ? null : text.toString(),
                thinking.isEmpty() ? null : thinking.toString(),
                List.of(),
                toolCalls,
                parsed.stopReason(),
                usage,
                latencyMs);
    }

    private static Map<String, Object> cacheControlObject(CacheTtl ttl) {
        Map<String, Object> cc = new LinkedHashMap<>();
        cc.put("type", "ephemeral");
        cc.put("ttl", ttl.yamlValue());
        return cc;
    }

    private static URI resolveEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Anthropic base-url must not be blank");
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/v1/messages")) {
            return URI.create(trimmed);
        }
        if (trimmed.endsWith("/v1")) {
            return URI.create(trimmed + "/messages");
        }
        return URI.create(trimmed + "/v1/messages");
    }

    private static String truncateError(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replace('\n', ' ').trim();
        return compact.length() <= 1200 ? compact : compact.substring(0, 1200) + "...";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AnthropicResponse(
            @JsonProperty("id") String id,
            @JsonProperty("model") String model,
            @JsonProperty("stop_reason") String stopReason,
            @JsonProperty("content") List<AnthropicContentBlock> content,
            @JsonProperty("usage") AnthropicUsage usage) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AnthropicContentBlock(
            @JsonProperty("type") String type,
            @JsonProperty("text") String text,
            @JsonProperty("thinking") String thinking,
            @JsonProperty("id") String id,
            @JsonProperty("name") String name,
            @JsonProperty("input") Map<String, Object> input) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AnthropicUsage(
            @JsonProperty("input_tokens") Integer inputTokens,
            @JsonProperty("output_tokens") Integer outputTokens,
            @JsonProperty("cache_creation_input_tokens") Integer cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") Integer cacheReadInputTokens) {}
}
