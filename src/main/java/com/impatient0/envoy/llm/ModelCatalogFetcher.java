package com.impatient0.envoy.llm;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Protocol-dispatched HTTP client for fetching provider model catalogs across
 * {@link LlmPreset.Protocol#OPENAI_COMPLETIONS}, {@link LlmPreset.Protocol#GOOGLE_GEMINI},
 * and {@link LlmPreset.Protocol#ANTHROPIC_MESSAGES} (ADR 0019 §3).
 */
public class ModelCatalogFetcher {

    private static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    private static final List<String> ANTHROPIC_INPUT_MODALITIES = List.of("text", "image");
    private static final List<String> ANTHROPIC_OUTPUT_MODALITIES = List.of("text");

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final ModelCatalogProperties properties;

    public ModelCatalogFetcher(
            HttpClient httpClient, JsonMapper jsonMapper, ModelCatalogProperties properties) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    /**
     * Returns whether a configured provider has enough configuration to query its model catalog.
     * Providers without an API key are skipped except {@link LlmPreset#OPENROUTER}, whose
     * {@code /models} endpoint is public (ADR 0019 §3).
     */
    public static boolean isEligible(LlmProperties.ProviderConfig config) {
        if (config == null || config.getPreset() == null) {
            return false;
        }
        if (config.getBaseUrl() == null || config.getBaseUrl().isBlank()) {
            return false;
        }
        return switch (config.getPreset().protocol()) {
            case OPENAI_COMPLETIONS ->
                config.getPreset() == LlmPreset.OPENROUTER || hasNonBlank(config.getApiKey());
            case GOOGLE_GEMINI, ANTHROPIC_MESSAGES -> hasNonBlank(config.getApiKey());
        };
    }

    public List<FetchedModel> fetch(String providerName, LlmProperties.ProviderConfig config)
            throws InterruptedException {
        if (providerName == null || providerName.isBlank()) {
            throw new IllegalArgumentException("providerName must not be blank");
        }
        Objects.requireNonNull(config, "config must not be null");
        LlmPreset preset = config.getPreset();
        if (preset == null) {
            throw new ModelCatalogFetchException(
                    "No preset configured for LLM provider '" + providerName + "'");
        }
        if (!isEligible(config)) {
            throw new ModelCatalogFetchException(
                    "Provider '" + providerName + "' is not configured for model catalog fetch");
        }
        return switch (preset.protocol()) {
            case OPENAI_COMPLETIONS -> fetchOpenAiCompletions(providerName, config);
            case GOOGLE_GEMINI -> fetchGoogleGemini(providerName, config);
            case ANTHROPIC_MESSAGES -> fetchAnthropicMessages(providerName, config);
        };
    }

    private List<FetchedModel> fetchOpenAiCompletions(
            String providerName, LlmProperties.ProviderConfig config) throws InterruptedException {
        URI uri = resolveOpenAiModelsUri(config.getBaseUrl());
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(properties.fetchTimeout())
                .header("Accept", "application/json")
                .GET();
        if (hasNonBlank(config.getApiKey())) {
            builder.header("Authorization", "Bearer " + config.getApiKey().trim());
        }
        if (config.getPreset() == LlmPreset.OPENROUTER) {
            if (hasNonBlank(config.getAppReferer())) {
                builder.header("HTTP-Referer", config.getAppReferer().trim());
            }
            if (hasNonBlank(config.getAppTitle())) {
                builder.header("X-Title", config.getAppTitle().trim());
            }
        }

        JsonNode root = executeGetJson(providerName, builder.build());
        JsonNode data = root.get("data");
        if (data == null || !data.isArray()) {
            throw new ModelCatalogFetchException(
                    "Provider '" + providerName + "' returned unexpected /models payload without 'data' array");
        }

        Map<String, FetchedModel> byId = new LinkedHashMap<>();
        for (JsonNode item : data) {
            if (!item.isObject()) {
                continue;
            }
            String modelId = textOrNull(item, "id");
            if (modelId == null) {
                continue;
            }
            String displayName = textOrNull(item, "name");
            Integer contextLength = positiveIntOrNull(item, "context_length");

            JsonNode arch = item.get("architecture");
            List<String> inputModalities =
                    (arch != null && arch.isObject()) ? stringArrayOrNull(arch.get("input_modalities")) : null;
            List<String> outputModalities =
                    (arch != null && arch.isObject()) ? stringArrayOrNull(arch.get("output_modalities")) : null;

            JsonNode pricing = item.get("pricing");
            Double promptPrice =
                    (pricing != null && pricing.isObject()) ? parsePricePerMillion(pricing.get("prompt")) : null;
            Double completionPrice =
                    (pricing != null && pricing.isObject()) ? parsePricePerMillion(pricing.get("completion")) : null;

            byId.putIfAbsent(
                    modelId,
                    new FetchedModel(
                            modelId,
                            displayName,
                            contextLength,
                            inputModalities,
                            outputModalities,
                            promptPrice,
                            completionPrice));
        }
        return List.copyOf(byId.values());
    }

    private List<FetchedModel> fetchGoogleGemini(
            String providerName, LlmProperties.ProviderConfig config) throws InterruptedException {
        String base = stripTrailingSlashes(config.getBaseUrl().trim());
        // Gracefully strip legacy OpenAI-compat /openai suffix (matching GoogleGeminiLlmClient).
        if (base.endsWith("/openai")) {
            base = stripTrailingSlashes(base.substring(0, base.length() - "/openai".length()));
        }
        String modelsBase = base.endsWith("/models") ? base : base + "/models";
        String apiKey = config.getApiKey().trim();

        Map<String, FetchedModel> byId = new LinkedHashMap<>();
        Set<String> seenTokens = new HashSet<>();
        String pageToken = null;

        for (int page = 0; page < properties.maxPages(); page++) {
            String url = modelsBase + "?pageSize=1000"
                    + (pageToken != null ? "&pageToken=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8) : "");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(properties.fetchTimeout())
                    .header("Accept", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .GET()
                    .build();

            JsonNode root = executeGetJson(providerName, request);
            if (!root.isObject()) {
                throw new ModelCatalogFetchException(
                        "Provider '" + providerName + "' returned non-object JSON payload");
            }
            JsonNode modelsNode = root.get("models");
            if (modelsNode != null && !modelsNode.isNull()) {
                if (!modelsNode.isArray()) {
                    throw new ModelCatalogFetchException(
                            "Provider '" + providerName + "' returned non-array 'models' field");
                }
                for (JsonNode item : modelsNode) {
                    if (!item.isObject() || !supportsGenerateContent(item.get("supportedGenerationMethods"))) {
                        continue;
                    }
                    String rawName = textOrNull(item, "name");
                    if (rawName == null) {
                        continue;
                    }
                    String modelId = rawName.startsWith("models/")
                            ? rawName.substring("models/".length()).trim()
                            : rawName;
                    if (modelId.isEmpty()) {
                        continue;
                    }
                    String displayName = textOrNull(item, "displayName");
                    Integer contextLength = positiveIntOrNull(item, "inputTokenLimit");
                    byId.putIfAbsent(
                            modelId,
                            new FetchedModel(modelId, displayName, contextLength, null, null, null, null));
                }
            }

            String nextToken = textOrNull(root, "nextPageToken");
            if (nextToken == null || !seenTokens.add(nextToken)) {
                break;
            }
            pageToken = nextToken;
        }
        return List.copyOf(byId.values());
    }

    private List<FetchedModel> fetchAnthropicMessages(
            String providerName, LlmProperties.ProviderConfig config) throws InterruptedException {
        String modelsBase = resolveAnthropicModelsBase(config.getBaseUrl());
        String apiKey = config.getApiKey().trim();
        String apiVersion = hasNonBlank(config.getAnthropicVersion())
                ? config.getAnthropicVersion().trim()
                : DEFAULT_ANTHROPIC_VERSION;

        Map<String, FetchedModel> byId = new LinkedHashMap<>();
        Set<String> seenAfterIds = new HashSet<>();
        String afterId = null;

        for (int page = 0; page < properties.maxPages(); page++) {
            String url = modelsBase + "?limit=1000"
                    + (afterId != null ? "&after_id=" + URLEncoder.encode(afterId, StandardCharsets.UTF_8) : "");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(properties.fetchTimeout())
                    .header("Accept", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", apiVersion)
                    .GET()
                    .build();

            JsonNode root = executeGetJson(providerName, request);
            JsonNode data = root.get("data");
            if (data == null || !data.isArray()) {
                throw new ModelCatalogFetchException(
                        "Provider '" + providerName + "' returned unexpected /v1/models payload without 'data' array");
            }
            for (JsonNode item : data) {
                if (!item.isObject()) {
                    continue;
                }
                String modelId = textOrNull(item, "id");
                if (modelId == null) {
                    continue;
                }
                String displayName = textOrNull(item, "display_name");
                Integer contextLength = positiveIntOrNull(item, "max_input_tokens");
                // ADR 0019 §3: native Anthropic Messages supports text + image input (no audio).
                byId.putIfAbsent(
                        modelId,
                        new FetchedModel(
                                modelId,
                                displayName,
                                contextLength,
                                ANTHROPIC_INPUT_MODALITIES,
                                ANTHROPIC_OUTPUT_MODALITIES,
                                null,
                                null));
            }

            boolean hasMore = root.path("has_more").asBoolean(false);
            String lastId = textOrNull(root, "last_id");
            if (!hasMore || lastId == null || !seenAfterIds.add(lastId)) {
                break;
            }
            afterId = lastId;
        }
        return List.copyOf(byId.values());
    }

    private JsonNode executeGetJson(String providerName, HttpRequest request) throws InterruptedException {
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new ModelCatalogFetchException(
                    "Transport error fetching models from '" + providerName + "': " + ex.getMessage(), ex);
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new ModelCatalogFetchException(
                    "Provider '" + providerName + "' returned HTTP " + status + ": " + truncateError(response.body()));
        }
        try {
            return jsonMapper.readTree(response.body());
        } catch (JacksonException ex) {
            throw new ModelCatalogFetchException(
                    "Invalid JSON from provider '" + providerName + "': " + ex.getMessage(), ex);
        }
    }

    private static URI resolveOpenAiModelsUri(String baseUrl) {
        String trimmed = stripTrailingSlashes(baseUrl.trim());
        if (trimmed.endsWith("/models")) {
            return URI.create(trimmed);
        }
        return URI.create(trimmed + "/models");
    }

    private static String resolveAnthropicModelsBase(String baseUrl) {
        String trimmed = stripTrailingSlashes(baseUrl.trim());
        if (trimmed.endsWith("/v1/models")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/models";
        }
        return trimmed + "/v1/models";
    }

    private static boolean supportsGenerateContent(JsonNode methodsNode) {
        if (methodsNode == null || !methodsNode.isArray()) {
            return false;
        }
        for (JsonNode method : methodsNode) {
            if (method.isString() && "generateContent".equals(method.asString().trim())) {
                return true;
            }
        }
        return false;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isString()) {
            return null;
        }
        String value = child.asString().trim();
        return value.isEmpty() ? null : value;
    }

    private static Integer positiveIntOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isNumber()) {
            return null;
        }
        int val = child.asInt(-1);
        return val > 0 ? val : null;
    }

    private static List<String> stringArrayOrNull(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray() || arrayNode.isEmpty()) {
            return null;
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (JsonNode elem : arrayNode) {
            if (elem.isString()) {
                String value = elem.asString().trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty()) {
                    normalized.add(value);
                }
            }
        }
        return normalized.isEmpty() ? null : List.copyOf(normalized);
    }

    private static Double parsePricePerMillion(JsonNode priceNode) {
        if (priceNode == null || priceNode.isNull()) {
            return null;
        }
        String raw;
        if (priceNode.isString()) {
            raw = priceNode.asString().trim();
        } else if (priceNode.isNumber()) {
            raw = priceNode.decimalValue().toPlainString();
        } else {
            return null;
        }
        if (raw.isEmpty()) {
            return null;
        }
        try {
            BigDecimal perToken = new BigDecimal(raw);
            if (perToken.compareTo(BigDecimal.ZERO) < 0) {
                return null;
            }
            return perToken.multiply(ONE_MILLION).doubleValue();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static List<String> normalizeModalities(List<String> modalities) {
        if (modalities == null || modalities.isEmpty()) {
            return null;
        }
        List<String> normalized = new ArrayList<>(modalities.size());
        for (String m : modalities) {
            if (m != null && !m.isBlank()) {
                normalized.add(m.trim().toLowerCase(Locale.ROOT));
            }
        }
        return normalized.isEmpty() ? null : List.copyOf(normalized);
    }

    private static boolean hasNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String truncateError(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replace('\n', ' ').replace('\r', ' ').trim();
        return compact.length() <= 500 ? compact : compact.substring(0, 500) + "...";
    }

    public record FetchedModel(
            String modelId,
            String displayName,
            Integer contextLength,
            List<String> inputModalities,
            List<String> outputModalities,
            Double promptPricePerMillion,
            Double completionPricePerMillion) {

        public FetchedModel {
            inputModalities = normalizeModalities(inputModalities);
            outputModalities = normalizeModalities(outputModalities);
        }
    }

    public static class ModelCatalogFetchException extends RuntimeException {

        public ModelCatalogFetchException(String message) {
            super(message);
        }

        public ModelCatalogFetchException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
