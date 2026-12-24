package com.impatient0.envoy.eval;

import com.impatient0.envoy.eval.HistoricalReplayEvaluator.EvalConfig;
import com.impatient0.envoy.eval.HistoricalReplayEvaluator.StyleProfileSource;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ReplayDataset;
import com.impatient0.envoy.llm.LlmConfiguration;
import com.impatient0.envoy.llm.LlmException;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyValidationException;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.DialogToolCatalog;
import com.impatient0.envoy.runner.PromptAssembler;
import com.impatient0.envoy.runner.PromptResourceLoader;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone CLI entry point for {@link HistoricalReplayEvaluator} (ADR 0003 §2).
 * Excluded from Spring Boot component scanning so normal {@code EnvoyApplication} boot never touches it.
 */
public final class ReplayEvalCli {

    private static final String DEFAULT_POLICIES_PATH = "config/policies.yaml";
    private static final String DEFAULT_TIMEZONE = "+03:00";
    private static final int DEFAULT_WINDOWS = 3;
    private static final int DEFAULT_TURNS_PER_WINDOW = 6;
    private static final int DEFAULT_SESSION_GAP_MIN = 60;
    private static final long DEFAULT_SEED = 42L;

    private static final Set<String> KNOWN_VALUE_FLAGS = Set.of(
            "--db",
            "--envoy-db",
            "--style-profile-json",
            "--policies",
            "--app-config",
            "--timezone",
            "--chat-id",
            "--tag",
            "--model",
            "--reasoning-effort",
            "--windows",
            "--turns-per-window",
            "--session-gap-min",
            "--seed",
            "--prompt-variant",
            "--compare",
            "--diff",
            "--format",
            "--out");

    private ReplayEvalCli() {}

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System::getenv);
    }

    static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> envLookup) {
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");
        Objects.requireNonNull(envLookup, "envLookup must not be null");

        ParsedArgs parsed;
        try {
            parsed = parseArgs(args == null ? new String[0] : args);
        } catch (CliUsageException ex) {
            err.println("Error: " + ex.getMessage());
            err.println();
            printUsage(err);
            return 2;
        }

        if (parsed.help()) {
            printUsage(out);
            return 0;
        }

        try {
            // ADR 0003 §1: reuse LlmConfiguration's deterministic LinkedHashMap-order JsonMapper.
            JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();

            if (!parsed.diffPaths().isEmpty()) {
                List<ReplayReport> reports = new ArrayList<>(parsed.diffPaths().size());
                List<String> labels = new ArrayList<>(parsed.diffPaths().size());
                for (Path p : parsed.diffPaths()) {
                    if (!Files.exists(p) || !Files.isRegularFile(p)) {
                        throw new IllegalArgumentException("ReplayReport JSON file not found: " + p.toAbsolutePath());
                    }
                    String raw = Files.readString(p, StandardCharsets.UTF_8);
                    try {
                        reports.add(jsonMapper.readValue(raw, ReplayReport.class));
                    } catch (JacksonException ex) {
                        throw new IllegalArgumentException(
                                "Invalid ReplayReport JSON (" + p + "): " + ex.getOriginalMessage(), ex);
                    }
                    labels.add(p.getFileName() == null ? p.toString() : p.getFileName().toString());
                }
                writeComparisonOutput(parsed.format(), parsed.outPath(), reports, labels, jsonMapper, out);
                return 0;
            }

            ZoneId zoneId = ZoneId.of(parsed.timezone());

            AppConfigLoader.LoadedAppConfig appConfig = AppConfigLoader.load(parsed.appConfigPath(), envLookup);
            PolicyLoader policyLoader = new PolicyLoader();
            String rawPoliciesYaml = Files.readString(parsed.policiesPath(), StandardCharsets.UTF_8);
            PolicyCatalog baselineCatalog = policyLoader.loadYaml(rawPoliciesYaml);
            DialogToolCatalog toolCatalog = DialogToolCatalog.loadDefault();
            LlmRouter llmRouter = AppConfigLoader.createLlmRouter(appConfig.llmProperties());

            StyleProfileSource styleProfileSource = loadStyleProfileSource(parsed.styleProfilePath(), jsonMapper);
            ReplayMessagesDbReader dbReader = new ReplayMessagesDbReader(jsonMapper);
            ReplayDataset dataset = dbReader.load(
                    parsed.dbPath(),
                    parsed.envoyDbPath(),
                    new Filter(parsed.chatIds(), parsed.tag()));
            PromptResourceLoader promptResources =
                    PromptResourceLoader.loadFromConfig(appConfig.runnerProperties().getOwnerProfilePath());
            if (dataset.ownerProfileOverride() != null) {
                promptResources = promptResources.withSqliteOwnerProfileOverride(dataset.ownerProfileOverride());
            }
            PolicyCatalog catalog = CompositePolicyCatalogProvider.composeOffline(
                    baselineCatalog,
                    policyLoader.parseYamlTree(rawPoliciesYaml),
                    dataset.policyOverrides(),
                    Map.of(),
                    dataset.styleLibraryProfiles().keySet(),
                    policyLoader,
                    jsonMapper);

            HistoricalReplayEvaluator evaluator = new HistoricalReplayEvaluator(
                    catalog,
                    toolCatalog,
                    new PromptAssembler(),
                    promptResources,
                    llmRouter,
                    appConfig.runnerProperties(),
                    jsonMapper);

            PromptFormatVariant effectiveVariant = parsed.promptVariant() == null
                    ? PromptFormatVariant.BASELINE
                    : parsed.promptVariant();
            EvalConfig baseEvalConfig = new EvalConfig(
                    zoneId,
                    parsed.windows(),
                    parsed.turnsPerWindow(),
                    parsed.sessionGapMin(),
                    parsed.seed(),
                    parsed.modelOverride(),
                    parsed.reasoningEffortOverride(),
                    parsed.dryRunPrompts(),
                    styleProfileSource,
                    parsed.dbPath().toString(),
                    parsed.envoyDbPath() == null ? null : parsed.envoyDbPath().toString(),
                    parsed.styleProfilePath() == null ? null : parsed.styleProfilePath().toString(),
                    parsed.policiesPath().toString(),
                    effectiveVariant);

            if (!parsed.compareVariants().isEmpty()) {
                List<ReplayReport> reports = new ArrayList<>(parsed.compareVariants().size());
                List<String> labels = new ArrayList<>(parsed.compareVariants().size());
                for (PromptFormatVariant variant : parsed.compareVariants()) {
                    reports.add(evaluator.evaluate(dataset, baseEvalConfig.withPromptVariant(variant)));
                    labels.add(variant.id());
                }
                writeComparisonOutput(parsed.format(), parsed.outPath(), reports, labels, jsonMapper, out);
                return 0;
            }

            ReplayReport report = evaluator.evaluate(dataset, baseEvalConfig);
            if (parsed.format() == OutputFormat.HTML) {
                ReplayDiffHtmlRenderer.renderDirectory(
                        parsed.outPath(), List.of(report), List.of(effectiveVariant.id()), jsonMapper);
                return 0;
            }
            String rendered = parsed.format() == OutputFormat.JSON
                    ? report.formatJson(jsonMapper) + System.lineSeparator()
                    : report.formatMarkdown();

            writeTextOutput(parsed.outPath(), rendered, out);
            return 0;
        } catch (PolicyValidationException
                | LlmException
                | IllegalArgumentException
                | IllegalStateException
                | DateTimeException
                | SQLException
                | IOException ex) {
            err.println("Replay evaluation failed: " + ex.getMessage());
            return 1;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            err.println("Replay evaluation interrupted: " + ex.getMessage());
            return 1;
        }
    }

    static StyleProfileSource loadStyleProfileSource(Path styleProfilePath, JsonMapper jsonMapper) throws IOException {
        if (styleProfilePath == null) {
            return StyleProfileSource.empty();
        }
        if (!Files.exists(styleProfilePath) || !Files.isRegularFile(styleProfilePath)) {
            throw new IllegalArgumentException(
                    "Style profile JSON file not found: " + styleProfilePath.toAbsolutePath());
        }
        String raw = Files.readString(styleProfilePath, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = jsonMapper.readTree(raw);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Invalid style profile JSON (" + styleProfilePath + "): " + ex.getOriginalMessage(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException(
                    "Style profile JSON must be a JSON object: " + styleProfilePath);
        }

        if (isPerChatStyleMap(root)) {
            Map<Long, StyleProfile> byChat = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                long chatId = Long.parseLong(entry.getKey().strip());
                StyleProfile profile = treeToStyleProfile(entry.getValue(), jsonMapper, styleProfilePath);
                byChat.put(chatId, profile);
            }
            return StyleProfileSource.perChat(byChat);
        }

        JsonNode targetNode = root.has("style_profile") && root.get("style_profile").isObject()
                ? root.get("style_profile")
                : root;
        return StyleProfileSource.single(treeToStyleProfile(targetNode, jsonMapper, styleProfilePath));
    }

    private static boolean isPerChatStyleMap(JsonNode root) {
        if (root.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            if (!entry.getValue().isObject()) {
                return false;
            }
            try {
                Long.parseLong(entry.getKey().strip());
            } catch (NumberFormatException ex) {
                return false;
            }
        }
        return true;
    }

    private static StyleProfile treeToStyleProfile(JsonNode node, JsonMapper jsonMapper, Path source) {
        try {
            return jsonMapper.treeToValue(node, StyleProfile.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Malformed StyleProfile JSON in " + source + ": " + ex.getOriginalMessage(), ex);
        }
    }

    private static ParsedArgs parseArgs(String[] args) throws CliUsageException {
        boolean help = false;
        Path dbPath = null;
        Path envoyDbPath = null;
        Path styleProfilePath = null;
        Path policiesPath = Path.of(DEFAULT_POLICIES_PATH);
        Path appConfigPath = null;
        String timezone = DEFAULT_TIMEZONE;
        Set<Long> chatIds = new LinkedHashSet<>();
        String tag = null;
        String modelOverride = null;
        ReasoningEffort reasoningEffortOverride = null;
        int windows = DEFAULT_WINDOWS;
        int turnsPerWindow = DEFAULT_TURNS_PER_WINDOW;
        int sessionGapMin = DEFAULT_SESSION_GAP_MIN;
        long seed = DEFAULT_SEED;
        PromptFormatVariant promptVariant = null;
        List<PromptFormatVariant> compareVariants = new ArrayList<>();
        List<Path> diffPaths = new ArrayList<>();
        OutputFormat format = OutputFormat.MARKDOWN;
        Path outPath = null;
        boolean dryRunPrompts = false;

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            if (rawArg == null || rawArg.isBlank()) {
                continue;
            }
            if ("-h".equals(rawArg) || "--help".equals(rawArg)) {
                help = true;
                continue;
            }
            if ("--dry-run-prompts".equals(rawArg)) {
                dryRunPrompts = true;
                continue;
            }

            String flag;
            String inlineValue = null;
            int eq = rawArg.indexOf('=');
            if (eq > 0 && rawArg.startsWith("--")) {
                flag = rawArg.substring(0, eq);
                inlineValue = rawArg.substring(eq + 1);
            } else {
                flag = rawArg;
            }

            if (!KNOWN_VALUE_FLAGS.contains(flag)) {
                throw new CliUsageException("Unknown option: " + rawArg);
            }
            String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
            switch (flag) {
                case "--db" -> dbPath = Path.of(requireNonBlank(flag, val));
                case "--envoy-db" -> envoyDbPath = Path.of(requireNonBlank(flag, val));
                case "--style-profile-json" -> styleProfilePath = Path.of(requireNonBlank(flag, val));
                case "--policies" -> policiesPath = Path.of(requireNonBlank(flag, val));
                case "--app-config" -> appConfigPath = Path.of(requireNonBlank(flag, val));
                case "--timezone" -> timezone = requireNonBlank(flag, val);
                case "--chat-id" -> {
                    try {
                        chatIds.add(Long.parseLong(val.strip()));
                    } catch (NumberFormatException ex) {
                        throw new CliUsageException("Invalid --chat-id value: " + val);
                    }
                }
                case "--tag" -> tag = requireNonBlank(flag, val);
                case "--model" -> modelOverride = requireNonBlank(flag, val);
                case "--reasoning-effort" -> {
                    String trimmed = requireNonBlank(flag, val);
                    try {
                        reasoningEffortOverride = ReasoningEffort.fromYaml(trimmed);
                    } catch (IllegalArgumentException ex) {
                        throw new CliUsageException(
                                "Invalid --reasoning-effort value (expected none|low|medium|high|xhigh|max): " + val);
                    }
                }
                case "--windows" -> windows = parsePositiveInt(flag, val);
                case "--turns-per-window" -> turnsPerWindow = parsePositiveInt(flag, val);
                case "--session-gap-min" -> sessionGapMin = parsePositiveInt(flag, val);
                case "--seed" -> {
                    try {
                        seed = Long.parseLong(val.strip());
                    } catch (NumberFormatException ex) {
                        throw new CliUsageException("Invalid --seed value: " + val);
                    }
                }
                case "--prompt-variant" -> {
                    try {
                        promptVariant = PromptFormatVariant.parse(requireNonBlank(flag, val));
                    } catch (IllegalArgumentException ex) {
                        throw new CliUsageException(ex.getMessage());
                    }
                }
                case "--compare" -> {
                    for (String part : requireNonBlank(flag, val).split(",")) {
                        String trimmed = part.strip();
                        if (trimmed.isEmpty()) {
                            continue;
                        }
                        try {
                            compareVariants.add(PromptFormatVariant.parse(trimmed));
                        } catch (IllegalArgumentException ex) {
                            throw new CliUsageException(ex.getMessage());
                        }
                    }
                }
                case "--diff" -> {
                    for (String part : requireNonBlank(flag, val).split(",")) {
                        String trimmed = part.strip();
                        if (!trimmed.isEmpty()) {
                            diffPaths.add(Path.of(trimmed));
                        }
                    }
                }
                case "--format" -> format = OutputFormat.parse(val);
                case "--out" -> outPath = Path.of(requireNonBlank(flag, val));
                default -> throw new CliUsageException("Unknown option: " + rawArg);
            }
        }

        if (!help) {
            if (!diffPaths.isEmpty()) {
                if (diffPaths.size() < 2) {
                    throw new CliUsageException("--diff requires at least 2 ReplayReport JSON files");
                }
                if (!compareVariants.isEmpty() || promptVariant != null || dbPath != null) {
                    throw new CliUsageException("--diff cannot be combined with --db, --prompt-variant, or --compare");
                }
            } else {
                if (dbPath == null) {
                    throw new CliUsageException("--db <path> is required");
                }
                if (promptVariant != null && !compareVariants.isEmpty()) {
                    throw new CliUsageException("Cannot combine --prompt-variant with --compare");
                }
                if (!compareVariants.isEmpty() && compareVariants.size() < 2) {
                    throw new CliUsageException("--compare requires at least 2 comma-separated variants");
                }
            }
            if (format == OutputFormat.HTML && outPath == null) {
                throw new CliUsageException("--format html requires --out <dir>");
            }
        }

        return new ParsedArgs(
                help,
                dbPath,
                envoyDbPath,
                styleProfilePath,
                policiesPath,
                appConfigPath,
                timezone,
                chatIds,
                tag,
                modelOverride,
                reasoningEffortOverride,
                windows,
                turnsPerWindow,
                sessionGapMin,
                seed,
                promptVariant,
                List.copyOf(compareVariants),
                List.copyOf(diffPaths),
                format,
                outPath,
                dryRunPrompts);
    }

    private static void writeComparisonOutput(
            OutputFormat format,
            Path outPath,
            List<ReplayReport> reports,
            List<String> labels,
            JsonMapper jsonMapper,
            PrintStream out)
            throws IOException {
        if (format == OutputFormat.HTML) {
            ReplayDiffHtmlRenderer.renderDirectory(outPath, reports, labels, jsonMapper);
            return;
        }
        ReplayDiffReport diff = ReplayDiffReport.compare(reports, labels);
        String rendered = format == OutputFormat.JSON
                ? diff.formatJson(jsonMapper) + System.lineSeparator()
                : diff.formatMarkdown();
        writeTextOutput(outPath, rendered, out);
    }

    private static void writeTextOutput(Path outPath, String rendered, PrintStream out) throws IOException {
        if (outPath != null) {
            Path parent = outPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outPath, rendered, StandardCharsets.UTF_8);
        } else {
            out.print(rendered);
        }
    }

    private static String requireNonBlank(String flag, String val) throws CliUsageException {
        if (val == null || val.isBlank()) {
            throw new CliUsageException(flag + " must not be blank");
        }
        return val.strip();
    }

    private static String nextValue(String[] args, int index, String flag) throws CliUsageException {
        if (index >= args.length || args[index] == null) {
            throw new CliUsageException("Missing value for " + flag);
        }
        return args[index];
    }

    private static int parsePositiveInt(String flag, String raw) throws CliUsageException {
        int val;
        try {
            val = Integer.parseInt(raw.strip());
        } catch (NumberFormatException ex) {
            throw new CliUsageException("Invalid " + flag + " value: " + raw);
        }
        if (val <= 0) {
            throw new CliUsageException(flag + " must be >= 1");
        }
        return val;
    }

    private static void printUsage(PrintStream stream) {
        stream.println("""
                Usage: ReplayEvalCli --db <path> [options]
                       ReplayEvalCli --diff <report1.json> --diff <report2.json> [options]

                Options:
                  --db <path>                               Path to read-only tg-cadence messages.db (required unless --diff)
                  --envoy-db <path>                         Optional read-only Envoy envoy.db (chat_settings, policy_overrides, config_overrides, media_artifacts, chat_style_profiles, chat_pragmatics_profiles, sticker_visual_cache)
                  --style-profile-json <path>               Optional Cadence v1.7/v1.8 JSON StyleProfile exported from tg-cadence
                  --policies <path>                         Path to policies.yaml (default: config/policies.yaml)
                  --app-config <path>                       Optional override for application.yaml LLM routing
                  --timezone <zone>                         IANA zone or offset (default: +03:00)
                  --chat-id <long>                          Filter to chat_id (repeatable)
                  --tag <string>                            With --envoy-db, filter to contacts with tag; without --envoy-db, apply as eval profile tag
                  --model <string>                          Optional policy model override
                  --reasoning-effort <none|low|medium|high|xhigh|max> Optional policy reasoning-effort override
                  --windows <int>                           Max contiguous windows to sample (default: 3)
                  --turns-per-window <int>                  Turns per sampled window (default: 6)
                  --session-gap-min <int>                   Session gap threshold in minutes (default: 60)
                  --seed <long>                             Deterministic RNG seed (default: 42)
                  --prompt-variant <id>                     Prompt-format arm (baseline|flat_cold_start)
                  --compare <v1,v2,...>                     Run multiple prompt variants on identical windows and produce an A/B comparison
                  --diff <report.json>                      Offline A/B diff across 2+ saved ReplayReport JSON files (repeatable or comma-separated)
                  --format <markdown|json|html>             Output format (default: markdown; html requires --out <dir>)
                  --out <path>                              Output file path (or output directory for --format html)
                  --dry-run-prompts                         Build Block 1-4 prompts and window plan without LLM calls
                  -h, --help                                Show this help message""");
    }

    private enum OutputFormat {
        MARKDOWN,
        JSON,
        HTML;

        static OutputFormat parse(String raw) throws CliUsageException {
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "markdown", "md" -> MARKDOWN;
                case "json" -> JSON;
                case "html" -> HTML;
                default -> throw new CliUsageException(
                        "Invalid --format value (expected markdown|json|html): " + raw);
            };
        }
    }

    private record ParsedArgs(
            boolean help,
            Path dbPath,
            Path envoyDbPath,
            Path styleProfilePath,
            Path policiesPath,
            Path appConfigPath,
            String timezone,
            Set<Long> chatIds,
            String tag,
            String modelOverride,
            ReasoningEffort reasoningEffortOverride,
            int windows,
            int turnsPerWindow,
            int sessionGapMin,
            long seed,
            PromptFormatVariant promptVariant,
            List<PromptFormatVariant> compareVariants,
            List<Path> diffPaths,
            OutputFormat format,
            Path outPath,
            boolean dryRunPrompts) {}

    private static final class CliUsageException extends Exception {
        CliUsageException(String message) {
            super(message);
        }
    }
}
