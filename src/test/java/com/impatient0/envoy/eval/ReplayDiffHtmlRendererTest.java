package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.PriorMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.testsupport.EvalFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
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
                EvalFixtures.turnResult(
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
                EvalFixtures.turnResult(
                        101L, 0, 1,
                        List.of(new PeerMessageSummary(4L, 1_764_310_100L, "лол", null)),
                        List.of(), List.of(), 4L, "stk_cat_1",
                        "send_sticker", List.of(), List.of(), 4L, null, "stk_cat_1", 1,
                        2, 220, 12, 0, 0, 150, 0.0008, null, 200L, 210),
                EvalFixtures.turnResult(
                        101L, 0, 2,
                        List.of(new PeerMessageSummary(5L, 1_764_310_200L, "круто", null)),
                        List.of("угу"), List.of(new BubbleSummary("угу", null)), null, null,
                        "send_reaction", List.of(), List.of(), null, "👍", null, 0,
                        1, 230, 8, 0, 0, 160, 0.0005, null, 150L, 220),
                EvalFixtures.turnResult(
                        101L, 0, 3,
                        List.of(new PeerMessageSummary(6L, 1_764_310_250L, "переведи деньги", null)),
                        List.of("сек"), List.of(new BubbleSummary("сек", null)), null, null,
                        "escalate_to_owner", List.of("минутку"), List.of(new BubbleSummary("минутку", null)),
                        null, null, null, 0,
                        1, 240, 15, 0, 0, 170, 0.0006, null, 180L, 230));

        List<TurnResult> arm1Turns = List.of(
                EvalFixtures.turnResult(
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
                EvalFixtures.turnResult(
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

        // Verify Arm 1+ renders its real turn data on 1-window multi-arm reports (regression for armIndex >= windowCount)
        JsonNode win0Data = extractEmbeddedDataJson(win0Html);
        assertThat(win0Data.path("arms")).hasSize(2);
        assertThat(win0Data.path("arms").get(0).path("turns")).hasSize(4);
        assertThat(win0Data.path("arms").get(1).path("turns")).hasSize(4);
        assertThat(win0Data.path("arms").get(1).path("turns").get(0).path("bubbles").get(0).path("text").asString())
                .isEqualTo("да ок");
        assertThat(win0Data.path("arms").get(1).path("turns").get(1).path("action").asString())
                .isEqualTo("noop");

        // Single-report mode works cleanly too
        Path singleDir = tempDir.resolve("html-single");
        ReplayDiffHtmlRenderer.renderDirectory(singleDir, List.of(r0), List.of("baseline"), JSON_MAPPER);
        assertThat(singleDir.resolve("index.html")).exists();
        assertThat(singleDir.resolve("window-0.html")).exists();
        assertThat(Files.readString(singleDir.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("Envoy Replay Eval — baseline")
                .contains("window-0.html");
    }

    @Test
    void handlesMismatchedWindowCountsAcrossArmsWithoutIndexOutOfBounds() throws Exception {
        WindowSummary win0 = window(101L, "Alice", 0);
        WindowSummary win1 = window(102L, "Bob", 1);

        TurnResult w0Turn = EvalFixtures.turnResult(
                101L, 0, 0,
                List.of(new PeerMessageSummary(1L, 1_764_310_000L, "hi", null)),
                List.of("yo"), List.of(new BubbleSummary("yo", null)), null, null,
                "send_message", List.of("привет"), List.of(new BubbleSummary("привет", null)),
                null, null, null, 0, 1, 100, 10, 0, 0, 50, 0.001, null, 150L, 95);
        TurnResult w1Turn = EvalFixtures.turnResult(
                102L, 1, 0,
                List.of(new PeerMessageSummary(2L, 1_764_320_000L, "ping", null)),
                List.of("ok"), List.of(new BubbleSummary("ok", null)), null, null,
                "send_message", List.of("ага"), List.of(new BubbleSummary("ага", null)),
                null, null, null, 0, 1, 120, 12, 0, 0, 60, 0.001, null, 160L, 110);

        ReplayReport twoWindowArm0 = new ReplayReport(
                "messages.db", "envoy.db", null, "config/policies.yaml", "+03:00", 42L, false,
                "baseline", "google:gemini-4-hydrogen", "low", 60, 2, 1, 2, 2, 2, 2,
                TokenSummary.fromTurns(List.of(w0Turn, w1Turn)),
                LatencyQuantiles.fromTurns(List.of(w0Turn, w1Turn), false),
                StyleTellAnalyzer.analyze(List.of(w0Turn, w1Turn)),
                List.of(win0, win1),
                List.of(w0Turn, w1Turn));

        // Arm 1 has only window 0 (shorter than primary)
        ReplayReport oneWindowArm1 = report("v1_clean", win0, List.of(w0Turn));
        // Arm 2 has window 1 first, window 0 second (out-of-order / mismatched)
        ReplayReport reorderedArm2 = new ReplayReport(
                "messages.db", "envoy.db", null, "config/policies.yaml", "+03:00", 42L, false,
                "v2_b2_tool_excerpts", "google:gemini-4-hydrogen", "low", 60, 2, 1, 2, 2, 2, 2,
                TokenSummary.fromTurns(List.of(w1Turn, w0Turn)),
                LatencyQuantiles.fromTurns(List.of(w1Turn, w0Turn), false),
                StyleTellAnalyzer.analyze(List.of(w1Turn, w0Turn)),
                List.of(win1, win0),
                List.of(w1Turn, w0Turn));

        Path outDir = tempDir.resolve("html-mismatched");
        ReplayDiffHtmlRenderer.renderDirectory(
                outDir,
                List.of(twoWindowArm0, oneWindowArm1, reorderedArm2),
                List.of("baseline", "v1_clean", "v2_b2_tool_excerpts"),
                JSON_MAPPER);

        assertThat(outDir.resolve("index.html")).exists();
        assertThat(outDir.resolve("window-0.html")).exists();
        assertThat(outDir.resolve("window-1.html")).exists();

        JsonNode w0Data = extractEmbeddedDataJson(Files.readString(outDir.resolve("window-0.html"), StandardCharsets.UTF_8));
        assertThat(w0Data.path("arms").get(0).path("turns")).hasSize(1);
        assertThat(w0Data.path("arms").get(1).path("turns")).hasSize(1);
        assertThat(w0Data.path("arms").get(2).path("turns")).hasSize(1);

        JsonNode w1Data = extractEmbeddedDataJson(Files.readString(outDir.resolve("window-1.html"), StandardCharsets.UTF_8));
        assertThat(w1Data.path("arms").get(0).path("turns")).hasSize(1);
        assertThat(w1Data.path("arms").get(1).path("turns")).isEmpty();
        assertThat(w1Data.path("arms").get(2).path("turns")).hasSize(1);
        assertThat(w1Data.path("arms").get(2).path("turns").get(0).path("bubbles").get(0).path("text").asString())
                .isEqualTo("ага");
    }

    @Test
    void rendersMultiActionWriteBatchTurnsWithOrderedBadgesAndAllModalities() throws Exception {
        WindowSummary win = window(101L, "Alice", 0);
        TurnResult batchTurn = new TurnResult(
                101L, 0, 0,
                List.of(new PeerMessageSummary(1L, 1_764_310_000L, "dinner at 7?", null)),
                List.of("yes"), List.of(new BubbleSummary("yes", 1L)), 1L, "stk_cat_1",
                "write_batch",
                List.of("on my way!"),
                List.of(new BubbleSummary("on my way!", 1L)),
                1L, "🔥", "stk_cat_1",
                List.of("send_reaction", "send_message", "send_sticker"),
                List.of("🔥"),
                List.of("stk_cat_1"),
                0, 1, 150, 25, 0, 0, 80, 0.001, null, 200L, 140);

        ReplayReport batchReport = report("batch_arm", win, List.of(batchTurn));
        Path outDir = tempDir.resolve("html-batch");
        ReplayDiffHtmlRenderer.renderDirectory(outDir, List.of(batchReport), List.of("batch_arm"), JSON_MAPPER);

        String win0Html = Files.readString(outDir.resolve("window-0.html"), StandardCharsets.UTF_8);
        assertThat(win0Html)
                .contains("renderActionBadges")
                .contains("mt.reactions")
                .contains("mt.sticker_ids");

        JsonNode win0Data = extractEmbeddedDataJson(win0Html);
        JsonNode turnData = win0Data.path("arms").get(0).path("turns").get(0);
        assertThat(turnData.path("action").asString()).isEqualTo("write_batch");
        assertThat(turnData.path("executed_actions")).hasSize(3);
        assertThat(turnData.path("executed_actions").get(0).asString()).isEqualTo("send_reaction");
        assertThat(turnData.path("executed_actions").get(1).asString()).isEqualTo("send_message");
        assertThat(turnData.path("executed_actions").get(2).asString()).isEqualTo("send_sticker");
        assertThat(turnData.path("reactions").get(0).asString()).isEqualTo("🔥");
        assertThat(turnData.path("sticker_ids").get(0).asString()).isEqualTo("stk_cat_1");
        assertThat(turnData.path("bubbles").get(0).path("text").asString()).isEqualTo("on my way!");
    }

    @Test
    void doesNotExpandTemplatePlaceholdersEmbeddedInDataOrTitle() throws Exception {
        String sentinel = "literal {{SHARED_CSS}} {{DATA_JSON}} {{PAGE_TITLE}} {{NAV_PREV}} {{NAV_NEXT}} {{TOKEN_MATRIX_ROWS}} $1";
        WindowSummary win = window(101L, "Alice " + sentinel, 0);
        TurnResult turn = EvalFixtures.turnResult(
                101L, 0, 0,
                List.of(new PeerMessageSummary(1L, 1_764_310_000L, "peer " + sentinel, null)),
                List.of("owner " + sentinel),
                List.of(new BubbleSummary("owner " + sentinel, null)),
                null, null,
                "send_message",
                List.of("envoy " + sentinel),
                List.of(new BubbleSummary("envoy " + sentinel, null)),
                null, null, null, 0, 1, 100, 10, 0, 0, 50, 0.001, null, 150L, 95);

        ReplayReport r = report("arm_" + sentinel, win, List.of(turn));
        Path outDir = tempDir.resolve("html-placeholder-injection");
        ReplayDiffHtmlRenderer.renderDirectory(outDir, List.of(r), List.of("arm_" + sentinel), JSON_MAPPER);

        String indexHtml = Files.readString(outDir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(countOccurrences(indexHtml, "--bg: #0e1621;")).isEqualTo(1);
        assertThat(indexHtml).contains("Alice " + sentinel);
        assertThat(indexHtml).contains("arm_" + sentinel);

        String win0Html = Files.readString(outDir.resolve("window-0.html"), StandardCharsets.UTF_8);
        assertThat(countOccurrences(win0Html, "--bg: #0e1621;")).isEqualTo(1);
        assertThat(win0Html).contains("<title>Envoy Replay Eval — Window 0 (Alice " + sentinel + ")</title>");

        JsonNode win0Data = extractEmbeddedDataJson(win0Html);
        assertThat(win0Data.path("display_name").asString()).isEqualTo("Alice " + sentinel);
        assertThat(win0Data.path("turns").get(0).path("peer_burst").get(0).path("text").asString())
                .isEqualTo("peer " + sentinel);
        assertThat(win0Data.path("arms").get(0).path("turns").get(0).path("bubbles").get(0).path("text").asString())
                .isEqualTo("envoy " + sentinel);
    }

    @Test
    void sharedEvalHtmlSupportEscapesHtmlAndJsonForScript() {
        assertThat(EvalHtmlSupport.escapeHtml(null)).isEmpty();
        assertThat(EvalHtmlSupport.escapeHtml("")).isEmpty();
        assertThat(EvalHtmlSupport.escapeHtml("<a & \"b\" 'c'>")).isEqualTo("&lt;a &amp; &quot;b&quot; &#39;c&#39;&gt;");

        assertThat(EvalHtmlSupport.escapeJsonForScript(null)).isEqualTo("null");
        assertThat(EvalHtmlSupport.escapeJsonForScript("a&b<c>d\u2028e\u2029f"))
                .isEqualTo("a\\u0026b\\u003cc\\u003ed\\u2028e\\u2029f");
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static JsonNode extractEmbeddedDataJson(String html) throws Exception {
        String marker = "const DATA = ";
        int start = html.indexOf(marker);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int jsonStart = start + marker.length();
        int jsonEnd = html.indexOf(";\n", jsonStart);
        assertThat(jsonEnd).isGreaterThan(jsonStart);
        String json = html.substring(jsonStart, jsonEnd)
                .replace("\\u003c", "<")
                .replace("\\u003e", ">")
                .replace("\\u0026", "&");
        return JSON_MAPPER.readTree(json);
    }

    private static WindowSummary window(long chatId, String name, int windowIdx) {
        return new WindowSummary(
                chatId, name, windowIdx, "friend", "google:gemini-4-hydrogen", "low",
                true, ReplayReport.STYLE_SOURCE_CURATED, ReplayReport.PRAGMATICS_SOURCE_CURATED, 1,
                List.of("send_message"), 100, 200, 300, 2, List.of(),
                1_764_310_000L, 1_764_310_100L);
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
