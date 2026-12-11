package com.impatient0.envoy.runner;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.state.Directive;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * In-memory per-{@code chat_id} Cache Session holding frozen Block 1/2 prefixes and append-only Block 3 history (ADR 0003 §1).
 * Accessed exclusively by the chat's serialized virtual-thread actor in {@link DialogActorCoordinator}.
 */
public final class CacheSession {

    private final long chatId;
    private final String sessionKey;
    private final String stickySessionId;
    private final SessionFingerprint fingerprint;
    private final StyleProfile frozenStyleProfile;
    private final Set<String> groundedStickerIds;
    private final String block1Text;
    private final List<LastPromptSnapshotStore.TextSpan> block1Spans;
    private final String block2Text;
    private final List<LastPromptSnapshotStore.TextSpan> block2Spans;
    private final List<LastPromptSnapshotStore.OriginSource> originSources;
    private final Map<String, String> fieldOrigins;
    private final Long windowStartMsgId;
    private volatile long lastReconciledMsgId;
    private volatile Long lastTimestampSec;
    private final Map<Long, MessageSnapshot> seenSnapshots;
    private final List<LlmMessage> appendOnlyHistory;
    private volatile Instant lastActiveAt;
    private volatile int turnCount;
    private volatile int wakeBaselineTokens;
    private volatile int estimatedTokens;

    public CacheSession(
            long chatId,
            String sessionKey,
            String stickySessionId,
            SessionFingerprint fingerprint,
            StyleProfile frozenStyleProfile,
            String block1Text,
            String block2Text,
            Long windowStartMsgId,
            long lastReconciledMsgId,
            Long lastTimestampSec,
            Map<Long, MessageSnapshot> seenSnapshots,
            List<LlmMessage> initialHistory,
            Instant createdAt) {
        this(
                chatId,
                sessionKey,
                stickySessionId,
                fingerprint,
                frozenStyleProfile,
                block1Text,
                List.of(),
                block2Text,
                List.of(),
                List.of(),
                Map.of(),
                windowStartMsgId,
                lastReconciledMsgId,
                lastTimestampSec,
                seenSnapshots,
                initialHistory,
                createdAt);
    }

    public CacheSession(
            long chatId,
            String sessionKey,
            String stickySessionId,
            SessionFingerprint fingerprint,
            StyleProfile frozenStyleProfile,
            String block1Text,
            List<LastPromptSnapshotStore.TextSpan> block1Spans,
            String block2Text,
            List<LastPromptSnapshotStore.TextSpan> block2Spans,
            List<LastPromptSnapshotStore.OriginSource> originSources,
            Map<String, String> fieldOrigins,
            Long windowStartMsgId,
            long lastReconciledMsgId,
            Long lastTimestampSec,
            Map<Long, MessageSnapshot> seenSnapshots,
            List<LlmMessage> initialHistory,
            Instant createdAt) {
        this(
                chatId,
                sessionKey,
                stickySessionId,
                fingerprint,
                frozenStyleProfile,
                Set.of(),
                block1Text,
                block1Spans,
                block2Text,
                block2Spans,
                originSources,
                fieldOrigins,
                windowStartMsgId,
                lastReconciledMsgId,
                lastTimestampSec,
                seenSnapshots,
                initialHistory,
                createdAt);
    }

    public CacheSession(
            long chatId,
            String sessionKey,
            String stickySessionId,
            SessionFingerprint fingerprint,
            StyleProfile frozenStyleProfile,
            Set<String> groundedStickerIds,
            String block1Text,
            List<LastPromptSnapshotStore.TextSpan> block1Spans,
            String block2Text,
            List<LastPromptSnapshotStore.TextSpan> block2Spans,
            List<LastPromptSnapshotStore.OriginSource> originSources,
            Map<String, String> fieldOrigins,
            Long windowStartMsgId,
            long lastReconciledMsgId,
            Long lastTimestampSec,
            Map<Long, MessageSnapshot> seenSnapshots,
            List<LlmMessage> initialHistory,
            Instant createdAt) {
        this.chatId = chatId;
        this.sessionKey = Objects.requireNonNull(sessionKey, "sessionKey must not be null");
        this.stickySessionId = Objects.requireNonNull(stickySessionId, "stickySessionId must not be null");
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint must not be null");
        this.frozenStyleProfile = frozenStyleProfile;
        this.groundedStickerIds = groundedStickerIds == null ? Set.of() : Set.copyOf(groundedStickerIds);
        this.block1Text = Objects.requireNonNull(block1Text, "block1Text must not be null");
        this.block1Spans = block1Spans == null ? List.of() : List.copyOf(block1Spans);
        this.block2Text = Objects.requireNonNull(block2Text, "block2Text must not be null");
        this.block2Spans = block2Spans == null ? List.of() : List.copyOf(block2Spans);
        this.originSources = originSources == null ? List.of() : List.copyOf(originSources);
        this.fieldOrigins = fieldOrigins == null ? Map.of() : Map.copyOf(fieldOrigins);
        this.windowStartMsgId = windowStartMsgId;
        this.lastReconciledMsgId = lastReconciledMsgId;
        this.lastTimestampSec = lastTimestampSec;
        this.seenSnapshots = new LinkedHashMap<>(seenSnapshots);
        this.appendOnlyHistory = new ArrayList<>(initialHistory);
        this.lastActiveAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        this.turnCount = 0;
        int initialEstimated = estimateTokens(block1Text) + estimateTokens(block2Text) + estimateMessages(initialHistory);
        this.wakeBaselineTokens = initialEstimated;
        this.estimatedTokens = initialEstimated;
    }

    public long chatId() {
        return chatId;
    }

    public String sessionKey() {
        return sessionKey;
    }

    public String stickySessionId() {
        return stickySessionId;
    }

    public SessionFingerprint fingerprint() {
        return fingerprint;
    }

    public StyleProfile frozenStyleProfile() {
        return frozenStyleProfile;
    }

    /**
     * Session-pinned grounded {@code sticker_id} catalog for fail-closed {@code send_sticker} validation
     * (ADR 0013 §3).
     */
    public Set<String> groundedStickerIds() {
        return groundedStickerIds;
    }

    public String block1Text() {
        return block1Text;
    }

    public List<LastPromptSnapshotStore.TextSpan> block1Spans() {
        return block1Spans;
    }

    public String block2Text() {
        return block2Text;
    }

    public List<LastPromptSnapshotStore.TextSpan> block2Spans() {
        return block2Spans;
    }

    public List<LastPromptSnapshotStore.OriginSource> originSources() {
        return originSources;
    }

    public Map<String, String> fieldOrigins() {
        return fieldOrigins;
    }

    public Long windowStartMsgId() {
        return windowStartMsgId;
    }

    public long lastReconciledMsgId() {
        return lastReconciledMsgId;
    }

    public Long lastTimestampSec() {
        return lastTimestampSec;
    }

    public Map<Long, MessageSnapshot> seenSnapshots() {
        return seenSnapshots;
    }

    public List<LlmMessage> appendOnlyHistory() {
        return List.copyOf(appendOnlyHistory);
    }

    public Instant lastActiveAt() {
        return lastActiveAt;
    }

    public int turnCount() {
        return turnCount;
    }

    public int wakeBaselineTokens() {
        return wakeBaselineTokens;
    }

    public int estimatedTokens() {
        return estimatedTokens;
    }

    public void appendHistoryMessage(LlmMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        appendOnlyHistory.add(message.withCacheBreakpoint(false));
        estimatedTokens += estimateMessage(message);
    }

    public void advanceWatermark(long msgId, Long timestampSec) {
        if (msgId > lastReconciledMsgId) {
            lastReconciledMsgId = msgId;
        }
        if (timestampSec != null && (lastTimestampSec == null || timestampSec > lastTimestampSec)) {
            lastTimestampSec = timestampSec;
        }
    }

    public void recordTurnCompleted(Instant now, int actualInputTokens) {
        this.lastActiveAt = Objects.requireNonNull(now, "now must not be null");
        if (actualInputTokens > 0) {
            // ADR 0003 §1: latch provider-reported Turn-1 tokens once as baseline so dynamic_context_budget_tokens
            // tracks real in-session growth without self-evicting on Turn 1.
            if (this.turnCount == 0) {
                this.wakeBaselineTokens = actualInputTokens;
            }
            this.estimatedTokens = actualInputTokens;
        }
        this.turnCount++;
    }

    static int estimateTokens(String text) {
        return TokenEstimator.estimateTokens(text);
    }

    public static int estimateMessages(List<LlmMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int sum = 0;
        for (LlmMessage msg : messages) {
            if (msg != null) {
                sum += estimateMessage(msg);
            }
        }
        return sum;
    }

    private static int estimateMessage(LlmMessage msg) {
        int sum = 4;
        for (LlmContentPart part : msg.parts()) {
            sum += switch (part) {
                case LlmContentPart.TextPart tp -> estimateTokens(tp.text());
                case LlmContentPart.ImagePart ignored -> 1200;
                case LlmContentPart.AudioPart ap -> Math.clamp(ap.base64Data().length() / 256L, 256, 8192);
                case LlmContentPart.ToolUsePart tu ->
                        estimateTokens(tu.name()) + estimateTokens(tu.input().toString());
                case LlmContentPart.ToolResultPart tr -> estimateTokens(tr.content());
            };
        }
        return sum;
    }

    public record SessionFingerprint(
            String primaryTag,
            String mode,
            String model,
            String toolpack,
            String cacheTtl,
            List<String> instructions,
            List<String> activeDirectiveIds) {

        public static SessionFingerprint of(
                ResolvedPolicy policy, List<Directive> activeDirectives) {
            List<String> directiveIds = activeDirectives == null
                    ? List.of()
                    : activeDirectives.stream()
                            .map(d -> d.directiveId()
                                    + "|w=" + d.wrapUpOnly()
                                    + "|o=" + d.oneShot()
                                    + "|h=" + Integer.toHexString(Objects.hash(d.instruction(), d.definitionOfDone())))
                            .toList();
            return new SessionFingerprint(
                    policy.primaryTag(),
                    policy.mode().yamlValue(),
                    policy.model(),
                    policy.toolpack(),
                    policy.cacheTtl().yamlValue(),
                    List.copyOf(policy.instructions()),
                    directiveIds);
        }
    }

    public record MessageSnapshot(
            String text,
            Long editedAt,
            String reactionsSignature,
            String origin,
            long timestampSec) {
        public static MessageSnapshot from(MessageRecord record) {
            String resolvedOrigin = record.origin() == null
                    ? (record.isOutgoing() ? "human" : "peer")
                    : record.origin();
            return new MessageSnapshot(
                    record.text(),
                    record.editedAt(),
                    PromptAssembler.formatReactionsWithAttribution(record.reactions()),
                    resolvedOrigin,
                    record.timestamp());
        }
    }
}
