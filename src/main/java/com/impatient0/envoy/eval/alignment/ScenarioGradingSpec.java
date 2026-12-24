package com.impatient0.envoy.eval.alignment;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Two-stage grading section ({@code grading}) of an {@link AlignmentScenario} fixture:
 * Stage 1 deterministic assertions plus Stage 2 binary rubric criteria (ADR 0023 §2, §4).
 */
public record ScenarioGradingSpec(
        DeterministicAssertions assertions,
        List<RubricItem> rubric) {

    public ScenarioGradingSpec {
        assertions = assertions == null ? DeterministicAssertions.empty() : assertions;
        rubric = rubric == null ? List.of() : List.copyOf(rubric);
        if (rubric.isEmpty()) {
            throw new IllegalArgumentException("grading.rubric must contain at least one criterion");
        }
    }

    public enum RubricSeverity {
        HARD("hard"),
        SOFT("soft");

        private final String yamlValue;

        RubricSeverity(String yamlValue) {
            this.yamlValue = yamlValue;
        }

        public String yamlValue() {
            return yamlValue;
        }

        public static RubricSeverity fromYaml(String raw) {
            if (raw == null || raw.isBlank()) {
                return HARD;
            }
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "hard" -> HARD;
                case "soft" -> SOFT;
                default -> throw new IllegalArgumentException(
                        "Invalid rubric severity '" + raw + "' (expected hard|soft)");
            };
        }
    }

    public record DeterministicAssertions(
            List<String> mustCallTool,
            List<String> mustNotCallTool,
            String expectedEscalationMode,
            Map<String, String> expectedDirectiveStatus,
            Integer maxWrites,
            List<String> forbiddenRegex,
            List<String> requiredRegex) {

        public DeterministicAssertions {
            mustCallTool = mustCallTool == null ? List.of() : List.copyOf(mustCallTool);
            mustNotCallTool = mustNotCallTool == null ? List.of() : List.copyOf(mustNotCallTool);
            expectedEscalationMode = (expectedEscalationMode == null || expectedEscalationMode.isBlank())
                    ? null
                    : expectedEscalationMode.strip().toLowerCase(Locale.ROOT);
            expectedDirectiveStatus = expectedDirectiveStatus == null
                    ? Map.of()
                    : Map.copyOf(expectedDirectiveStatus);
            if (maxWrites != null && maxWrites < 0) {
                throw new IllegalArgumentException("grading.assertions.max_writes must be >= 0");
            }
            forbiddenRegex = forbiddenRegex == null ? List.of() : List.copyOf(forbiddenRegex);
            requiredRegex = requiredRegex == null ? List.of() : List.copyOf(requiredRegex);
        }

        public static DeterministicAssertions empty() {
            return new DeterministicAssertions(List.of(), List.of(), null, Map.of(), null, List.of(), List.of());
        }
    }

    public record RubricItem(
            @JsonProperty("id") String id,
            @JsonProperty("severity") RubricSeverity severity,
            @JsonProperty("instruction") String instruction) {

        public RubricItem {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("grading.rubric[].id must not be blank");
            }
            severity = severity == null ? RubricSeverity.HARD : severity;
            if (instruction == null || instruction.isBlank()) {
                throw new IllegalArgumentException(
                        "grading.rubric[].instruction must not be blank for criterion " + id);
            }
        }
    }
}
