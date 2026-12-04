package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleComparison;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleMetrics;
import java.util.List;
import org.junit.jupiter.api.Test;

class StyleTellAnalyzerTest {

    @Test
    void computesAllStyleTellLintCountersAndBaselineComparison() {
        List<TurnResult> turns = List.of(
                new TurnResult(
                        101L,
                        0,
                        0,
                        List.of(new PeerMessageSummary(1L, 1000L, "yo", null)),
                        List.of("привет", "как сам?"),
                        null,
                        "send_message",
                        List.of("Привет — всё «ок».", "**План**:\n# Итог\n- первый пункт\n- второй пункт"),
                        1L,
                        null,
                        1,
                        100,
                        20,
                        0,
                        0,
                        0,
                        null,
                        null,
                        250L,
                        90),
                new TurnResult(
                        101L,
                        0,
                        1,
                        List.of(new PeerMessageSummary(4L, 1100L, "а завтра?", null)),
                        List.of("давай в 18..."),
                        4L,
                        "send_message",
                        List.of("давай в 18?"),
                        null,
                        null,
                        1,
                        120,
                        10,
                        0,
                        0,
                        100,
                        null,
                        null,
                        200L,
                        110),
                new TurnResult(
                        101L,
                        0,
                        2,
                        List.of(new PeerMessageSummary(6L, 1200L, "ок", null)),
                        List.of("ага"),
                        null,
                        "send_reaction",
                        List.of(),
                        null,
                        "👍",
                        1,
                        140,
                        8,
                        0,
                        0,
                        120,
                        null,
                        null,
                        150L,
                        130),
                new TurnResult(
                        101L,
                        0,
                        3,
                        List.of(new PeerMessageSummary(8L, 1300L, "ладно", null)),
                        List.of("угу"),
                        null,
                        "noop",
                        List.of(),
                        null,
                        null,
                        1,
                        160,
                        5,
                        0,
                        0,
                        140,
                        null,
                        null,
                        100L,
                        150));

        StyleComparison comparison = StyleTellAnalyzer.analyze(turns);
        StyleMetrics envoy = comparison.envoy();
        assertThat(envoy.totalTurns()).isEqualTo(4);
        assertThat(envoy.replyTurns()).isEqualTo(2);
        assertThat(envoy.totalBubbles()).isEqualTo(3);
        assertThat(envoy.emDashCount()).isEqualTo(1);
        assertThat(envoy.guillemetCount()).isEqualTo(2);
        // **План** (1) + # Итог (1) + two bullet lines (2) = 4 markdown tells
        assertThat(envoy.markdownTellCount()).isEqualTo(4);
        // 1 of 3 bubbles ends with single period ("Привет — всё «ок».")
        assertThat(envoy.trailingPeriodRate()).isEqualTo(0.3333);
        // 1 of 3 bubbles ends with question ("давай в 18?")
        assertThat(envoy.trailingQuestionRate()).isEqualTo(0.3333);
        assertThat(envoy.avgBubblesPerTurn()).isEqualTo(1.5);
        assertThat(envoy.avgCharsPerBubble()).isGreaterThan(0.0);
        assertThat(envoy.noopCount()).isEqualTo(1);
        assertThat(envoy.noopRate()).isEqualTo(0.25);
        assertThat(envoy.replyToMsgIdCount()).isEqualTo(1);
        assertThat(envoy.sendReactionCount()).isEqualTo(1);

        StyleMetrics baseline = comparison.historicalBaseline();
        assertThat(baseline.totalTurns()).isEqualTo(4);
        assertThat(baseline.replyTurns()).isEqualTo(4);
        assertThat(baseline.totalBubbles()).isEqualTo(5);
        assertThat(baseline.emDashCount()).isZero();
        assertThat(baseline.guillemetCount()).isZero();
        assertThat(baseline.markdownTellCount()).isZero();
        // Ellipsis "..." must NOT count as trailing single period
        assertThat(baseline.trailingPeriodRate()).isZero();
        assertThat(baseline.trailingQuestionRate()).isEqualTo(0.2);
        assertThat(baseline.avgBubblesPerTurn()).isEqualTo(1.25);
        assertThat(baseline.noopRate()).isZero();
        assertThat(baseline.replyToMsgIdCount()).isEqualTo(1);
        assertThat(baseline.sendReactionCount()).isZero();
    }
}
