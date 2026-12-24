package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.CancelOutboundJobsResponse;
import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.LeaveChatResponse;
import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.MessageRecord;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import com.impatient0.envoy.mcp.SearchChatHistoryResponse;
import com.impatient0.envoy.mcp.SearchMatch;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory fake {@link DialogClient} for closed-loop alignment evaluation (ADR 0023 §1).
 *
 * <p>Implements authentic {@code after_msg_id} warm reconciliation, immediate {@code "sent"}
 * {@code get_job_status} termination (zero wall-clock sleep), unread tracking, and full write
 * telemetry capture for deterministic assertions and transcript rendering.
 */
public final class AlignmentFakeDialogClient implements DialogClient {

    private static final long OWNER_SENDER_ID = 1L;

    private final long chatId;
    private final String displayName;
    private final String username;
    private final Clock clock;
    private final List<MessageRecord> messages = new ArrayList<>();
    private final List<RecordedWrite> allWrites = new ArrayList<>();
    private final List<RecordedWrite> currentTurnWrites = new ArrayList<>();
    private final AtomicLong nextMsgId = new AtomicLong(1L);
    private final AtomicInteger nextJobSeq = new AtomicInteger(1);

    private int unreadCount;
    private boolean daemonInChat;
    private Long lastDaemonInChatAt;
    private Long lastHumanMessageAt;
    private AbortedDraftSummary lastAbortedDraft;
    private int cancelOutboundCalls;

    public AlignmentFakeDialogClient(
            long chatId,
            String displayName,
            String username,
            Clock clock,
            List<ScenarioEnvoySetup.SeedMessage> initialMessages,
            ScenarioEnvoySetup.SeedAbortedDraft abortedDraft,
            boolean recentlyInChat) {
        this.chatId = chatId;
        this.displayName = displayName == null ? "Alex" : displayName;
        this.username = username;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.daemonInChat = recentlyInChat;
        this.lastDaemonInChatAt = recentlyInChat ? clock.instant().getEpochSecond() : null;

        long maxId = 0L;
        if (initialMessages != null) {
            for (ScenarioEnvoySetup.SeedMessage seed : initialMessages) {
                long id = seed.msgId();
                maxId = Math.max(maxId, id);
                boolean outgoing = seed.isOutgoing();
                messages.add(new MessageRecord(
                        chatId,
                        id,
                        outgoing ? OWNER_SENDER_ID : chatId,
                        outgoing,
                        seed.origin(),
                        seed.text(),
                        null,
                        null,
                        seed.replyToMsgId(),
                        seed.timestampSec(),
                        null,
                        null,
                        List.of(),
                        seed.timestampSec()));
                if (!outgoing && seed.unread()) {
                    unreadCount++;
                }
                if ("human".equals(seed.origin())) {
                    lastHumanMessageAt = lastHumanMessageAt == null
                            ? seed.timestampSec()
                            : Math.max(lastHumanMessageAt, seed.timestampSec());
                }
            }
        }
        messages.sort(Comparator.comparingLong(MessageRecord::msgId));
        nextMsgId.set(Math.max(100L, maxId + 1L));

        if (abortedDraft != null) {
            this.lastAbortedDraft = new AbortedDraftSummary(
                    abortedDraft.jobId(),
                    abortedDraft.abortReason(),
                    abortedDraft.sentBubbles(),
                    abortedDraft.unsentBubbles());
        }
    }

    public synchronized List<WebhookBurstMessage> appendPeerBurst(List<String> bubbles, Instant at) {
        Objects.requireNonNull(bubbles, "bubbles must not be null");
        long ts = at.getEpochSecond();
        List<WebhookBurstMessage> burst = new ArrayList<>(bubbles.size());
        for (int i = 0; i < bubbles.size(); i++) {
            String text = bubbles.get(i);
            if (text == null || text.isBlank()) {
                continue;
            }
            long msgId = nextMsgId.getAndIncrement();
            long msgTs = ts + i;
            messages.add(new MessageRecord(
                    chatId,
                    msgId,
                    chatId,
                    false,
                    "peer",
                    text,
                    null,
                    null,
                    null,
                    msgTs,
                    null,
                    null,
                    List.of(),
                    msgTs));
            unreadCount++;
            burst.add(new WebhookBurstMessage(
                    msgId,
                    text,
                    null,
                    null,
                    null,
                    Instant.ofEpochSecond(msgTs).toString(),
                    false,
                    null));
        }
        return List.copyOf(burst);
    }

    public synchronized List<WebhookBurstMessage> currentUnreadPeerBurst() {
        if (unreadCount <= 0) {
            return List.of();
        }
        List<MessageRecord> unread = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0 && unread.size() < unreadCount; i--) {
            MessageRecord m = messages.get(i);
            if (!m.isOutgoing()) {
                unread.add(m);
            }
        }
        unread.sort(Comparator.comparingLong(MessageRecord::msgId));
        List<WebhookBurstMessage> burst = new ArrayList<>(unread.size());
        for (MessageRecord m : unread) {
            burst.add(new WebhookBurstMessage(
                    m.msgId(),
                    m.text(),
                    m.replyToMsgId(),
                    m.mediaType(),
                    m.mediaMeta(),
                    Instant.ofEpochSecond(m.timestamp()).toString(),
                    false,
                    null));
        }
        return List.copyOf(burst);
    }

    public synchronized void clearTurnWrites() {
        currentTurnWrites.clear();
    }

    public synchronized List<RecordedWrite> drainTurnWrites() {
        List<RecordedWrite> copy = List.copyOf(currentTurnWrites);
        currentTurnWrites.clear();
        return copy;
    }

    public synchronized List<RecordedWrite> allWrites() {
        return List.copyOf(allWrites);
    }

    public synchronized List<MessageRecord> snapshotMessages() {
        return List.copyOf(messages);
    }

    public synchronized int unreadCount() {
        return unreadCount;
    }

    public synchronized boolean daemonInChat() {
        return daemonInChat;
    }

    public synchronized Long lastDaemonInChatAt() {
        return lastDaemonInChatAt;
    }

    public synchronized AbortedDraftSummary lastAbortedDraft() {
        return lastAbortedDraft;
    }

    public synchronized int cancelOutboundCalls() {
        return cancelOutboundCalls;
    }

    @Override
    public synchronized ReadChatResponse readChat(
            Integer limit, Long beforeMsgId, Long aroundMsgId, Long afterMsgId) {
        List<MessageRecord> filtered = new ArrayList<>();
        for (MessageRecord m : messages) {
            if (afterMsgId != null && m.msgId() <= afterMsgId) {
                continue;
            }
            if (beforeMsgId != null && m.msgId() >= beforeMsgId) {
                continue;
            }
            filtered.add(m);
        }
        filtered.sort(Comparator.comparingLong(MessageRecord::msgId));

        boolean hasMore = false;
        if (limit != null && limit > 0 && filtered.size() > limit) {
            hasMore = true;
            if (afterMsgId != null) {
                filtered = new ArrayList<>(filtered.subList(0, limit));
            } else {
                filtered = new ArrayList<>(filtered.subList(filtered.size() - limit, filtered.size()));
            }
        }

        Long nextBefore = filtered.isEmpty() ? null : filtered.getFirst().msgId();
        Long nextAfter = filtered.isEmpty() ? afterMsgId : filtered.getLast().msgId();
        return new ReadChatResponse(
                chatId,
                displayName,
                username,
                "online",
                clock.instant().getEpochSecond(),
                false,
                unreadCount,
                false,
                lastHumanMessageAt,
                null,
                lastAbortedDraft,
                filtered,
                hasMore,
                nextBefore,
                nextAfter,
                daemonInChat,
                lastDaemonInChatAt,
                false,
                "idle",
                null,
                null);
    }

    @Override
    public synchronized SearchChatHistoryResponse searchChatHistory(String query, Integer limit) {
        String needle = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        int cap = (limit == null || limit <= 0) ? 20 : limit;
        List<SearchMatch> matches = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0 && matches.size() < cap; i--) {
            MessageRecord m = messages.get(i);
            if (m.deletedAt() != null) {
                continue;
            }
            if (needle.isEmpty()
                    || (m.text() != null && m.text().toLowerCase(Locale.ROOT).contains(needle))) {
                matches.add(new SearchMatch(
                        m.msgId(), m.timestamp(), m.origin(), m.isOutgoing(), m.text(), m.text()));
            }
        }
        matches.sort(Comparator.comparingLong(SearchMatch::msgId));
        return new SearchChatHistoryResponse(chatId, query, matches);
    }

    @Override
    public synchronized OutboundJobQueuedResponse sendMessage(
            List<OutboundBubble> bubbles,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double typingCreditSec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        List<OutboundBubble> safe = bubbles == null ? List.of() : List.copyOf(bubbles);
        long baseTs = clock.instant().getEpochSecond();
        List<Long> sentIds = new ArrayList<>(safe.size());
        List<String> texts = new ArrayList<>(safe.size());
        List<Long> replyTos = new ArrayList<>(safe.size());

        for (int i = 0; i < safe.size(); i++) {
            OutboundBubble b = safe.get(i);
            long msgId = nextMsgId.getAndIncrement();
            long msgTs = baseTs + i;
            messages.add(new MessageRecord(
                    chatId,
                    msgId,
                    OWNER_SENDER_ID,
                    true,
                    "daemon",
                    b.text(),
                    null,
                    null,
                    b.replyToMsgId(),
                    msgTs,
                    null,
                    null,
                    List.of(),
                    msgTs));
            sentIds.add(msgId);
            texts.add(b.text());
            replyTos.add(b.replyToMsgId());
        }
        if (Boolean.TRUE.equals(markRead)) {
            unreadCount = 0;
        }
        daemonInChat = holdInChatSec != null && holdInChatSec > 0.0;
        lastDaemonInChatAt = baseTs;
        lastAbortedDraft = null;

        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "send_message",
                jobId,
                texts,
                replyTos,
                sentIds,
                null,
                null,
                null,
                Boolean.TRUE.equals(markRead));
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized OutboundJobQueuedResponse sendReaction(
            long msgId,
            String emoji,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        long ts = clock.instant().getEpochSecond();
        for (int i = 0; i < messages.size(); i++) {
            MessageRecord m = messages.get(i);
            if (m.msgId() == msgId) {
                List<MessageReaction> updated = new ArrayList<>(m.reactions());
                updated.add(new MessageReaction(emoji, 1, true));
                messages.set(i, new MessageRecord(
                        m.chatId(), m.msgId(), m.senderId(), m.isOutgoing(), m.origin(),
                        m.text(), m.mediaType(), m.mediaMeta(), m.replyToMsgId(),
                        m.timestamp(), m.editedAt(), m.deletedAt(), updated, m.ingestedAt()));
                break;
            }
        }
        if (Boolean.TRUE.equals(markRead)) {
            unreadCount = 0;
        }
        lastDaemonInChatAt = ts;
        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "send_reaction",
                jobId,
                List.of(),
                List.of(),
                List.of(),
                msgId,
                emoji,
                null,
                Boolean.TRUE.equals(markRead));
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized OutboundJobQueuedResponse sendSticker(
            String stickerId,
            Long replyToMsgId,
            Boolean markRead,
            Double patience,
            Double holdInChatSec,
            Double offlineDelaySec,
            Double readingPauseSec,
            Double mediaIngestionSpeed) {
        long ts = clock.instant().getEpochSecond();
        long msgId = nextMsgId.getAndIncrement();
        messages.add(new MessageRecord(
                chatId,
                msgId,
                OWNER_SENDER_ID,
                true,
                "daemon",
                "[sticker:" + stickerId + "]",
                "sticker",
                null,
                replyToMsgId,
                ts,
                null,
                null,
                List.of(),
                ts));
        if (Boolean.TRUE.equals(markRead)) {
            unreadCount = 0;
        }
        lastDaemonInChatAt = ts;
        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "send_sticker",
                jobId,
                List.of(),
                replyToMsgId == null ? List.of() : List.of(replyToMsgId),
                List.of(msgId),
                replyToMsgId,
                null,
                stickerId,
                Boolean.TRUE.equals(markRead));
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized OutboundJobQueuedResponse editMessage(long msgId, String text) {
        long ts = clock.instant().getEpochSecond();
        for (int i = 0; i < messages.size(); i++) {
            MessageRecord m = messages.get(i);
            if (m.msgId() == msgId) {
                messages.set(i, new MessageRecord(
                        m.chatId(), m.msgId(), m.senderId(), m.isOutgoing(), m.origin(),
                        text, m.mediaType(), m.mediaMeta(), m.replyToMsgId(),
                        m.timestamp(), ts, m.deletedAt(), m.reactions(), m.ingestedAt()));
                break;
            }
        }
        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "edit_message",
                jobId,
                text == null ? List.of() : List.of(text),
                List.of(),
                List.of(msgId),
                msgId,
                null,
                null,
                false);
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized OutboundJobQueuedResponse deleteMessage(long msgId) {
        long ts = clock.instant().getEpochSecond();
        for (int i = 0; i < messages.size(); i++) {
            MessageRecord m = messages.get(i);
            if (m.msgId() == msgId) {
                messages.set(i, new MessageRecord(
                        m.chatId(), m.msgId(), m.senderId(), m.isOutgoing(), m.origin(),
                        m.text(), m.mediaType(), m.mediaMeta(), m.replyToMsgId(),
                        m.timestamp(), m.editedAt(), ts, m.reactions(), m.ingestedAt()));
                break;
            }
        }
        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "delete_message",
                jobId,
                List.of(),
                List.of(),
                List.of(),
                msgId,
                null,
                null,
                false);
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized OutboundJobQueuedResponse markAsRead(
            long upToMsgId,
            Double holdInChatSec,
            Double offlineDelaySec,
            Boolean startTyping,
            Double typingDelaySec,
            Double mediaIngestionSpeed) {
        unreadCount = 0;
        daemonInChat = holdInChatSec != null && holdInChatSec > 0.0;
        lastDaemonInChatAt = clock.instant().getEpochSecond();
        String jobId = "eval-job-" + nextJobSeq.getAndIncrement();
        RecordedWrite write = new RecordedWrite(
                "mark_as_read",
                jobId,
                List.of(),
                List.of(),
                List.of(),
                upToMsgId,
                null,
                null,
                true);
        allWrites.add(write);
        currentTurnWrites.add(write);
        return new OutboundJobQueuedResponse("queued", jobId, 0);
    }

    @Override
    public synchronized LeaveChatResponse leaveChat(Double afterSec, Double offlineDelaySec) {
        daemonInChat = false;
        return new LeaveChatResponse("ok", chatId, false);
    }

    @Override
    public synchronized CancelOutboundJobsResponse cancelOutboundJobs(String reason) {
        cancelOutboundCalls++;
        daemonInChat = false;
        return new CancelOutboundJobsResponse("cancelled", chatId, 0, false);
    }

    @Override
    public OutboundJobRecord getJobStatus(String jobId) {
        // ADR 0023 §1: Immediate terminal "sent" status ensures zero wall-clock sleeps during Soft-Stall drain.
        long now = clock.instant().getEpochSecond();
        return new OutboundJobRecord(
                jobId, chatId, "send_message", List.of(), null, null, false, 1.0, "sent", List.of(), null, now, now);
    }

    @Override
    public void close() {
        // Persistent across turns within a single trial; intentionally no-op per turn close.
    }

    public record RecordedWrite(
            String tool,
            String jobId,
            List<String> bubbles,
            List<Long> replyToMsgIds,
            List<Long> sentMsgIds,
            Long targetMsgId,
            String reactionEmoji,
            String stickerId,
            boolean markRead) {

        public RecordedWrite {
            bubbles = bubbles == null ? List.of() : List.copyOf(bubbles);
            replyToMsgIds = replyToMsgIds == null
                    ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(replyToMsgIds));
            sentMsgIds = sentMsgIds == null ? List.of() : List.copyOf(sentMsgIds);
        }
    }
}
