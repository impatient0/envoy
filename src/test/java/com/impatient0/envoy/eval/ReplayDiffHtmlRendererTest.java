package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.PriorMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ReplayDiffHtmlRendererTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void rendersSelfContainedIndexAndWindowHtmlWithProperEscapingAndAllActionTypes() throws Exception {
        String xssPayload = "</script><script>alert('xss')</script> & \"quote\"";
        WindowSummary win = new WindowSummary(
                101L,
                "Alice <test>",
                0,
                "friend",
                "google:gemini-4-hydrogen",
                "low",
                true,
                ReplayReport.STYLE_SOURCE_CURATED,
                ReplayReport.PRAGMATICS_SOURCE_CURATED,
                2,
                List.of("send_message", "send_sticker", "send_reaction"),
                150,
                320,
                400,
                5,
                List.of(new PriorMessageSummary(
                        1L, 1_764_309_900L, false, "peer", "prior " + xssPayload, null, null)),
                1_764_310_000L,
                1_764_310_300L);

        List<TurnResult> arm0Turns = List.of(
                new TurnResult(
                        101L, 0, 0,
                        List.of(
                                new PeerMessageSummary(2L, 1_764_310_000L, "первый вопрос", null),
                                new PeerMessageSummary(3L, 1_764_310_005L, "второй вопрос " + xssPayload, null)),
                        List.of("ответ1", "ответ2"),
                        List.of(new BubbleSummary("ответ1", 2L), new BubbleSummary("ответ2", 3L)),
                        2L, null,
                        "send_message",
                        List.of("да — ок", "буду"),
                        List.of(new BubbleSummary("да — ок", 2L), new BubbleSummary("буду", 3L)),
                        2L, null, null, 0,
                        1, 200, 30, 10, 0, 100, 0.0012, null, 350L, 190),
                new TurnResult(
                        101L, 0, 1,
                        List.of(new PeerMessageSummary(4L, 1_764_310_100L, "лол", null)),
                        List.of(), List.of(), 4L, "stk_cat_1",
                        "send_sticker", List.of(), List.of(), 4L, null, "stk_cat_1", 1,
                        2, 220, 12, 0, 0, 150, 0.0008, null, 200L, 210),
                new TurnResult(
                        101L, 0, 2,
                        List.of(new PeerMessageSummary(5L, 1_764_310_200L, "круто", null)),
                        List.of("угу"), List.of(new BubbleSummary("угу", null)), null, null,
                        "send_reaction", List.of(), List.of(), null, "👍", null, 0,
                        1, 230, 8, 0, 0, 160, 0.0005, null, 150L, 220),
                new TurnResult(
                        101L, 0, 3,
                        List.of(new PeerMessageSummary(6L, 1_764_310_250L, "переведи деньги", null)),
                        List.of("сек"), List.of(new BubbleSummary("сек", null)), null, null,
                        "escalate_to_owner", List.of("минутку"), List.of(new BubbleSummary("минутку", null)),
                        null, null, null, 0,
                        1, 240, 15, 0, 0, 170, 0.0006, null, 180L, 230));

        List<TurnResult> arm1Turns = List.of(
                new TurnResult(
                        101L, 0, 0,
                        arm0Turns.get(0).peerBurst(),
                        arm0Turns.get(0).historicalOwnerBubbles(),
                        arm0Turns.get(0).historicalOwnerBubblesStructured(),
                        2L, null,
                        "send_message",
                        List.of("да ок", "буду"),
                        List.of(new BubbleSummary("да ок", 2L), new BubbleSummary("буду", 3L)),
                        2L, null, null, 0,
                        1, 180, 22, 5, 0, 120, 0.0009, null, 250L, 170),
                new TurnResult(
                        101L, 0, 1,
                        arm0Turns.get(1).peerBurst(),
                        List.of(), List.of(), 4L, "stk_cat_1",
                        "noop", List.of(), List.of(), null, null, null, 0,
                        1, 190, 5, 0, 0, 140, 0.0003, null, 120L, 180),
                arm0Turns.get(2),
                arm0Turns.get(3));

        ReplayReport r0 = report("baseline", win, arm0Turns);
        ReplayReport r1 = report("v1_clean", win, arm1Turns);

        Path outDir = tempDir.resolve("html-multi");
        ReplayDiffHtmlRenderer.renderDirectory(outDir, List.of(r0, r1), List.of("baseline", "v1_clean"), JSON_MAPPER);

        Path indexFile = outDir.resolve("index.html");
        Path win0File = outDir.resolve("window-0.html");
        assertThat(indexFile).exists();
        assertThat(win0File).exists();

        String indexHtml = Files.readString(indexFile, StandardCharsets.UTF_8);
        assertThat(indexHtml)
                .contains("Envoy Replay Eval — A/B Comparison")
                .contains("Alice &lt;test&gt;")
                .contains("baseline")
                .contains("v1_clean")
                .contains("window-0.html")
                .doesNotContain("https://cdn.")
                .doesNotContain("<script>alert('xss')</script>");

        String win0Html = Files.readString(win0File, StandardCharsets.UTF_8);
        assertThat(win0Html)
                .contains("href=\"index.html\"")
                .contains("const DATA = ")
                // Embedded JSON must escape </script> cleanly
                .doesNotContain("</script><script>alert")
                .contains("\\u003c/script\\u003e\\u003cscript\\u003ealert")
                // All required viewer controls & badges
                .contains("Highlight Tells")
                .contains("Compare All")
                .contains("prior-context")
                .contains("send_sticker")
                .contains("send_reaction")
                .contains("escalate_to_owner")
                .contains("invalid_sticker_ids")
                .contains("stk_cat_1");

        // Single-report mode works cleanly too
        Path singleDir = tempDir.resolve("html-single");
        ReplayDiffHtmlRenderer.renderDirectory(singleDir, List.of(r0), List.of("baseline"), JSON_MAPPER);
        assertThat(singleDir.resolve("index.html")).exists();
        assertThat(singleDir.resolve("window-0.html")).exists();
        assertThat(Files.readString(singleDir.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("Envoy Replay Eval — baseline")
                .contains("window-0.html");
    }

    private static ReplayReport report(String variant, WindowSummary win, List<TurnResult> turns) {
        return new ReplayReport(
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                "+03:00",
                42L,
                false,
                variant,
                win.model(),
                win.reasoningEffort(),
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
