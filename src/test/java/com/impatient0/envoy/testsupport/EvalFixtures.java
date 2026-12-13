package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.eval.HistoricalReplayEvaluator.EvalConfig;
import com.impatient0.envoy.eval.HistoricalReplayEvaluator.StyleProfileSource;
import com.impatient0.envoy.eval.PromptFormatVariant;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ContactHistory;
import com.impatient0.envoy.eval.ReplayMessagesDbReader.ReplayDataset;
import com.impatient0.envoy.eval.ReplayReport;
import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.eval.StyleTellAnalyzer;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * Test-only factories and defaults for {@code com.impatient0.envoy.eval} records,
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class EvalFixtures {

    private EvalFixtures() {}

    public static EvalConfig evalConfig(
            ZoneId timezone,
            int windows,
            int turnsPerWindow,
            int sessionGapMin,
            long seed,
            String modelOverride,
            ReasoningEffort reasoningEffortOverride,
            boolean dryRunPrompts,
            StyleProfileSource styleProfileSource,
            String dbPathLabel,
            String envoyDbPathLabel,
            String styleProfilePathLabel,
            String policiesPathLabel) {
        return new EvalConfig(
                timezone,
                windows,
                turnsPerWindow,
                sessionGapMin,
                seed,
                modelOverride,
                reasoningEffortOverride,
                dryRunPrompts,
                styleProfileSource,
                dbPathLabel,
                envoyDbPathLabel,
                styleProfilePathLabel,
                policiesPathLabel,
                PromptFormatVariant.BASELINE);
    }

    public static ReplayDataset replayDataset(List<ContactHistory> contacts, int totalMessages) {
        return new ReplayDataset(contacts, totalMessages, List.of(), Map.of(), Map.of(), Map.of(), Map.of(), null);
    }

    public static ReplayReport replayReport(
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
        return new ReplayReport(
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

    public static WindowSummary windowSummary(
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
        return new WindowSummary(
                chatId,
                displayName,
                windowIndex,
                policyProfile,
                model,
                reasoningEffort,
                usedFrozenStyleProfile,
                styleProfileSource,
                ReplayReport.PRAGMATICS_SOURCE_NONE,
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

    public static WindowSummary windowSummary(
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
        return windowSummary(
                chatId,
                displayName,
                windowIndex,
                policyProfile,
                model,
                reasoningEffort,
                usedFrozenStyleProfile,
                usedFrozenStyleProfile ? ReplayReport.STYLE_SOURCE_JSON : ReplayReport.STYLE_SOURCE_COLD_START,
                toolNames,
                block1Tokens,
                block2Tokens,
                initialBlock3Tokens,
                initialHistoryMessages,
                sessionStartTimestamp,
                sessionEndTimestamp);
    }

    public static TurnResult turnResult(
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

    public static TurnResult turnResult(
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
        return turnResult(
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
}
