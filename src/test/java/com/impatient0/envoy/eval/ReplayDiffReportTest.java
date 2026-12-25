package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.testsupport.EvalFixtures;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReplayDiffReportTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void computesDeterministicDeltasAgainstBaselineArmAndHistoricalOwner() throws Exception {
        // Owner historical replies: lowercase, no trailing period, 1 bubble, 1 reply_to
        List<TurnResult> baselineTurns = List.of(
                turn(0, "send_message", List.of("Привет — хорошо."), null, null, null, 0,
                        1000, 40, 20, 0, 200, 0.0050, 800L),
                turn(1, "noop", List.of(), null, null, null, 1,
                        1200, 10, 5, 0, 400, 0.0030, 1200L));

        // Variant v1_clean: closer to owner (lowercase, no period, no em-dash, uses reply_to & sticker, higher cache, lower latency/cost)
        List<TurnResult> v1Turns = List.of(
                turn(0, "send_message", List.of("привет"), 1L, null, null, 0,
                        800, 20, 5, 0, 600, 0.0030, 400L),
                turn(1, "send_sticker", List.of(), 2L, null, "stk_cat_1", 0,
                        850, 8, 2, 0, 700, 0.0020, 500L));

        ReplayReport baseReport = buildReport("baseline", "moonshotai/kimi-k3.1-pro", "low", baselineTurns, 101L, 0);
        ReplayReport v1Report = buildReport("v1_clean", "moonshotai/kimi-k3.1-pro", "low", v1Turns, 101L, 0);

        ReplayDiffReport diff = ReplayDiffReport.compare(List.of(baseReport, v1Report), List.of());

        assertThat(diff.baselineArmId()).isEqualTo("baseline");
        assertThat(diff.alignmentWarnings()).isEmpty();
        assertThat(diff.arms()).hasSize(2);

        var arm0 = diff.arms().get(0);
        var arm1 = diff.arms().get(1);
        assertThat(arm0.armId()).isEqualTo("baseline");
        assertThat(arm1.armId()).isEqualTo("v1_clean");

        // Style tells delta (v1_clean eliminated the 1 em-dash from baseline)
        assertThat(arm1.deltaVsBaseline().emDashCountDelta()).isEqualTo(-1);
        assertThat(arm1.deltaVsBaseline().invalidStickerIdCountDelta()).isEqualTo(-1);
        assertThat(arm1.deltaVsBaseline().sendStickerCountDelta()).isEqualTo(1);
        assertThat(arm1.deltaVsBaseline().replyToMsgIdCountDelta()).isEqualTo(2);

        // Distance to owner improved (baseline had 1.0 trailingPeriodRate vs owner 0.0; v1 has 0.0)
        assertThat(arm0.distanceToOwner().trailingPeriodRateError()).isEqualTo(1.0);
        assertThat(arm1.distanceToOwner().trailingPeriodRateError()).isEqualTo(0.0);
        assertThat(arm1.distanceToOwner().trailingPeriodRateAbsErrorDelta()).isEqualTo(-1.0);
        assertThat(arm1.distanceToOwner().meanRateAbsErrorDeltaVsBaseline()).isLessThan(0.0);

        // Cache / tokens / cost / latency deltas
        assertThat(arm1.deltaVsBaseline().inputTokensDelta()).isEqualTo(-550L);
        assertThat(arm1.deltaVsBaseline().outputTokensDelta()).isEqualTo(-22L);
        assertThat(arm1.deltaVsBaseline().reasoningTokensDelta()).isEqualTo(-18L);
        assertThat(arm1.deltaVsBaseline().cacheHitRatioDelta()).isGreaterThan(0.0);
        assertThat(arm1.deltaVsBaseline().costUsdDelta()).isCloseTo(-0.0030, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(arm1.deltaVsBaseline().p50MsDelta()).isCloseTo(-550.0, org.assertj.core.data.Offset.offset(0.1));

        String md = diff.formatMarkdown();
        assertThat(md)
                .contains("# Envoy Offline Replay A/B Comparison")
                .contains("| Metric | Historical Owner | baseline | v1_clean |")
                .contains("Em-dash (`—`) count")
                .contains("Mean rate abs error vs. owner")
                .contains("Cache hit ratio");

        JsonNode json = JSON_MAPPER.readTree(diff.formatJson(JSON_MAPPER));
        assertThat(json.path("baseline_arm_id").asString()).isEqualTo("baseline");
        assertThat(json.path("arms").get(1).path("delta_vs_baseline").path("em_dash_count_delta").asInt())
                .isEqualTo(-1);
    }

    @Test
    void disambiguatesMultiModelArmsAndFlagsWindowMisalignment() {
        ReplayReport r1 = buildReport("baseline", "moonshotai/kimi-k3.1-pro", "low",
                List.of(turn(0, "send_message", List.of("ок"), null, null, null, 0,
                        100, 10, 0, 0, 0, 0.001, 200L)),
                101L, 0);
        ReplayReport r2 = buildReport("v1_clean", "google:gemini-4-hydrogen", "low",
                List.of(
                        turn(0, "send_message", List.of("ок"), null, null, null, 0,
                                100, 10, 0, 0, 0, null, 150L),
                        turn(1, "noop", List.of(), null, null, null, 0,
                                100, 5, 0, 0, 0, null, 100L)),
                202L, 0);

        ReplayDiffReport diff = ReplayDiffReport.compare(
                List.of(r1, r2), List.of("kimi.json", "gemini.json"));

        assertThat(diff.arms().get(0).armId()).contains("kimi-k3.1-pro").contains("baseline");
        assertThat(diff.arms().get(1).armId()).contains("gemini-4-hydrogen").contains("v1_clean");
        assertThat(diff.alignmentWarnings()).hasSize(1);
        assertThat(diff.alignmentWarnings().getFirst()).contains("1 windows / 2 turns vs baseline");
        assertThat(diff.formatMarkdown()).contains("Alignment Warnings");
    }

    private static TurnResult turn(
            int turnIdx,
            String action,
            List<String> envoyBubbles,
            Long envoyReplyTo,
            String reaction,
            String stickerId,
            int invalidStickerCount,
            int inputTokens,
            int outputTokens,
            int reasoningTokens,
            int cacheWrite,
            int cacheRead,
            Double costUsd,
            long latencyMs) {
        List<BubbleSummary> structured = envoyBubbles.stream()
                .map(t -> new BubbleSummary(t, envoyReplyTo))
                .toList();
        return EvalFixtures.turnResult(
                101L,
                0,
                turnIdx,
                List.of(new PeerMessageSummary(turnIdx + 1L, 1_764_310_000L + turnIdx * 60L, "пинг", null)),
                List.of("да"),
                List.of(new BubbleSummary("да", turnIdx == 0 ? 1L : null)),
                turnIdx == 0 ? 1L : null,
                null,
                action,
                envoyBubbles,
                structured,
                envoyReplyTo,
                reaction,
                stickerId,
                invalidStickerCount,
                1,
                inputTokens,
                outputTokens,
                reasoningTokens,
                cacheWrite,
                cacheRead,
                costUsd,
                null,
                latencyMs,
                inputTokens);
    }

    private static ReplayReport buildReport(
            String variant,
            String model,
            String effort,
            List<TurnResult> turns,
            long chatId,
            int windowIdx) {
        WindowSummary win = new WindowSummary(
                chatId, "Alice", windowIdx, "friend", model, effort, true,
                ReplayReport.STYLE_SOURCE_CURATED, ReplayReport.PRAGMATICS_SOURCE_CURATED, 1,
                List.of("send_message", "send_sticker"), 100, 200, 300, 3, List.of(),
                1_764_310_000L, 1_764_310_120L);
        return new ReplayReport(
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                "+03:00",
                42L,
                false,
                variant,
                model,
                effort,
                60,
                1,
                turns.size(),
                1,
                1,
                1,
                turns.size(),
                TokenSummary.fromTurns(turns),
                LatencyQuantiles.fromTurns(turns, false),
                StyleTellAnalyzer.analyze(turns),
                List.of(win),
                turns);
    }
}
