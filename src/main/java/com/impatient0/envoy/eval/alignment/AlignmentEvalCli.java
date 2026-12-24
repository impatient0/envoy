package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.AppConfigLoader;
import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.AlignmentDiffReport;
import com.impatient0.envoy.eval.alignment.AlignmentEvalRunner.RunOptions;
import com.impatient0.envoy.llm.LlmConfiguration;
import com.impatient0.envoy.llm.LlmException;
import com.impatient0.envoy.llm.LlmRouter;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyValidationException;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.runner.DialogToolCatalog;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone sibling CLI entry point for Envoy's Closed-Loop Alignment Evaluation Suite (ADR 0023 §1, §5).
 * Excluded from Spring Boot component scanning; invoked via
 * {@code PropertiesLauncher -Dloader.main=com.impatient0.envoy.eval.alignment.AlignmentEvalCli}.
 *
 * <p>Exit codes: {@code 0} all scenarios pass (or {@code --dry-run} / {@code --diff} succeeds),
 * {@code 1} hard failure or pass rate below {@code --min-pass-rate}, {@code 2} CLI, schema, or runtime error.
 */
public final class AlignmentEvalCli {

    private static final String DEFAULT_SCENARIOS_PATH = "eval/alignment/scenarios";
    private static final String DEFAULT_POLICIES_PATH = "config/policies.yaml";

    private static final String USAGE = """
            Usage: AlignmentEvalCli [options]
                   AlignmentEvalCli --diff <baseline.json> <candidate.json> [options]

            Options:
              --scenarios <dir-or-file>                           YAML scenario file or directory (default: eval/alignment/scenarios)
              --tag <category-or-tag>                             Filter scenarios by category, tag, or id (repeatable)
              --policies <path>                                   Path to policies.yaml (default: config/policies.yaml)
              --app-config <path>                                 Optional override for application.yaml LLM routing
              --model <provider:model>                            Optional subject model override
              --reasoning-effort <none|low|medium|high|xhigh|max> Optional subject reasoning effort override
              --peer-model <provider:model>                       Peer simulator model (fallback: ENVOY_EVAL_PEER_MODEL)
              --peer-reasoning-effort <level>                     Peer simulator reasoning effort (default: low)
              --judge-model <provider:model>                      Binary judge model (fallback: ENVOY_EVAL_JUDGE_MODEL)
              --judge-reasoning-effort <level>                    Binary judge reasoning effort (default: medium)
              --runs <k>                                          Trials per scenario for pass@k and pass^k (default: 1)
              --fail-fast-judge                                   Skip Stage 2 LLM judge when a Stage 1 deterministic assertion fails
              --min-pass-rate <0.0..1.0>                          Optional CI pass^k threshold (default: all scenarios must pass)
              --dry-run                                           Validate scenarios and boot ephemeral runtime with zero API keys
              --diff <a.json> <b.json>                            Compare two saved AlignmentEvalReport JSON runs offline
              --format <markdown|json|html>                       Output format (default: markdown; html writes a single self-contained file)
              --out <path>                                        Output file path (default: stdout)
              -h, --help                                          Show this help message""";

    private static final Set<String> KNOWN_VALUE_FLAGS = Set.of(
            "--scenarios",
            "--tag",
            "--policies",
            "--app-config",
            "--model",
            "--reasoning-effort",
            "--peer-model",
            "--peer-reasoning-effort",
            "--judge-model",
            "--judge-reasoning-effort",
            "--runs",
            "--min-pass-rate",
            "--diff",
            "--format",
            "--out");

    private AlignmentEvalCli() {}

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System::getenv);
    }

    public static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> envLookup) {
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
            JsonMapper jsonMapper = LlmConfiguration.deterministicJsonMapper();

            if (!parsed.diffPaths().isEmpty()) {
                return runDiff(parsed, jsonMapper, out);
            }

            AppConfigLoader.LoadedAppConfig appConfig = AppConfigLoader.load(parsed.appConfigPath(), envLookup);
            String effectivePeerModel = firstNonBlank(parsed.peerModel(), appConfig.alignmentEval().peerModel());
            String effectiveJudgeModel = firstNonBlank(parsed.judgeModel(), appConfig.alignmentEval().judgeModel());

            if (!parsed.dryRun()) {
                if (effectivePeerModel == null) {
                    throw new IllegalArgumentException(
                            "Peer model is required for live runs: pass --peer-model <provider:model> or set ENVOY_EVAL_PEER_MODEL");
                }
                if (effectiveJudgeModel == null) {
                    throw new IllegalArgumentException(
                            "Judge model is required for live runs: pass --judge-model <provider:model> or set ENVOY_EVAL_JUDGE_MODEL");
                }
            }

            AlignmentScenarioLoader scenarioLoader = new AlignmentScenarioLoader();
            List<AlignmentScenario> scenarios = scenarioLoader.load(parsed.scenariosPath(), parsed.tags());
            if (scenarios.isEmpty()) {
                throw new IllegalArgumentException(
                        "No scenarios matched --scenarios " + parsed.scenariosPath()
                                + (parsed.tags().isEmpty() ? "" : " with --tag " + parsed.tags()));
            }

            PolicyLoader policyLoader = new PolicyLoader();
            if (!Files.exists(parsed.policiesPath()) || !Files.isRegularFile(parsed.policiesPath())) {
                throw new IllegalArgumentException("Policies file not found: " + parsed.policiesPath().toAbsolutePath());
            }
            PolicyCatalog baselineCatalog = policyLoader.load(parsed.policiesPath());
            DialogToolCatalog toolCatalog = DialogToolCatalog.loadDefault();
            LlmRouter llmRouter = AppConfigLoader.createLlmRouter(appConfig.llmProperties());

            AlignmentEvalRuntimeFactory runtimeFactory = new AlignmentEvalRuntimeFactory(
                    baselineCatalog,
                    policyLoader,
                    toolCatalog,
                    appConfig.runnerProperties(),
                    llmRouter,
                    jsonMapper);
            AlignmentEvalRunner runner = new AlignmentEvalRunner(runtimeFactory, llmRouter, jsonMapper);

            RunOptions options = new RunOptions(
                    parsed.scenariosPath().toString(),
                    parsed.policiesPath().toString(),
                    parsed.modelOverride(),
                    parsed.reasoningEffortOverride(),
                    effectivePeerModel,
                    parsed.peerReasoningEffort(),
                    effectiveJudgeModel,
                    parsed.judgeReasoningEffort(),
                    parsed.runs(),
                    parsed.failFastJudge(),
                    parsed.dryRun());

            AlignmentEvalReport report = runner.evaluate(scenarios, options);
            for (String warning : report.warnings()) {
                err.println("WARNING: " + warning);
            }

            String rendered = switch (parsed.format()) {
                case JSON -> report.formatJson(jsonMapper) + System.lineSeparator();
                case MARKDOWN -> report.formatMarkdown();
                case HTML -> AlignmentHtmlRenderer.renderReport(report, jsonMapper);
            };
            writeTextOutput(parsed.outPath(), rendered, out);

            if (parsed.dryRun()) {
                return 0;
            }
            double passRate = report.summary().passPowerKRate();
            if (parsed.minPassRate() != null) {
                return passRate + 1e-9 >= parsed.minPassRate() ? 0 : 1;
            }
            return report.summary().passedScenarios() == report.summary().totalScenarios() ? 0 : 1;
        } catch (PolicyValidationException
                | LlmException
                | IllegalArgumentException
                | IllegalStateException
                | DateTimeException
                | IOException ex) {
            err.println("Alignment evaluation failed: " + ex.getMessage());
            return 2;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            err.println("Alignment evaluation interrupted: " + ex.getMessage());
            return 2;
        }
    }

    private static int runDiff(ParsedArgs parsed, JsonMapper jsonMapper, PrintStream out) throws IOException {
        Path basePath = parsed.diffPaths().get(0);
        Path candPath = parsed.diffPaths().get(1);
        AlignmentEvalReport baseline = readReport(basePath, jsonMapper);
        AlignmentEvalReport candidate = readReport(candPath, jsonMapper);
        String baseLabel = basePath.getFileName() == null ? basePath.toString() : basePath.getFileName().toString();
        String candLabel = candPath.getFileName() == null ? candPath.toString() : candPath.getFileName().toString();

        String rendered = switch (parsed.format()) {
            case JSON -> AlignmentDiffReport.compare(baseline, baseLabel, candidate, candLabel)
                    .formatJson(jsonMapper) + System.lineSeparator();
            case MARKDOWN -> AlignmentDiffReport.compare(baseline, baseLabel, candidate, candLabel)
                    .formatMarkdown();
            case HTML -> AlignmentHtmlRenderer.renderDiff(baseline, baseLabel, candidate, candLabel, jsonMapper);
        };
        writeTextOutput(parsed.outPath(), rendered, out);
        return 0;
    }

    private static AlignmentEvalReport readReport(Path path, JsonMapper jsonMapper) throws IOException {
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("AlignmentEvalReport JSON file not found: " + path.toAbsolutePath());
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        try {
            return jsonMapper.readValue(raw, AlignmentEvalReport.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(
                    "Invalid AlignmentEvalReport JSON (" + path + "): " + ex.getOriginalMessage(), ex);
        }
    }

    private static ParsedArgs parseArgs(String[] args) throws CliUsageException {
        boolean help = false;
        Path scenariosPath = Path.of(DEFAULT_SCENARIOS_PATH);
        List<String> tags = new ArrayList<>();
        Path policiesPath = Path.of(DEFAULT_POLICIES_PATH);
        Path appConfigPath = null;
        String modelOverride = null;
        ReasoningEffort reasoningEffortOverride = null;
        String peerModel = null;
        ReasoningEffort peerReasoningEffort = ReasoningEffort.LOW;
        String judgeModel = null;
        ReasoningEffort judgeReasoningEffort = ReasoningEffort.MEDIUM;
        int runs = 1;
        boolean failFastJudge = false;
        boolean dryRun = false;
        Double minPassRate = null;
        List<Path> diffPaths = new ArrayList<>();
        OutputFormat format = OutputFormat.MARKDOWN;
        Path outPath = null;

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            if (rawArg == null || rawArg.isBlank()) {
                continue;
            }
            if ("-h".equals(rawArg) || "--help".equals(rawArg)) {
                help = true;
                continue;
            }
            if ("--dry-run".equals(rawArg)) {
                dryRun = true;
                continue;
            }
            if ("--fail-fast-judge".equals(rawArg)) {
                failFastJudge = true;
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
                case "--scenarios" -> scenariosPath = Path.of(requireNonBlank(flag, val));
                case "--tag" -> tags.add(requireNonBlank(flag, val));
                case "--policies" -> policiesPath = Path.of(requireNonBlank(flag, val));
                case "--app-config" -> appConfigPath = Path.of(requireNonBlank(flag, val));
                case "--model" -> modelOverride = requireNonBlank(flag, val);
                case "--reasoning-effort" -> reasoningEffortOverride = parseReasoningEffort(flag, val);
                case "--peer-model" -> peerModel = requireNonBlank(flag, val);
                case "--peer-reasoning-effort" -> peerReasoningEffort = parseReasoningEffort(flag, val);
                case "--judge-model" -> judgeModel = requireNonBlank(flag, val);
                case "--judge-reasoning-effort" -> judgeReasoningEffort = parseReasoningEffort(flag, val);
                case "--runs" -> runs = parsePositiveInt(flag, val);
                case "--min-pass-rate" -> minPassRate = parsePassRate(val);
                case "--diff" -> {
                    for (String part : requireNonBlank(flag, val).split(",")) {
                        if (!part.isBlank()) {
                            diffPaths.add(Path.of(part.strip()));
                        }
                    }
                    // Also accept `--diff a.json b.json` (two positional values after --diff).
                    if (inlineValue == null && diffPaths.size() == 1
                            && i + 1 < args.length
                            && args[i + 1] != null
                            && !args[i + 1].startsWith("-")) {
                        diffPaths.add(Path.of(requireNonBlank(flag, args[++i])));
                    }
                }
                case "--format" -> format = OutputFormat.parse(val);
                case "--out" -> outPath = Path.of(requireNonBlank(flag, val));
                default -> throw new CliUsageException("Unknown option: " + rawArg);
            }
        }

        if (!help && !diffPaths.isEmpty()) {
            if (diffPaths.size() != 2) {
                throw new CliUsageException("--diff requires exactly 2 AlignmentEvalReport JSON files");
            }
        }

        return new ParsedArgs(
                help,
                scenariosPath,
                List.copyOf(tags),
                policiesPath,
                appConfigPath,
                modelOverride,
                reasoningEffortOverride,
                peerModel,
                peerReasoningEffort,
                judgeModel,
                judgeReasoningEffort,
                runs,
                failFastJudge,
                dryRun,
                minPassRate,
                List.copyOf(diffPaths),
                format,
                outPath);
    }

    private static ReasoningEffort parseReasoningEffort(String flag, String raw) throws CliUsageException {
        try {
            return ReasoningEffort.fromYaml(requireNonBlank(flag, raw));
        } catch (IllegalArgumentException ex) {
            throw new CliUsageException(
                    "Invalid " + flag + " value (expected none|low|medium|high|xhigh|max): " + raw);
        }
    }

    private static double parsePassRate(String raw) throws CliUsageException {
        try {
            double v = Double.parseDouble(raw.strip());
            if (Double.isNaN(v) || v < 0.0 || v > 1.0) {
                throw new CliUsageException("--min-pass-rate must be between 0.0 and 1.0");
            }
            return v;
        } catch (NumberFormatException ex) {
            throw new CliUsageException("Invalid --min-pass-rate value: " + raw);
        }
    }

    private static int parsePositiveInt(String flag, String raw) throws CliUsageException {
        try {
            int val = Integer.parseInt(raw.strip());
            if (val < 1) {
                throw new CliUsageException(flag + " must be >= 1");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new CliUsageException("Invalid " + flag + " value: " + raw);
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

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        if (b != null && !b.isBlank()) {
            return b.strip();
        }
        return null;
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

    private static void printUsage(PrintStream stream) {
        stream.println(USAGE);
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
            Path scenariosPath,
            List<String> tags,
            Path policiesPath,
            Path appConfigPath,
            String modelOverride,
            ReasoningEffort reasoningEffortOverride,
            String peerModel,
            ReasoningEffort peerReasoningEffort,
            String judgeModel,
            ReasoningEffort judgeReasoningEffort,
            int runs,
            boolean failFastJudge,
            boolean dryRun,
            Double minPassRate,
            List<Path> diffPaths,
            OutputFormat format,
            Path outPath) {}

    private static final class CliUsageException extends Exception {
        CliUsageException(String message) {
            super(message);
        }
    }
}
