package com.impatient0.envoy.eval;

import com.impatient0.envoy.eval.ReplayDiffReport.ArmSummary;
import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.PriorMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.eval.StyleTellAnalyzer.StyleMetrics;
import com.impatient0.envoy.llm.LlmUsage;
import com.impatient0.envoy.runner.PromptResourceLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Self-contained offline HTML artifact generator writing {@code index.html} and per-window
 * {@code window-N.html} interactive comparison viewers (ADR 0014 §4).
 * Templates and CSS live as dedicated classpath resources under {@code eval/replay/} and are
 * inlined at render time; zero external CDN dependencies and all dynamic text is HTML- and
 * script-escaped.
 */
public final class ReplayDiffHtmlRenderer {

    private static final String SHARED_CSS_RESOURCE = "eval/replay/replay-report.css";
    private static final String INDEX_TEMPLATE_RESOURCE = "eval/replay/replay-index.html";
    private static final String WINDOW_TEMPLATE_RESOURCE = "eval/replay/replay-window.html";

    private static final String SHARED_CSS = PromptResourceLoader.loadClasspathResource(SHARED_CSS_RESOURCE);
    private static final String INDEX_HTML_TEMPLATE =
            PromptResourceLoader.loadClasspathResource(INDEX_TEMPLATE_RESOURCE);
    private static final String WINDOW_HTML_TEMPLATE =
            PromptResourceLoader.loadClasspathResource(WINDOW_TEMPLATE_RESOURCE);

    private static final String[] ACCENT_PALETTE = {
        "#38bdf8", "#34d399", "#f59e0b", "#fb7185", "#a78bfa", "#2dd4bf"
    };
    private static final DateTimeFormatter TIME_HM = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter SPAN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private ReplayDiffHtmlRenderer() {}

    public static void renderDirectory(
            Path outDir,
            List<ReplayReport> reports,
            List<String> sourceLabels,
            JsonMapper jsonMapper) throws IOException {
        Objects.requireNonNull(outDir, "outDir must not be null");
        Objects.requireNonNull(reports, "reports must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (reports.isEmpty()) {
            throw new IllegalArgumentException("At least one ReplayReport is required for HTML rendering");
        }
        if (Files.exists(outDir) && !Files.isDirectory(outDir)) {
            throw new IllegalArgumentException("--out path must be a directory for --format html: " + outDir);
        }
        Files.createDirectories(outDir);

        ReplayDiffReport diff = ReplayDiffReport.compare(reports, sourceLabels);
        ReplayReport primary = reports.getFirst();
        int windowCount = primary.windows().size();

        Files.writeString(outDir.resolve("index.html"), renderIndexHtml(diff, reports), StandardCharsets.UTF_8);
        for (int w = 0; w < windowCount; w++) {
            String windowHtml = renderWindowHtml(diff, reports, w, windowCount, jsonMapper);
            Files.writeString(outDir.resolve("window-" + w + ".html"), windowHtml, StandardCharsets.UTF_8);
        }
    }

    static String renderIndexHtml(ReplayDiffReport diff, List<ReplayReport> reports) {
        boolean multiArm = diff.arms().size() > 1;
        ArmSummary baseArm = diff.arms().getFirst();
        String title = multiArm
                ? "Envoy Replay Eval — A/B Comparison"
                : "Envoy Replay Eval — " + baseArm.armId();

        StringBuilder warningsHtml = new StringBuilder();
        if (!diff.alignmentWarnings().isEmpty()) {
            warningsHtml.append("<div class=\"warn-banner\"><strong>Alignment Notice:</strong><ul>");
            for (String w : diff.alignmentWarnings()) {
                warningsHtml.append("<li>").append(EvalHtmlSupport.escapeHtml(w)).append("</li>");
            }
            warningsHtml.append("</ul></div>");
        }

        // Section 1: Token, Cache, Cost & Latency Matrix
        StringBuilder armHeaders = new StringBuilder();
        for (int i = 0; i < diff.arms().size(); i++) {
            ArmSummary arm = diff.arms().get(i);
            String accent = ACCENT_PALETTE[i % ACCENT_PALETTE.length];
            armHeaders.append("<th><span class=\"tab-dot\" style=\"background:").append(accent)
                    .append(";display:inline-block;margin-right:6px\"></span>")
                    .append(EvalHtmlSupport.escapeHtml(arm.armId())).append("</th>");
        }

        StringBuilder tokenRows = new StringBuilder();
        appendTokenMatrixRow(tokenRows, "Prompt Variant", diff.arms(), a -> EvalHtmlSupport.escapeHtml(a.promptVariant()));
        appendTokenMatrixRow(tokenRows, "Model / Effort", diff.arms(), a -> EvalHtmlSupport.escapeHtml(
                a.model() + (a.reasoningEffort() == null ? "" : " · " + a.reasoningEffort())));
        appendTokenMatrixRow(tokenRows, "Input tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalInputTokens(), a.deltaVsBaseline().inputTokensDelta(), isBase(diff, a), true));
        appendTokenMatrixRow(tokenRows, "Output tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalOutputTokens(), a.deltaVsBaseline().outputTokensDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(tokenRows, "Reasoning tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalReasoningTokens(), a.deltaVsBaseline().reasoningTokensDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(tokenRows, "Cache read tokens", diff.arms(), a -> Long.toString(a.tokens().totalCacheReadInputTokens()));
        appendTokenMatrixRow(tokenRows, "Cache hit ratio", diff.arms(), a -> formatPctCell(
                a.tokens().cacheHitRatio(), a.deltaVsBaseline().cacheHitRatioDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(tokenRows, "Total cost (USD)", diff.arms(), a -> formatCostCell(
                a.tokens().totalCostUsd(), a.deltaVsBaseline().costUsdDelta(), isBase(diff, a)));
        appendTokenMatrixRow(tokenRows, "Latency p50 (ms)", diff.arms(), a -> formatDoubleLatencyCell(
                a.latencyMs().p50Ms(), a.deltaVsBaseline().p50MsDelta(), isBase(diff, a)));
        appendTokenMatrixRow(tokenRows, "Latency p90 (ms)", diff.arms(), a -> formatDoubleLatencyCell(
                a.latencyMs().p90Ms(), a.deltaVsBaseline().p90MsDelta(), isBase(diff, a)));
        appendTokenMatrixRow(tokenRows, "Latency max (ms)", diff.arms(), a -> formatLongLatencyCell(
                a.latencyMs().maxMs(), a.deltaVsBaseline().maxMsDelta(), isBase(diff, a)));

        // Section 2: Style Tells & Distance-to-Owner-Baseline Matrix
        StyleMetrics owner = diff.ownerBaseline();
        StringBuilder styleRows = new StringBuilder();
        appendOwnerMatrixRow(styleRows, "Em-dash (—) count", Integer.toString(owner.emDashCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().emDashCount(), a.deltaVsBaseline().emDashCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(styleRows, "Guillemet («/») count", Integer.toString(owner.guillemetCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().guillemetCount(), a.deltaVsBaseline().guillemetCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(styleRows, "Markdown tells", Integer.toString(owner.markdownTellCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().markdownTellCount(), a.deltaVsBaseline().markdownTellCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(styleRows, "Avg bubbles / turn", String.format(Locale.ROOT, "%.2f", owner.avgBubblesPerTurn()), diff.arms(),
                a -> formatOwnerDoubleCell(
                        a.envoyStyle().avgBubblesPerTurn(),
                        a.deltaVsBaseline().avgBubblesPerTurnDelta(),
                        a.distanceToOwner().avgBubblesPerTurnError(),
                        a.distanceToOwner().avgBubblesPerTurnAbsErrorDelta(),
                        2,
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Avg chars / bubble", String.format(Locale.ROOT, "%.1f", owner.avgCharsPerBubble()), diff.arms(),
                a -> formatOwnerDoubleCell(
                        a.envoyStyle().avgCharsPerBubble(),
                        a.deltaVsBaseline().avgCharsPerBubbleDelta(),
                        a.distanceToOwner().avgCharsPerBubbleError(),
                        a.distanceToOwner().avgCharsPerBubbleAbsErrorDelta(),
                        1,
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Trailing-period rate", formatPct(owner.trailingPeriodRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().trailingPeriodRate(),
                        a.deltaVsBaseline().trailingPeriodRateDelta(),
                        a.distanceToOwner().trailingPeriodRateError(),
                        a.distanceToOwner().trailingPeriodRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Trailing-question rate", formatPct(owner.trailingQuestionRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().trailingQuestionRate(),
                        a.deltaVsBaseline().trailingQuestionRateDelta(),
                        a.distanceToOwner().trailingQuestionRateError(),
                        a.distanceToOwner().trailingQuestionRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Lowercase rate", formatPct(owner.lowercaseRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().lowercaseRate(),
                        a.deltaVsBaseline().lowercaseRateDelta(),
                        a.distanceToOwner().lowercaseRateError(),
                        a.distanceToOwner().lowercaseRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Emoji rate", formatPct(owner.emojiRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().emojiRate(),
                        a.deltaVsBaseline().emojiRateDelta(),
                        a.distanceToOwner().emojiRateError(),
                        a.distanceToOwner().emojiRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "Short-backchannel rate", formatPct(owner.shortBackchannelRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().shortBackchannelRate(),
                        a.deltaVsBaseline().shortBackchannelRateDelta(),
                        a.distanceToOwner().shortBackchannelRateError(),
                        a.distanceToOwner().shortBackchannelRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "noop rate", formatPct(owner.noopRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().noopRate(),
                        a.deltaVsBaseline().noopRateDelta(),
                        a.distanceToOwner().noopRateError(),
                        a.distanceToOwner().noopRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(styleRows, "reply_to_msg_id count", Integer.toString(owner.replyToMsgIdCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().replyToMsgIdCount(), a.deltaVsBaseline().replyToMsgIdCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(styleRows, "send_reaction count", Integer.toString(owner.sendReactionCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().sendReactionCount(), a.deltaVsBaseline().sendReactionCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(styleRows, "send_sticker count", Integer.toString(owner.sendStickerCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().sendStickerCount(), a.deltaVsBaseline().sendStickerCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(styleRows, "Invalid sticker IDs", Integer.toString(owner.invalidStickerIdCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().invalidStickerIdCount(), a.deltaVsBaseline().invalidStickerIdCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(styleRows, "Mean rate |err| vs owner", "0.00pp", diff.arms(), a -> {
            double errPp = a.distanceToOwner().meanRateAbsError() * 100.0;
            if (isBase(diff, a)) {
                return String.format(Locale.ROOT, "%.2fpp", errPp);
            }
            double deltaPp = a.distanceToOwner().meanRateAbsErrorDeltaVsBaseline() * 100.0;
            return String.format(Locale.ROOT, "%.2fpp %s", errPp, deltaBadge(deltaPp, "pp", true));
        });

        // Section 3: Sampled Windows Directory
        ReplayReport primary = reports.getFirst();
        ZoneId zoneId = safeZoneId(primary.timezone());
        StringBuilder windowsHtml = new StringBuilder();
        if (primary.windows().isEmpty()) {
            windowsHtml.append("<div class=\"empty-state\">No sampled windows in report.</div>");
        } else {
            windowsHtml.append("<div class=\"window-grid\">\n");
            for (int w = 0; w < primary.windows().size(); w++) {
                WindowSummary win = primary.windows().get(w);
                String span = formatSpan(win.sessionStartTimestamp(), win.sessionEndTimestamp(), zoneId);
                windowsHtml.append("<div class=\"window-card\">\n")
                        .append("  <div class=\"window-card-head\">\n")
                        .append("    <div><strong>Window ").append(w).append(" — ").append(EvalHtmlSupport.escapeHtml(win.displayName())).append("</strong>\n")
                        .append("      <div class=\"window-meta\">chat ").append(win.chatId()).append(" · ")
                        .append(EvalHtmlSupport.escapeHtml(win.policyProfile())).append(" · ").append(EvalHtmlSupport.escapeHtml(span)).append("</div>\n")
                        .append("    </div>\n")
                        .append("    <a class=\"btn-link\" href=\"window-").append(w).append(".html\">Open Window ")
                        .append(w).append(" →</a>\n")
                        .append("  </div>\n")
                        .append("  <div class=\"badge-row\">\n")
                        .append("    <span class=\"badge\">B1 ").append(win.block1Tokens()).append("t · B2 ")
                        .append(win.block2Tokens()).append("t · B3 ").append(win.initialBlock3Tokens()).append("t</span>\n")
                        .append("    <span class=\"badge\">style: ").append(EvalHtmlSupport.escapeHtml(win.styleProfileSource())).append("</span>\n")
                        .append("    <span class=\"badge\">pragmatics: ").append(EvalHtmlSupport.escapeHtml(win.pragmaticsSource()))
                        .append(" (").append(win.groundedStickerCount()).append(" stk)</span>\n")
                        .append("  </div>\n")
                        .append("</div>\n");
            }
            windowsHtml.append("</div>");
        }

        // Static CSS precedes dynamic fragments, and single-pass substitution prevents any untrusted
        // display name or arm ID containing literal placeholder tokens from being expanded.
        Map<String, String> placeholders = new LinkedHashMap<>();
        placeholders.put("SHARED_CSS", SHARED_CSS);
        placeholders.put("PAGE_TITLE", EvalHtmlSupport.escapeHtml(title));
        placeholders.put("BASELINE_ARM_ID", EvalHtmlSupport.escapeHtml(diff.baselineArmId()));
        placeholders.put("ARM_COUNT_LABEL", diff.arms().size() + (diff.arms().size() == 1 ? " arm" : " arms"));
        placeholders.put("WINDOWS_TURNS_LABEL", baseArm.windowsSampled() + " windows · " + baseArm.totalTurns() + " turns");
        placeholders.put("ALIGNMENT_WARNINGS", warningsHtml.toString());
        placeholders.put("TOKEN_MATRIX_HEADERS", armHeaders.toString());
        placeholders.put("TOKEN_MATRIX_ROWS", tokenRows.toString());
        placeholders.put("STYLE_MATRIX_HEADERS", armHeaders.toString());
        placeholders.put("STYLE_MATRIX_ROWS", styleRows.toString());
        placeholders.put("SAMPLED_WINDOWS", windowsHtml.toString());
        return EvalHtmlSupport.renderTemplate(INDEX_HTML_TEMPLATE, placeholders);
    }

    static String renderWindowHtml(
            ReplayDiffReport diff,
            List<ReplayReport> reports,
            int windowIdx,
            int totalWindows,
            JsonMapper jsonMapper) {
        ReplayReport primary = reports.getFirst();
        WindowSummary baseWin = primary.windows().get(windowIdx);
        ZoneId zoneId = safeZoneId(primary.timezone());

        Map<Long, String> msgPreviewById = buildMessagePreviewIndex(primary, baseWin, windowIdx);
        List<TurnResult> baseWinTurns = turnsForWindow(primary, baseWin.chatId(), baseWin.windowIndex());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("window_index", windowIdx);
        data.put("total_windows", totalWindows);
        data.put("chat_id", baseWin.chatId());
        data.put("display_name", baseWin.displayName());
        data.put("policy_profile", baseWin.policyProfile());
        data.put("style_profile_source", baseWin.styleProfileSource());
        data.put("pragmatics_source", baseWin.pragmaticsSource());
        data.put("grounded_sticker_count", baseWin.groundedStickerCount());
        data.put("time_span", formatSpan(baseWin.sessionStartTimestamp(), baseWin.sessionEndTimestamp(), zoneId));
        data.put("block1_tokens", baseWin.block1Tokens());
        data.put("block2_tokens", baseWin.block2Tokens());
        data.put("block3_tokens", baseWin.initialBlock3Tokens());
        data.put("prior_history_count", baseWin.initialHistoryMessages());

        List<Map<String, Object>> priorList = new ArrayList<>();
        for (PriorMessageSummary pm : baseWin.priorContext()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("msg_id", pm.msgId());
            entry.put("is_outgoing", pm.isOutgoing());
            entry.put("origin", pm.origin());
            entry.put("text", (pm.text() != null && !pm.text().isEmpty())
                    ? pm.text()
                    : (pm.mediaType() != null ? "[media: " + pm.mediaType() + "]" : "[empty]"));
            entry.put("time", TIME_HM.format(Instant.ofEpochSecond(pm.timestamp()).atZone(zoneId)));
            priorList.add(entry);
        }
        data.put("prior_context", priorList);

        List<Map<String, Object>> turnsData = new ArrayList<>(baseWinTurns.size());
        for (TurnResult t : baseWinTurns) {
            Map<String, Object> turnMap = new LinkedHashMap<>();
            turnMap.put("turn_index", t.turnIndex());
            List<Map<String, Object>> burstList = new ArrayList<>(t.peerBurst().size());
            for (PeerMessageSummary p : t.peerBurst()) {
                Map<String, Object> pMap = new LinkedHashMap<>();
                pMap.put("msg_id", p.msgId());
                pMap.put("text", (p.text() != null && !p.text().isEmpty())
                        ? p.text()
                        : (p.mediaType() != null ? "[media: " + p.mediaType() + "]" : "[empty]"));
                pMap.put("time", TIME_HM.format(Instant.ofEpochSecond(p.timestamp()).atZone(zoneId)));
                burstList.add(pMap);
            }
            turnMap.put("peer_burst", burstList);
            turnMap.put("owner_bubbles", toBubbleMaps(t.historicalOwnerBubblesStructured(), t.historicalOwnerBubbles(), t.historicalReplyToMsgId(), msgPreviewById));
            turnMap.put("owner_sticker_id", t.historicalOwnerStickerId());
            turnMap.put("owner_reply_to_msg_id", t.historicalReplyToMsgId());
            turnMap.put("owner_reply_to_preview", previewFor(t.historicalReplyToMsgId(), msgPreviewById));
            turnsData.add(turnMap);
        }
        data.put("turns", turnsData);

        List<Map<String, Object>> armList = new ArrayList<>(reports.size());
        WindowMetricsSnapshot baseWinMetrics = null;
        for (int i = 0; i < reports.size(); i++) {
            ReplayReport r = reports.get(i);
            ArmSummary armSummary = diff.arms().get(i);
            WindowSummary armWin = findMatchingWindow(r, baseWin.chatId(), baseWin.windowIndex());
            List<TurnResult> armTurns = armWin == null
                    ? List.of()
                    : turnsForWindow(r, armWin.chatId(), armWin.windowIndex());

            WindowMetricsSnapshot winSnap = WindowMetricsSnapshot.fromTurns(armTurns, r.dryRun());
            if (i == 0) {
                baseWinMetrics = winSnap;
            }

            Map<String, Object> summaryMap = new LinkedHashMap<>();
            summaryMap.put("p50_ms", winSnap.p50Ms());
            summaryMap.put("max_ms", winSnap.maxMs());
            summaryMap.put("input_tokens", winSnap.inputTokens());
            summaryMap.put("output_tokens", winSnap.outputTokens());
            summaryMap.put("reasoning_tokens", winSnap.reasoningTokens());
            summaryMap.put("cache_pct", winSnap.cachePct());
            summaryMap.put("cost_usd", winSnap.costUsd());
            summaryMap.put("tool_rounds", winSnap.toolRounds());
            summaryMap.put("block1_tokens", armWin == null ? 0 : armWin.block1Tokens());
            summaryMap.put("block2_tokens", armWin == null ? 0 : armWin.block2Tokens());
            summaryMap.put("block3_tokens", armWin == null ? 0 : armWin.initialBlock3Tokens());
            if (i > 0 && baseWinMetrics != null) {
                summaryMap.put("delta_input_tokens", winSnap.inputTokens() - baseWinMetrics.inputTokens());
                summaryMap.put("delta_output_tokens", winSnap.outputTokens() - baseWinMetrics.outputTokens());
                summaryMap.put("delta_cache_pct", round1(winSnap.cachePct() - baseWinMetrics.cachePct()));
                summaryMap.put("delta_p50_ms", (winSnap.p50Ms() != null && baseWinMetrics.p50Ms() != null)
                        ? round1(winSnap.p50Ms() - baseWinMetrics.p50Ms())
                        : null);
                summaryMap.put("delta_cost_usd", (winSnap.costUsd() != null && baseWinMetrics.costUsd() != null)
                        ? winSnap.costUsd() - baseWinMetrics.costUsd()
                        : null);
            }

            List<Map<String, Object>> armTurnMaps = new ArrayList<>(armTurns.size());
            for (TurnResult mt : armTurns) {
                Map<String, Object> mtMap = new LinkedHashMap<>();
                mtMap.put("action", mt.envoyTerminalAction());
                mtMap.put("executed_actions", mt.envoyExecutedActions());
                mtMap.put("bubbles", toBubbleMaps(mt.envoyBubblesStructured(), mt.envoyBubbles(), mt.envoyReplyToMsgId(), msgPreviewById));
                mtMap.put("reply_to_msg_id", mt.envoyReplyToMsgId());
                mtMap.put("reply_to_preview", previewFor(mt.envoyReplyToMsgId(), msgPreviewById));
                mtMap.put("reaction", mt.envoyReactionEmoji());
                mtMap.put("reactions", mt.envoyReactions());
                mtMap.put("sticker_id", mt.envoyStickerId());
                mtMap.put("sticker_ids", mt.envoyStickerIds());
                mtMap.put("invalid_sticker_id_count", mt.invalidStickerIdCount());
                mtMap.put("latency_ms", mt.latencyMs());
                mtMap.put("tool_rounds", mt.toolRounds());
                mtMap.put("input_tokens", mt.inputTokens());
                mtMap.put("output_tokens", mt.outputTokens());
                mtMap.put("reasoning_tokens", mt.reasoningTokens());
                mtMap.put("cache_read_tokens", mt.cacheReadInputTokens());
                long turnPrompt = LlmUsage.totalInputTokens(mt.inputTokens(), mt.cacheCreationInputTokens(), mt.cacheReadInputTokens());
                mtMap.put("cache_pct", turnPrompt == 0 ? 0.0 : round1(((double) mt.cacheReadInputTokens() / turnPrompt) * 100.0));
                mtMap.put("cost_usd", mt.costUsd());
                armTurnMaps.add(mtMap);
            }

            Map<String, Object> armMap = new LinkedHashMap<>();
            armMap.put("id", armSummary.armId());
            armMap.put("label", armSummary.label());
            armMap.put("variant", armSummary.promptVariant());
            armMap.put("model", armSummary.model());
            armMap.put("sub", (armSummary.reasoningEffort() == null ? "-" : armSummary.reasoningEffort())
                    + " · " + armSummary.promptVariant());
            armMap.put("accent", ACCENT_PALETTE[i % ACCENT_PALETTE.length]);
            armMap.put("summary", summaryMap);
            armMap.put("turns", armTurnMaps);
            armList.add(armMap);
        }
        data.put("arms", armList);

        String escapedJson = EvalHtmlSupport.escapeJsonForScript(jsonMapper.writeValueAsString(data));
        String pageTitle = "Envoy Replay Eval — Window " + windowIdx + " (" + baseWin.displayName() + ")";
        String prevLink = windowIdx > 0
                ? "<a class=\"nav-link\" href=\"window-" + (windowIdx - 1) + ".html\">← Window " + (windowIdx - 1) + "</a>"
                : "<span class=\"nav-link disabled\">← Prev</span>";
        String nextLink = (windowIdx + 1) < totalWindows
                ? "<a class=\"nav-link\" href=\"window-" + (windowIdx + 1) + ".html\">Window " + (windowIdx + 1) + " →</a>"
                : "<span class=\"nav-link disabled\">Next →</span>";

        // Static placeholders precede DATA_JSON, and single-pass substitution prevents literal
        // placeholder tokens inside DATA_JSON or PAGE_TITLE from ever being expanded.
        Map<String, String> placeholders = new LinkedHashMap<>();
        placeholders.put("SHARED_CSS", SHARED_CSS);
        placeholders.put("NAV_PREV", prevLink);
        placeholders.put("NAV_NEXT", nextLink);
        placeholders.put("PAGE_TITLE", EvalHtmlSupport.escapeHtml(pageTitle));
        placeholders.put("DATA_JSON", escapedJson);
        return EvalHtmlSupport.renderTemplate(WINDOW_HTML_TEMPLATE, placeholders);
    }

    private static List<Map<String, Object>> toBubbleMaps(
            List<BubbleSummary> structured,
            List<String> flat,
            Long fallbackReplyTo,
            Map<Long, String> previewIndex) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (structured != null && !structured.isEmpty()) {
            for (BubbleSummary b : structured) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("text", b.text());
                m.put("reply_to_msg_id", b.replyToMsgId());
                m.put("reply_to_preview", previewFor(b.replyToMsgId(), previewIndex));
                out.add(m);
            }
            return out;
        }
        if (flat != null) {
            for (int i = 0; i < flat.size(); i++) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("text", flat.get(i));
                Long rId = i == 0 ? fallbackReplyTo : null;
                m.put("reply_to_msg_id", rId);
                m.put("reply_to_preview", previewFor(rId, previewIndex));
                out.add(m);
            }
        }
        return out;
    }

    private static Map<Long, String> buildMessagePreviewIndex(
            ReplayReport report, WindowSummary win, int windowIdx) {
        Map<Long, String> previews = new LinkedHashMap<>();
        for (PriorMessageSummary pm : win.priorContext()) {
            String preview = (pm.text() != null && !pm.text().isEmpty())
                    ? pm.text()
                    : (pm.mediaType() != null ? "[media: " + pm.mediaType() + "]" : "[empty]");
            previews.put(pm.msgId(), truncate(preview, 80));
        }
        for (TurnResult t : turnsForWindow(report, win.chatId(), win.windowIndex())) {
            for (PeerMessageSummary p : t.peerBurst()) {
                String preview = (p.text() != null && !p.text().isEmpty())
                        ? p.text()
                        : (p.mediaType() != null ? "[media: " + p.mediaType() + "]" : "[empty]");
                previews.put(p.msgId(), truncate(preview, 80));
            }
        }
        return previews;
    }

    private static String previewFor(Long msgId, Map<Long, String> previews) {
        if (msgId == null) {
            return null;
        }
        return previews.get(msgId);
    }

    private static WindowSummary findMatchingWindow(ReplayReport report, long chatId, int windowIndex) {
        for (WindowSummary win : report.windows()) {
            if (win != null && win.chatId() == chatId && win.windowIndex() == windowIndex) {
                return win;
            }
        }
        return null;
    }

    private static List<TurnResult> turnsForWindow(ReplayReport report, long chatId, int windowIndex) {
        return report.turns().stream()
                .filter(t -> t.chatId() == chatId && t.windowIndex() == windowIndex)
                .sorted(Comparator.comparingInt(TurnResult::turnIndex))
                .toList();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max - 1) + "…";
    }

    private static ZoneId safeZoneId(String tz) {
        if (tz == null || tz.isBlank()) {
            return ZoneId.of("+03:00");
        }
        try {
            return ZoneId.of(tz.strip());
        } catch (Exception ex) {
            return ZoneId.of("+03:00");
        }
    }

    private static String formatSpan(long startSec, long endSec, ZoneId zone) {
        if (startSec <= 0 || endSec <= 0) {
            return "-";
        }
        return SPAN_FMT.format(Instant.ofEpochSecond(startSec).atZone(zone))
                + " - "
                + TIME_HM.format(Instant.ofEpochSecond(endSec).atZone(zone))
                + " (" + zone.getId() + ")";
    }

    private static boolean isBase(ReplayDiffReport diff, ArmSummary arm) {
        return !diff.arms().isEmpty() && diff.arms().getFirst().armId().equals(arm.armId());
    }

    private static void appendTokenMatrixRow(
            StringBuilder sb,
            String label,
            List<ArmSummary> arms,
            java.util.function.Function<ArmSummary, String> fn) {
        sb.append("<tr><td>").append(EvalHtmlSupport.escapeHtml(label)).append("</td>");
        for (ArmSummary arm : arms) {
            sb.append("<td class=\"num\">").append(fn.apply(arm)).append("</td>");
        }
        sb.append("</tr>\n");
    }

    private static void appendOwnerMatrixRow(
            StringBuilder sb,
            String label,
            String ownerVal,
            List<ArmSummary> arms,
            java.util.function.Function<ArmSummary, String> fn) {
        sb.append("<tr><td>").append(EvalHtmlSupport.escapeHtml(label)).append("</td><td class=\"num owner-col\">")
                .append(EvalHtmlSupport.escapeHtml(ownerVal)).append("</td>");
        for (ArmSummary arm : arms) {
            sb.append("<td class=\"num\">").append(fn.apply(arm)).append("</td>");
        }
        sb.append("</tr>\n");
    }

    private static String formatLongCell(long value, long delta, boolean base, boolean lowerIsBetter) {
        if (base) {
            return Long.toString(value);
        }
        return value + " " + deltaBadge(delta, "", lowerIsBetter);
    }

    private static String formatPct(double rate) {
        return String.format(Locale.ROOT, "%.2f%%", rate * 100.0);
    }

    private static String formatPctCell(double rate, double delta, boolean base, boolean lowerIsBetter) {
        String s = formatPct(rate);
        if (base) {
            return s;
        }
        return s + " " + deltaBadge(delta * 100.0, "pp", lowerIsBetter);
    }

    private static String formatCostCell(Double cost, Double delta, boolean base) {
        if (cost == null) {
            return "-";
        }
        String s = String.format(Locale.ROOT, "$%.5f", cost);
        if (base || delta == null) {
            return s;
        }
        String cls = Math.abs(delta) < 1e-7 ? "delta-neutral" : (delta < 0 ? "delta-good" : "delta-bad");
        return s + String.format(Locale.ROOT, " <span class=\"delta %s\">%+.5f</span>", cls, delta);
    }

    private static String formatDoubleLatencyCell(Double ms, Double delta, boolean base) {
        if (ms == null) {
            return "-";
        }
        String s = String.format(Locale.ROOT, "%.0f", ms);
        if (base || delta == null) {
            return s;
        }
        return s + " " + deltaBadge(delta, "ms", true);
    }

    private static String formatLongLatencyCell(Long ms, Long delta, boolean base) {
        if (ms == null) {
            return "-";
        }
        if (base || delta == null) {
            return Long.toString(ms);
        }
        return ms + " " + deltaBadge(delta, "ms", true);
    }

    private static String formatOwnerDoubleCell(
            double val, double armDelta, double err, double absErrDelta, int dec, boolean base) {
        String fmt = "%." + dec + "f";
        String valStr = String.format(Locale.ROOT, fmt, val);
        if (base) {
            return valStr + String.format(Locale.ROOT, " <span class=\"delta delta-neutral\">err %+" + dec + "f</span>", err);
        }
        return valStr + " " + deltaBadge(absErrDelta, "", true);
    }

    private static String formatOwnerRateCell(
            double val, double armDelta, double err, double absErrDelta, boolean base) {
        String valStr = formatPct(val);
        if (base) {
            return valStr + String.format(Locale.ROOT, " <span class=\"delta delta-neutral\">err %+.1fpp</span>", err * 100.0);
        }
        return valStr + " " + deltaBadge(absErrDelta * 100.0, "pp", true);
    }

    private static String deltaBadge(double delta, String unit, boolean lowerIsBetter) {
        String cls;
        if (Math.abs(delta) < 1e-6) {
            cls = "delta-neutral";
        } else {
            boolean good = lowerIsBetter ? (delta < 0) : (delta > 0);
            cls = good ? "delta-good" : "delta-bad";
        }
        String num = (Math.abs(delta - Math.rint(delta)) < 1e-6 && unit.isEmpty())
                ? String.format(Locale.ROOT, "%+.0f", delta)
                : String.format(Locale.ROOT, "%+.2f", delta);
        return "<span class=\"delta " + cls + "\">" + num + EvalHtmlSupport.escapeHtml(unit) + "</span>";
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private record WindowMetricsSnapshot(
            Double p50Ms,
            Long maxMs,
            long inputTokens,
            long outputTokens,
            long reasoningTokens,
            double cachePct,
            Double costUsd,
            int toolRounds) {

        static WindowMetricsSnapshot fromTurns(List<TurnResult> turns, boolean dryRun) {
            TokenSummary tok = TokenSummary.fromTurns(turns);
            LatencyQuantiles lat = LatencyQuantiles.fromTurns(turns, dryRun);
            int rounds = turns.stream().mapToInt(TurnResult::toolRounds).sum();
            return new WindowMetricsSnapshot(
                    lat.p50Ms(),
                    lat.maxMs(),
                    tok.totalInputTokens(),
                    tok.totalOutputTokens(),
                    tok.totalReasoningTokens(),
                    round1(tok.cacheHitRatio() * 100.0),
                    tok.totalCostUsd(),
                    rounds);
        }
    }
}
