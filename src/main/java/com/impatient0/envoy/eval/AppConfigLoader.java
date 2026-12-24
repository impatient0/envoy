package com.impatient0.envoy.eval;

import com.impatient0.envoy.llm.LlmConfiguration;
import com.impatient0.envoy.llm.LlmPreset;
import com.impatient0.envoy.llm.LlmProperties;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.llm.OpenRouterProviderRouting;
import com.impatient0.envoy.policy.DurationParser;
import com.impatient0.envoy.runner.RunnerProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Loads {@link LlmProperties}, {@link RunnerProperties}, and {@link LlmRouter} directly from
 * {@code application.yaml} (or {@code --app-config}) with {@code ${VAR:default}} interpolation
 * without starting a Spring Boot container (ADR 0003 §2).
 */
public final class AppConfigLoader {

    private static final String DEFAULT_APP_CONFIG_RESOURCE = "application.yaml";
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    private AppConfigLoader() {}

    public record AlignmentEvalDefaults(String peerModel, String judgeModel) {

        public AlignmentEvalDefaults {
            peerModel = (peerModel == null || peerModel.isBlank()) ? null : peerModel.strip();
            judgeModel = (judgeModel == null || judgeModel.isBlank()) ? null : judgeModel.strip();
        }
    }

    public record LoadedAppConfig(
            LlmProperties llmProperties,
            RunnerProperties runnerProperties,
            AlignmentEvalDefaults alignmentEval) {}

    public static LoadedAppConfig load(Path overridePath) throws IOException {
        return load(overridePath, System::getenv);
    }

    public static LoadedAppConfig load(Path overridePath, Function<String, String> envLookup) throws IOException {
        Objects.requireNonNull(envLookup, "envLookup must not be null");
        String rawYaml;
        if (overridePath != null) {
            if (!Files.exists(overridePath) || !Files.isRegularFile(overridePath)) {
                throw new IllegalArgumentException(
                        "Application config file not found: " + overridePath.toAbsolutePath());
            }
            rawYaml = Files.readString(overridePath, StandardCharsets.UTF_8);
        } else {
            ClassPathResource resource = new ClassPathResource(DEFAULT_APP_CONFIG_RESOURCE);
            if (!resource.exists()) {
                throw new IllegalStateException("Missing classpath resource: " + DEFAULT_APP_CONFIG_RESOURCE);
            }
            try (InputStream in = resource.getInputStream()) {
                rawYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        YAMLMapper yamlMapper = YAMLMapper.builder().build();
        JsonNode root;
        try {
            root = yamlMapper.readTree(rawYaml);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Invalid application YAML: " + ex.getOriginalMessage(), ex);
        }
        if (root == null || root.isMissingNode() || root.isNull()) {
            return new LoadedAppConfig(
                    new LlmProperties(), new RunnerProperties(), new AlignmentEvalDefaults(null, null));
        }

        JsonNode envoyNode = root.path("envoy");
        LlmProperties llmProperties = parseLlmProperties(envoyNode.path("llm"), envLookup);
        RunnerProperties runnerProperties = parseRunnerProperties(envoyNode.path("runner"), envLookup);
        AlignmentEvalDefaults alignmentEval = parseAlignmentEvalDefaults(
                envoyNode.path("eval").path("alignment"), envLookup);
        return new LoadedAppConfig(llmProperties, runnerProperties, alignmentEval);
    }

    public static LlmRouter createLlmRouter(LlmProperties properties) {
        return LlmConfiguration.createLlmRouter(properties);
    }

    private static LlmProperties parseLlmProperties(JsonNode llmNode, Function<String, String> envLookup) {
        LlmProperties props = new LlmProperties();
        if (llmNode == null || llmNode.isMissingNode() || llmNode.isNull()) {
            return props;
        }
        String defaultProvider = readString(llmNode, "default-provider", envLookup);
        if (defaultProvider != null && !defaultProvider.isBlank()) {
            props.setDefaultProvider(defaultProvider.strip());
        }
        String connectTimeout = readString(llmNode, "connect-timeout", envLookup);
        if (connectTimeout != null && !connectTimeout.isBlank()) {
            props.setConnectTimeout(DurationParser.parsePositive(connectTimeout, "envoy.llm.connect-timeout"));
        }
        String requestTimeout = readString(llmNode, "request-timeout", envLookup);
        if (requestTimeout != null && !requestTimeout.isBlank()) {
            props.setRequestTimeout(DurationParser.parsePositive(requestTimeout, "envoy.llm.request-timeout"));
        }

        JsonNode providersNode = llmNode.path("providers");
        if (providersNode.isObject()) {
            Map<String, LlmProperties.ProviderConfig> providers = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : providersNode.properties()) {
                providers.put(entry.getKey(), parseProviderConfig(entry.getValue(), envLookup));
            }
            props.setProviders(providers);
        }

        JsonNode routesNode = llmNode.path("model-routes");
        if (routesNode.isObject()) {
            Map<String, LlmProperties.ModelRouteConfig> routes = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : routesNode.properties()) {
                String normalizedKey = unescapeSpringMapKey(entry.getKey());
                routes.put(normalizedKey, parseModelRouteConfig(entry.getValue(), envLookup));
            }
            props.setModelRoutes(routes);
        }
        return props;
    }

    private static LlmProperties.ProviderConfig parseProviderConfig(
            JsonNode node, Function<String, String> envLookup) {
        LlmProperties.ProviderConfig cfg = new LlmProperties.ProviderConfig();
        String preset = readString(node, "preset", envLookup);
        if (preset != null && !preset.isBlank()) {
            cfg.setPreset(LlmPreset.fromString(preset));
        }
        String baseUrl = readString(node, "base-url", envLookup);
        if (baseUrl != null) {
            cfg.setBaseUrl(baseUrl.strip());
        }
        String apiKey = readString(node, "api-key", envLookup);
        if (apiKey != null) {
            cfg.setApiKey(apiKey.strip());
        }
        String anthropicVersion = readString(node, "anthropic-version", envLookup);
        if (anthropicVersion != null && !anthropicVersion.isBlank()) {
            cfg.setAnthropicVersion(anthropicVersion.strip());
        }
        Integer maxTokens = readInt(node, "max-tokens", envLookup);
        if (maxTokens != null) {
            cfg.setMaxTokens(maxTokens);
        }
        String appReferer = readString(node, "app-referer", envLookup);
        if (appReferer != null) {
            cfg.setAppReferer(appReferer.strip());
        }
        String appTitle = readString(node, "app-title", envLookup);
        if (appTitle != null) {
            cfg.setAppTitle(appTitle.strip());
        }
        JsonNode routingNode = node.path("openrouter-provider");
        if (routingNode.isObject()) {
            cfg.setOpenrouterProvider(parseOpenRouterRouting(routingNode, envLookup));
        }
        return cfg;
    }

    private static LlmProperties.ModelRouteConfig parseModelRouteConfig(
            JsonNode node, Function<String, String> envLookup) {
        LlmProperties.ModelRouteConfig cfg = new LlmProperties.ModelRouteConfig();
        String provider = readString(node, "provider", envLookup);
        if (provider != null && !provider.isBlank()) {
            cfg.setProvider(provider.strip());
        }
        String targetModel = readString(node, "target-model", envLookup);
        if (targetModel != null && !targetModel.isBlank()) {
            cfg.setTargetModel(targetModel.strip());
        }
        Boolean supportsVision = readBoolean(node, "supports-vision", envLookup);
        if (supportsVision != null) {
            cfg.setSupportsVision(supportsVision);
        }
        JsonNode routingNode = node.path("openrouter-provider");
        if (routingNode.isObject()) {
            cfg.setOpenrouterProvider(parseOpenRouterRouting(routingNode, envLookup));
        }
        return cfg;
    }

    private static OpenRouterProviderRouting parseOpenRouterRouting(
            JsonNode node, Function<String, String> envLookup) {
        List<String> order = readStringList(node.path("order"), envLookup);
        List<String> only = readStringList(node.path("only"), envLookup);
        List<String> ignore = readStringList(node.path("ignore"), envLookup);
        Boolean allowFallbacks = readBoolean(node, "allow-fallbacks", envLookup);
        String sort = readString(node, "sort", envLookup);
        String dataCollection = readString(node, "data-collection", envLookup);
        Boolean zdr = readBoolean(node, "zdr", envLookup);
        return new OpenRouterProviderRouting(order, only, ignore, allowFallbacks, sort, dataCollection, zdr);
    }

    private static RunnerProperties parseRunnerProperties(JsonNode runnerNode, Function<String, String> envLookup) {
        RunnerProperties props = new RunnerProperties();
        if (runnerNode == null || runnerNode.isMissingNode() || runnerNode.isNull()) {
            return props;
        }
        String ownerProfilePath = readString(runnerNode, "owner-profile-path", envLookup);
        if (ownerProfilePath != null) {
            props.setOwnerProfilePath(ownerProfilePath.strip());
        }
        String timezone = readString(runnerNode, "timezone", envLookup);
        if (timezone != null && !timezone.isBlank()) {
            props.setTimezone(timezone.strip());
        }
        Integer maxInit = readInt(runnerNode, "max-initial-history-messages", envLookup);
        if (maxInit != null) {
            props.setMaxInitialHistoryMessages(maxInit);
        }
        Integer maxTurns = readInt(runnerNode, "max-session-turns", envLookup);
        if (maxTurns != null) {
            props.setMaxSessionTurns(maxTurns);
        }
        Integer maxRounds = readInt(runnerNode, "max-tool-rounds", envLookup);
        if (maxRounds != null) {
            props.setMaxToolRounds(maxRounds);
        }
        return props;
    }

    private static AlignmentEvalDefaults parseAlignmentEvalDefaults(
            JsonNode alignmentNode, Function<String, String> envLookup) {
        if (alignmentNode == null || alignmentNode.isMissingNode() || alignmentNode.isNull()) {
            return new AlignmentEvalDefaults(null, null);
        }
        String peerModel = readString(alignmentNode, "peer-model", envLookup);
        String judgeModel = readString(alignmentNode, "judge-model", envLookup);
        return new AlignmentEvalDefaults(peerModel, judgeModel);
    }

    private static String unescapeSpringMapKey(String key) {
        if (key != null && key.length() >= 2 && key.startsWith("[") && key.endsWith("]")) {
            return key.substring(1, key.length() - 1);
        }
        return key;
    }

    private static String readString(JsonNode parent, String field, Function<String, String> envLookup) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        String raw = node.isString() ? node.asString() : node.toString();
        return resolvePlaceholders(raw, envLookup);
    }

    private static Integer readInt(JsonNode parent, String field, Function<String, String> envLookup) {
        String str = readString(parent, field, envLookup);
        if (str == null || str.isBlank()) {
            return null;
        }
        return Integer.parseInt(str.strip());
    }

    private static Boolean readBoolean(JsonNode parent, String field, Function<String, String> envLookup) {
        String str = readString(parent, field, envLookup);
        if (str == null || str.isBlank()) {
            return null;
        }
        return Boolean.parseBoolean(str.strip());
    }

    private static List<String> readStringList(JsonNode arrayNode, Function<String, String> envLookup) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            if (item != null && !item.isNull()) {
                String resolved = resolvePlaceholders(item.isString() ? item.asString() : item.toString(), envLookup);
                if (resolved != null && !resolved.isBlank()) {
                    result.add(resolved.strip());
                }
            }
        }
        return List.copyOf(result);
    }

    static String resolvePlaceholders(String input, Function<String, String> envLookup) {
        if (input == null || !input.contains("${")) {
            return input;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String expr = matcher.group(1);
            int colonIdx = expr.indexOf(':');
            String varName = colonIdx >= 0 ? expr.substring(0, colonIdx) : expr;
            String fallback = colonIdx >= 0 ? expr.substring(colonIdx + 1) : null;
            String value = envLookup.apply(varName);
            if (value == null) {
                value = fallback != null ? fallback : "";
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
