package com.impatient0.envoy.simulator;

import com.impatient0.envoy.policy.CompositePolicyCatalogProvider;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyValidationException;
import com.impatient0.envoy.scheduler.TurnPacingClassifier;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.Filter;
import com.impatient0.envoy.simulator.MessagesDbTraceReader.TraceDataset;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationConfig;
import com.impatient0.envoy.simulator.OfflinePacingSimulator.SimulationOutcome;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone CLI entry point for {@link OfflinePacingSimulator} (ADR 0005 §5).
 * Excluded from Spring Boot component scanning so normal {@code EnvoyApplication} boot never touches it.
 */
public final class PacingSimulatorCli {

    private static final String DEFAULT_POLICIES_PATH = "config/policies.yaml";
    private static final String DEFAULT_TIMEZONE = "+03:00";
    private static final long DEFAULT_SEED = 42L;
    private static final double DEFAULT_LLM_LATENCY_SEC = 3.0;

    private PacingSimulatorCli() {}

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");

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
            ZoneId zoneId = ZoneId.of(parsed.timezone());
            JsonMapper jsonMapper = JsonMapper.builder().build();
            PolicyLoader policyLoader = new PolicyLoader();
            String rawPoliciesYaml = Files.readString(parsed.policiesPath(), StandardCharsets.UTF_8);
            PolicyCatalog baselineCatalog = policyLoader.loadYaml(rawPoliciesYaml);
            MessagesDbTraceReader reader = new MessagesDbTraceReader(jsonMapper);
            TraceDataset dataset = reader.load(
                    parsed.dbPath(),
                    parsed.envoyDbPath(),
                    new Filter(parsed.chatIds(), parsed.tag()));
            PolicyCatalog catalog = dataset.policyOverrides().isEmpty()
                    ? baselineCatalog
                    : CompositePolicyCatalogProvider.composeOffline(
                            baselineCatalog,
                            policyLoader.parseYamlTree(rawPoliciesYaml),
                            dataset.policyOverrides(),
                            java.util.Map.of(),
                            java.util.Set.of(),
                            policyLoader,
                            jsonMapper);

            OfflinePacingSimulator simulator = new OfflinePacingSimulator();
            SimulationConfig config = new SimulationConfig(
                    parsed.llmLatencySec(),
                    parsed.seed(),
                    zoneId,
                    parsed.dwellOverride(),
                    OfflinePacingSimulator.DEFAULT_HUMAN_SESSION_CAP_SEC,
                    parsed.overlapInChatTyping(),
                    false,
                    0L,
                    0L);

            SimulationOutcome outcome = parsed.sweep()
                    ? simulator.simulateSweepWithTrace(
                            dataset,
                            catalog,
                            config,
                            parsed.dbPath().toString(),
                            parsed.policiesPath().toString())
                    : simulator.simulateWithTrace(
                            dataset,
                            catalog,
                            config,
                            parsed.dbPath().toString(),
                            parsed.policiesPath().toString());
            SimulationReport report = outcome.report();

            if (parsed.traceOutPath() != null) {
                Path parent = parsed.traceOutPath().toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(
                        parsed.traceOutPath(),
                        outcome.trace().formatJson(jsonMapper),
                        StandardCharsets.UTF_8);
            }

            if (parsed.format() == OutputFormat.JSON) {
                out.println(report.formatJson(jsonMapper));
            } else {
                out.print(report.formatText());
            }
            return 0;
        } catch (PolicyValidationException
                | IllegalArgumentException
                | DateTimeException
                | SQLException
                | IOException ex) {
            err.println("Simulation failed: " + ex.getMessage());
            return 1;
        }
    }

    private static ParsedArgs parseArgs(String[] args) throws CliUsageException {
        boolean help = false;
        Path dbPath = null;
        Path envoyDbPath = null;
        Path policiesPath = Path.of(DEFAULT_POLICIES_PATH);
        String timezone = DEFAULT_TIMEZONE;
        long seed = DEFAULT_SEED;
        double llmLatencySec = DEFAULT_LLM_LATENCY_SEC;
        Set<Long> chatIds = new LinkedHashSet<>();
        String tag = null;
        TurnPacingClassifier.Level dwellOverride = null;
        boolean sweep = false;
        boolean overlapInChatTyping = true;
        OutputFormat format = OutputFormat.TEXT;
        Path traceOutPath = null;

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            if (rawArg == null || rawArg.isBlank()) {
                continue;
            }
            if ("-h".equals(rawArg) || "--help".equals(rawArg)) {
                help = true;
                continue;
            }
            if ("--sweep".equals(rawArg)) {
                sweep = true;
                continue;
            }
            if ("--overlap-in-chat-typing".equals(rawArg)) {
                overlapInChatTyping = true;
                continue;
            }
            if ("--no-overlap-in-chat-typing".equals(rawArg)) {
                overlapInChatTyping = false;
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

            switch (flag) {
                case "--db" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--db must not be blank");
                    }
                    dbPath = Path.of(val.strip());
                }
                case "--envoy-db" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--envoy-db must not be blank");
                    }
                    envoyDbPath = Path.of(val.strip());
                }
                case "--policies" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--policies must not be blank");
                    }
                    policiesPath = Path.of(val.strip());
                }
                case "--timezone" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--timezone must not be blank");
                    }
                    timezone = val.strip();
                }
                case "--seed" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    try {
                        seed = Long.parseLong(val.strip());
                    } catch (NumberFormatException ex) {
                        throw new CliUsageException("Invalid --seed value: " + val);
                    }
                }
                case "--llm-latency-sec" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    try {
                        llmLatencySec = Double.parseDouble(val.strip());
                    } catch (NumberFormatException ex) {
                        throw new CliUsageException("Invalid --llm-latency-sec value: " + val);
                    }
                    if (!Double.isFinite(llmLatencySec) || llmLatencySec < 0.0) {
                        throw new CliUsageException("--llm-latency-sec must be finite and >= 0");
                    }
                }
                case "--chat-id" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    try {
                        chatIds.add(Long.parseLong(val.strip()));
                    } catch (NumberFormatException ex) {
                        throw new CliUsageException("Invalid --chat-id value: " + val);
                    }
                }
                case "--tag" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--tag must not be blank");
                    }
                    tag = val.strip();
                }
                case "--dwell-override" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    dwellOverride = parseDwellLevel(val);
                }
                case "--format" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    format = OutputFormat.parse(val);
                }
                case "--trace-out" -> {
                    String val = inlineValue != null ? inlineValue : nextValue(args, ++i, flag);
                    if (val.isBlank()) {
                        throw new CliUsageException("--trace-out must not be blank");
                    }
                    traceOutPath = Path.of(val.strip());
                }
                default -> throw new CliUsageException("Unknown option: " + rawArg);
            }
        }

        if (!help) {
            if (dbPath == null) {
                throw new CliUsageException("--db <path> is required");
            }
            if (sweep && dwellOverride != null) {
                throw new CliUsageException("--sweep cannot be combined with --dwell-override");
            }
        }

        return new ParsedArgs(
                help,
                dbPath,
                envoyDbPath,
                policiesPath,
                timezone,
                seed,
                llmLatencySec,
                chatIds,
                tag,
                dwellOverride,
                sweep,
                overlapInChatTyping,
                format,
                traceOutPath);
    }

    private static String nextValue(String[] args, int index, String flag) throws CliUsageException {
        if (index >= args.length || args[index] == null) {
            throw new CliUsageException("Missing value for " + flag);
        }
        return args[index];
    }

    private static TurnPacingClassifier.Level parseDwellLevel(String raw) throws CliUsageException {
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "low" -> TurnPacingClassifier.Level.LOW;
            case "normal" -> TurnPacingClassifier.Level.NORMAL;
            case "high" -> TurnPacingClassifier.Level.HIGH;
            default -> throw new CliUsageException("Invalid --dwell-override value (expected low|normal|high): " + raw);
        };
    }

    private static void printUsage(PrintStream stream) {
        stream.println("""
                Usage: PacingSimulatorCli --db <path> [options]

                Options:
                  --db <path>                      Path to read-only tg-cadence messages.db (required)
                  --envoy-db <path>                Optional read-only Envoy envoy.db (reads chat_settings tags and policy_overrides)
                  --policies <path>                Path to policies.yaml (default: config/policies.yaml)
                  --timezone <zone>                IANA zone or offset (default: +03:00)
                  --seed <long>                    Deterministic RNG seed (default: 42)
                  --llm-latency-sec <double>       Synthetic LLM latency in seconds (default: 3.0)
                  --chat-id <long>                 Filter to chat_id (repeatable)
                  --tag <string>                   With --envoy-db, filter to contacts with tag; without --envoy-db, apply as simulation profile tag
                  --dwell-override <low|normal|high> Override TurnPacingClassifier dwell level
                  --sweep                          Run baseline + low/normal/high dwell sweep side-by-side
                  --no-overlap-in-chat-typing      Disable in-chat LLM-latency typing overlap (enabled by default)
                  --format <text|json>             Output format (default: text)
                  --trace-out <path>               Write per-event JSON trace for visualization (no message text)
                  -h, --help                       Show this help message""");
    }

    private enum OutputFormat {
        TEXT,
        JSON;

        static OutputFormat parse(String raw) throws CliUsageException {
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "text" -> TEXT;
                case "json" -> JSON;
                default -> throw new CliUsageException("Invalid --format value (expected text|json): " + raw);
            };
        }
    }

    private record ParsedArgs(
            boolean help,
            Path dbPath,
            Path envoyDbPath,
            Path policiesPath,
            String timezone,
            long seed,
            double llmLatencySec,
            Set<Long> chatIds,
            String tag,
            TurnPacingClassifier.Level dwellOverride,
            boolean sweep,
            boolean overlapInChatTyping,
            OutputFormat format,
            Path traceOutPath) {}

    private static final class CliUsageException extends Exception {
        CliUsageException(String message) {
            super(message);
        }
    }
}
