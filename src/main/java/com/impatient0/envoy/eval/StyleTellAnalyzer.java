package com.impatient0.envoy.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic style-tell lint analyzer comparing Envoy {@code send_message} bubbles against
 * the historical owner baseline across the same sampled windows (ADR 0003 §2).
 * Zero LLM-as-judge calls are performed.
 */
public final class StyleTellAnalyzer {

    private static final Pattern MARKDOWN_BOLD_PATTERN = Pattern.compile("\\*\\*[^*\\n]+\\*\\*");
    private static final Pattern MARKDOWN_HEADER_PATTERN = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s+\\S");
    private static final Pattern MARKDOWN_BULLET_PATTERN = Pattern.compile("(?m)^\\s*[-*]\\s+\\S");

    private StyleTellAnalyzer() {}

    public static StyleComparison analyze(List<ReplayReport.TurnResult> turns) {
        if (turns == null || turns.isEmpty()) {
            StyleMetrics empty = StyleMetrics.empty();
            return new StyleComparison(empty, empty);
        }

        MetricsAccumulator envoyAcc = new MetricsAccumulator();
        MetricsAccumulator baselineAcc = new MetricsAccumulator();

        for (ReplayReport.TurnResult turn : turns) {
            if (turn == null) {
                continue;
            }
            envoyAcc.totalTurns++;
            String action = turn.envoyTerminalAction();
            if ("noop".equals(action)) {
                envoyAcc.noopCount++;
            } else if ("send_reaction".equals(action)) {
                envoyAcc.sendReactionCount++;
            } else if ("send_message".equals(action)) {
                envoyAcc.replyTurns++;
                if (turn.envoyReplyToMsgId() != null) {
                    envoyAcc.replyToMsgIdCount++;
                }
                envoyAcc.recordBubbles(turn.envoyBubbles());
            }

            baselineAcc.totalTurns++;
            List<String> ownerBubbles = turn.historicalOwnerBubbles();
            if (ownerBubbles != null && !ownerBubbles.isEmpty()) {
                baselineAcc.replyTurns++;
                baselineAcc.recordBubbles(ownerBubbles);
            }
            if (turn.historicalReplyToMsgId() != null) {
                baselineAcc.replyToMsgIdCount++;
            }
        }

        return new StyleComparison(envoyAcc.build(), baselineAcc.build());
    }

    public static int countEmDashes(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\u2014') {
                count++;
            }
        }
        return count;
    }

    public static int countGuillemets(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u00AB' || c == '\u00BB') {
                count++;
            }
        }
        return count;
    }

    public static int countMarkdownTells(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return countMatches(MARKDOWN_BOLD_PATTERN, text)
                + countMatches(MARKDOWN_HEADER_PATTERN, text)
                + countMatches(MARKDOWN_BULLET_PATTERN, text);
    }

    private static int countMatches(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static boolean hasTrailingSinglePeriod(String bubble) {
        String trimmed = bubble.stripTrailing();
        return trimmed.endsWith(".") && !trimmed.endsWith("..");
    }

    private static boolean hasTrailingQuestion(String bubble) {
        return bubble.stripTrailing().endsWith("?");
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private static final class MetricsAccumulator {
        int totalTurns;
        int replyTurns;
        int totalBubbles;
        long totalChars;
        int emDashCount;
        int guillemetCount;
        int markdownTellCount;
        int trailingPeriodBubbles;
        int trailingQuestionBubbles;
        int noopCount;
        int replyToMsgIdCount;
        int sendReactionCount;

        void recordBubbles(List<String> bubbles) {
            if (bubbles == null || bubbles.isEmpty()) {
                return;
            }
            for (String bubble : bubbles) {
                if (bubble == null || bubble.isBlank()) {
                    continue;
                }
                totalBubbles++;
                totalChars += bubble.length();
                emDashCount += countEmDashes(bubble);
                guillemetCount += countGuillemets(bubble);
                markdownTellCount += countMarkdownTells(bubble);
                if (hasTrailingSinglePeriod(bubble)) {
                    trailingPeriodBubbles++;
                }
                if (hasTrailingQuestion(bubble)) {
                    trailingQuestionBubbles++;
                }
            }
        }

        StyleMetrics build() {
            double trailingPeriodRate = totalBubbles == 0 ? 0.0 : round4((double) trailingPeriodBubbles / totalBubbles);
            double trailingQuestionRate =
                    totalBubbles == 0 ? 0.0 : round4((double) trailingQuestionBubbles / totalBubbles);
            double avgBubblesPerTurn = replyTurns == 0 ? 0.0 : round4((double) totalBubbles / replyTurns);
            double avgCharsPerBubble = totalBubbles == 0 ? 0.0 : round4((double) totalChars / totalBubbles);
            double noopRate = totalTurns == 0 ? 0.0 : round4((double) noopCount / totalTurns);
            return new StyleMetrics(
                    totalTurns,
                    replyTurns,
                    totalBubbles,
                    emDashCount,
                    guillemetCount,
                    markdownTellCount,
                    trailingPeriodRate,
                    trailingQuestionRate,
                    avgBubblesPerTurn,
                    avgCharsPerBubble,
                    noopCount,
                    noopRate,
                    replyToMsgIdCount,
                    sendReactionCount);
        }
    }

    public record StyleComparison(
            @JsonProperty("envoy") StyleMetrics envoy,
            @JsonProperty("historical_baseline") StyleMetrics historicalBaseline) {}

    public record StyleMetrics(
            @JsonProperty("total_turns") int totalTurns,
            @JsonProperty("reply_turns") int replyTurns,
            @JsonProperty("total_bubbles") int totalBubbles,
            @JsonProperty("em_dash_count") int emDashCount,
            @JsonProperty("guillemet_count") int guillemetCount,
            @JsonProperty("markdown_tell_count") int markdownTellCount,
            @JsonProperty("trailing_period_rate") double trailingPeriodRate,
            @JsonProperty("trailing_question_rate") double trailingQuestionRate,
            @JsonProperty("avg_bubbles_per_turn") double avgBubblesPerTurn,
            @JsonProperty("avg_chars_per_bubble") double avgCharsPerBubble,
            @JsonProperty("noop_count") int noopCount,
            @JsonProperty("noop_rate") double noopRate,
            @JsonProperty("reply_to_msg_id_count") int replyToMsgIdCount,
            @JsonProperty("send_reaction_count") int sendReactionCount) {

        public static StyleMetrics empty() {
            return new StyleMetrics(0, 0, 0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0, 0);
        }
    }
}
