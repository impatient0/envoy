package com.impatient0.envoy.eval;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic style-tell lint analyzer comparing Envoy {@code send_message} / {@code send_sticker} /
 * {@code send_reaction} actions against the historical owner baseline across the same sampled windows
 * (ADR 0003 §2, ADR 0014 §2).
 * Zero LLM-as-judge calls are performed.
 */
public final class StyleTellAnalyzer {

    private static final Pattern MARKDOWN_BOLD_PATTERN = Pattern.compile("\\*\\*[^*\\n]+\\*\\*");
    private static final Pattern MARKDOWN_HEADER_PATTERN = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s+\\S");
    private static final Pattern MARKDOWN_BULLET_PATTERN = Pattern.compile("(?m)^\\s*[-*]\\s+\\S");
    private static final int SHORT_BACKCHANNEL_MAX_CHARS = 12;
    private static final int SHORT_BACKCHANNEL_MAX_WORDS = 2;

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
            envoyAcc.invalidStickerIdCount += Math.max(0, turn.invalidStickerIdCount());
            String action = turn.envoyTerminalAction();
            List<String> executedActions = turn.envoyExecutedActions();
            // ADR 0016 §5.4: score text replies, reactions, and stickers independently per turn
            // so multi-tool write_batch turns credit every executed modality without mutual exclusion.
            if ("noop".equals(action) && (executedActions.isEmpty() || executedActions.equals(List.of("noop")))) {
                envoyAcc.noopCount++;
            } else {
                int reactionCalls = countActionOccurrences(executedActions, "send_reaction");
                if (reactionCalls == 0 && executedActions.isEmpty() && "send_reaction".equals(action)) {
                    reactionCalls = 1;
                }
                envoyAcc.sendReactionCount += reactionCalls;

                int stickerCalls = countActionOccurrences(executedActions, "send_sticker");
                if (stickerCalls == 0 && executedActions.isEmpty() && "send_sticker".equals(action)) {
                    stickerCalls = 1;
                }
                envoyAcc.sendStickerCount += stickerCalls;

                boolean hasSendMessage = executedActions.contains("send_message")
                        || (executedActions.isEmpty() && "send_message".equals(action));
                if (hasSendMessage) {
                    envoyAcc.replyTurns++;
                    envoyAcc.replyToMsgIdCount += countStructuredReplyTos(
                            turn.envoyBubblesStructured(), turn.envoyReplyToMsgId());
                    envoyAcc.recordBubbles(turn.envoyBubbles());
                    envoyAcc.recordTurnBackchannel(turn.envoyBubbles());
                } else if (stickerCalls > 0 && turn.envoyReplyToMsgId() != null) {
                    envoyAcc.replyToMsgIdCount++;
                }
            }

            baselineAcc.totalTurns++;
            List<String> ownerBubbles = turn.historicalOwnerBubbles();
            if (ownerBubbles != null && !ownerBubbles.isEmpty()) {
                baselineAcc.replyTurns++;
                baselineAcc.recordBubbles(ownerBubbles);
                baselineAcc.recordTurnBackchannel(ownerBubbles);
            }
            if (turn.historicalOwnerStickerId() != null && !turn.historicalOwnerStickerId().isBlank()) {
                baselineAcc.sendStickerCount++;
            }
            baselineAcc.replyToMsgIdCount += countStructuredReplyTos(
                    turn.historicalOwnerBubblesStructured(), turn.historicalReplyToMsgId());
        }

        return new StyleComparison(envoyAcc.build(), baselineAcc.build());
    }

    private static int countActionOccurrences(List<String> executedActions, String targetAction) {
        if (executedActions == null || executedActions.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String act : executedActions) {
            if (targetAction.equals(act)) {
                count++;
            }
        }
        return count;
    }

    private static int countStructuredReplyTos(
            List<ReplayReport.BubbleSummary> structured, Long fallbackReplyTo) {
        if (structured != null && !structured.isEmpty()) {
            int count = 0;
            for (ReplayReport.BubbleSummary bubble : structured) {
                if (bubble != null && bubble.replyToMsgId() != null) {
                    count++;
                }
            }
            if (count > 0) {
                return count;
            }
            return fallbackReplyTo != null ? 1 : 0;
        }
        return fallbackReplyTo != null ? 1 : 0;
    }

    public static boolean containsEmoji(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return text.codePoints().anyMatch(cp ->
                (cp >= 0x1F300 && cp <= 0x1FAFF)
                        || (cp >= 0x2600 && cp <= 0x27BF)
                        || (cp >= 0x231A && cp <= 0x23FF)
                        || (cp >= 0x1F1E6 && cp <= 0x1F1FF)
                        || cp == 0xFE0F
                        || cp == 0x20E3);
    }

    static boolean isShortBackchannelTurn(List<String> bubbles) {
        if (bubbles == null || bubbles.isEmpty()) {
            return false;
        }
        List<String> nonBlank = new ArrayList<>(bubbles.size());
        for (String b : bubbles) {
            if (b != null && !b.isBlank()) {
                nonBlank.add(b.strip());
            }
        }
        if (nonBlank.isEmpty()) {
            return false;
        }
        String joined = String.join(" ", nonBlank).strip();
        if (joined.length() <= SHORT_BACKCHANNEL_MAX_CHARS) {
            return true;
        }
        String[] words = joined.split("\\s+");
        return words.length <= SHORT_BACKCHANNEL_MAX_WORDS;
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
        int emojiBubbles;
        int letterBubbles;
        int lowercaseStarterBubbles;
        int shortBackchannelTurns;
        int noopCount;
        int replyToMsgIdCount;
        int sendReactionCount;
        int sendStickerCount;
        int invalidStickerIdCount;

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
                if (containsEmoji(bubble)) {
                    emojiBubbles++;
                }
                bubble.codePoints()
                        .filter(Character::isLetter)
                        .findFirst()
                        .ifPresent(firstLetter -> {
                            letterBubbles++;
                            if (Character.isLowerCase(firstLetter)) {
                                lowercaseStarterBubbles++;
                            }
                        });
            }
        }

        void recordTurnBackchannel(List<String> bubbles) {
            if (isShortBackchannelTurn(bubbles)) {
                shortBackchannelTurns++;
            }
        }

        StyleMetrics build() {
            double trailingPeriodRate = totalBubbles == 0 ? 0.0 : round4((double) trailingPeriodBubbles / totalBubbles);
            double trailingQuestionRate =
                    totalBubbles == 0 ? 0.0 : round4((double) trailingQuestionBubbles / totalBubbles);
            double avgBubblesPerTurn = replyTurns == 0 ? 0.0 : round4((double) totalBubbles / replyTurns);
            double avgCharsPerBubble = totalBubbles == 0 ? 0.0 : round4((double) totalChars / totalBubbles);
            double noopRate = totalTurns == 0 ? 0.0 : round4((double) noopCount / totalTurns);
            double emojiRate = totalBubbles == 0 ? 0.0 : round4((double) emojiBubbles / totalBubbles);
            double lowercaseRate = letterBubbles == 0 ? 0.0 : round4((double) lowercaseStarterBubbles / letterBubbles);
            double shortBackchannelRate = replyTurns == 0 ? 0.0 : round4((double) shortBackchannelTurns / replyTurns);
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
                    sendReactionCount,
                    sendStickerCount,
                    invalidStickerIdCount,
                    emojiRate,
                    lowercaseRate,
                    shortBackchannelRate);
        }
    }

    public record StyleComparison(
            @JsonProperty("envoy") StyleMetrics envoy,
            @JsonProperty("historical_baseline") StyleMetrics historicalBaseline) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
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
            @JsonProperty("send_reaction_count") int sendReactionCount,
            @JsonProperty("send_sticker_count") int sendStickerCount,
            @JsonProperty("invalid_sticker_id_count") int invalidStickerIdCount,
            @JsonProperty("emoji_rate") double emojiRate,
            @JsonProperty("lowercase_rate") double lowercaseRate,
            @JsonProperty("short_backchannel_rate") double shortBackchannelRate) {

        @JsonCreator
        static StyleMetrics fromJson(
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
                @JsonProperty("send_reaction_count") int sendReactionCount,
                @JsonProperty("send_sticker_count") Integer sendStickerCount,
                @JsonProperty("invalid_sticker_id_count") Integer invalidStickerIdCount,
                @JsonProperty("emoji_rate") Double emojiRate,
                @JsonProperty("lowercase_rate") Double lowercaseRate,
                @JsonProperty("short_backchannel_rate") Double shortBackchannelRate) {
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
                    sendReactionCount,
                    sendStickerCount == null ? 0 : sendStickerCount,
                    invalidStickerIdCount == null ? 0 : invalidStickerIdCount,
                    emojiRate == null ? 0.0 : emojiRate,
                    lowercaseRate == null ? 0.0 : lowercaseRate,
                    shortBackchannelRate == null ? 0.0 : shortBackchannelRate);
        }

        public StyleMetrics(
                int totalTurns,
                int replyTurns,
                int totalBubbles,
                int emDashCount,
                int guillemetCount,
                int markdownTellCount,
                double trailingPeriodRate,
                double trailingQuestionRate,
                double avgBubblesPerTurn,
                double avgCharsPerBubble,
                int noopCount,
                double noopRate,
                int replyToMsgIdCount,
                int sendReactionCount) {
            this(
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
                    sendReactionCount,
                    0,
                    0,
                    0.0,
                    0.0,
                    0.0);
        }

        public static StyleMetrics empty() {
            return new StyleMetrics(
                    0, 0, 0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0, 0, 0, 0, 0.0, 0.0, 0.0);
        }
    }
}
