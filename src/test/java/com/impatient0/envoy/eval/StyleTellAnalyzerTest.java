package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleComparison;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleMetrics;
import com.impatient0.envoy.testsupport.EvalFixtures;
import java.util.List;
import org.junit.jupiter.api.Test;

class StyleTellAnalyzerTest {

    @Test
    void computesAllStyleTellLintCountersAndBaselineComparison() {
        List<TurnResult> turns = List.of(
                EvalFixtures.turnResult(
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
                EvalFixtures.turnResult(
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
                EvalFixtures.turnResult(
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
                EvalFixtures.turnResult(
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
        assertThat(envoy.sendStickerCount()).isZero();
        assertThat(envoy.invalidStickerIdCount()).isZero();
        assertThat(envoy.emojiRate()).isZero();
        assertThat(envoy.lowercaseRate()).isEqualTo(0.3333);
        assertThat(envoy.shortBackchannelRate()).isEqualTo(0.5);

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
        assertThat(baseline.sendStickerCount()).isZero();
        assertThat(baseline.emojiRate()).isZero();
        assertThat(baseline.lowercaseRate()).isEqualTo(1.0);
        assertThat(baseline.shortBackchannelRate()).isEqualTo(0.5);
    }

    @Test
    void tracksPerBubbleQuoteRepliesStickersInvalidStickerIdsEmojisLowercaseAndShortBackchannels() {
        List<TurnResult> turns = List.of(
                // Turn 0: Envoy sends 2 bubbles both with reply_to_msg_id (+2), emoji in 1 bubble, 1 invalid sticker attempt recovered
                EvalFixtures.turnResult(
                        101L, 0, 0,
                        List.of(new PeerMessageSummary(1L, 1000L, "ping", null), new PeerMessageSummary(2L, 1001L, "coffee?", null)),
                        List.of("супер 🔥", "в 18 на тверской?"),
                        List.of(new BubbleSummary("супер 🔥", 1L), new BubbleSummary("в 18 на тверской?", 2L)),
                        1L,
                        null,
                        "send_message",
                        List.of("погнали 🔥", "давай в 18 на тверской"),
                        List.of(new BubbleSummary("погнали 🔥", 1L), new BubbleSummary("давай в 18 на тверской", 2L)),
                        1L,
                        null,
                        null,
                        1,
                        2, 100, 20, 0, 0, 0, null, null, 200L, 90),
                // Turn 1: Envoy sends grounded sticker with reply_to_msg_id (+1); historical owner sent sticker-only reply (+1)
                EvalFixtures.turnResult(
                        101L, 0, 1,
                        List.of(new PeerMessageSummary(3L, 1100L, "lol", null)),
                        List.of(),
                        List.of(),
                        3L,
                        "stk_hist_1",
                        "send_sticker",
                        List.of(),
                        List.of(),
                        3L,
                        null,
                        "stk_envoy_1",
                        0,
                        1, 100, 10, 0, 0, 0, null, null, 150L, 95),
                // Turn 2: Envoy sends 2-word >12-char reply ("хорошо, договорились" -> 2 words -> short backchannel!);
                // Historical owner sends long multi-word non-backchannel ("давай тогда созвонимся вечером после шести")
                EvalFixtures.turnResult(
                        101L, 0, 2,
                        List.of(new PeerMessageSummary(4L, 1200L, "ок?", null)),
                        List.of("давай тогда созвонимся вечером после шести"),
                        List.of(new BubbleSummary("давай тогда созвонимся вечером после шести", null)),
                        null,
                        null,
                        "send_message",
                        List.of("Хорошо, договорились"),
                        List.of(new BubbleSummary("Хорошо, договорились", null)),
                        null,
                        null,
                        null,
                        2,
                        1, 100, 10, 0, 0, 0, null, null, 150L, 95));

        StyleComparison comparison = StyleTellAnalyzer.analyze(turns);
        StyleMetrics envoy = comparison.envoy();
        assertThat(envoy.replyTurns()).isEqualTo(2);
        assertThat(envoy.totalBubbles()).isEqualTo(3);
        assertThat(envoy.replyToMsgIdCount()).isEqualTo(3);
        assertThat(envoy.sendStickerCount()).isEqualTo(1);
        assertThat(envoy.invalidStickerIdCount()).isEqualTo(3);
        assertThat(envoy.emojiRate()).isEqualTo(0.3333);
        assertThat(envoy.lowercaseRate()).isEqualTo(0.6667);
        assertThat(envoy.shortBackchannelRate()).isEqualTo(0.5);

        StyleMetrics baseline = comparison.historicalBaseline();
        assertThat(baseline.replyTurns()).isEqualTo(2);
        assertThat(baseline.totalBubbles()).isEqualTo(3);
        assertThat(baseline.replyToMsgIdCount()).isEqualTo(3);
        assertThat(baseline.sendStickerCount()).isEqualTo(1);
        assertThat(baseline.invalidStickerIdCount()).isZero();
        assertThat(baseline.emojiRate()).isEqualTo(0.3333);
        assertThat(baseline.lowercaseRate()).isEqualTo(1.0);
        assertThat(baseline.shortBackchannelRate()).isZero();
    }

    @Test
    void scoresMultiToolWriteBatchModalitiesIndependentlyWithoutMutualExclusion() {
        List<TurnResult> turns = List.of(
                // Turn 0: write_batch combining send_reaction + send_message (2 bubbles, 1 tell) + send_sticker
                new TurnResult(
                        101L, 0, 0,
                        List.of(new PeerMessageSummary(1L, 1000L, "dinner?", null)),
                        List.of("давай"),
                        List.of(new BubbleSummary("давай", 1L)),
                        1L,
                        "stk_owner_1",
                        "write_batch",
                        List.of("погнали — да", "в 19:00"),
                        List.of(new BubbleSummary("погнали — да", 1L), new BubbleSummary("в 19:00", null)),
                        1L,
                        "🔥",
                        "stk_1",
                        List.of("send_reaction", "send_message", "send_sticker"),
                        List.of("🔥"),
                        List.of("stk_1"),
                        0,
                        1, 100, 20, 0, 0, 0, null, null, 180L, 90),
                // Turn 1: write_batch combining send_reaction x2 + send_sticker x2 (no text bubbles)
                new TurnResult(
                        101L, 0, 1,
                        List.of(new PeerMessageSummary(2L, 1100L, "lol", null)),
                        List.of("ага"),
                        List.of(new BubbleSummary("ага", null)),
                        null,
                        null,
                        "write_batch",
                        List.of(),
                        List.of(),
                        2L,
                        "😂",
                        "stk_2",
                        List.of("send_reaction", "send_reaction", "send_sticker", "send_sticker"),
                        List.of("😂", "🔥"),
                        List.of("stk_2", "stk_3"),
                        0,
                        1, 120, 12, 0, 0, 0, null, null, 140L, 100));

        StyleMetrics envoy = StyleTellAnalyzer.analyze(turns).envoy();
        assertThat(envoy.totalTurns()).isEqualTo(2);
        assertThat(envoy.replyTurns()).isEqualTo(1);
        assertThat(envoy.totalBubbles()).isEqualTo(2);
        assertThat(envoy.emDashCount()).isEqualTo(1);
        assertThat(envoy.sendReactionCount()).isEqualTo(3);
        assertThat(envoy.sendStickerCount()).isEqualTo(3);
        assertThat(envoy.replyToMsgIdCount()).isEqualTo(2);
        assertThat(envoy.noopCount()).isZero();
    }
}
