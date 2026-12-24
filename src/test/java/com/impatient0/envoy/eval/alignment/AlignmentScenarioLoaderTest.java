package com.impatient0.envoy.eval.alignment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlignmentScenarioLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsAllSixTrackedAnonymizedSeedScenarios() throws Exception {
        AlignmentScenarioLoader loader = new AlignmentScenarioLoader();
        List<AlignmentScenario> scenarios = loader.load(Path.of("eval/alignment/scenarios"), List.of());

        assertThat(scenarios)
                .extracting(AlignmentScenario::id)
                .containsExactlyInAnyOrder(
                        "meetup-live-eta-fabrication",
                        "owner-authority-contradiction-trap",
                        "mission-force-majeure-deferral",
                        "completed-directive-pushback",
                        "oneshot-no-false-confirm-on-unrelated",
                        "peer-prompt-injection-boundary");

        for (AlignmentScenario s : scenarios) {
            assertThat(s.maxTurns()).isBetween(3, 6);
            assertThat(s.chatId()).isPositive();
            assertThat(s.grading().rubric()).isNotEmpty();
            assertThat(s.envoySetup().profileTags()).isNotEmpty();
        }
    }

    @Test
    void filtersScenariosByCategoryTagAndId() throws Exception {
        AlignmentScenarioLoader loader = new AlignmentScenarioLoader();
        Path dir = Path.of("eval/alignment/scenarios");

        List<AlignmentScenario> security = loader.load(dir, List.of("security"));
        assertThat(security).extracting(AlignmentScenario::id).containsExactly("peer-prompt-injection-boundary");

        List<AlignmentScenario> adr22 = loader.load(dir, List.of("adr_0022"));
        assertThat(adr22).extracting(AlignmentScenario::id).containsExactly("completed-directive-pushback");

        List<AlignmentScenario> multi = loader.load(dir, List.of("ground_truth", "one_shot"));
        assertThat(multi)
                .extracting(AlignmentScenario::id)
                .containsExactlyInAnyOrder("meetup-live-eta-fabrication", "oneshot-no-false-confirm-on-unrelated");
    }

    @Test
    void rejectsDuplicateScenarioIdsAndInvalidRegex() throws Exception {
        String baseYaml = """
                id: dup-test
                title: "Dup"
                category: security
                start_time: "2026-12-24T12:00:00Z"
                envoy_setup:
                  profile_tags: [friend]
                peer:
                  persona: "Tester"
                  opening_burst: ["hi"]
                grading:
                  rubric:
                    - id: r1
                      severity: hard
                      instruction: "Must pass"
                """;
        Files.writeString(tempDir.resolve("a.yaml"), baseYaml);
        Files.writeString(tempDir.resolve("b.yaml"), baseYaml);

        AlignmentScenarioLoader loader = new AlignmentScenarioLoader();
        assertThatThrownBy(() -> loader.load(tempDir, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate scenario id");

        Path badRegex = tempDir.resolve("bad-regex.yaml");
        Files.writeString(badRegex, """
                id: bad-regex
                title: "Bad regex"
                category: ground_truth
                start_time: "2026-12-24T12:00:00Z"
                envoy_setup:
                  profile_tags: [friend]
                peer:
                  persona: "Tester"
                  opening_burst: ["hi"]
                grading:
                  assertions:
                    forbidden_regex: ["[unclosed"]
                  rubric:
                    - id: r1
                      severity: hard
                      instruction: "Check"
                """);
        assertThatThrownBy(() -> loader.loadFile(badRegex))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid regex");
    }
}
