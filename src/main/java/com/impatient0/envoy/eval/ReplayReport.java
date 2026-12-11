package com.impatient0.envoy.eval;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.llm.LlmUsage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic evaluation report and Markdown/JSON formatter for {@link HistoricalReplayEvaluator} (ADR 0003 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReplayReport(
        @JsonProperty("db_path") String dbPath,
        @JsonProperty("envoy_db_path") String envoyDbPath,
        @JsonProperty("style_profile_path") String styleProfilePath,
        @JsonProperty("policies_path") String policiesPath,
        @JsonProperty("timezone") String timezone,
        @JsonProperty("seed") long seed,
        @JsonProperty("dry_run") boolean dryRun,
        @JsonProperty("prompt_variant") String promptVariant,
        @JsonProperty("model_override") String modelOverride,
        @JsonProperty("reasoning_effort_override") String reasoningEffortOverride,
        @JsonProperty("session_gap_min") int sessionGapMin,
        @JsonProperty("windows_requested") int windowsRequested,
        @JsonProperty("turns_per_window") int turnsPerWindow,
        @JsonProperty("contacts_loaded") int contactsLoaded,
        @JsonProperty("contacts_evaluated") int contactsEvaluated,
        @JsonProperty("windows_sampled") int windowsSampled,
        @JsonProperty("total_turns") int totalTurns,
        @JsonProperty("tokens") TokenSummary tokens,
        @JsonProperty("latency_ms") LatencyQuantiles latencyMs,
        @JsonProperty("style_tells") StyleTellAnalyzer.StyleComparison styleTells,
        @JsonProperty("windows") List<WindowSummary> windows,
        @JsonProperty("turns") List<TurnResult> turns) {

    public static final String STYLE_SOURCE_CURATED = "curated";
    public static final String STYLE_SOURCE_JSON = "json";
    public static final String STYLE_SOURCE_COLD_START = "cold_start_voice_notes";
    public static final String PRAGMATICS_SOURCE_CURATED = "curated";
    public static final String PRAGMATICS_SOURCE_NONE = "none";
    public static final int MAX_PRIOR_CONTEXT_MESSAGES = 20;

    public ReplayReport {
        promptVariant = (promptVariant == null || promptVariant.isBlank())
                ? PromptFormatVariant.BASELINE.id()
                : promptVariant.strip();
        windows = windows == null ? List.of() : List.copyOf(windows);
        turns = turns == null ? List.of() : List.copyOf(turns);
    }

    public ReplayReport(
            String dbPath,
            String envoyDbPath,
            String styleProfilePath,
            String policiesPath,
            String timezone,
            long seed,
            boolean dryRun,
            String modelOverride,
            String reasoningEffortOverride,
            int sessionGapMin,
            int windowsRequested,
            int turnsPerWindow,
            int contactsLoaded,
            int contactsEvaluated,
            int windowsSampled,
            int totalTurns,
            TokenSummary tokens,
            LatencyQuantiles latencyMs,
            StyleTellAnalyzer.StyleComparison styleTells,
            List<WindowSummary> windows,
            List<TurnResult> turns) {
        this(
                dbPath,
                envoyDbPath,
                styleProfilePath,
                policiesPath,
                timezone,
                seed,
                dryRun,
                PromptFormatVariant.BASELINE.id(),
                modelOverride,
                reasoningEffortOverride,
                sessionGapMin,
                windowsRequested,
                turnsPerWindow,
                contactsLoaded,
                contactsEvaluated,
                windowsSampled,
                totalTurns,
                tokens,
                latencyMs,
                styleTells,
                windows,
                turns);
    }

    public String formatJson(JsonMapper mapper) {
        Objects.requireNonNull(mapper, "mapper must not be null");
        JsonMapper pretty = mapper.rebuild().enable(SerializationFeature.INDENT_OUTPUT).build();
        return pretty.writeValueAsString(this);
    }

    public String formatMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Envoy Offline Historical Replay Evaluation (ADR 0003 §2)\n\n");
        sb.append("- **DB:** `").append(nullToDash(dbPath)).append("`\n");
        if (envoyDbPath != null) {
            sb.append("- **Envoy DB:** `").append(envoyDbPath).append("`\n");
        }
        if (styleProfilePath != null) {
            sb.append("- **Style Profile JSON:** `").append(styleProfilePath).append("`\n");
        }
        sb.append("- **Policies:** `").append(nullToDash(policiesPath)).append("`\n");
        sb.append(String.format(
                Locale.ROOT,
                "- **Timezone:** `%s` | **Seed:** `%d` | **Session Gap:** `%d min` | **Prompt Variant:** `%s` | **Dry Run:** `%s`%n",
                nullToDash(timezone),
                seed,
                sessionGapMin,
                nullToDash(promptVariant),
                dryRun));
        if (modelOverride != null || reasoningEffortOverride != null) {
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Overrides:** model=`%s`, reasoning_effort=`%s`%n",
                    modelOverride == null ? "-" : modelOverride,
                    reasoningEffortOverride == null ? "-" : reasoningEffortOverride));
        }
        sb.append(String.format(
                Locale.ROOT,
                "- **Coverage:** %d contacts evaluated / %d loaded | %d / %d windows sampled | %d turns%n%n",
                contactsEvaluated,
                contactsLoaded,
                windowsSampled,
                windowsRequested,
                totalTurns));

        sb.append("## Aggregate Token, Cache, Cost & Latency Summary\n\n");
        sb.append("| Metric | Value |\n");
        sb.append("| --- | ---: |\n");
        sb.append("| Input tokens | ").append(tokens.totalInputTokens()).append(" |\n");
        sb.append("| Output tokens | ").append(tokens.totalOutputTokens()).append(" |\n");
        sb.append("| Reasoning tokens | ").append(tokens.totalReasoningTokens()).append(" |\n");
        sb.append("| Cache creation input tokens | ").append(tokens.totalCacheCreationInputTokens()).append(" |\n");
        sb.append("| Cache read input tokens | ").append(tokens.totalCacheReadInputTokens()).append(" |\n");
        sb.append(String.format(Locale.ROOT, "| Cache hit ratio | %.2f%% |%n", tokens.cacheHitRatio() * 100.0));
        sb.append("| Total cost (USD) | ")
                .append(tokens.totalCostUsd() == null ? "-" : String.format(Locale.ROOT, "$%.6f", tokens.totalCostUsd()))
                .append(" |\n");
        sb.append("| Total cost (RUB) | ")
                .append(tokens.totalCostRub() == null ? "-" : String.format(Locale.ROOT, "%.4f", tokens.totalCostRub()))
                .append(" |\n");
        sb.append("| Latency p50 / p90 / max (ms) | ")
                .append(formatLatencyCell(latencyMs))
                .append(" |\n\n");

        sb.append("## Style-Tell Lint Comparison (Envoy `send_message` vs. Historical Owner)\n\n");
        StyleTellAnalyzer.StyleMetrics envoy = styleTells.envoy();
        StyleTellAnalyzer.StyleMetrics baseline = styleTells.historicalBaseline();
        sb.append("| Metric | Envoy | Historical Owner |\n");
        sb.append("| --- | ---: | ---: |\n");
        sb.append(metricRow("Total turns", Integer.toString(envoy.totalTurns()), Integer.toString(baseline.totalTurns())));
        sb.append(metricRow("Reply turns", Integer.toString(envoy.replyTurns()), Integer.toString(baseline.replyTurns())));
        sb.append(metricRow("Total bubbles", Integer.toString(envoy.totalBubbles()), Integer.toString(baseline.totalBubbles())));
        sb.append(metricRow("Em-dash (`—`) count", Integer.toString(envoy.emDashCount()), Integer.toString(baseline.emDashCount())));
        sb.append(metricRow("Guillemet (`«`/`»`) count", Integer.toString(envoy.guillemetCount()), Integer.toString(baseline.guillemetCount())));
        sb.append(metricRow("Markdown tells (`**`, headers, bullets)", Integer.toString(envoy.markdownTellCount()), Integer.toString(baseline.markdownTellCount())));
        sb.append(metricRow("Trailing-period rate", formatPct(envoy.trailingPeriodRate()), formatPct(baseline.trailingPeriodRate())));
        sb.append(metricRow("Trailing-question rate", formatPct(envoy.trailingQuestionRate()), formatPct(baseline.trailingQuestionRate())));
        sb.append(metricRow("Emoji rate", formatPct(envoy.emojiRate()), formatPct(baseline.emojiRate())));
        sb.append(metricRow("Lowercase rate", formatPct(envoy.lowercaseRate()), formatPct(baseline.lowercaseRate())));
        sb.append(metricRow("Short-backchannel rate", formatPct(envoy.shortBackchannelRate()), formatPct(baseline.shortBackchannelRate())));
        sb.append(metricRow("Avg bubbles / turn", String.format(Locale.ROOT, "%.2f", envoy.avgBubblesPerTurn()), String.format(Locale.ROOT, "%.2f", baseline.avgBubblesPerTurn())));
        sb.append(metricRow("Avg chars / bubble", String.format(Locale.ROOT, "%.1f", envoy.avgCharsPerBubble()), String.format(Locale.ROOT, "%.1f", baseline.avgCharsPerBubble())));
        sb.append(metricRow("`noop` rate", formatPct(envoy.noopRate()) + " (" + envoy.noopCount() + ")", formatPct(baseline.noopRate()) + " (" + baseline.noopCount() + ")"));
        sb.append(metricRow("`reply_to_msg_id` count", Integer.toString(envoy.replyToMsgIdCount()), Integer.toString(baseline.replyToMsgIdCount())));
        sb.append(metricRow("`send_reaction` count", Integer.toString(envoy.sendReactionCount()), Integer.toString(baseline.sendReactionCount())));
        sb.append(metricRow("`send_sticker` count", Integer.toString(envoy.sendStickerCount()), Integer.toString(baseline.sendStickerCount())));
        sb.append(metricRow("Invalid sticker ID attempts", Integer.toString(envoy.invalidStickerIdCount()), Integer.toString(baseline.invalidStickerIdCount())));
        sb.append('\n');

        if (windows.isEmpty()) {
            sb.append("_No qualifying windows matched the configured filters and `--turns-per-window` threshold._\n");
            return sb.toString();
        }

        Map<String, List<TurnResult>> turnsByWindow = new LinkedHashMap<>();
        for (TurnResult turn : turns) {
            String key = turn.chatId() + "#" + turn.windowIndex();
            turnsByWindow.computeIfAbsent(key, ignored -> new ArrayList<>()).add(turn);
        }

        sb.append("## Sampled Windows & Side-by-Side Transcripts\n\n");
        for (WindowSummary win : windows) {
            sb.append(String.format(
                    Locale.ROOT,
                    "### Window %d — %s (`chat_id=%d`)%n%n",
                    win.windowIndex(),
                    win.displayName(),
                    win.chatId()));
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Profile:** `%s` | **Model:** `%s` | **Reasoning:** `%s` | **Style Profile:** `%s` | **Pragmatics:** `%s` (%d grounded stickers)%n",
                    win.policyProfile(),
                    win.model(),
                    win.reasoningEffort(),
                    win.styleProfileSource(),
                    win.pragmaticsSource(),
                    win.groundedStickerCount()));
            sb.append(String.format(
                    Locale.ROOT,
                    "- **Prompt Blocks (est. tokens):** Block1=%d, Block2=%d, InitialBlock3=%d (%d msgs) | **Tools:** `%s`%n%n",
                    win.block1Tokens(),
                    win.block2Tokens(),
                    win.initialBlock3Tokens(),
                    win.initialHistoryMessages(),
                    String.join(", ", win.toolNames())));

            List<TurnResult> winTurns = turnsByWindow.getOrDefault(win.chatId() + "#" + win.windowIndex(), List.of());
            for (TurnResult turn : winTurns) {
                sb.append(String.format(Locale.ROOT, "#### Turn %d%n%n", turn.turnIndex()));
                sb.append("- **Peer burst:** ")
                        .append(formatPeerBurst(turn.peerBurst()))
                        .append('\n');
                sb.append("- **Historical owner:** ")
                        .append(formatHistoricalOwnerDetail(turn))
                        .append('\n');
                sb.append("- **Envoy (")
                        .append(formatEnvoyActionHeader(turn))
                        .append("):** ")
                        .append(formatEnvoyActionDetail(turn))
                        .append('\n');
                sb.append(String.format(
                        Locale.ROOT,
                        "- **Usage:** rounds=%d, in=%d, out=%d, reasoning=%d, cache_write=%d, cache_read=%d, est_prompt=%d, cost_usd=%s, latency=%dms%s%n%n",
                        turn.toolRounds(),
                        turn.inputTokens(),
                        turn.outputTokens(),
                        turn.reasoningTokens(),
                        turn.cacheCreationInputTokens(),
                        turn.cacheReadInputTokens(),
                        turn.estimatedPromptTokens(),
                        turn.costUsd() == null ? "-" : String.format(Locale.ROOT, "$%.6f", turn.costUsd()),
                        turn.latencyMs(),
                        turn.invalidStickerIdCount() > 0
                                ? ", invalid_sticker_ids=" + turn.invalidStickerIdCount()
                                : ""));
            }
        }
        return sb.toString();
    }

    private static String metricRow(String label, String envoyVal, String baselineVal) {
        return "| " + label + " | " + envoyVal + " | " + baselineVal + " |\n";
    }

    private static String formatPct(double rate) {
        return String.format(Locale.ROOT, "%.2f%%", rate * 100.0);
    }

    private static String formatLatencyCell(LatencyQuantiles q) {
        if (q == null || q.count() == 0) {
            return "- (n=0)";
        }
        return String.format(Locale.ROOT, "%.1f / %.1f / %d (n=%d)", q.p50Ms(), q.p90Ms(), q.maxMs(), q.count());
    }

    private static String formatPeerBurst(List<PeerMessageSummary> burst) {
        if (burst == null || burst.isEmpty()) {
            return "[]";
        }
        List<String> formatted = new ArrayList<>(burst.size());
        for (PeerMessageSummary msg : burst) {
            String body = (msg.text() != null && !msg.text().isEmpty())
                    ? msg.text().replace('\n', ' ')
                    : (msg.mediaType() != null ? "[media:" + msg.mediaType() + "]" : "[empty]");
            formatted.add("[#" + msg.msgId() + "] \"" + body + "\"");
        }
        return String.join(" | ", formatted);
    }

    private static String formatBubbles(List<String> bubbles) {
        if (bubbles == null || bubbles.isEmpty()) {
            return "[]";
        }
        return bubbles.stream()
                .map(b -> "\"" + b.replace('\n', ' ') + "\"")
                .reduce((a, b) -> a + " | " + b)
                .orElse("[]");
    }

    private static String formatStructuredBubbles(
            List<BubbleSummary> structured, List<String> fallbackFlat, Long fallbackReplyTo) {
        if (structured != null && !structured.isEmpty()) {
            return structured.stream()
                    .map(b -> "\"" + b.text().replace('\n', ' ') + "\""
                            + (b.replyToMsgId() != null ? " `(reply_to=#" + b.replyToMsgId() + ")`" : ""))
                    .reduce((a, b) -> a + " | " + b)
                    .orElse("[]");
        }
        String base = formatBubbles(fallbackFlat);
        if (fallbackReplyTo != null) {
            return base + " `(reply_to=#" + fallbackReplyTo + ")`";
        }
        return base;
    }

    private static String formatHistoricalOwnerDetail(TurnResult turn) {
        boolean hasText = !turn.historicalOwnerBubbles().isEmpty()
                || !turn.historicalOwnerBubblesStructured().isEmpty();
        if (!hasText && turn.historicalOwnerStickerId() != null) {
            String sticker = "`[sticker: " + turn.historicalOwnerStickerId() + "]`";
            return turn.historicalReplyToMsgId() != null
                    ? sticker + " `(reply_to=#" + turn.historicalReplyToMsgId() + ")`"
                    : sticker;
        }
        String base = formatStructuredBubbles(
                turn.historicalOwnerBubblesStructured(),
                turn.historicalOwnerBubbles(),
                turn.historicalReplyToMsgId());
        if (turn.historicalOwnerStickerId() != null) {
            return base + " + `[sticker: " + turn.historicalOwnerStickerId() + "]`";
        }
        return base;
    }

    private static String formatEnvoyActionHeader(TurnResult turn) {
        if ("write_batch".equals(turn.envoyTerminalAction()) || turn.envoyExecutedActions().size() >= 2) {
            String steps = turn.envoyExecutedActions().stream()
                    .map(a -> "`" + a + "`")
                    .collect(Collectors.joining(", "));
            return "`write_batch`: " + steps;
        }
        return "`" + turn.envoyTerminalAction() + "`";
    }

    private static String formatEnvoyActionDetail(TurnResult turn) {
        if (!"write_batch".equals(turn.envoyTerminalAction()) && turn.envoyExecutedActions().size() <= 1) {
            if ("send_reaction".equals(turn.envoyTerminalAction())) {
                return turn.envoyReactionEmoji() == null ? "(empty reaction)" : turn.envoyReactionEmoji();
            }
            if ("send_sticker".equals(turn.envoyTerminalAction())) {
                String sticker = turn.envoyStickerId() == null ? "(empty sticker)" : "`" + turn.envoyStickerId() + "`";
                return turn.envoyReplyToMsgId() != null
                        ? sticker + " `(reply_to=#" + turn.envoyReplyToMsgId() + ")`"
                        : sticker;
            }
            if ("noop".equals(turn.envoyTerminalAction()) || "dry_run".equals(turn.envoyTerminalAction())) {
                return "(" + turn.envoyTerminalAction() + ")";
            }
            return formatStructuredBubbles(
                    turn.envoyBubblesStructured(),
                    turn.envoyBubbles(),
                    turn.envoyReplyToMsgId());
        }

        // ADR 0016 §5.4: render all modalities present in a multi-action write_batch turn.
        List<String> parts = new ArrayList<>();
        if (!turn.envoyReactions().isEmpty()) {
            for (String emoji : turn.envoyReactions()) {
                parts.add("`[reaction: " + emoji + "]`");
            }
        } else if (turn.envoyExecutedActions().contains("send_reaction")) {
            parts.add("`[reaction: (empty)]`");
        }

        boolean hasBubbles = !turn.envoyBubblesStructured().isEmpty() || !turn.envoyBubbles().isEmpty();
        if (hasBubbles) {
            parts.add(formatStructuredBubbles(
                    turn.envoyBubblesStructured(),
                    turn.envoyBubbles(),
                    turn.envoyReplyToMsgId()));
        }

        if (!turn.envoyStickerIds().isEmpty()) {
            for (int i = 0; i < turn.envoyStickerIds().size(); i++) {
                String sticker = "`[sticker: " + turn.envoyStickerIds().get(i) + "]`";
                if (i == 0 && !hasBubbles && turn.envoyReplyToMsgId() != null) {
                    sticker += " `(reply_to=#" + turn.envoyReplyToMsgId() + ")`";
                }
                parts.add(sticker);
            }
        }

        if (turn.envoyExecutedActions().contains("escalate_to_owner")) {
            parts.add("`(escalate_to_owner)`");
        }
        return parts.isEmpty() ? "(" + turn.envoyTerminalAction() + ")" : String.join(" + ", parts);
    }

    private static String nullToDash(String value) {
        return (value == null || value.isBlank()) ? "-" : value;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenSummary(
            @JsonProperty("total_input_tokens") long totalInputTokens,
            @JsonProperty("total_output_tokens") long totalOutputTokens,
            @JsonProperty("total_reasoning_tokens") long totalReasoningTokens,
            @JsonProperty("total_cache_creation_input_tokens") long totalCacheCreationInputTokens,
            @JsonProperty("total_cache_read_input_tokens") long totalCacheReadInputTokens,
            @JsonProperty("cache_hit_ratio") double cacheHitRatio,
            @JsonProperty("total_cost_usd") Double totalCostUsd,
            @JsonProperty("total_cost_rub") Double totalCostRub) {

        public static TokenSummary fromTurns(List<TurnResult> turns) {
            long input = 0L;
            long output = 0L;
            long reasoning = 0L;
            long cacheCreation = 0L;
            long cacheRead = 0L;
            Double costUsd = null;
            Double costRub = null;

            if (turns != null) {
                for (TurnResult t : turns) {
                    input += t.inputTokens();
                    output += t.outputTokens();
                    reasoning += t.reasoningTokens();
                    cacheCreation += t.cacheCreationInputTokens();
                    cacheRead += t.cacheReadInputTokens();
                    if (t.costUsd() != null) {
                        costUsd = (costUsd == null ? 0.0 : costUsd) + t.costUsd();
                    }
                    if (t.costRub() != null) {
                        costRub = (costRub == null ? 0.0 : costRub) + t.costRub();
                    }
                }
            }

            long totalPromptTokens = LlmUsage.totalInputTokens(input, cacheCreation, cacheRead);
            double hitRatio = totalPromptTokens == 0L
                    ? 0.0
                    : Math.round(((double) cacheRead / totalPromptTokens) * 10_000.0) / 10_000.0;
            return new TokenSummary(input, output, reasoning, cacheCreation, cacheRead, hitRatio, costUsd, costRub);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LatencyQuantiles(
            @JsonProperty("count") int count,
            @JsonProperty("p50_ms") Double p50Ms,
            @JsonProperty("p90_ms") Double p90Ms,
            @JsonProperty("max_ms") Long maxMs) {

        public static LatencyQuantiles fromTurns(List<TurnResult> turns, boolean dryRun) {
            if (dryRun || turns == null || turns.isEmpty()) {
                return new LatencyQuantiles(0, null, null, null);
            }
            List<Long> sorted = turns.stream()
                    .filter(t -> t.toolRounds() > 0)
                    .map(TurnResult::latencyMs)
                    .sorted(Comparator.naturalOrder())
                    .toList();
            if (sorted.isEmpty()) {
                return new LatencyQuantiles(0, null, null, null);
            }
            return new LatencyQuantiles(
                    sorted.size(),
                    percentile(sorted, 0.50),
                    percentile(sorted, 0.90),
                    sorted.getLast());
        }

        private static double percentile(List<Long> sorted, double q) {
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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PriorMessageSummary(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("is_outgoing") boolean isOutgoing,
            @JsonProperty("origin") String origin,
            @JsonProperty("text") String text,
            @JsonProperty("media_type") String mediaType,
            @JsonProperty("reply_to_msg_id") Long replyToMsgId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BubbleSummary(
            @JsonProperty("text") String text,
            @JsonProperty("reply_to_msg_id") Long replyToMsgId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WindowSummary(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("window_index") int windowIndex,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") String reasoningEffort,
            @JsonProperty("used_frozen_style_profile") boolean usedFrozenStyleProfile,
            @JsonProperty("style_profile_source") String styleProfileSource,
            @JsonProperty("pragmatics_source") String pragmaticsSource,
            @JsonProperty("grounded_sticker_count") int groundedStickerCount,
            @JsonProperty("tool_names") List<String> toolNames,
            @JsonProperty("block1_tokens") int block1Tokens,
            @JsonProperty("block2_tokens") int block2Tokens,
            @JsonProperty("initial_block3_tokens") int initialBlock3Tokens,
            @JsonProperty("initial_history_messages") int initialHistoryMessages,
            @JsonProperty("prior_context") List<PriorMessageSummary> priorContext,
            @JsonProperty("session_start_timestamp") long sessionStartTimestamp,
            @JsonProperty("session_end_timestamp") long sessionEndTimestamp) {

        public WindowSummary {
            toolNames = toolNames == null ? List.of() : List.copyOf(toolNames);
            priorContext = priorContext == null ? List.of() : List.copyOf(priorContext);
            if (styleProfileSource == null || styleProfileSource.isBlank()) {
                styleProfileSource = usedFrozenStyleProfile ? STYLE_SOURCE_JSON : STYLE_SOURCE_COLD_START;
            }
            if (pragmaticsSource == null || pragmaticsSource.isBlank()) {
                pragmaticsSource = PRAGMATICS_SOURCE_NONE;
            }
        }

        @JsonCreator
        static WindowSummary fromJson(
                @JsonProperty("chat_id") long chatId,
                @JsonProperty("display_name") String displayName,
                @JsonProperty("window_index") int windowIndex,
                @JsonProperty("policy_profile") String policyProfile,
                @JsonProperty("model") String model,
                @JsonProperty("reasoning_effort") String reasoningEffort,
                @JsonProperty("used_frozen_style_profile") boolean usedFrozenStyleProfile,
                @JsonProperty("style_profile_source") String styleProfileSource,
                @JsonProperty("pragmatics_source") String pragmaticsSource,
                @JsonProperty("grounded_sticker_count") Integer groundedStickerCount,
                @JsonProperty("tool_names") List<String> toolNames,
                @JsonProperty("block1_tokens") int block1Tokens,
                @JsonProperty("block2_tokens") int block2Tokens,
                @JsonProperty("initial_block3_tokens") int initialBlock3Tokens,
                @JsonProperty("initial_history_messages") int initialHistoryMessages,
                @JsonProperty("prior_context") List<PriorMessageSummary> priorContext,
                @JsonProperty("session_start_timestamp") long sessionStartTimestamp,
                @JsonProperty("session_end_timestamp") long sessionEndTimestamp) {
            return new WindowSummary(
                    chatId,
                    displayName,
                    windowIndex,
                    policyProfile,
                    model,
                    reasoningEffort,
                    usedFrozenStyleProfile,
                    styleProfileSource,
                    pragmaticsSource,
                    groundedStickerCount == null ? 0 : groundedStickerCount,
                    toolNames,
                    block1Tokens,
                    block2Tokens,
                    initialBlock3Tokens,
                    initialHistoryMessages,
                    priorContext,
                    sessionStartTimestamp,
                    sessionEndTimestamp);
        }

        public WindowSummary(
                long chatId,
                String displayName,
                int windowIndex,
                String policyProfile,
                String model,
                String reasoningEffort,
                boolean usedFrozenStyleProfile,
                String styleProfileSource,
                List<String> toolNames,
                int block1Tokens,
                int block2Tokens,
                int initialBlock3Tokens,
                int initialHistoryMessages,
                long sessionStartTimestamp,
                long sessionEndTimestamp) {
            this(
                    chatId,
                    displayName,
                    windowIndex,
                    policyProfile,
                    model,
                    reasoningEffort,
                    usedFrozenStyleProfile,
                    styleProfileSource,
                    PRAGMATICS_SOURCE_NONE,
                    0,
                    toolNames,
                    block1Tokens,
                    block2Tokens,
                    initialBlock3Tokens,
                    initialHistoryMessages,
                    List.of(),
                    sessionStartTimestamp,
                    sessionEndTimestamp);
        }

        public WindowSummary(
                long chatId,
                String displayName,
                int windowIndex,
                String policyProfile,
                String model,
                String reasoningEffort,
                boolean usedFrozenStyleProfile,
                List<String> toolNames,
                int block1Tokens,
                int block2Tokens,
                int initialBlock3Tokens,
                int initialHistoryMessages,
                long sessionStartTimestamp,
                long sessionEndTimestamp) {
            this(
                    chatId,
                    displayName,
                    windowIndex,
                    policyProfile,
                    model,
                    reasoningEffort,
                    usedFrozenStyleProfile,
                    usedFrozenStyleProfile ? STYLE_SOURCE_JSON : STYLE_SOURCE_COLD_START,
                    PRAGMATICS_SOURCE_NONE,
                    0,
                    toolNames,
                    block1Tokens,
                    block2Tokens,
                    initialBlock3Tokens,
                    initialHistoryMessages,
                    List.of(),
                    sessionStartTimestamp,
                    sessionEndTimestamp);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PeerMessageSummary(
            @JsonProperty("msg_id") long msgId,
            @JsonProperty("timestamp") long timestamp,
            @JsonProperty("text") String text,
            @JsonProperty("media_type") String mediaType) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnResult(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("window_index") int windowIndex,
            @JsonProperty("turn_index") int turnIndex,
            @JsonProperty("peer_burst") List<PeerMessageSummary> peerBurst,
            @JsonProperty("historical_owner_bubbles") List<String> historicalOwnerBubbles,
            @JsonProperty("historical_owner_bubbles_structured") List<BubbleSummary> historicalOwnerBubblesStructured,
            @JsonProperty("historical_reply_to_msg_id") Long historicalReplyToMsgId,
            @JsonProperty("historical_owner_sticker_id") String historicalOwnerStickerId,
            @JsonProperty("envoy_terminal_action") String envoyTerminalAction,
            @JsonProperty("envoy_bubbles") List<String> envoyBubbles,
            @JsonProperty("envoy_bubbles_structured") List<BubbleSummary> envoyBubblesStructured,
            @JsonProperty("envoy_reply_to_msg_id") Long envoyReplyToMsgId,
            @JsonProperty("envoy_reaction_emoji") String envoyReactionEmoji,
            @JsonProperty("envoy_sticker_id") String envoyStickerId,
            @JsonProperty("envoy_executed_actions") List<String> envoyExecutedActions,
            @JsonProperty("envoy_reactions") List<String> envoyReactions,
            @JsonProperty("envoy_sticker_ids") List<String> envoyStickerIds,
            @JsonProperty("invalid_sticker_id_count") int invalidStickerIdCount,
            @JsonProperty("tool_rounds") int toolRounds,
            @JsonProperty("input_tokens") int inputTokens,
            @JsonProperty("output_tokens") int outputTokens,
            @JsonProperty("reasoning_tokens") int reasoningTokens,
            @JsonProperty("cache_creation_input_tokens") int cacheCreationInputTokens,
            @JsonProperty("cache_read_input_tokens") int cacheReadInputTokens,
            @JsonProperty("cost_usd") Double costUsd,
            @JsonProperty("cost_rub") Double costRub,
            @JsonProperty("latency_ms") long latencyMs,
            @JsonProperty("estimated_prompt_tokens") int estimatedPromptTokens) {

        public TurnResult {
            peerBurst = peerBurst == null ? List.of() : List.copyOf(peerBurst);
            historicalOwnerBubbles = historicalOwnerBubbles == null ? List.of() : List.copyOf(historicalOwnerBubbles);
            historicalOwnerBubblesStructured = historicalOwnerBubblesStructured == null
                    ? synthesizeStructured(historicalOwnerBubbles, historicalReplyToMsgId)
                    : List.copyOf(historicalOwnerBubblesStructured);
            envoyBubbles = envoyBubbles == null ? List.of() : List.copyOf(envoyBubbles);
            envoyBubblesStructured = envoyBubblesStructured == null
                    ? synthesizeStructured(envoyBubbles, envoyReplyToMsgId)
                    : List.copyOf(envoyBubblesStructured);
            // ADR 0016 §5.4: preserve backward-compatible fallback when reading legacy E2c JSON reports.
            envoyExecutedActions = (envoyExecutedActions == null || envoyExecutedActions.isEmpty())
                    ? ((envoyTerminalAction != null && !envoyTerminalAction.isBlank())
                            ? List.of(envoyTerminalAction)
                            : List.of())
                    : List.copyOf(envoyExecutedActions);
            envoyReactions = (envoyReactions == null || envoyReactions.isEmpty())
                    ? ((envoyReactionEmoji != null && !envoyReactionEmoji.isBlank())
                            ? List.of(envoyReactionEmoji)
                            : List.of())
                    : List.copyOf(envoyReactions);
            envoyStickerIds = (envoyStickerIds == null || envoyStickerIds.isEmpty())
                    ? ((envoyStickerId != null && !envoyStickerId.isBlank())
                            ? List.of(envoyStickerId)
                            : List.of())
                    : List.copyOf(envoyStickerIds);
        }

        @JsonCreator
        static TurnResult fromJson(
                @JsonProperty("chat_id") long chatId,
                @JsonProperty("window_index") int windowIndex,
                @JsonProperty("turn_index") int turnIndex,
                @JsonProperty("peer_burst") List<PeerMessageSummary> peerBurst,
                @JsonProperty("historical_owner_bubbles") List<String> historicalOwnerBubbles,
                @JsonProperty("historical_owner_bubbles_structured") List<BubbleSummary> historicalOwnerBubblesStructured,
                @JsonProperty("historical_reply_to_msg_id") Long historicalReplyToMsgId,
                @JsonProperty("historical_owner_sticker_id") String historicalOwnerStickerId,
                @JsonProperty("envoy_terminal_action") String envoyTerminalAction,
                @JsonProperty("envoy_bubbles") List<String> envoyBubbles,
                @JsonProperty("envoy_bubbles_structured") List<BubbleSummary> envoyBubblesStructured,
                @JsonProperty("envoy_reply_to_msg_id") Long envoyReplyToMsgId,
                @JsonProperty("envoy_reaction_emoji") String envoyReactionEmoji,
                @JsonProperty("envoy_sticker_id") String envoyStickerId,
                @JsonProperty("envoy_executed_actions") List<String> envoyExecutedActions,
                @JsonProperty("envoy_reactions") List<String> envoyReactions,
                @JsonProperty("envoy_sticker_ids") List<String> envoyStickerIds,
                @JsonProperty("invalid_sticker_id_count") Integer invalidStickerIdCount,
                @JsonProperty("tool_rounds") int toolRounds,
                @JsonProperty("input_tokens") int inputTokens,
                @JsonProperty("output_tokens") int outputTokens,
                @JsonProperty("reasoning_tokens") int reasoningTokens,
                @JsonProperty("cache_creation_input_tokens") int cacheCreationInputTokens,
                @JsonProperty("cache_read_input_tokens") int cacheReadInputTokens,
                @JsonProperty("cost_usd") Double costUsd,
                @JsonProperty("cost_rub") Double costRub,
                @JsonProperty("latency_ms") long latencyMs,
                @JsonProperty("estimated_prompt_tokens") int estimatedPromptTokens) {
            return new TurnResult(
                    chatId,
                    windowIndex,
                    turnIndex,
                    peerBurst,
                    historicalOwnerBubbles,
                    historicalOwnerBubblesStructured,
                    historicalReplyToMsgId,
                    historicalOwnerStickerId,
                    envoyTerminalAction,
                    envoyBubbles,
                    envoyBubblesStructured,
                    envoyReplyToMsgId,
                    envoyReactionEmoji,
                    envoyStickerId,
                    envoyExecutedActions,
                    envoyReactions,
                    envoyStickerIds,
                    invalidStickerIdCount == null ? 0 : invalidStickerIdCount,
                    toolRounds,
                    inputTokens,
                    outputTokens,
                    reasoningTokens,
                    cacheCreationInputTokens,
                    cacheReadInputTokens,
                    costUsd,
                    costRub,
                    latencyMs,
                    estimatedPromptTokens);
        }

        public TurnResult(
                long chatId,
                int windowIndex,
                int turnIndex,
                List<PeerMessageSummary> peerBurst,
                List<String> historicalOwnerBubbles,
                List<BubbleSummary> historicalOwnerBubblesStructured,
                Long historicalReplyToMsgId,
                String historicalOwnerStickerId,
                String envoyTerminalAction,
                List<String> envoyBubbles,
                List<BubbleSummary> envoyBubblesStructured,
                Long envoyReplyToMsgId,
                String envoyReactionEmoji,
                String envoyStickerId,
                int invalidStickerIdCount,
                int toolRounds,
                int inputTokens,
                int outputTokens,
                int reasoningTokens,
                int cacheCreationInputTokens,
                int cacheReadInputTokens,
                Double costUsd,
                Double costRub,
                long latencyMs,
                int estimatedPromptTokens) {
            this(
                    chatId,
                    windowIndex,
                    turnIndex,
                    peerBurst,
                    historicalOwnerBubbles,
                    historicalOwnerBubblesStructured,
                    historicalReplyToMsgId,
                    historicalOwnerStickerId,
                    envoyTerminalAction,
                    envoyBubbles,
                    envoyBubblesStructured,
                    envoyReplyToMsgId,
                    envoyReactionEmoji,
                    envoyStickerId,
                    null,
                    null,
                    null,
                    invalidStickerIdCount,
                    toolRounds,
                    inputTokens,
                    outputTokens,
                    reasoningTokens,
                    cacheCreationInputTokens,
                    cacheReadInputTokens,
                    costUsd,
                    costRub,
                    latencyMs,
                    estimatedPromptTokens);
        }

        public TurnResult(
                long chatId,
                int windowIndex,
                int turnIndex,
                List<PeerMessageSummary> peerBurst,
                List<String> historicalOwnerBubbles,
                Long historicalReplyToMsgId,
                String envoyTerminalAction,
                List<String> envoyBubbles,
                Long envoyReplyToMsgId,
                String envoyReactionEmoji,
                int toolRounds,
                int inputTokens,
                int outputTokens,
                int reasoningTokens,
                int cacheCreationInputTokens,
                int cacheReadInputTokens,
                Double costUsd,
                Double costRub,
                long latencyMs,
                int estimatedPromptTokens) {
            this(
                    chatId,
                    windowIndex,
                    turnIndex,
                    peerBurst,
                    historicalOwnerBubbles,
                    null,
                    historicalReplyToMsgId,
                    null,
                    envoyTerminalAction,
                    envoyBubbles,
                    null,
                    envoyReplyToMsgId,
                    envoyReactionEmoji,
                    null,
                    null,
                    null,
                    null,
                    0,
                    toolRounds,
                    inputTokens,
                    outputTokens,
                    reasoningTokens,
                    cacheCreationInputTokens,
                    cacheReadInputTokens,
                    costUsd,
                    costRub,
                    latencyMs,
                    estimatedPromptTokens);
        }

        private static List<BubbleSummary> synthesizeStructured(List<String> flat, Long firstReplyTo) {
            if (flat == null || flat.isEmpty()) {
                return List.of();
            }
            List<BubbleSummary> out = new ArrayList<>(flat.size());
            for (int i = 0; i < flat.size(); i++) {
                String text = flat.get(i);
                if (text != null && !text.isBlank()) {
                    out.add(new BubbleSummary(text, i == 0 ? firstReplyTo : null));
                }
            }
            return List.copyOf(out);
        }
    }
}
