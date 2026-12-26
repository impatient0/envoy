package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmToolCall;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.policy.ToolpackShaper;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared pure protocol engine for Ordered Multi-Tool Write Batching (ADR 0016 §2, §5.4).
 *
 * <p>Owns write-call schema/argument validation, canonical deduplication keys, mixed-exclusive
 * control rejection, trailing-{@code noop} stripping, strict-prefix deduplication across retry
 * rounds, hybrid prefix pre-validation, and retry/skipped error signaling for both production
 * {@link DialogTurnRunner} and offline {@code HistoricalReplayEvaluator}.
 */
public final class DialogWriteBatchEngine {

    public static final int MAX_WRITES_PER_TURN = 10;

    private static final Set<String> EXCLUSIVE_CONTROL_TERMINALS =
            Set.of("escalate_to_owner", "noop", "save_shadow_draft");

    private final JsonMapper jsonMapper;

    public DialogWriteBatchEngine(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    /**
     * Previously committed outbound write in the active turn, tracked for strict-prefix
     * deduplication and {@code executed_actions} telemetry (ADR 0016 §2, §4).
     */
    public record CommittedWrite(String toolName, String canonicalArgsKey, String jobId) {}

    /**
     * Protocol decision for the action tail ({@code calls[firstActionIdx .. calls.size()-1]})
     * of a single assistant tool-call round.
     */
    public sealed interface ActionTailPlan {

        /**
         * Protocol rejected or short-circuited the action tail and populated all corresponding
         * {@code resultSlots}; caller should continue to the next LLM round.
         */
        record RetryRound(int invalidStickerIdCount) implements ActionTailPlan {}

        /**
         * All action-tail calls resolved cleanly on previously committed writes (e.g. single retry
         * {@code noop} or 100% deduplicated prefix); caller should end the turn with {@code terminalAction}.
         */
        record CompletedOnCommittedWrites(String terminalAction) implements ActionTailPlan {}

        /**
         * Single valid exclusive control terminal ({@code escalate_to_owner}, or {@code noop} /
         * {@code save_shadow_draft} before any write commitment) ready for caller execution.
         */
        record ExecuteExclusiveControl(LlmToolCall call, int callIndex) implements ActionTailPlan {}

        /**
         * Non-empty validated write prefix ready for caller execution ({@code 1 <= validSpecs.size()}).
         * Deduplicated prefix slots {@code [firstActionIdx .. netStartIdx-1]} are already populated.
         */
        record ExecuteWritePrefix(
                int netStartIdx,
                int writeEndIdx,
                List<ValidatedWriteSpec> validSpecs,
                boolean completeBatch,
                String trailingValidationError,
                int invalidStickerIdCount)
                implements ActionTailPlan {}
    }

    /**
     * Completion signal returned by {@link #completeWritePrefix} after the caller executes all
     * specs in an {@link ActionTailPlan.ExecuteWritePrefix}.
     */
    public record PrefixCompletion(boolean turnFinished, String terminalAction) {}

    public static boolean isWriteTool(String toolName) {
        return toolName != null && ToolpackShaper.DIALOG_WRITE_TOOLS.contains(toolName);
    }

    public static boolean isExclusiveControlTerminal(String toolName) {
        return toolName != null && EXCLUSIVE_CONTROL_TERMINALS.contains(toolName);
    }

    /**
     * Returns the index of the first write or exclusive control terminal call in {@code calls},
     * or {@code calls.size()} if the round contains only non-terminal calls.
     */
    public static int findFirstActionIndex(List<LlmToolCall> calls) {
        int idx = 0;
        while (idx < calls.size()) {
            String name = calls.get(idx).name();
            if (isWriteTool(name) || isExclusiveControlTerminal(name)) {
                break;
            }
            idx++;
        }
        return idx;
    }

    /**
     * Resolves the low-cardinality {@code terminal_action} for non-empty committed writes
     * (ADR 0016 §4: exact tool name for a single write, {@code "write_batch"} for {@code >= 2}).
     */
    public static String resolveCommittedTerminalAction(List<CommittedWrite> committedWrites) {
        if (committedWrites.size() >= 2) {
            return "write_batch";
        }
        return committedWrites.getFirst().toolName();
    }

    /**
     * Builds the ordered {@code executed_actions} list persisted to telemetry/eval reports (ADR 0016 §4).
     */
    public static List<String> buildExecutedActions(
            List<CommittedWrite> committedWrites, String terminalAction, boolean appendTerminalAction) {
        if (!committedWrites.isEmpty()) {
            List<String> list = new ArrayList<>(committedWrites.size() + 1);
            for (CommittedWrite cw : committedWrites) {
                list.add(cw.toolName());
            }
            if (appendTerminalAction) {
                list.add(terminalAction);
            }
            return List.copyOf(list);
        }
        return List.of(terminalAction);
    }

    /**
     * Evaluates the action tail starting at {@code firstActionIdx}, applying mixed-exclusive
     * rejection, trailing-{@code noop} stripping, strict-prefix deduplication, and hybrid prefix
     * pre-validation (ADR 0016 §2). Populates any immediately resolved {@code resultSlots}.
     */
    public ActionTailPlan planActionTail(
            List<LlmToolCall> calls,
            int firstActionIdx,
            List<CommittedWrite> committedWritesInTurn,
            Set<String> groundedStickerIds,
            LlmContentPart.ToolResultPart[] resultSlots) {
        LlmToolCall firstAction = calls.get(firstActionIdx);
        int tailSize = calls.size() - firstActionIdx;

        if (isExclusiveControlTerminal(firstAction.name())) {
            if (tailSize > 1) {
                // ADR 0016 §2: Exclusive control terminals cannot be mixed with other terminal/write tools.
                String mixError = buildExclusiveMixingError(
                        firstAction.name(), !committedWritesInTurn.isEmpty());
                for (int i = firstActionIdx; i < calls.size(); i++) {
                    LlmToolCall c = calls.get(i);
                    resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
                }
                return new ActionTailPlan.RetryRound(0);
            }
            if ("noop".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                // ADR 0016 §2: Retry round yielding noop after committed writes ends cleanly on those writes.
                Map<String, Object> args = firstAction.arguments() == null ? Map.of() : firstAction.arguments();
                String reason = Objects.requireNonNullElse(asString(args.get("reason")), "");
                resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                        firstAction.id(),
                        firstAction.name(),
                        toJson(orderedMap("status", "noop", "reason", reason)),
                        false);
                return new ActionTailPlan.CompletedOnCommittedWrites(
                        resolveCommittedTerminalAction(committedWritesInTurn));
            }
            if ("save_shadow_draft".equals(firstAction.name()) && !committedWritesInTurn.isEmpty()) {
                resultSlots[firstActionIdx] = new LlmContentPart.ToolResultPart(
                        firstAction.id(),
                        firstAction.name(),
                        buildEarlierQueuedError(
                                "save_shadow_draft cannot be called after write tools were already committed in this turn",
                                committedWritesInTurn.size()),
                        true);
                return new ActionTailPlan.RetryRound(0);
            }
            return new ActionTailPlan.ExecuteExclusiveControl(firstAction, firstActionIdx);
        }

        // Composable write batch (ADR 0016 §2).
        String mixedExclusive = findMixedExclusiveTerminal(calls, firstActionIdx);
        if (mixedExclusive != null) {
            // Reject mixing writes with escalate_to_owner or save_shadow_draft before committing anything.
            String mixError = buildExclusiveMixingError(mixedExclusive, !committedWritesInTurn.isEmpty());
            for (int i = firstActionIdx; i < calls.size(); i++) {
                LlmToolCall c = calls.get(i);
                resultSlots[i] = new LlmContentPart.ToolResultPart(c.id(), c.name(), mixError, true);
            }
            return new ActionTailPlan.RetryRound(0);
        }

        // Strip trailing noop calls cleanly without cancelling or blocking writes (ADR 0016 §2).
        int writeEndIdx = calls.size();
        while (writeEndIdx > firstActionIdx && "noop".equals(calls.get(writeEndIdx - 1).name())) {
            writeEndIdx--;
        }

        // Strict-prefix deduplication against committedWritesInTurn (ADR 0016 §2).
        int maxDedup = Math.min(writeEndIdx - firstActionIdx, committedWritesInTurn.size());
        int dedupCount = 0;
        while (dedupCount < maxDedup) {
            LlmToolCall dupCandidate = calls.get(firstActionIdx + dedupCount);
            WriteValidationResult validated = validateWriteCall(dupCandidate, groundedStickerIds);
            CommittedWrite prior = committedWritesInTurn.get(dedupCount);
            if (validated.spec() == null
                    || !prior.toolName().equals(validated.spec().toolName())
                    || !prior.canonicalArgsKey().equals(validated.spec().canonicalArgsKey())) {
                break;
            }
            dedupCount++;
        }
        for (int d = 0; d < dedupCount; d++) {
            LlmToolCall dupCall = calls.get(firstActionIdx + d);
            CommittedWrite prior = committedWritesInTurn.get(d);
            resultSlots[firstActionIdx + d] = new LlmContentPart.ToolResultPart(
                    dupCall.id(),
                    dupCall.name(),
                    toJson(orderedMap(
                            "status", "already_queued",
                            "origin", "envoy (proxy)",
                            "deduplicated", true,
                            "job_id", prior.jobId())),
                    false);
        }

        int netStartIdx = firstActionIdx + dedupCount;
        int netCount = writeEndIdx - netStartIdx;
        if (netCount == 0) {
            // All writes were deduplicated (plus optional trailing noop): end cleanly on committed writes.
            fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
            return new ActionTailPlan.CompletedOnCommittedWrites(
                    resolveCommittedTerminalAction(committedWritesInTurn));
        }

        // Hybrid prefix pre-validation across 0..netCount-1 (ADR 0016 §2).
        List<ValidatedWriteSpec> validSpecs = new ArrayList<>(netCount);
        String firstValidationError = null;
        int invalidStickerIdCount = 0;
        for (int j = 0; j < netCount; j++) {
            LlmToolCall writeCall = calls.get(netStartIdx + j);
            if (!isWriteTool(writeCall.name())) {
                firstValidationError = "Tool '" + writeCall.name()
                        + "' cannot follow write tools in the same batch";
                break;
            }
            if (committedWritesInTurn.size() + j >= MAX_WRITES_PER_TURN) {
                firstValidationError = "Per-turn write limit (" + MAX_WRITES_PER_TURN
                        + ") reached; do not emit more than " + MAX_WRITES_PER_TURN
                        + " writes in a single turn";
                break;
            }
            WriteValidationResult validated = validateWriteCall(writeCall, groundedStickerIds);
            if (validated.errorMessage() != null) {
                if (validated.invalidStickerId()) {
                    invalidStickerIdCount++;
                }
                firstValidationError = validated.errorMessage();
                break;
            }
            validSpecs.add(validated.spec());
        }

        int prefixCount = validSpecs.size();
        if (prefixCount == 0) {
            String errorJson = !committedWritesInTurn.isEmpty()
                    ? buildEarlierQueuedError(firstValidationError, committedWritesInTurn.size())
                    : toJson(Map.of("error", firstValidationError));
            LlmToolCall failedCall = calls.get(netStartIdx);
            resultSlots[netStartIdx] = new LlmContentPart.ToolResultPart(
                    failedCall.id(), failedCall.name(), errorJson, true);
            fillSkippedErrors(
                    calls,
                    netStartIdx + 1,
                    writeEndIdx,
                    !committedWritesInTurn.isEmpty(),
                    resultSlots);
            fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
            return new ActionTailPlan.RetryRound(invalidStickerIdCount);
        }

        return new ActionTailPlan.ExecuteWritePrefix(
                netStartIdx,
                writeEndIdx,
                List.copyOf(validSpecs),
                prefixCount == netCount,
                firstValidationError,
                invalidStickerIdCount);
    }

    /**
     * Finalizes {@code resultSlots} after the caller executes all {@code plan.validSpecs()}:
     * populates trailing-{@code noop} results and, for partial prefixes ({@code 1 <= P < M}),
     * populates the {@code earlier_calls_already_queued} error and skipped tail errors (ADR 0016 §2).
     */
    public PrefixCompletion completeWritePrefix(
            List<LlmToolCall> calls,
            ActionTailPlan.ExecuteWritePrefix plan,
            List<CommittedWrite> committedWritesInTurn,
            LlmContentPart.ToolResultPart[] resultSlots) {
        fillTrailingNoopResults(calls, plan.writeEndIdx(), resultSlots);
        if (plan.completeBatch()) {
            return new PrefixCompletion(true, resolveCommittedTerminalAction(committedWritesInTurn));
        }
        int failedIdx = plan.netStartIdx() + plan.validSpecs().size();
        LlmToolCall failedCall = calls.get(failedIdx);
        resultSlots[failedIdx] = new LlmContentPart.ToolResultPart(
                failedCall.id(),
                failedCall.name(),
                buildEarlierQueuedError(plan.trailingValidationError(), committedWritesInTurn.size()),
                true);
        fillSkippedErrors(calls, failedIdx + 1, plan.writeEndIdx(), true, resultSlots);
        return new PrefixCompletion(false, null);
    }

    /**
     * Populates {@code resultSlots} when a mid-batch transport/RPC error aborts execution at
     * {@code failedCallIdx}, preserving 1:1 tool-result parity across failed, skipped, and trailing
     * {@code noop} calls (ADR 0016 §2).
     */
    public void fillMidBatchRpcError(
            List<LlmToolCall> calls,
            int failedCallIdx,
            int writeEndIdx,
            String errorMessage,
            int alreadyQueuedCount,
            LlmContentPart.ToolResultPart[] resultSlots) {
        LlmToolCall failedCall = calls.get(failedCallIdx);
        String rpcErrorJson = alreadyQueuedCount > 0
                ? buildEarlierQueuedError(errorMessage, alreadyQueuedCount)
                : toJson(Map.of("error", Objects.requireNonNullElse(errorMessage, "Tool execution failed")));
        resultSlots[failedCallIdx] = new LlmContentPart.ToolResultPart(
                failedCall.id(), failedCall.name(), rpcErrorJson, true);
        fillSkippedErrors(calls, failedCallIdx + 1, writeEndIdx, alreadyQueuedCount > 0, resultSlots);
        fillTrailingNoopResults(calls, writeEndIdx, resultSlots);
    }

    /**
     * Validates and canonicalizes a single outbound write tool call for hybrid prefix pre-validation
     * and strict-prefix deduplication (ADR 0016 §2, §5.4).
     */
    public WriteValidationResult validateWriteCall(LlmToolCall call, Set<String> groundedStickerIds) {
        Map<String, Object> args = call.arguments() == null ? Map.of() : call.arguments();
        Set<String> effectiveStickers = groundedStickerIds == null ? Set.of() : groundedStickerIds;
        return switch (call.name()) {
            case "send_message" -> {
                // ADR 0011 §4: validate structured bubbles: [{text, reply_to_msg_id?}].
                List<OutboundBubble> bubbles;
                try {
                    bubbles = parseSendMessageBubbles(args.get("bubbles"));
                } catch (IllegalArgumentException ex) {
                    yield WriteValidationResult.error(ex.getMessage());
                }
                Boolean markRead = asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendMessageKey(bubbles, markRead);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendMessage(canonicalKey, bubbles, markRead));
            }
            case "send_reaction" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield WriteValidationResult.error("msg_id is required");
                }
                String emoji = asString(args.get("emoji"));
                Boolean markRead = asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendReactionKey(msgId, emoji, markRead);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendReaction(canonicalKey, msgId, emoji, markRead));
            }
            case "send_sticker" -> {
                String rawStickerId = asString(args.get("sticker_id"));
                if (rawStickerId == null || rawStickerId.isBlank()) {
                    yield WriteValidationResult.invalidSticker("sticker_id is required");
                }
                String stickerId = rawStickerId.strip();
                // ADR 0013 §3: Fail-closed anti-hallucination guard — never invoke /mcp/dialog send_sticker
                // for a sticker_id absent from the chat's active grounded Sticker library.
                if (!effectiveStickers.contains(stickerId)) {
                    yield WriteValidationResult.invalidSticker(
                            "sticker_id is not in this chat's active grounded Sticker library");
                }
                Object rawReplyTo = args.get("reply_to_msg_id");
                Long replyToMsgId = asLong(rawReplyTo);
                if (rawReplyTo != null
                        && (replyToMsgId == null
                                || replyToMsgId <= 0L
                                || (rawReplyTo instanceof Double d && (!Double.isFinite(d) || Math.rint(d) != d))
                                || (rawReplyTo instanceof Float f && (!Float.isFinite(f) || Math.rint(f) != f)))) {
                    yield WriteValidationResult.error("reply_to_msg_id must be a positive integer message ID");
                }
                Boolean markRead = args.get("mark_read") == null
                        ? Boolean.TRUE
                        : asBoolean(args.get("mark_read"));
                String canonicalKey = canonicalSendStickerKey(stickerId, replyToMsgId, markRead);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.SendSticker(canonicalKey, stickerId, replyToMsgId, markRead));
            }
            case "edit_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                String text = asString(args.get("text"));
                if (msgId == null || text == null || text.isBlank()) {
                    yield WriteValidationResult.error("msg_id and text are required");
                }
                String canonicalKey = canonicalEditMessageKey(msgId, text);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.EditMessage(canonicalKey, msgId, text));
            }
            case "delete_message" -> {
                Long msgId = asLong(args.get("msg_id"));
                if (msgId == null) {
                    yield WriteValidationResult.error("msg_id is required");
                }
                String canonicalKey = canonicalDeleteMessageKey(msgId);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.DeleteMessage(canonicalKey, msgId));
            }
            case "mark_as_read" -> {
                Long upTo = asLong(args.get("up_to_msg_id"));
                if (upTo == null) {
                    yield WriteValidationResult.error("up_to_msg_id is required");
                }
                String canonicalKey = canonicalMarkAsReadKey(upTo);
                yield WriteValidationResult.valid(
                        new ValidatedWriteSpec.MarkAsRead(canonicalKey, upTo));
            }
            default -> WriteValidationResult.error("Unknown write tool: " + call.name());
        };
    }

    /**
     * Parses and validates structured {@code send_message.bubbles} payloads
     * ({@code [{text, reply_to_msg_id?}]}, ADR 0011 §4).
     */
    public static List<OutboundBubble> parseSendMessageBubbles(Object raw) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(
                    "bubbles must be a non-empty array of {text, reply_to_msg_id?} objects");
        }
        List<OutboundBubble> result = new ArrayList<>(col.size());
        for (Object item : col) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(
                        "each bubble in bubbles must be an object with non-blank text");
            }
            Object rawText = map.get("text");
            if (!(rawText instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException(
                        "each bubble in bubbles must include a non-blank text string");
            }
            Object rawReplyTo = map.get("reply_to_msg_id");
            Long replyTo = asLong(rawReplyTo);
            if (rawReplyTo != null
                    && (replyTo == null
                            || replyTo <= 0L
                            || (rawReplyTo instanceof Double d && (!Double.isFinite(d) || Math.rint(d) != d))
                            || (rawReplyTo instanceof Float f && (!Float.isFinite(f) || Math.rint(f) != f)))) {
                throw new IllegalArgumentException(
                        "reply_to_msg_id must be a positive integer message ID");
            }
            result.add(new OutboundBubble(text, replyTo));
        }
        return List.copyOf(result);
    }

    public static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        String text = value.toString().trim();
        if (text.startsWith("#")) {
            text = text.substring(1).trim();
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static Map<String, Object> orderedMap(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
            map.put(String.valueOf(keysAndValues[i]), keysAndValues[i + 1]);
        }
        return map;
    }

    private static String findMixedExclusiveTerminal(List<LlmToolCall> calls, int startIdx) {
        for (int i = startIdx; i < calls.size(); i++) {
            String name = calls.get(i).name();
            if ("escalate_to_owner".equals(name) || "save_shadow_draft".equals(name)) {
                return name;
            }
        }
        return null;
    }

    private void fillTrailingNoopResults(
            List<LlmToolCall> calls, int writeEndIdx, LlmContentPart.ToolResultPart[] resultSlots) {
        for (int i = writeEndIdx; i < calls.size(); i++) {
            LlmToolCall noopCall = calls.get(i);
            resultSlots[i] = new LlmContentPart.ToolResultPart(
                    noopCall.id(),
                    noopCall.name(),
                    toJson(orderedMap("status", "ignored", "reason", "trailing_noop_after_writes")),
                    false);
        }
    }

    private void fillSkippedErrors(
            List<LlmToolCall> calls,
            int fromIdx,
            int toIdxExclusive,
            boolean earlierCallsAlreadyQueued,
            LlmContentPart.ToolResultPart[] resultSlots) {
        for (int i = fromIdx; i < toIdxExclusive; i++) {
            LlmToolCall skippedCall = calls.get(i);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("error", "Skipped because an earlier write call in this batch failed");
            payload.put("skipped", true);
            if (earlierCallsAlreadyQueued) {
                payload.put("earlier_calls_already_queued", true);
            }
            resultSlots[i] = new LlmContentPart.ToolResultPart(
                    skippedCall.id(), skippedCall.name(), toJson(payload), true);
        }
    }

    private String buildEarlierQueuedError(String message, int alreadyQueuedCount) {
        return toJson(orderedMap(
                "error", Objects.requireNonNullElse(message, "Validation failed"),
                "earlier_calls_already_queued", true,
                "already_queued_count", alreadyQueuedCount,
                "instruction", "Earlier write calls in this turn were already queued on Telegram. "
                        + "Do NOT repeat already-queued writes; emit only the corrected follow-up write(s), "
                        + "escalate_to_owner, or noop."));
    }

    private String buildExclusiveMixingError(String exclusiveTool, boolean earlierCallsAlreadyQueued) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "Exclusive control tool '" + exclusiveTool
                + "' cannot be mixed with write or other terminal tools in the same response. "
                + "Either emit only write tools, or call '" + exclusiveTool + "' alone.");
        if (earlierCallsAlreadyQueued) {
            payload.put("earlier_calls_already_queued", true);
        }
        return toJson(payload);
    }

    private String canonicalSendMessageKey(List<OutboundBubble> bubbles, Boolean requestedMarkRead) {
        List<Map<String, Object>> normalizedBubbles = new ArrayList<>(bubbles.size());
        for (OutboundBubble bubble : bubbles) {
            Map<String, Object> entry = new TreeMap<>();
            if (bubble.replyToMsgId() != null) {
                entry.put("reply_to_msg_id", bubble.replyToMsgId());
            }
            entry.put("text", bubble.text().strip());
            normalizedBubbles.add(entry);
        }
        Map<String, Object> root = new TreeMap<>();
        root.put("bubbles", normalizedBubbles);
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        return toJson(root);
    }

    private String canonicalSendReactionKey(long msgId, String emoji, Boolean requestedMarkRead) {
        Map<String, Object> root = new TreeMap<>();
        root.put("emoji", emoji == null ? null : emoji.strip());
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        root.put("msg_id", msgId);
        return toJson(root);
    }

    private String canonicalSendStickerKey(String stickerId, Long replyToMsgId, Boolean requestedMarkRead) {
        Map<String, Object> root = new TreeMap<>();
        root.put("mark_read", requestedMarkRead == null ? Boolean.TRUE : requestedMarkRead);
        if (replyToMsgId != null) {
            root.put("reply_to_msg_id", replyToMsgId);
        }
        root.put("sticker_id", stickerId.strip());
        return toJson(root);
    }

    private String canonicalEditMessageKey(long msgId, String text) {
        Map<String, Object> root = new TreeMap<>();
        root.put("msg_id", msgId);
        root.put("text", text.strip());
        return toJson(root);
    }

    private String canonicalDeleteMessageKey(long msgId) {
        Map<String, Object> root = new TreeMap<>();
        root.put("msg_id", msgId);
        return toJson(root);
    }

    private String canonicalMarkAsReadKey(long upToMsgId) {
        Map<String, Object> root = new TreeMap<>();
        root.put("up_to_msg_id", upToMsgId);
        return toJson(root);
    }

    private String toJson(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            return "{}";
        }
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static Boolean asBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(value.toString().trim());
    }
}
