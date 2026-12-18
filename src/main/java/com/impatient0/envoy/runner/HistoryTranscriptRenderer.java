package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.policy.ToolpackShaper;
import com.impatient0.envoy.state.MediaArtifact;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Single unified Block 3 cold-start and warm-session {@code v4} multi-turn transcript renderer
 * (ADR 0014 §6, ADR 0016 §5.1, ADR 0021 §2.2).
 */
public final class HistoryTranscriptRenderer {

    public static final String SYNTHETIC_OWNER_REACTION_RESULT_JSON =
            "{\"status\":\"sent\",\"origin\":\"owner (human)\"}";

    private HistoryTranscriptRenderer() {}

    public static String formatSentMsgIdsJson(List<Long> msgIds) {
        StringBuilder sb = new StringBuilder("{\"status\":\"sent\",\"origin\":\"owner (human)\",\"msg_ids\":[");
        for (int idx = 0; idx < msgIds.size(); idx++) {
            if (idx > 0) {
                sb.append(',');
            }
            sb.append(msgIds.get(idx));
        }
        sb.append("]}");
        return sb.toString();
    }

    static List<LlmMessage> render(
            List<MessageRecord> rawMessages,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Long previousLastTimestampSec,
            ZoneId zoneId,
            boolean initialWake,
            Map<Long, MediaArtifact> mediaArtifacts,
            Set<Long> activeVisualMsgIds,
            Map<String, String> stickerVisualSummariesByStickerId,
            Collection<String> activeToolNames,
            Set<String> groundedStickerIds,
            int maxMultiturnOwnerTurns,
            String callIdPrefix) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            return List.of();
        }
        Map<Long, MediaArtifact> artifacts = mediaArtifacts == null ? Map.of() : mediaArtifacts;
        Set<Long> activeVisuals = activeVisualMsgIds == null ? Set.of() : activeVisualMsgIds;
        Map<String, String> stickerVisuals =
                stickerVisualSummariesByStickerId == null ? Map.of() : stickerVisualSummariesByStickerId;
        List<MessageRecord> sorted = rawMessages.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.deletedAt() == null)
                .sorted(Comparator.comparingLong(MessageRecord::msgId))
                .toList();
        if (sorted.isEmpty()) {
            return List.of();
        }

        Set<String> activeTools = PromptAssembler.toToolNameSet(activeToolNames);
        boolean hasReactionTool = activeTools.contains("send_reaction");
        boolean hasStickerTool = activeTools.contains(ToolpackShaper.SEND_STICKER_TOOL);
        Set<String> effectiveGroundedStickers =
                (hasStickerTool && groundedStickerIds != null) ? groundedStickerIds : Set.of();
        String effectiveCallPrefix =
                (callIdPrefix == null || callIdPrefix.isBlank()) ? "hist" : callIdPrefix.strip();

        // Pass 1: identify convertible tail turns (authentic owner bursts split on >= 300s gaps
        // plus pure reaction-only peer bursts when send_reaction is active).
        Map<Integer, TailTurn> selectedByStartIdx = new LinkedHashMap<>();
        Set<Long> stripChosenOnPeerMsgIds = new LinkedHashSet<>();
        if (maxMultiturnOwnerTurns > 0) {
            List<TailTurn> convertibleTurns = collectConvertibleTurns(
                    sorted, snapshotIndex, hasReactionTool, effectiveGroundedStickers);
            if (!convertibleTurns.isEmpty()) {
                int tailStartTurnIdx = Math.max(0, convertibleTurns.size() - maxMultiturnOwnerTurns);
                List<TailTurn> selectedTurns = convertibleTurns.subList(tailStartTurnIdx, convertibleTurns.size());
                for (TailTurn t : selectedTurns) {
                    selectedByStartIdx.put(t.startIdx(), t);
                    if (t.kind() == TailTurnKind.OWNER_MESSAGE_OR_STICKER) {
                        for (ChosenReactionRef ref : t.chosenReactions()) {
                            stripChosenOnPeerMsgIds.add(ref.msgId());
                        }
                    }
                }
            }
        }

        // Pass 2: render non-selected messages/deltas/delivered echoes into USER chunks and emit
        // selected tail turns into synthetic ASSISTANT + TOOL_RESULT pairs.
        List<LlmMessage> messages = new ArrayList<>();
        List<String> userLines = new ArrayList<>();
        List<Long> pendingDeliveredIds = new ArrayList<>();
        Long lastTs = previousLastTimestampSec;
        boolean firstUserChunk = initialWake;
        int synthTurnIdx = 0;

        int i = 0;
        while (i < sorted.size()) {
            TailTurn selected = selectedByStartIdx.get(i);
            if (selected == null) {
                MessageRecord msg = sorted.get(i);
                CacheSession.MessageSnapshot currentSnap = CacheSession.MessageSnapshot.from(msg);
                CacheSession.MessageSnapshot prevSnap = snapshotIndex.get(msg.msgId());

                if (prevSnap != null) {
                    PromptAssembler.flushDeliveredMarker(userLines, pendingDeliveredIds);
                    if (!initialWake && !prevSnap.equals(currentSnap)) {
                        userLines.add(PromptAssembler.formatDeltaEntry(msg, prevSnap, currentSnap));
                        snapshotIndex.put(msg.msgId(), currentSnap);
                    }
                    i++;
                    continue;
                }

                if (!initialWake && "daemon".equals(PromptAssembler.resolveOrigin(msg))) {
                    // ADR 0014 §6 (v3_b3_compact_echo): collapse re-echoed daemon messages into [delivered #id].
                    if (msg.reactions().isEmpty()) {
                        pendingDeliveredIds.add(msg.msgId());
                    } else {
                        PromptAssembler.flushDeliveredMarker(userLines, pendingDeliveredIds);
                        userLines.add("[delivered #" + msg.msgId() + "] [reactions: "
                                + PromptAssembler.formatReactionsWithAttribution(msg.reactions()) + "]");
                    }
                    snapshotIndex.put(msg.msgId(), currentSnap);
                    lastTs = msg.timestamp();
                    i++;
                    continue;
                }

                PromptAssembler.flushDeliveredMarker(userLines, pendingDeliveredIds);
                appendTimeGapIfNeeded(userLines, lastTs, msg.timestamp());
                List<MessageReaction> reactionsToRender = stripChosenOnPeerMsgIds.contains(msg.msgId())
                        ? stripAllChosenReactions(msg.reactions())
                        : msg.reactions();
                userLines.add(PromptAssembler.formatMessageLine(
                        msg,
                        zoneId,
                        artifacts.get(msg.msgId()),
                        !activeVisuals.contains(msg.msgId()),
                        PromptAssembler.resolveStickerVisualSummary(msg, stickerVisuals),
                        reactionsToRender));
                snapshotIndex.put(msg.msgId(), currentSnap);
                lastTs = msg.timestamp();
                i++;
                continue;
            }

            PromptAssembler.flushDeliveredMarker(userLines, pendingDeliveredIds);

            if (selected.kind() == TailTurnKind.PURE_REACTION) {
                MessageRecord peerMsg = sorted.get(i);
                snapshotIndex.put(peerMsg.msgId(), CacheSession.MessageSnapshot.from(peerMsg));
                List<MessageReaction> strippedReactions = stripAllChosenReactions(peerMsg.reactions());
                appendTimeGapIfNeeded(userLines, lastTs, peerMsg.timestamp());
                userLines.add(PromptAssembler.formatMessageLine(
                        peerMsg,
                        zoneId,
                        artifacts.get(peerMsg.msgId()),
                        !activeVisuals.contains(peerMsg.msgId()),
                        PromptAssembler.resolveStickerVisualSummary(peerMsg, stickerVisuals),
                        strippedReactions));
                messages.add(wrapUserChunk(userLines, firstUserChunk));
                userLines.clear();
                firstUserChunk = false;

                int turnIdx = synthTurnIdx++;
                int callIdx = 0;
                List<LlmContentPart> assistantParts = new ArrayList<>(selected.chosenReactions().size());
                List<LlmContentPart> toolResultParts = new ArrayList<>(selected.chosenReactions().size());
                for (ChosenReactionRef ref : selected.chosenReactions()) {
                    String toolCallId =
                            effectiveCallPrefix + "_" + turnIdx + "_" + (callIdx++) + "_" + ref.msgId();
                    Map<String, Object> reactArgs = new LinkedHashMap<>();
                    reactArgs.put("msg_id", ref.msgId());
                    reactArgs.put("emoji", ref.emoji());
                    assistantParts.add(
                            new LlmContentPart.ToolUsePart(toolCallId, "send_reaction", reactArgs, null, true));
                    toolResultParts.add(new LlmContentPart.ToolResultPart(
                            toolCallId, "send_reaction", SYNTHETIC_OWNER_REACTION_RESULT_JSON, false));
                }
                messages.add(new LlmMessage(LlmMessage.Role.ASSISTANT, assistantParts, false, null, List.of()));
                messages.add(new LlmMessage(LlmMessage.Role.TOOL_RESULT, toolResultParts, false, null, List.of()));
                lastTs = peerMsg.timestamp();
                i++;
                continue;
            }

            // TailTurnKind.OWNER_MESSAGE_OR_STICKER (ADR 0016 §5.1 ordered multi-tool batch)
            List<MessageRecord> ownerGroup = sorted.subList(selected.startIdx(), selected.endIdxExclusive());
            for (MessageRecord om : ownerGroup) {
                snapshotIndex.put(om.msgId(), CacheSession.MessageSnapshot.from(om));
            }

            appendTimeGapIfNeeded(userLines, lastTs, ownerGroup.getFirst().timestamp());
            if (!userLines.isEmpty()) {
                messages.add(wrapUserChunk(userLines, firstUserChunk));
                userLines.clear();
                firstUserChunk = false;
            } else if (initialWake && messages.isEmpty()) {
                // Ensure cold-start conversations always open with a USER turn across all providers.
                messages.add(LlmMessage.userText("<conversation_history>\n[session start]\n</conversation_history>"));
                firstUserChunk = false;
            }

            int turnIdx = synthTurnIdx++;
            int callIdx = 0;
            List<LlmContentPart> assistantParts = new ArrayList<>();
            List<LlmContentPart> toolResultParts = new ArrayList<>();
            for (ChosenReactionRef ref : selected.chosenReactions()) {
                String callId = effectiveCallPrefix + "_" + turnIdx + "_" + (callIdx++) + "_" + ref.msgId();
                Map<String, Object> reactArgs = new LinkedHashMap<>();
                reactArgs.put("msg_id", ref.msgId());
                reactArgs.put("emoji", ref.emoji());
                assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_reaction", reactArgs, null, true));
                toolResultParts.add(new LlmContentPart.ToolResultPart(
                        callId, "send_reaction", SYNTHETIC_OWNER_REACTION_RESULT_JSON, false));
            }

            List<MessageRecord> pendingTextRun = new ArrayList<>();
            List<MessageRecord> nonGroundedOwnerMedia = new ArrayList<>();
            for (MessageRecord om : ownerGroup) {
                if (om.text() != null && !om.text().isBlank()) {
                    pendingTextRun.add(om);
                } else if (isGroundedStickerMessage(om, effectiveGroundedStickers)) {
                    if (!pendingTextRun.isEmpty()) {
                        flushOwnerTextRun(
                                effectiveCallPrefix,
                                turnIdx,
                                callIdx++,
                                pendingTextRun,
                                assistantParts,
                                toolResultParts);
                        pendingTextRun.clear();
                    }
                    String callId = effectiveCallPrefix + "_" + turnIdx + "_" + (callIdx++) + "_" + om.msgId();
                    String stickerId = om.mediaMeta().stickerId().strip();
                    Map<String, Object> args = new LinkedHashMap<>();
                    args.put("sticker_id", stickerId);
                    if (om.replyToMsgId() != null) {
                        args.put("reply_to_msg_id", om.replyToMsgId());
                    }
                    assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_sticker", args, null, true));
                    toolResultParts.add(new LlmContentPart.ToolResultPart(
                            callId,
                            "send_sticker",
                            formatSentMsgIdsJson(List.of(om.msgId())),
                            false));
                } else {
                    nonGroundedOwnerMedia.add(om);
                }
            }
            if (!pendingTextRun.isEmpty()) {
                flushOwnerTextRun(
                        effectiveCallPrefix,
                        turnIdx,
                        callIdx++,
                        pendingTextRun,
                        assistantParts,
                        toolResultParts);
                pendingTextRun.clear();
            }

            if (!assistantParts.isEmpty()) {
                messages.add(new LlmMessage(LlmMessage.Role.ASSISTANT, assistantParts, false, null, List.of()));
                messages.add(new LlmMessage(LlmMessage.Role.TOOL_RESULT, toolResultParts, false, null, List.of()));
            }
            for (MessageRecord extra : nonGroundedOwnerMedia) {
                userLines.add(PromptAssembler.formatMessageLine(
                        extra,
                        zoneId,
                        artifacts.get(extra.msgId()),
                        !activeVisuals.contains(extra.msgId()),
                        PromptAssembler.resolveStickerVisualSummary(extra, stickerVisuals),
                        extra.reactions()));
            }
            lastTs = ownerGroup.getLast().timestamp();
            i = selected.endIdxExclusive();
        }

        PromptAssembler.flushDeliveredMarker(userLines, pendingDeliveredIds);
        if (!userLines.isEmpty()) {
            messages.add(wrapUserChunk(userLines, firstUserChunk));
        }
        return messages;
    }

    private static List<TailTurn> collectConvertibleTurns(
            List<MessageRecord> sorted,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            boolean hasReactionTool,
            Set<String> effectiveGroundedStickers) {
        List<TailTurn> convertibleTurns = new ArrayList<>();
        List<ChosenReactionRef> pendingPeerChosenReactions = List.of();
        int scan = 0;
        while (scan < sorted.size()) {
            MessageRecord m = sorted.get(scan);
            if (snapshotIndex.containsKey(m.msgId())) {
                pendingPeerChosenReactions = List.of();
                scan++;
                continue;
            }
            String origin = PromptAssembler.resolveOrigin(m);
            if ("human".equals(origin)) {
                int groupStart = scan;
                boolean hasText = false;
                boolean hasGroundedSticker = false;
                // ADR 0016 §5.1: break authentic owner runs on >= 300s gaps so distinct bursts never merge.
                while (scan < sorted.size()
                        && !snapshotIndex.containsKey(sorted.get(scan).msgId())
                        && "human".equals(PromptAssembler.resolveOrigin(sorted.get(scan)))
                        && (scan == groupStart
                                || (sorted.get(scan).timestamp() - sorted.get(scan - 1).timestamp())
                                        < PromptAssembler.GAP_ANNOTATION_THRESHOLD_SEC)) {
                    MessageRecord om = sorted.get(scan);
                    if (om.text() != null && !om.text().isBlank()) {
                        hasText = true;
                    } else if (isGroundedStickerMessage(om, effectiveGroundedStickers)) {
                        hasGroundedSticker = true;
                    }
                    scan++;
                }
                if (hasText || hasGroundedSticker) {
                    convertibleTurns.add(new TailTurn(
                            groupStart, scan, TailTurnKind.OWNER_MESSAGE_OR_STICKER, pendingPeerChosenReactions));
                }
                pendingPeerChosenReactions = List.of();
            } else if ("peer".equals(origin)) {
                int peerStart = scan;
                scan++;
                while (scan < sorted.size()
                        && !snapshotIndex.containsKey(sorted.get(scan).msgId())
                        && "peer".equals(PromptAssembler.resolveOrigin(sorted.get(scan)))
                        && (sorted.get(scan).timestamp() - sorted.get(scan - 1).timestamp())
                                < PromptAssembler.GAP_ANNOTATION_THRESHOLD_SEC) {
                    scan++;
                }
                boolean followedByConvertibleOwner =
                        isConvertibleHumanBurstAt(sorted, scan, snapshotIndex, effectiveGroundedStickers);
                if (hasReactionTool && followedByConvertibleOwner) {
                    pendingPeerChosenReactions = collectChosenReactions(sorted, peerStart, scan);
                } else {
                    pendingPeerChosenReactions = List.of();
                    if (hasReactionTool) {
                        for (int p = peerStart; p < scan; p++) {
                            List<ChosenReactionRef> chosenRefs = collectChosenReactions(sorted, p, p + 1);
                            if (!chosenRefs.isEmpty()) {
                                convertibleTurns.add(new TailTurn(
                                        p, p + 1, TailTurnKind.PURE_REACTION, chosenRefs));
                            }
                        }
                    }
                }
            } else {
                // origin == "daemon": always kept in USER chunks to avoid self-conditioning.
                pendingPeerChosenReactions = List.of();
                scan++;
            }
        }
        return convertibleTurns;
    }

    private enum TailTurnKind {
        OWNER_MESSAGE_OR_STICKER,
        PURE_REACTION
    }

    private record ChosenReactionRef(long msgId, String emoji) {}

    private record TailTurn(
            int startIdx,
            int endIdxExclusive,
            TailTurnKind kind,
            List<ChosenReactionRef> chosenReactions) {}

    private static boolean isConvertibleHumanBurstAt(
            List<MessageRecord> sorted,
            int startIdx,
            Map<Long, CacheSession.MessageSnapshot> snapshotIndex,
            Set<String> effectiveGroundedStickers) {
        if (startIdx >= sorted.size()
                || snapshotIndex.containsKey(sorted.get(startIdx).msgId())
                || !"human".equals(PromptAssembler.resolveOrigin(sorted.get(startIdx)))) {
            return false;
        }
        for (int idx = startIdx; idx < sorted.size(); idx++) {
            MessageRecord m = sorted.get(idx);
            if (snapshotIndex.containsKey(m.msgId()) || !"human".equals(PromptAssembler.resolveOrigin(m))) {
                break;
            }
            if (idx > startIdx
                    && (m.timestamp() - sorted.get(idx - 1).timestamp()) >= PromptAssembler.GAP_ANNOTATION_THRESHOLD_SEC) {
                break;
            }
            if ((m.text() != null && !m.text().isBlank())
                    || isGroundedStickerMessage(m, effectiveGroundedStickers)) {
                return true;
            }
        }
        return false;
    }

    private static List<ChosenReactionRef> collectChosenReactions(
            List<MessageRecord> sorted, int startIdx, int endIdxExclusive) {
        List<ChosenReactionRef> refs = new ArrayList<>();
        for (int idx = startIdx; idx < endIdxExclusive; idx++) {
            MessageRecord peerMsg = sorted.get(idx);
            for (MessageReaction r : peerMsg.reactions()) {
                if (r != null && r.chosen() && r.emoji() != null && !r.emoji().isBlank()) {
                    refs.add(new ChosenReactionRef(peerMsg.msgId(), r.emoji()));
                }
            }
        }
        return refs.isEmpty() ? List.of() : List.copyOf(refs);
    }

    private static void flushOwnerTextRun(
            String callPrefix,
            int turnIdx,
            int callIdx,
            List<MessageRecord> textRun,
            List<LlmContentPart> assistantParts,
            List<LlmContentPart> toolResultParts) {
        if (textRun.isEmpty()) {
            return;
        }
        List<Map<String, Object>> bubbles = new ArrayList<>(textRun.size());
        List<Long> sentIds = new ArrayList<>(textRun.size());
        for (MessageRecord om : textRun) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("text", om.text());
            if (om.replyToMsgId() != null) {
                b.put("reply_to_msg_id", om.replyToMsgId());
            }
            bubbles.add(b);
            sentIds.add(om.msgId());
        }
        String callId = callPrefix + "_" + turnIdx + "_" + callIdx + "_" + textRun.getFirst().msgId();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("bubbles", bubbles);
        assistantParts.add(new LlmContentPart.ToolUsePart(callId, "send_message", args, null, true));
        toolResultParts.add(new LlmContentPart.ToolResultPart(
                callId, "send_message", formatSentMsgIdsJson(sentIds), false));
    }

    private static void appendTimeGapIfNeeded(List<String> lines, Long lastTs, long currentTs) {
        if (lastTs != null && currentTs > lastTs) {
            long gapSec = currentTs - lastTs;
            if (gapSec >= PromptAssembler.GAP_ANNOTATION_THRESHOLD_SEC) {
                lines.add(PromptAssembler.formatTimeGapAnnotation(gapSec));
            }
        }
    }

    private static LlmMessage wrapUserChunk(List<String> lines, boolean initial) {
        String tag = initial ? "conversation_history" : "new_messages";
        return LlmMessage.userText("<" + tag + ">\n" + String.join("\n", lines) + "\n</" + tag + ">");
    }

    private static boolean isGroundedStickerMessage(MessageRecord msg, Set<String> groundedStickerIds) {
        if (msg == null || groundedStickerIds == null || groundedStickerIds.isEmpty()) {
            return false;
        }
        if (!"sticker".equalsIgnoreCase(msg.mediaType()) || msg.mediaMeta() == null) {
            return false;
        }
        String stickerId = msg.mediaMeta().stickerId();
        return stickerId != null && !stickerId.isBlank() && groundedStickerIds.contains(stickerId.strip());
    }

    private static List<MessageReaction> stripAllChosenReactions(List<MessageReaction> reactions) {
        if (reactions == null || reactions.isEmpty()) {
            return List.of();
        }
        List<MessageReaction> result = new ArrayList<>(reactions.size());
        for (MessageReaction r : reactions) {
            if (r == null) {
                continue;
            }
            if (r.chosen()) {
                if (r.count() >= 2) {
                    result.add(new MessageReaction(r.emoji(), r.count() - 1, false));
                }
            } else {
                result.add(r);
            }
        }
        return result;
    }
}
