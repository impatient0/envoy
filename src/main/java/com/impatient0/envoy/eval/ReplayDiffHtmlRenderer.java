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
 * Zero external CDN dependencies; all dynamic text is HTML- and script-escaped.
 */
public final class ReplayDiffHtmlRenderer {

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
        StringBuilder sb = new StringBuilder();
        boolean multiArm = diff.arms().size() > 1;
        ArmSummary baseArm = diff.arms().getFirst();
        String title = multiArm
                ? "Envoy Replay Eval — A/B Comparison"
                : "Envoy Replay Eval — " + baseArm.armId();

        sb.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n")
                .append("<meta charset=\"UTF-8\" />\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" />\n")
                .append("<title>").append(escapeHtml(title)).append("</title>\n")
                .append("<style>\n").append(sharedCss()).append(indexCss()).append("</style>\n")
                .append("</head>\n<body>\n");

        sb.append("<div class=\"topbar\"><div class=\"topbar-inner\">\n")
                .append("<div class=\"header-row\">\n")
                .append("  <div class=\"chat-title\"><h1>").append(escapeHtml(title)).append("</h1>\n")
                .append("    <span class=\"badge\">baseline: ").append(escapeHtml(diff.baselineArmId())).append("</span>\n")
                .append("    <span class=\"badge\">").append(diff.arms().size()).append(diff.arms().size() == 1 ? " arm" : " arms").append("</span>\n")
                .append("    <span class=\"badge\">").append(baseArm.windowsSampled()).append(" windows · ")
                .append(baseArm.totalTurns()).append(" turns</span>\n")
                .append("  </div>\n")
                .append("</div>\n")
                .append("</div></div>\n");

        sb.append("<div class=\"container\">\n");

        if (!diff.alignmentWarnings().isEmpty()) {
            sb.append("<div class=\"warn-banner\"><strong>Alignment Notice:</strong><ul>");
            for (String w : diff.alignmentWarnings()) {
                sb.append("<li>").append(escapeHtml(w)).append("</li>");
            }
            sb.append("</ul></div>\n");
        }

        // Section 1: Token, Cache, Cost & Latency Matrix
        sb.append("<section class=\"panel\">\n<h2>Token, Prefix Cache, Cost &amp; Latency Matrix</h2>\n")
                .append("<div class=\"table-wrap\"><table><thead><tr><th>Metric</th>");
        for (int i = 0; i < diff.arms().size(); i++) {
            ArmSummary arm = diff.arms().get(i);
            String accent = ACCENT_PALETTE[i % ACCENT_PALETTE.length];
            sb.append("<th><span class=\"tab-dot\" style=\"background:").append(accent)
                    .append(";display:inline-block;margin-right:6px\"></span>")
                    .append(escapeHtml(arm.armId())).append("</th>");
        }
        sb.append("</tr></thead><tbody>\n");
        appendTokenMatrixRow(sb, "Prompt Variant", diff.arms(), a -> escapeHtml(a.promptVariant()));
        appendTokenMatrixRow(sb, "Model / Effort", diff.arms(), a -> escapeHtml(
                a.model() + (a.reasoningEffort() == null ? "" : " · " + a.reasoningEffort())));
        appendTokenMatrixRow(sb, "Input tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalInputTokens(), a.deltaVsBaseline().inputTokensDelta(), isBase(diff, a), true));
        appendTokenMatrixRow(sb, "Output tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalOutputTokens(), a.deltaVsBaseline().outputTokensDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(sb, "Reasoning tokens", diff.arms(), a -> formatLongCell(
                a.tokens().totalReasoningTokens(), a.deltaVsBaseline().reasoningTokensDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(sb, "Cache read tokens", diff.arms(), a -> Long.toString(a.tokens().totalCacheReadInputTokens()));
        appendTokenMatrixRow(sb, "Cache hit ratio", diff.arms(), a -> formatPctCell(
                a.tokens().cacheHitRatio(), a.deltaVsBaseline().cacheHitRatioDelta(), isBase(diff, a), false));
        appendTokenMatrixRow(sb, "Total cost (USD)", diff.arms(), a -> formatCostCell(
                a.tokens().totalCostUsd(), a.deltaVsBaseline().costUsdDelta(), isBase(diff, a)));
        appendTokenMatrixRow(sb, "Latency p50 (ms)", diff.arms(), a -> formatDoubleLatencyCell(
                a.latencyMs().p50Ms(), a.deltaVsBaseline().p50MsDelta(), isBase(diff, a)));
        appendTokenMatrixRow(sb, "Latency p90 (ms)", diff.arms(), a -> formatDoubleLatencyCell(
                a.latencyMs().p90Ms(), a.deltaVsBaseline().p90MsDelta(), isBase(diff, a)));
        appendTokenMatrixRow(sb, "Latency max (ms)", diff.arms(), a -> formatLongLatencyCell(
                a.latencyMs().maxMs(), a.deltaVsBaseline().maxMsDelta(), isBase(diff, a)));
        sb.append("</tbody></table></div>\n</section>\n");

        // Section 2: Style Tells & Distance-to-Owner-Baseline Matrix
        StyleMetrics owner = diff.ownerBaseline();
        sb.append("<section class=\"panel\">\n<h2>Style Tells &amp; Distance-to-Owner-Baseline</h2>\n")
                .append("<div class=\"table-wrap\"><table><thead><tr><th>Metric</th><th>Historical Owner</th>");
        for (int i = 0; i < diff.arms().size(); i++) {
            ArmSummary arm = diff.arms().get(i);
            String accent = ACCENT_PALETTE[i % ACCENT_PALETTE.length];
            sb.append("<th><span class=\"tab-dot\" style=\"background:").append(accent)
                    .append(";display:inline-block;margin-right:6px\"></span>")
                    .append(escapeHtml(arm.armId())).append("</th>");
        }
        sb.append("</tr></thead><tbody>\n");
        appendOwnerMatrixRow(sb, "Em-dash (—) count", Integer.toString(owner.emDashCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().emDashCount(), a.deltaVsBaseline().emDashCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(sb, "Guillemet («/») count", Integer.toString(owner.guillemetCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().guillemetCount(), a.deltaVsBaseline().guillemetCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(sb, "Markdown tells", Integer.toString(owner.markdownTellCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().markdownTellCount(), a.deltaVsBaseline().markdownTellCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(sb, "Avg bubbles / turn", String.format(Locale.ROOT, "%.2f", owner.avgBubblesPerTurn()), diff.arms(),
                a -> formatOwnerDoubleCell(
                        a.envoyStyle().avgBubblesPerTurn(),
                        a.deltaVsBaseline().avgBubblesPerTurnDelta(),
                        a.distanceToOwner().avgBubblesPerTurnError(),
                        a.distanceToOwner().avgBubblesPerTurnAbsErrorDelta(),
                        2,
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Avg chars / bubble", String.format(Locale.ROOT, "%.1f", owner.avgCharsPerBubble()), diff.arms(),
                a -> formatOwnerDoubleCell(
                        a.envoyStyle().avgCharsPerBubble(),
                        a.deltaVsBaseline().avgCharsPerBubbleDelta(),
                        a.distanceToOwner().avgCharsPerBubbleError(),
                        a.distanceToOwner().avgCharsPerBubbleAbsErrorDelta(),
                        1,
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Trailing-period rate", formatPct(owner.trailingPeriodRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().trailingPeriodRate(),
                        a.deltaVsBaseline().trailingPeriodRateDelta(),
                        a.distanceToOwner().trailingPeriodRateError(),
                        a.distanceToOwner().trailingPeriodRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Trailing-question rate", formatPct(owner.trailingQuestionRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().trailingQuestionRate(),
                        a.deltaVsBaseline().trailingQuestionRateDelta(),
                        a.distanceToOwner().trailingQuestionRateError(),
                        a.distanceToOwner().trailingQuestionRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Lowercase rate", formatPct(owner.lowercaseRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().lowercaseRate(),
                        a.deltaVsBaseline().lowercaseRateDelta(),
                        a.distanceToOwner().lowercaseRateError(),
                        a.distanceToOwner().lowercaseRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Emoji rate", formatPct(owner.emojiRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().emojiRate(),
                        a.deltaVsBaseline().emojiRateDelta(),
                        a.distanceToOwner().emojiRateError(),
                        a.distanceToOwner().emojiRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "Short-backchannel rate", formatPct(owner.shortBackchannelRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().shortBackchannelRate(),
                        a.deltaVsBaseline().shortBackchannelRateDelta(),
                        a.distanceToOwner().shortBackchannelRateError(),
                        a.distanceToOwner().shortBackchannelRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "noop rate", formatPct(owner.noopRate()), diff.arms(),
                a -> formatOwnerRateCell(
                        a.envoyStyle().noopRate(),
                        a.deltaVsBaseline().noopRateDelta(),
                        a.distanceToOwner().noopRateError(),
                        a.distanceToOwner().noopRateAbsErrorDelta(),
                        isBase(diff, a)));
        appendOwnerMatrixRow(sb, "reply_to_msg_id count", Integer.toString(owner.replyToMsgIdCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().replyToMsgIdCount(), a.deltaVsBaseline().replyToMsgIdCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(sb, "send_reaction count", Integer.toString(owner.sendReactionCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().sendReactionCount(), a.deltaVsBaseline().sendReactionCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(sb, "send_sticker count", Integer.toString(owner.sendStickerCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().sendStickerCount(), a.deltaVsBaseline().sendStickerCountDelta(), isBase(diff, a), false));
        appendOwnerMatrixRow(sb, "Invalid sticker IDs", Integer.toString(owner.invalidStickerIdCount()), diff.arms(),
                a -> formatLongCell(a.envoyStyle().invalidStickerIdCount(), a.deltaVsBaseline().invalidStickerIdCountDelta(), isBase(diff, a), true));
        appendOwnerMatrixRow(sb, "Mean rate |err| vs owner", "0.00pp", diff.arms(), a -> {
            double errPp = a.distanceToOwner().meanRateAbsError() * 100.0;
            if (isBase(diff, a)) {
                return String.format(Locale.ROOT, "%.2fpp", errPp);
            }
            double deltaPp = a.distanceToOwner().meanRateAbsErrorDeltaVsBaseline() * 100.0;
            return String.format(Locale.ROOT, "%.2fpp %s", errPp, deltaBadge(deltaPp, "pp", true));
        });
        sb.append("</tbody></table></div>\n</section>\n");

        // Section 3: Sampled Windows Directory
        ReplayReport primary = reports.getFirst();
        ZoneId zoneId = safeZoneId(primary.timezone());
        sb.append("<section class=\"panel\">\n<h2>Sampled Windows</h2>\n");
        if (primary.windows().isEmpty()) {
            sb.append("<div class=\"empty-state\">No sampled windows in report.</div>\n");
        } else {
            sb.append("<div class=\"window-grid\">\n");
            for (int w = 0; w < primary.windows().size(); w++) {
                WindowSummary win = primary.windows().get(w);
                String span = formatSpan(win.sessionStartTimestamp(), win.sessionEndTimestamp(), zoneId);
                sb.append("<div class=\"window-card\">\n")
                        .append("  <div class=\"window-card-head\">\n")
                        .append("    <div><strong>Window ").append(w).append(" — ").append(escapeHtml(win.displayName())).append("</strong>\n")
                        .append("      <div class=\"window-meta\">chat ").append(win.chatId()).append(" · ")
                        .append(escapeHtml(win.policyProfile())).append(" · ").append(escapeHtml(span)).append("</div>\n")
                        .append("    </div>\n")
                        .append("    <a class=\"btn-link\" href=\"window-").append(w).append(".html\">Open Window ")
                        .append(w).append(" →</a>\n")
                        .append("  </div>\n")
                        .append("  <div class=\"badge-row\">\n")
                        .append("    <span class=\"badge\">B1 ").append(win.block1Tokens()).append("t · B2 ")
                        .append(win.block2Tokens()).append("t · B3 ").append(win.initialBlock3Tokens()).append("t</span>\n")
                        .append("    <span class=\"badge\">style: ").append(escapeHtml(win.styleProfileSource())).append("</span>\n")
                        .append("    <span class=\"badge\">pragmatics: ").append(escapeHtml(win.pragmaticsSource()))
                        .append(" (").append(win.groundedStickerCount()).append(" stk)</span>\n")
                        .append("  </div>\n")
                        .append("</div>\n");
            }
            sb.append("</div>\n");
        }
        sb.append("</section>\n</div>\n</body>\n</html>\n");
        return sb.toString();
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

        String escapedJson = escapeJsonForScript(jsonMapper.writeValueAsString(data));
        String pageTitle = "Envoy Replay Eval — Window " + windowIdx + " (" + baseWin.displayName() + ")";
        String prevLink = windowIdx > 0
                ? "<a class=\"nav-link\" href=\"window-" + (windowIdx - 1) + ".html\">← Window " + (windowIdx - 1) + "</a>"
                : "<span class=\"nav-link disabled\">← Prev</span>";
        String nextLink = (windowIdx + 1) < totalWindows
                ? "<a class=\"nav-link\" href=\"window-" + (windowIdx + 1) + ".html\">Window " + (windowIdx + 1) + " →</a>"
                : "<span class=\"nav-link disabled\">Next →</span>";

        return WINDOW_HTML_TEMPLATE
                .replace("{{PAGE_TITLE}}", escapeHtml(pageTitle))
                .replace("{{NAV_PREV}}", prevLink)
                .replace("{{NAV_NEXT}}", nextLink)
                .replace("{{DATA_JSON}}", escapedJson)
                .replace("{{SHARED_CSS}}", sharedCss());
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
        sb.append("<tr><td>").append(escapeHtml(label)).append("</td>");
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
        sb.append("<tr><td>").append(escapeHtml(label)).append("</td><td class=\"num owner-col\">")
                .append(escapeHtml(ownerVal)).append("</td>");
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
        return "<span class=\"delta " + cls + "\">" + num + escapeHtml(unit) + "</span>";
    }

    static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    static String escapeJsonForScript(String json) {
        if (json == null) {
            return "null";
        }
        return json.replace("&", "\\u0026")
                .replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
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

    private static String sharedCss() {
        return """
                  :root {
                    --bg: #0e1621;
                    --surface: #17212b;
                    --surface-2: #1f2c3a;
                    --border: #283747;
                    --text: #e8eef5;
                    --muted: #8a9bb0;
                    --peer-bg: #182533;
                    --owner-bg: #1f3b4d;
                    --owner-border: #2e5973;
                    --accent: #38bdf8;
                    --ok: #34d399;
                    --warn: #fbbf24;
                    --danger: #f87171;
                    --radius: 14px;
                    --font: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, Helvetica, Arial, sans-serif;
                    --mono: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
                  }
                  * { box-sizing: border-box; }
                  body {
                    margin: 0;
                    background: var(--bg);
                    color: var(--text);
                    font-family: var(--font);
                    font-size: 14px;
                    line-height: 1.45;
                  }
                  .topbar {
                    position: sticky;
                    top: 0;
                    z-index: 20;
                    background: rgba(14, 22, 33, 0.94);
                    backdrop-filter: blur(12px);
                    border-bottom: 1px solid var(--border);
                    padding: 12px 20px 10px;
                  }
                  .topbar-inner {
                    max-width: 1180px;
                    margin: 0 auto;
                    display: flex;
                    flex-direction: column;
                    gap: 10px;
                  }
                  .header-row {
                    display: flex;
                    align-items: center;
                    justify-content: space-between;
                    flex-wrap: wrap;
                    gap: 10px;
                  }
                  .chat-title {
                    display: flex;
                    align-items: baseline;
                    gap: 10px;
                    flex-wrap: wrap;
                  }
                  .chat-title h1 { margin: 0; font-size: 17px; font-weight: 600; }
                  .badge {
                    font-size: 11px;
                    font-family: var(--mono);
                    padding: 2px 7px;
                    border-radius: 999px;
                    background: var(--surface-2);
                    color: var(--muted);
                    border: 1px solid var(--border);
                  }
                  .tab-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--tab-accent, var(--accent)); }
                  .container {
                    max-width: 1180px;
                    margin: 18px auto 60px;
                    padding: 0 20px;
                    display: flex;
                    flex-direction: column;
                    gap: 18px;
                  }
                  .delta {
                    font-family: var(--mono);
                    font-size: 10.5px;
                    padding: 1px 5px;
                    border-radius: 6px;
                    margin-left: 4px;
                  }
                  .delta-good { background: rgba(52, 211, 153, 0.14); color: #34d399; }
                  .delta-bad { background: rgba(248, 113, 113, 0.16); color: #f87171; }
                  .delta-neutral { background: rgba(138, 155, 176, 0.14); color: var(--muted); }
                """;
    }

    private static String indexCss() {
        return """
                  .panel {
                    background: var(--surface);
                    border: 1px solid var(--border);
                    border-radius: var(--radius);
                    padding: 16px;
                  }
                  .panel h2 { margin: 0 0 12px; font-size: 15px; font-weight: 600; }
                  .table-wrap { overflow-x: auto; }
                  table { width: 100%; border-collapse: collapse; font-size: 13px; }
                  th, td { padding: 8px 10px; border-bottom: 1px solid var(--border); text-align: left; }
                  th { color: var(--muted); font-weight: 600; font-size: 12px; white-space: nowrap; }
                  td.num, th.num { text-align: right; font-family: var(--mono); white-space: nowrap; }
                  td.owner-col { color: #7dd3fc; }
                  .warn-banner {
                    background: rgba(251, 191, 36, 0.12);
                    border: 1px solid rgba(251, 191, 36, 0.35);
                    color: #fde68a;
                    padding: 10px 14px;
                    border-radius: 10px;
                    font-size: 13px;
                  }
                  .warn-banner ul { margin: 6px 0 0 18px; padding: 0; }
                  .window-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(320px, 1fr)); gap: 12px; }
                  .window-card {
                    background: var(--surface-2);
                    border: 1px solid var(--border);
                    border-radius: 12px;
                    padding: 12px 14px;
                    display: flex;
                    flex-direction: column;
                    gap: 10px;
                  }
                  .window-card-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 10px; }
                  .window-meta { font-size: 11.5px; color: var(--muted); font-family: var(--mono); margin-top: 2px; }
                  .badge-row { display: flex; flex-wrap: wrap; gap: 6px; }
                  .btn-link {
                    text-decoration: none;
                    color: #e0f2fe;
                    background: #1d354d;
                    border: 1px solid #38bdf8;
                    padding: 5px 10px;
                    border-radius: 8px;
                    font-size: 12px;
                    white-space: nowrap;
                  }
                  .btn-link:hover { background: #264869; }
                """;
    }

    private static final String WINDOW_HTML_TEMPLATE = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            <meta charset="UTF-8" />
            <meta name="viewport" content="width=device-width, initial-scale=1.0" />
            <title>{{PAGE_TITLE}}</title>
            <style>
            {{SHARED_CSS}}
              .nav-row {
                display: flex;
                align-items: center;
                gap: 8px;
                flex-wrap: wrap;
                font-size: 12px;
              }
              .nav-link {
                text-decoration: none;
                color: var(--text);
                background: var(--surface);
                border: 1px solid var(--border);
                padding: 4px 9px;
                border-radius: 8px;
                font-family: var(--mono);
              }
              .nav-link:hover { border-color: var(--accent); }
              .nav-link.disabled { opacity: 0.4; pointer-events: none; }
              .controls-row {
                display: flex;
                align-items: center;
                justify-content: space-between;
                flex-wrap: wrap;
                gap: 8px;
              }
              .model-tabs { display: flex; flex-wrap: wrap; gap: 6px; }
              .tab-btn {
                appearance: none;
                border: 1px solid var(--border);
                background: var(--surface);
                color: var(--muted);
                padding: 6px 11px;
                border-radius: 10px;
                cursor: pointer;
                font-family: var(--font);
                font-size: 12.5px;
                display: inline-flex;
                align-items: center;
                gap: 7px;
              }
              .tab-btn:hover { color: var(--text); border-color: #3d5269; }
              .tab-btn.active {
                color: #fff;
                background: var(--surface-2);
                border-color: var(--tab-accent, var(--accent));
                box-shadow: 0 0 0 1px var(--tab-accent, var(--accent)) inset;
              }
              .tab-sub { font-size: 11px; opacity: 0.75; font-family: var(--mono); }
              .kbd {
                font-family: var(--mono);
                font-size: 10px;
                padding: 1px 4px;
                border-radius: 4px;
                background: rgba(255,255,255,0.07);
                color: var(--muted);
              }
              .right-controls { display: flex; align-items: center; gap: 8px; }
              .toggle-btn {
                appearance: none;
                border: 1px solid var(--border);
                background: var(--surface);
                color: var(--muted);
                padding: 6px 10px;
                border-radius: 10px;
                cursor: pointer;
                font-size: 12px;
                display: inline-flex;
                align-items: center;
                gap: 6px;
              }
              .toggle-btn.active { background: #1d354d; color: #fff; border-color: #38bdf8; }
              .summary-strip {
                display: flex;
                flex-wrap: wrap;
                gap: 14px;
                align-items: center;
                padding: 8px 12px;
                background: var(--surface);
                border: 1px solid var(--border);
                border-radius: 10px;
                font-size: 12px;
              }
              .stat { display: flex; align-items: baseline; gap: 5px; }
              .stat-label { color: var(--muted); font-size: 11px; }
              .stat-val { font-family: var(--mono); font-weight: 600; color: var(--text); }
              .tok-bar-wrap { display: inline-flex; align-items: center; gap: 6px; }
              .tok-bar, .mini-tok-bar {
                height: 7px;
                border-radius: 999px;
                background: #243447;
                overflow: hidden;
                display: flex;
              }
              .tok-bar { width: 72px; }
              .mini-tok-bar { width: 48px; height: 6px; }
              .tok-bar-out { background: #34d399; height: 100%; }
              .tok-bar-reason { background: #f59e0b; height: 100%; }
              details.prior-context {
                background: var(--surface);
                border: 1px solid var(--border);
                border-radius: var(--radius);
                padding: 10px 14px;
              }
              details.prior-context summary { cursor: pointer; color: var(--muted); font-size: 12.5px; font-weight: 500; user-select: none; }
              .prior-list { margin-top: 12px; display: flex; flex-direction: column; gap: 6px; opacity: 0.82; }
              .mini-msg { max-width: 72%; padding: 6px 10px; border-radius: 11px; font-size: 13px; white-space: pre-wrap; word-wrap: break-word; }
              .mini-msg.in { align-self: flex-start; background: var(--peer-bg); border: 1px solid #223347; }
              .mini-msg.out { align-self: flex-end; background: var(--owner-bg); border: 1px solid var(--owner-border); }
              .mini-meta { font-size: 10.5px; color: var(--muted); font-family: var(--mono); margin-left: 6px; }
              .turn-card {
                background: rgba(23, 33, 43, 0.55);
                border: 1px solid var(--border);
                border-radius: var(--radius);
                padding: 14px 16px;
                display: flex;
                flex-direction: column;
                gap: 12px;
              }
              .turn-header {
                display: flex;
                align-items: center;
                justify-content: space-between;
                font-size: 11.5px;
                color: var(--muted);
                font-family: var(--mono);
                border-bottom: 1px solid rgba(40, 55, 71, 0.7);
                padding-bottom: 6px;
              }
              .peer-burst { display: flex; flex-direction: column; align-items: flex-start; gap: 5px; }
              .bubble { padding: 7px 11px; border-radius: 13px; max-width: 85%; word-wrap: break-word; }
              .bubble-text { white-space: pre-wrap; word-wrap: break-word; }
              .bubble.peer { background: var(--peer-bg); border: 1px solid #26394e; border-bottom-left-radius: 4px; }
              .bubble.peer::after { content: ""; display: block; clear: both; }
              .bubble-meta { float: right; margin-left: 10px; margin-top: 5px; font-size: 10.5px; line-height: 1; color: var(--muted); font-family: var(--mono); }
              .response-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; align-items: start; }
              .response-grid.compare-mode { grid-template-columns: 1fr; }
              @media (max-width: 820px) { .response-grid { grid-template-columns: 1fr; } }
              .lane { background: var(--surface); border: 1px solid var(--border); border-radius: 12px; padding: 10px 12px; display: flex; flex-direction: column; gap: 8px; }
              .lane.owner-lane { border-color: var(--owner-border); background: rgba(31, 59, 77, 0.28); }
              .lane.model-lane { border-color: color-mix(in srgb, var(--lane-accent, var(--accent)) 45%, var(--border)); }
              .lane-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; font-size: 12px; font-weight: 600; }
              .lane-title { display: inline-flex; align-items: center; gap: 6px; }
              .action-pills { display: inline-flex; flex-wrap: wrap; gap: 4px; align-items: center; }
              .action-pill { font-family: var(--mono); font-size: 10.5px; padding: 2px 7px; border-radius: 999px; font-weight: 600; }
              .action-send { background: rgba(52, 211, 153, 0.14); color: #34d399; border: 1px solid rgba(52, 211, 153, 0.3); }
              .action-sticker { background: rgba(167, 139, 250, 0.16); color: #c4b5fd; border: 1px solid rgba(167, 139, 250, 0.35); }
              .action-escalate { background: rgba(248, 113, 113, 0.14); color: #f87171; border: 1px solid rgba(248, 113, 113, 0.35); }
              .action-noop { background: rgba(148, 163, 184, 0.14); color: #94a3b8; border: 1px solid rgba(148, 163, 184, 0.3); }
              .action-react { background: rgba(251, 191, 36, 0.14); color: #fbbf24; border: 1px solid rgba(251, 191, 36, 0.3); }
              .bubbles-col { display: flex; flex-direction: column; gap: 5px; align-items: flex-start; }
              .bubble-wrap { display: flex; flex-direction: column; gap: 3px; max-width: 100%; }
              .bubble.owner { background: var(--owner-bg); border: 1px solid var(--owner-border); max-width: 100%; white-space: pre-wrap; }
              .bubble.model { background: var(--surface-2); border: 1px solid color-mix(in srgb, var(--lane-accent, var(--accent)) 30%, var(--border)); max-width: 100%; white-space: pre-wrap; }
              .reply-quote {
                font-size: 11.5px;
                color: var(--muted);
                border-left: 2px solid var(--lane-accent, var(--accent));
                padding: 2px 8px;
                background: rgba(255,255,255,0.03);
                border-radius: 0 6px 6px 0;
                font-family: var(--mono);
              }
              .sticker-badge, .reaction-badge {
                display: inline-flex;
                align-items: center;
                gap: 6px;
                padding: 5px 10px;
                border-radius: 10px;
                background: var(--surface-2);
                border: 1px solid var(--border);
                font-size: 12.5px;
              }
              .sticker-badge code { font-family: var(--mono); color: #c4b5fd; }
              .warn-badge { color: #fca5a5; font-weight: 600; }
              .empty-state { font-style: italic; color: var(--muted); font-size: 12.5px; padding: 4px 2px; }
              .telemetry {
                margin-top: 2px;
                padding-top: 7px;
                border-top: 1px dashed rgba(138, 155, 176, 0.22);
                display: flex;
                flex-wrap: wrap;
                gap: 10px;
                align-items: center;
                font-size: 11px;
                font-family: var(--mono);
                color: var(--muted);
              }
              .telemetry span strong { color: var(--text); font-weight: 600; }
              .mini-tok { display: inline-flex; align-items: center; gap: 5px; }
              .compare-subgrid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
              @media (max-width: 820px) { .compare-subgrid { grid-template-columns: 1fr; } }
              mark.tell { background: rgba(248, 113, 113, 0.28); color: #fecaca; padding: 0 2px; border-radius: 3px; }
              .legend { font-size: 11px; color: var(--muted); display: flex; gap: 12px; align-items: center; margin-left: auto; }
              .legend i { display: inline-block; width: 8px; height: 8px; border-radius: 2px; margin-right: 4px; vertical-align: middle; }
            </style>
            </head>
            <body>
            <div class="topbar">
              <div class="topbar-inner">
                <div class="nav-row">
                  <a class="nav-link" href="index.html">← Overview</a>
                  {{NAV_PREV}}
                  {{NAV_NEXT}}
                </div>
                <div class="header-row">
                  <div class="chat-title">
                    <h1 id="title"></h1>
                    <span class="badge" id="meta-chat"></span>
                    <span class="badge" id="meta-span"></span>
                    <span class="badge" id="meta-prompt"></span>
                    <span class="badge" id="meta-style"></span>
                  </div>
                  <div class="right-controls">
                    <button class="toggle-btn" id="btn-tells" title="Highlight typography tells (—, «», **)">Highlight Tells</button>
                    <button class="toggle-btn" id="btn-compare" title="Toggle all arms side-by-side (shortcut: C)">
                      Compare All <span class="kbd">C</span>
                    </button>
                  </div>
                </div>
                <div class="controls-row">
                  <div class="model-tabs" id="model-tabs"></div>
                </div>
                <div class="summary-strip" id="summary-strip"></div>
              </div>
            </div>

            <div class="container">
              <details class="prior-context">
                <summary id="prior-summary"></summary>
                <div class="prior-list" id="prior-list"></div>
              </details>
              <div id="turns-root"></div>
            </div>

            <script>
            const DATA = {{DATA_JSON}};

            let activeArmIdx = 0;
            let compareMode = false;
            let highlightTells = true;

            function esc(str) {
              return String(str ?? "")
                .replace(/&/g, "&amp;")
                .replace(/</g, "&lt;")
                .replace(/>/g, "&gt;")
                .replace(/"/g, "&quot;")
                .replace(/'/g, "&#39;");
            }

            function formatText(str) {
              let s = esc(str);
              if (highlightTells) {
                s = s.replace(/(—|«|»|\\*\\*)/g, '<mark class="tell">$1</mark>');
              }
              return s;
            }

            function fmtMs(ms) {
              if (ms === null || ms === undefined) return "-";
              return ms >= 1000 ? (ms / 1000).toFixed(2) + "s" : Math.round(ms) + "ms";
            }

            function fmtCost(c) {
              if (c === null || c === undefined) return "n/a";
              return "$" + Number(c).toFixed(4);
            }

            function deltaTag(val, unit, lowerIsBetter) {
              if (val === null || val === undefined) return "";
              const abs = Math.abs(val);
              let cls = "delta-neutral";
              if (abs > 1e-6) {
                const good = lowerIsBetter ? val < 0 : val > 0;
                cls = good ? "delta-good" : "delta-bad";
              }
              const txt = (unit === "$")
                ? (val >= 0 ? "+$" : "-$") + Math.abs(val).toFixed(4)
                : (val >= 0 ? "+" : "") + (Number.isInteger(val) ? val : val.toFixed(1)) + unit;
              return `<span class="delta ${cls}">${esc(txt)}</span>`;
            }

            function actionBadge(act) {
              if (act === "send_message" || act === "edit_message" || act === "delete_message" || act === "mark_as_read" || act === "write_batch") {
                return `<span class="action-pill action-send">${esc(act)}</span>`;
              }
              if (act === "send_sticker") return '<span class="action-pill action-sticker">send_sticker</span>';
              if (act === "escalate_to_owner") return '<span class="action-pill action-escalate">escalate_to_owner</span>';
              if (act === "send_reaction") return '<span class="action-pill action-react">send_reaction</span>';
              return `<span class="action-pill action-noop">${esc(act)}</span>`;
            }

            function renderActionBadges(mt) {
              const actions = (Array.isArray(mt.executed_actions) && mt.executed_actions.length > 0)
                ? mt.executed_actions
                : [mt.action];
              return `<div class="action-pills">${actions.map(actionBadge).join("")}</div>`;
            }

            function renderTokBar(outTok, reasonTok, barClass = "mini-tok-bar") {
              const total = outTok + reasonTok;
              const outPct = total > 0 ? Math.round((outTok / total) * 100) : 0;
              const rPct = total > 0 ? 100 - outPct : 0;
              return `
                <span class="${barClass}" title="Output: ${outTok} tok | Reasoning: ${reasonTok} tok">
                  <span class="tok-bar-out" style="width:${outPct}%"></span>
                  <span class="tok-bar-reason" style="width:${rPct}%"></span>
                </span>`;
            }

            function renderBubblesWithQuotes(bubbles, bubbleClass, quoteAccent) {
              return `<div class="bubbles-col">` + bubbles.map(b => {
                const quote = b.reply_to_msg_id
                  ? `<div class="reply-quote" style="--lane-accent:${quoteAccent}">↩ #${b.reply_to_msg_id}${b.reply_to_preview ? ": " + esc(b.reply_to_preview) : ""}</div>`
                  : "";
                return `<div class="bubble-wrap">${quote}<div class="bubble ${bubbleClass}">${formatText(b.text)}</div></div>`;
              }).join("") + `</div>`;
            }

            function renderHeader() {
              document.getElementById("title").textContent = `Window ${DATA.window_index} — ${DATA.display_name}`;
              document.getElementById("meta-chat").textContent = `chat ${DATA.chat_id} · ${DATA.policy_profile}`;
              document.getElementById("meta-span").textContent = DATA.time_span;
              document.getElementById("meta-prompt").textContent = `B1 ${DATA.block1_tokens}t · B2 ${DATA.block2_tokens}t · B3 ${DATA.block3_tokens}t`;
              document.getElementById("meta-style").textContent = `style: ${DATA.style_profile_source} · pragmatics: ${DATA.pragmatics_source} (${DATA.grounded_sticker_count} stk)`;

              const priorEl = document.getElementById("prior-list");
              document.getElementById("prior-summary").textContent =
                `Prior chat context (${DATA.prior_context.length} of ${DATA.prior_history_count} messages in Block 3 before Turn 0) — click to expand`;
              priorEl.innerHTML = DATA.prior_context.map(m =>
                `<div class="mini-msg ${m.is_outgoing ? "out" : "in"}"><span class="bubble-text">${esc(m.text)}</span><span class="mini-meta">${m.is_outgoing ? (m.origin === "daemon" ? "envoy" : "you") : "peer"} · ${esc(m.time)}</span></div>`
              ).join("");
            }

            function renderTabs() {
              const el = document.getElementById("model-tabs");
              el.innerHTML = DATA.arms.map((m, idx) => `
                <button class="tab-btn ${!compareMode && idx === activeArmIdx ? "active" : ""}"
                        style="--tab-accent:${m.accent}"
                        onclick="selectArm(${idx})">
                  <span class="tab-dot"></span>
                  <span>${esc(m.label)}</span>
                  <span class="tab-sub">${esc(m.sub)}</span>
                  ${idx < 9 ? `<span class="kbd">${idx + 1}</span>` : ""}
                </button>
              `).join("");

              document.getElementById("btn-compare").classList.toggle("active", compareMode);
              document.getElementById("btn-tells").classList.toggle("active", highlightTells);
            }

            function renderSummary() {
              const el = document.getElementById("summary-strip");
              if (compareMode) {
                el.innerHTML = DATA.arms.map(m => {
                  const s = m.summary;
                  return `
                    <div class="stat">
                      <span class="tab-dot" style="background:${m.accent}"></span>
                      <span class="stat-label">${esc(m.label)}:</span>
                      <span class="stat-val">${fmtMs(s.p50_ms)} p50 ${deltaTag(s.delta_p50_ms, "ms", true)} · ${fmtCost(s.cost_usd)} · ${s.cache_pct}% cache ${deltaTag(s.delta_cache_pct, "pp", false)} · ${s.output_tokens}o/${s.reasoning_tokens}r</span>
                    </div>`;
                }).join("");
                return;
              }

              const m = DATA.arms[activeArmIdx];
              const s = m.summary;
              el.innerHTML = `
                <div class="stat"><span class="stat-label">Variant</span><span class="stat-val">${esc(m.variant)}</span></div>
                <div class="stat"><span class="stat-label">Latency p50 / max</span><span class="stat-val">${fmtMs(s.p50_ms)} / ${fmtMs(s.max_ms)} ${deltaTag(s.delta_p50_ms, "ms", true)}</span></div>
                <div class="stat"><span class="stat-label">Window Cost</span><span class="stat-val">${fmtCost(s.cost_usd)} ${deltaTag(s.delta_cost_usd, "$", true)}</span></div>
                <div class="stat"><span class="stat-label">Cache Hit</span><span class="stat-val">${s.cache_pct}% ${deltaTag(s.delta_cache_pct, "pp", false)}</span></div>
                <div class="stat tok-bar-wrap">
                  <span class="stat-label">Out vs Reason</span>
                  ${renderTokBar(s.output_tokens, s.reasoning_tokens, "tok-bar")}
                  <span class="stat-val">${s.output_tokens} / ${s.reasoning_tokens} ${deltaTag(s.delta_output_tokens, "", false)}</span>
                </div>
                <div class="stat"><span class="stat-label">Tool Rounds</span><span class="stat-val">${s.tool_rounds}</span></div>
                <div class="legend">
                  <span><i style="background:#34d399"></i>Output</span>
                  <span><i style="background:#f59e0b"></i>Reasoning</span>
                </div>
              `;
            }

            function renderArmLane(arm, turnIdx) {
              const mt = arm.turns[turnIdx];
              if (!mt) {
                return `<div class="lane model-lane" style="--lane-accent:${arm.accent}"><div class="empty-state">(no turn data)</div></div>`;
              }
              const executedActions = (Array.isArray(mt.executed_actions) && mt.executed_actions.length > 0)
                ? mt.executed_actions
                : [mt.action];
              const reactions = (Array.isArray(mt.reactions) && mt.reactions.length > 0)
                ? mt.reactions
                : (mt.reaction ? [mt.reaction] : []);
              const stickerIds = (Array.isArray(mt.sticker_ids) && mt.sticker_ids.length > 0)
                ? mt.sticker_ids
                : (mt.sticker_id ? [mt.sticker_id] : []);

              let bodyHtml = "";
              for (const r of reactions) {
                bodyHtml += `<div class="reaction-badge">Reacted with <span>${esc(r)}</span></div>`;
              }
              if (reactions.length === 0 && executedActions.includes("send_reaction")) {
                bodyHtml += `<div class="reaction-badge">Reacted with <span>?</span></div>`;
              }
              if (mt.action === "escalate_to_owner" || executedActions.includes("escalate_to_owner")) {
                bodyHtml += `<div class="empty-state">Escalated to owner</div>`;
              }
              if (Array.isArray(mt.bubbles) && mt.bubbles.length > 0) {
                bodyHtml += renderBubblesWithQuotes(mt.bubbles, "model", arm.accent);
              }
              if (stickerIds.length > 0) {
                if ((!mt.bubbles || mt.bubbles.length === 0) && mt.reply_to_msg_id) {
                  bodyHtml += `<div class="reply-quote" style="--lane-accent:${arm.accent}">↩ #${mt.reply_to_msg_id}${mt.reply_to_preview ? ": " + esc(mt.reply_to_preview) : ""}</div>`;
                }
                for (const sid of stickerIds) {
                  bodyHtml += `<div class="sticker-badge">Sticker <code>${esc(sid)}</code></div>`;
                }
              }
              if (!bodyHtml) {
                bodyHtml = `<div class="empty-state">No reply (${esc(mt.action)})</div>`;
              }

              const invalidStickerHtml = mt.invalid_sticker_id_count > 0
                ? `<span class="warn-badge">invalid_sticker_ids: ${mt.invalid_sticker_id_count}</span>`
                : "";

              return `
                <div class="lane model-lane" style="--lane-accent:${arm.accent}">
                  <div class="lane-head">
                    <span class="lane-title">
                      <span class="tab-dot" style="background:${arm.accent}"></span>
                      ${esc(arm.label)} <span class="tab-sub">(${esc(arm.sub)})</span>
                    </span>
                    ${renderActionBadges(mt)}
                  </div>
                  ${bodyHtml}
                  <div class="telemetry">
                    <span><strong>${fmtMs(mt.latency_ms)}</strong></span>
                    <span>cost <strong>${fmtCost(mt.cost_usd)}</strong></span>
                    <span class="mini-tok">
                      ${renderTokBar(mt.output_tokens, mt.reasoning_tokens)}
                      <strong>${mt.output_tokens}</strong> out / <strong>${mt.reasoning_tokens}</strong> rsn
                    </span>
                    <span>cache <strong>${mt.cache_pct}%</strong></span>
                    <span>rounds <strong>${mt.tool_rounds}</strong></span>
                    ${invalidStickerHtml}
                  </div>
                </div>
              `;
            }

            function renderTurns() {
              const root = document.getElementById("turns-root");
              root.innerHTML = DATA.turns.map((t, idx) => {
                const peerHtml = t.peer_burst.map(p =>
                  `<div class="bubble peer"><span class="bubble-text">${esc(p.text)}</span><span class="bubble-meta">#${p.msg_id} · ${esc(p.time)}</span></div>`
                ).join("");

                let ownerBody = "";
                if (t.owner_bubbles.length > 0) {
                  ownerBody += renderBubblesWithQuotes(t.owner_bubbles, "owner", "#5ea8cc");
                }
                if (t.owner_sticker_id) {
                  if (t.owner_bubbles.length === 0 && t.owner_reply_to_msg_id) {
                    ownerBody += `<div class="reply-quote" style="--lane-accent:#5ea8cc">↩ #${t.owner_reply_to_msg_id}${t.owner_reply_to_preview ? ": " + esc(t.owner_reply_to_preview) : ""}</div>`;
                  }
                  ownerBody += `<div class="sticker-badge">Sticker <code>${esc(t.owner_sticker_id)}</code></div>`;
                }
                if (t.owner_bubbles.length === 0 && !t.owner_sticker_id) {
                  ownerBody = `<div class="empty-state">(no text — media or empty turn)</div>`;
                }

                const ownerCountLabel = t.owner_sticker_id && t.owner_bubbles.length === 0
                  ? "sticker"
                  : `${t.owner_bubbles.length} bubble${t.owner_bubbles.length === 1 ? "" : "s"}`;

                const ownerLane = `
                  <div class="lane owner-lane">
                    <div class="lane-head">
                      <span class="lane-title">You (Canonical)</span>
                      <span class="badge">${esc(ownerCountLabel)}</span>
                    </div>
                    ${ownerBody}
                  </div>
                `;

                let responsesHtml = "";
                if (compareMode) {
                  const allArms = DATA.arms.map(a => renderArmLane(a, idx)).join("");
                  responsesHtml = `
                    <div class="response-grid compare-mode">
                      ${ownerLane}
                      <div class="compare-subgrid">${allArms}</div>
                    </div>`;
                } else {
                  responsesHtml = `
                    <div class="response-grid">
                      ${ownerLane}
                      ${renderArmLane(DATA.arms[activeArmIdx], idx)}
                    </div>`;
                }

                return `
                  <div class="turn-card">
                    <div class="turn-header">
                      <span>TURN ${t.turn_index}</span>
                      <span>${t.peer_burst.length} peer msg${t.peer_burst.length === 1 ? "" : "s"} → teacher-forced after turn</span>
                    </div>
                    <div class="peer-burst">${peerHtml}</div>
                    ${responsesHtml}
                  </div>
                `;
              }).join("");
            }

            function selectArm(idx) {
              activeArmIdx = idx;
              compareMode = false;
              renderAll();
            }

            function renderAll() {
              renderTabs();
              renderSummary();
              renderTurns();
            }

            document.getElementById("btn-compare").addEventListener("click", () => {
              compareMode = !compareMode;
              renderAll();
            });
            document.getElementById("btn-tells").addEventListener("click", () => {
              highlightTells = !highlightTells;
              renderAll();
            });
            document.addEventListener("keydown", (e) => {
              if (e.target.tagName === "INPUT" || e.target.tagName === "TEXTAREA") return;
              const maxKey = Math.min(9, DATA.arms.length);
              if (e.key >= "1" && e.key <= String(maxKey)) {
                selectArm(Number(e.key) - 1);
              } else if (e.key.toLowerCase() === "c") {
                compareMode = !compareMode;
                renderAll();
              }
            });

            renderHeader();
            renderAll();
            </script>
            </body>
            </html>
            """;
}
