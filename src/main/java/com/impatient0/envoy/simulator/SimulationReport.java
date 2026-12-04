package com.impatient0.envoy.simulator;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Immutable side-by-side quantile report and formatter for {@link OfflinePacingSimulator} (ADR 0005 §5).
 */
public record SimulationReport(
        @JsonProperty("db_path") String dbPath,
        @JsonProperty("policies_path") String policiesPath,
        @JsonProperty("timezone") String timezone,
        @JsonProperty("seed") long seed,
        @JsonProperty("llm_latency_sec") double llmLatencySec,
        @JsonProperty("contacts_loaded") int contactsLoaded,
        @JsonProperty("contacts_simulated") int contactsSimulated,
        @JsonProperty("messages_loaded") int messagesLoaded,
        @JsonProperty("observation_span_sec") double observationSpanSec,
        @JsonProperty("human_baseline_reply_sec") QuantileStats humanBaselineReplySec,
        @JsonProperty("scenarios") List<ScenarioResult> scenarios) {

    public SimulationReport {
        scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
    }

    public String formatText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Envoy Offline Pacing Simulation (ADR 0005 §5)\n");
        sb.append(String.format(
                Locale.ROOT,
                "DB: %s | Policies: %s | TZ: %s | Seed: %d | LLM latency: %.2fs%n",
                dbPath,
                policiesPath,
                timezone,
                seed,
                llmLatencySec));
        sb.append(String.format(
                Locale.ROOT,
                "Contacts: %d simulated / %d loaded | Messages: %d | Observation span: %.1fs%n%n",
                contactsSimulated,
                contactsLoaded,
                messagesLoaded,
                observationSpanSec));

        List<String> columnHeaders = new ArrayList<>();
        columnHeaders.add("Metric");
        for (ScenarioResult scenario : scenarios) {
            columnHeaders.add("Sim [" + scenario.label() + "]");
        }
        columnHeaders.add("Human (origin=human)");

        List<List<String>> rows = new ArrayList<>();
        rows.add(buildQuantileRow("Burst settle (s)", scenarios.stream().map(ScenarioResult::burstSettleLatencySec).toList(), null));
        rows.add(buildQuantileRow("Time-to-read (s)", scenarios.stream().map(ScenarioResult::timeToReadSec).toList(), null));
        rows.add(buildQuantileRow("Time-to-first-reply (s)", scenarios.stream().map(ScenarioResult::timeToFirstReplySec).toList(), humanBaselineReplySec));
        rows.add(buildQuantileRow("In-chat dwell (s)", scenarios.stream().map(ScenarioResult::inChatDwellSec).toList(), null));

        List<String> dutyRow = new ArrayList<>();
        dutyRow.add("Online duty cycle (%)");
        for (ScenarioResult scenario : scenarios) {
            dutyRow.add(String.format(Locale.ROOT, "%.2f%% (turns=%d)", scenario.onlineDutyCycle() * 100.0, scenario.simulatedTurns()));
        }
        dutyRow.add("-");
        rows.add(dutyRow);

        appendTable(sb, columnHeaders, rows);

        if (!scenarios.isEmpty() && !scenarios.getFirst().perProfile().isEmpty()) {
            sb.append('\n');
            sb.append("Per-Profile Breakdown (p10 / p50 / p90 in seconds)\n");
            List<String> profileHeaders = List.of(
                    "Scenario",
                    "Profile",
                    "Chats",
                    "Turns",
                    "Burst Settle",
                    "Time-to-Read",
                    "Time-to-First-Reply",
                    "In-Chat Dwell");
            List<List<String>> profileRows = new ArrayList<>();
            for (ScenarioResult scenario : scenarios) {
                for (ProfileMetrics pm : scenario.perProfile()) {
                    profileRows.add(List.of(
                            scenario.label(),
                            pm.profile(),
                            Integer.toString(pm.chats()),
                            Integer.toString(pm.simulatedTurns()),
                            formatQuantileCell(pm.burstSettleLatencySec()),
                            formatQuantileCell(pm.timeToReadSec()),
                            formatQuantileCell(pm.timeToFirstReplySec()),
                            formatQuantileCell(pm.inChatDwellSec())));
                }
            }
            appendTable(sb, profileHeaders, profileRows);
        }

        return sb.toString();
    }

    public String formatJson(JsonMapper mapper) {
        Objects.requireNonNull(mapper, "mapper must not be null");
        JsonMapper pretty = mapper.rebuild().enable(SerializationFeature.INDENT_OUTPUT).build();
        return pretty.writeValueAsString(this);
    }

    private static List<String> buildQuantileRow(
            String metricName, List<QuantileStats> simulated, QuantileStats humanBaseline) {
        List<String> row = new ArrayList<>(simulated.size() + 2);
        row.add(metricName);
        for (QuantileStats q : simulated) {
            row.add(formatQuantileCell(q));
        }
        row.add(humanBaseline == null ? "-" : formatQuantileCell(humanBaseline));
        return row;
    }

    private static String formatQuantileCell(QuantileStats q) {
        if (q == null || q.count() == 0) {
            return "- (n=0)";
        }
        return String.format(Locale.ROOT, "%.2f / %.2f / %.2f (n=%d)", q.p10(), q.p50(), q.p90(), q.count());
    }

    private static void appendTable(StringBuilder sb, List<String> headers, List<List<String>> rows) {
        int cols = headers.size();
        int[] widths = new int[cols];
        for (int c = 0; c < cols; c++) {
            widths[c] = headers.get(c).length();
        }
        for (List<String> row : rows) {
            for (int c = 0; c < cols; c++) {
                widths[c] = Math.max(widths[c], row.get(c).length());
            }
        }
        appendRow(sb, headers, widths);
        List<String> sep = new ArrayList<>(cols);
        for (int c = 0; c < cols; c++) {
            sep.add("-".repeat(widths[c]));
        }
        appendRow(sb, sep, widths);
        for (List<String> row : rows) {
            appendRow(sb, row, widths);
        }
    }

    private static void appendRow(StringBuilder sb, List<String> cells, int[] widths) {
        for (int c = 0; c < cells.size(); c++) {
            if (c > 0) {
                sb.append(" | ");
            }
            String cell = cells.get(c);
            sb.append(cell);
            int pad = widths[c] - cell.length();
            if (pad > 0) {
                sb.append(" ".repeat(pad));
            }
        }
        sb.append('\n');
    }

    public record QuantileStats(
            @JsonProperty("count") int count,
            @JsonProperty("p10") Double p10,
            @JsonProperty("p50") Double p50,
            @JsonProperty("p90") Double p90) {

        public static QuantileStats empty() {
            return new QuantileStats(0, null, null, null);
        }

        public static QuantileStats fromValues(List<Double> values) {
            if (values == null || values.isEmpty()) {
                return empty();
            }
            List<Double> sorted = values.stream()
                    .filter(v -> v != null && Double.isFinite(v))
                    .sorted(Comparator.naturalOrder())
                    .toList();
            if (sorted.isEmpty()) {
                return empty();
            }
            return new QuantileStats(
                    sorted.size(),
                    percentile(sorted, 0.10),
                    percentile(sorted, 0.50),
                    percentile(sorted, 0.90));
        }

        private static double percentile(List<Double> sorted, double q) {
            int n = sorted.size();
            if (n == 1) {
                return sorted.getFirst();
            }
            double pos = q * (n - 1);
            int lo = (int) Math.floor(pos);
            int hi = (int) Math.ceil(pos);
            if (lo == hi) {
                return sorted.get(lo);
            }
            double frac = pos - lo;
            return sorted.get(lo) + frac * (sorted.get(hi) - sorted.get(lo));
        }
    }

    public record ProfileMetrics(
            @JsonProperty("profile") String profile,
            @JsonProperty("chats") int chats,
            @JsonProperty("simulated_turns") int simulatedTurns,
            @JsonProperty("burst_settle_latency_sec") QuantileStats burstSettleLatencySec,
            @JsonProperty("time_to_read_sec") QuantileStats timeToReadSec,
            @JsonProperty("time_to_first_reply_sec") QuantileStats timeToFirstReplySec,
            @JsonProperty("in_chat_dwell_sec") QuantileStats inChatDwellSec) {}

    public record ScenarioResult(
            @JsonProperty("label") String label,
            @JsonProperty("simulated_turns") int simulatedTurns,
            @JsonProperty("online_duty_cycle") double onlineDutyCycle,
            @JsonProperty("burst_settle_latency_sec") QuantileStats burstSettleLatencySec,
            @JsonProperty("time_to_read_sec") QuantileStats timeToReadSec,
            @JsonProperty("time_to_first_reply_sec") QuantileStats timeToFirstReplySec,
            @JsonProperty("in_chat_dwell_sec") QuantileStats inChatDwellSec,
            @JsonProperty("per_profile") List<ProfileMetrics> perProfile) {

        public ScenarioResult {
            perProfile = perProfile == null ? List.of() : List.copyOf(perProfile);
        }
    }
}
