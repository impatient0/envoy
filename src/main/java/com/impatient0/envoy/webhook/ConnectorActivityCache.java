package com.impatient0.envoy.webhook;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.ReadChatResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Thread-safe bounded LRU cache (cap {@code 200}, matching {@code ChatActivityTracker}) holding
 * live connector motor telemetry from {@code daemon_activity} webhooks and authoritatively
 * reconciled against {@code /mcp/ro read_chat} responses (ADR 0010 §3).
 */
public final class ConnectorActivityCache {

    public static final int DEFAULT_MAX_ENTRIES = 200;

    private final int maxEntries;
    private final Clock clock;
    private final LinkedHashMap<Long, CachedConnectorState> entries;

    public ConnectorActivityCache() {
        this(DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public ConnectorActivityCache(Clock clock) {
        this(DEFAULT_MAX_ENTRIES, clock);
    }

    public ConnectorActivityCache(int maxEntries, Clock clock) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        // ADR 0010 §3: Bounded in-memory LRU cap (200) matching ChatActivityTracker.
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, CachedConnectorState> eldest) {
                return size() > ConnectorActivityCache.this.maxEntries;
            }
        };
    }

    /**
     * Records a validated {@code daemon_activity} webhook transition (Cadence Protocol v1.5 §3.4).
     */
    public CachedConnectorState recordDaemonActivity(DaemonActivityWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        if (payload.chatId() <= 0) {
            return null;
        }
        Instant now = clock.instant();
        synchronized (this) {
            CachedConnectorState prev = entries.get(payload.chatId());
            if (prev != null
                    && prev.connectorTimestamp() != null
                    && payload.timestamp() < prev.connectorTimestamp()) {
                return prev;
            }
            Long nextLatestMsgId = payload.latestMsgId() != null
                    ? payload.latestMsgId()
                    : (prev == null ? null : prev.latestMsgId());
            Long nextLastDaemonInChatAt = payload.lastDaemonInChatAt() != null
                    ? payload.lastDaemonInChatAt()
                    : (prev == null ? null : prev.lastDaemonInChatAt());
            Double nextViewportHold = payload.daemonInChat() ? payload.viewportHoldRemainingSec() : null;
            boolean humanActive = prev != null && prev.effectiveHumanActiveInChatRecently(now);
            Long humanTakeoverUntil = prev == null ? null : prev.humanTakeoverUntil();
            CachedConnectorState next = new CachedConnectorState(
                    payload.chatId(),
                    prev == null ? null : prev.displayName(),
                    prev == null ? null : prev.username(),
                    prev == null ? null : prev.onlineStatus(),
                    prev == null ? null : prev.lastSeen(),
                    prev != null && prev.isTyping(),
                    prev == null ? 0 : prev.unreadCount(),
                    payload.daemonInChat(),
                    nextLastDaemonInChatAt,
                    humanActive,
                    prev == null ? null : prev.lastHumanMessageAt(),
                    payload.activeOutboundJob(),
                    prev == null ? null : prev.lastAbortedDraft(),
                    payload.daemonTyping(),
                    payload.motorPhase(),
                    nextViewportHold,
                    nextLatestMsgId,
                    payload.timestamp(),
                    now,
                    now,
                    humanTakeoverUntil);
            entries.put(payload.chatId(), next);
            return next;
        }
    }

    /**
     * Authoritatively reconciles connector motor and metadata state from {@code /mcp/ro read_chat},
     * preserving motor fields only when a {@code daemon_activity} webhook arrived after
     * {@code callStartedAt} (ADR 0010 §3).
     */
    public CachedConnectorState reconcileFromReadChat(
            long chatId, ReadChatResponse response, Instant callStartedAt) {
        if (chatId <= 0 || response == null) {
            return null;
        }
        Instant now = clock.instant();
        synchronized (this) {
            CachedConnectorState prev = entries.get(chatId);
            boolean keepFresherWebhookMotor = prev != null
                    && callStartedAt != null
                    && prev.motorUpdatedAt() != null
                    && prev.motorUpdatedAt().isAfter(callStartedAt);

            boolean daemonInChat = keepFresherWebhookMotor ? prev.daemonInChat() : response.daemonInChat();
            Long lastDaemonInChatAt = keepFresherWebhookMotor
                    ? (prev.lastDaemonInChatAt() != null
                            ? prev.lastDaemonInChatAt()
                            : response.lastDaemonInChatAt())
                    : response.lastDaemonInChatAt();
            OutboundJobRecord activeOutboundJob =
                    keepFresherWebhookMotor ? prev.activeOutboundJob() : response.activeOutboundJob();
            boolean daemonTyping = keepFresherWebhookMotor ? prev.daemonTyping() : response.daemonTyping();
            String motorPhase = keepFresherWebhookMotor ? prev.motorPhase() : response.motorPhase();
            Double viewportHoldRemainingSec = keepFresherWebhookMotor
                    ? prev.viewportHoldRemainingSec()
                    : response.viewportHoldRemainingSec();
            Instant motorUpdatedAt = keepFresherWebhookMotor ? prev.motorUpdatedAt() : now;
            Long connectorTimestamp = keepFresherWebhookMotor ? prev.connectorTimestamp() : null;
            Long latestMsgId = prev == null ? null : prev.latestMsgId();
            if (response.nextAfterMsgId() != null
                    && (latestMsgId == null || response.nextAfterMsgId() > latestMsgId)) {
                latestMsgId = response.nextAfterMsgId();
            }

            Long humanTakeoverUntil = response.humanTakeoverUntil();
            boolean humanActive = response.humanActiveInChatRecently()
                    && (humanTakeoverUntil == null || now.isBefore(Instant.ofEpochSecond(humanTakeoverUntil)));
            CachedConnectorState next = new CachedConnectorState(
                    chatId,
                    response.displayName(),
                    response.username(),
                    response.onlineStatus(),
                    response.lastSeen(),
                    response.isTyping(),
                    response.unreadCount(),
                    daemonInChat,
                    lastDaemonInChatAt,
                    humanActive,
                    response.lastHumanMessageAt(),
                    activeOutboundJob,
                    response.lastAbortedDraft(),
                    daemonTyping,
                    motorPhase,
                    daemonInChat ? viewportHoldRemainingSec : null,
                    latestMsgId,
                    connectorTimestamp,
                    now,
                    motorUpdatedAt,
                    humanTakeoverUntil);
            entries.put(chatId, next);
            return next;
        }
    }

    /**
     * Updates cached metadata when a {@code peer_message} webhook arrives so cached SSE snapshots
     * reflect updated unread counts, aborted drafts, and latest message IDs without polling.
     */
    public void recordPeerMessage(PeerMessageWebhookPayload payload) {
        if (payload == null || payload.chatId() <= 0) {
            return;
        }
        Instant now = clock.instant();
        synchronized (this) {
            CachedConnectorState prev = entries.get(payload.chatId());
            Long nextLatestMsgId = payload.message() != null && payload.message().msgId() > 0
                    ? payload.message().msgId()
                    : (prev == null ? null : prev.latestMsgId());
            boolean humanActive = prev != null && prev.effectiveHumanActiveInChatRecently(now);
            Long humanTakeoverUntil = prev == null ? null : prev.humanTakeoverUntil();
            CachedConnectorState next = new CachedConnectorState(
                    payload.chatId(),
                    payload.displayName() != null
                            ? payload.displayName()
                            : (prev == null ? null : prev.displayName()),
                    payload.username() != null
                            ? payload.username()
                            : (prev == null ? null : prev.username()),
                    prev == null ? null : prev.onlineStatus(),
                    prev == null ? null : prev.lastSeen(),
                    false,
                    payload.unreadCount(),
                    payload.daemonInChat(),
                    payload.lastDaemonInChatAt() != null
                            ? payload.lastDaemonInChatAt()
                            : (prev == null ? null : prev.lastDaemonInChatAt()),
                    humanActive,
                    prev == null ? null : prev.lastHumanMessageAt(),
                    prev == null ? null : prev.activeOutboundJob(),
                    payload.abortedDraft() != null
                            ? payload.abortedDraft()
                            : (prev == null ? null : prev.lastAbortedDraft()),
                    prev != null && prev.daemonTyping(),
                    prev == null ? null : prev.motorPhase(),
                    payload.daemonInChat() && prev != null ? prev.viewportHoldRemainingSec() : null,
                    nextLatestMsgId,
                    prev == null ? null : prev.connectorTimestamp(),
                    now,
                    prev == null ? now : prev.motorUpdatedAt(),
                    humanTakeoverUntil);
            entries.put(payload.chatId(), next);
        }
    }

    /**
     * Updates cached human takeover state immediately when a {@code human_takeover} webhook arrives.
     */
    public void recordHumanTakeover(HumanTakeoverWebhookPayload payload) {
        if (payload == null || payload.chatId() <= 0) {
            return;
        }
        Instant now = clock.instant();
        synchronized (this) {
            CachedConnectorState prev = entries.get(payload.chatId());
            Long humanMessageAt = "outgoing_message".equals(payload.triggerReason())
                    ? Long.valueOf(payload.lastHumanActivityAt())
                    : (prev == null ? null : prev.lastHumanMessageAt());
            Long humanTakeoverUntil = payload.humanTakeoverUntil();
            boolean humanActive = humanTakeoverUntil == null
                    || now.isBefore(Instant.ofEpochSecond(humanTakeoverUntil));
            CachedConnectorState next = new CachedConnectorState(
                    payload.chatId(),
                    prev == null ? null : prev.displayName(),
                    prev == null ? null : prev.username(),
                    prev == null ? null : prev.onlineStatus(),
                    prev == null ? null : prev.lastSeen(),
                    false,
                    prev == null ? 0 : prev.unreadCount(),
                    false,
                    prev == null ? null : prev.lastDaemonInChatAt(),
                    humanActive,
                    humanMessageAt,
                    null,
                    prev == null ? null : prev.lastAbortedDraft(),
                    false,
                    "idle",
                    null,
                    prev == null ? null : prev.latestMsgId(),
                    payload.lastHumanActivityAt(),
                    now,
                    now,
                    humanTakeoverUntil);
            entries.put(payload.chatId(), next);
        }
    }

    public synchronized Optional<CachedConnectorState> findByChatId(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        CachedConnectorState state = entries.get(chatId);
        if (state == null) {
            return Optional.empty();
        }
        CachedConnectorState decayed = state.decayed(clock.instant());
        if (decayed != state) {
            entries.put(chatId, decayed);
        }
        return Optional.of(decayed);
    }

    /**
     * Returns the connector's active {@code ~5s} mechanical write-collision fuse deadline for
     * {@code chatId} as of {@code now} when {@code human_takeover_until} is set and still in the
     * future (ADR 0011 §1, §3).
     */
    public synchronized Optional<Instant> activeMechanicalTakeoverUntil(long chatId, Instant now) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        CachedConnectorState state = entries.get(chatId);
        if (state == null) {
            return Optional.empty();
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        return state.activeMechanicalTakeoverUntil(effectiveNow);
    }

    /**
     * Returns cached entries that currently have active connector state (viewport hold, typing,
     * outbound job, or non-idle motor phase) for zero-RPC {@code GlobalLiveSummary} enrichment.
     */
    public synchronized Map<Long, CachedConnectorState> activeEntries() {
        Instant now = clock.instant();
        Map<Long, CachedConnectorState> active = new LinkedHashMap<>();
        for (Map.Entry<Long, CachedConnectorState> entry : entries.entrySet()) {
            CachedConnectorState state = entry.getValue();
            if (state != null && state.hasActiveConnectorWork()) {
                CachedConnectorState decayed = state.decayed(now);
                if (decayed != state) {
                    entry.setValue(decayed);
                }
                active.put(entry.getKey(), decayed);
            }
        }
        return Map.copyOf(active);
    }

    public synchronized int size() {
        return entries.size();
    }

    public int maxEntries() {
        return maxEntries;
    }

    public record CachedConnectorState(
            long chatId,
            String displayName,
            String username,
            String onlineStatus,
            Long lastSeen,
            boolean isTyping,
            int unreadCount,
            boolean daemonInChat,
            Long lastDaemonInChatAt,
            boolean humanActiveInChatRecently,
            Long lastHumanMessageAt,
            OutboundJobRecord activeOutboundJob,
            AbortedDraftSummary lastAbortedDraft,
            boolean daemonTyping,
            String motorPhase,
            Double viewportHoldRemainingSec,
            Long latestMsgId,
            Long connectorTimestamp,
            Instant updatedAt,
            Instant motorUpdatedAt,
            Long humanTakeoverUntil) {

        public CachedConnectorState(
                long chatId,
                String displayName,
                String username,
                String onlineStatus,
                Long lastSeen,
                boolean isTyping,
                int unreadCount,
                boolean daemonInChat,
                Long lastDaemonInChatAt,
                boolean humanActiveInChatRecently,
                Long lastHumanMessageAt,
                OutboundJobRecord activeOutboundJob,
                AbortedDraftSummary lastAbortedDraft,
                boolean daemonTyping,
                String motorPhase,
                Double viewportHoldRemainingSec,
                Long latestMsgId,
                Long connectorTimestamp,
                Instant updatedAt,
                Instant motorUpdatedAt) {
            this(
                    chatId,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    daemonInChat,
                    lastDaemonInChatAt,
                    humanActiveInChatRecently,
                    lastHumanMessageAt,
                    activeOutboundJob,
                    lastAbortedDraft,
                    daemonTyping,
                    motorPhase,
                    viewportHoldRemainingSec,
                    latestMsgId,
                    connectorTimestamp,
                    updatedAt,
                    motorUpdatedAt,
                    null);
        }

        public boolean hasActiveConnectorWork() {
            return daemonInChat
                    || daemonTyping
                    || activeOutboundJob != null
                    || (motorPhase != null && !motorPhase.isBlank() && !"idle".equals(motorPhase));
        }

        /**
         * Decays {@code humanActiveInChatRecently} against {@code humanTakeoverUntil}, treating it
         * as {@code false} once {@code now >= Instant.ofEpochSecond(humanTakeoverUntil)} (ADR 0011 §1).
         */
        public boolean effectiveHumanActiveInChatRecently(Instant now) {
            if (!humanActiveInChatRecently) {
                return false;
            }
            if (humanTakeoverUntil == null || now == null) {
                return true;
            }
            return now.isBefore(Instant.ofEpochSecond(humanTakeoverUntil));
        }

        /**
         * Returns the connector's active mechanical takeover fuse deadline when
         * {@code humanActiveInChatRecently} is {@code true} and
         * {@code now < Instant.ofEpochSecond(humanTakeoverUntil)} (ADR 0011 §1, §3).
         */
        public Optional<Instant> activeMechanicalTakeoverUntil(Instant now) {
            if (!humanActiveInChatRecently || humanTakeoverUntil == null) {
                return Optional.empty();
            }
            Instant until = Instant.ofEpochSecond(humanTakeoverUntil);
            if (now != null && !now.isBefore(until)) {
                return Optional.empty();
            }
            return Optional.of(until);
        }

        CachedConnectorState decayed(Instant now) {
            if (!humanActiveInChatRecently || effectiveHumanActiveInChatRecently(now)) {
                return this;
            }
            return new CachedConnectorState(
                    chatId,
                    displayName,
                    username,
                    onlineStatus,
                    lastSeen,
                    isTyping,
                    unreadCount,
                    daemonInChat,
                    lastDaemonInChatAt,
                    false,
                    lastHumanMessageAt,
                    activeOutboundJob,
                    lastAbortedDraft,
                    daemonTyping,
                    motorPhase,
                    viewportHoldRemainingSec,
                    latestMsgId,
                    connectorTimestamp,
                    updatedAt,
                    motorUpdatedAt,
                    humanTakeoverUntil);
        }

        /**
         * Computes remaining viewport-hold seconds decayed by elapsed wall time since the last
         * motor update, returning {@code null} when not in chat or no hold was reported.
         */
        public Double effectiveViewportHoldRemainingSec(Instant now) {
            if (!daemonInChat || viewportHoldRemainingSec == null) {
                return null;
            }
            if (motorUpdatedAt == null || now == null) {
                return Math.max(0.0, viewportHoldRemainingSec);
            }
            double elapsedSec = Math.max(0.0, Duration.between(motorUpdatedAt, now).toMillis() / 1000.0);
            return Math.max(0.0, viewportHoldRemainingSec - elapsedSec);
        }
    }
}
