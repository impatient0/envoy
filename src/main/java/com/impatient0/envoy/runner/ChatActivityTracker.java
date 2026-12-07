package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe bounded in-memory tracker for live per-{@code chat_id} turn phases, last {@code noop}
 * reasons, unresolved error/interruption banners, and bounded per-chat {@code recent_events} history
 * (ADR 0009 §3, ADR 0010 §2).
 *
 * <p>Historical {@code noop}/error/interruption entries use a bounded LRU map (default cap {@code 200},
 * matching {@link LastPromptSnapshotStore}), while active turn phases live separately until cleared in
 * {@code finally} so long-running turns are never evicted by background traffic.
 */
public final class ChatActivityTracker {

    public static final int DEFAULT_MAX_ENTRIES = 200;
    public static final int DEFAULT_MAX_RECENT_EVENTS = 10;

    private final int maxEntries;
    private final Clock clock;
    private final LiveMonitorEventBus liveMonitorEventBus;
    private final ConcurrentHashMap<Long, ActiveTurnPhase> activePhases = new ConcurrentHashMap<>();
    private final LinkedHashMap<Long, ChatHistoryEntry> history;

    public ChatActivityTracker() {
        this(DEFAULT_MAX_ENTRIES, Clock.systemUTC(), null);
    }

    public ChatActivityTracker(Clock clock) {
        this(DEFAULT_MAX_ENTRIES, clock, null);
    }

    public ChatActivityTracker(Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        this(DEFAULT_MAX_ENTRIES, clock, liveMonitorEventBus);
    }

    public ChatActivityTracker(int maxEntries, Clock clock) {
        this(maxEntries, clock, null);
    }

    public ChatActivityTracker(
            int maxEntries, Clock clock, LiveMonitorEventBus liveMonitorEventBus) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.liveMonitorEventBus = liveMonitorEventBus;
        // ADR 0009 §3: Bounded in-memory LRU cap (default 200) matching LastPromptSnapshotStore.
        this.history = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ChatHistoryEntry> eldest) {
                return size() > ChatActivityTracker.this.maxEntries;
            }
        };
    }

    public void startReadingChat(long chatId) {
        setPhase(chatId, TurnPhaseKind.READING_CHAT, null, null);
    }

    public void startProcessingMedia(long chatId) {
        setPhase(chatId, TurnPhaseKind.PROCESSING_MEDIA, null, null);
    }

    public void startCallingLlm(long chatId, int round) {
        setPhase(chatId, TurnPhaseKind.CALLING_LLM, Math.max(1, round), null);
    }

    public void startExecutingTool(long chatId, String toolName) {
        String normalized = (toolName == null || toolName.isBlank()) ? null : toolName.strip();
        setPhase(chatId, TurnPhaseKind.EXECUTING_TOOL, null, normalized);
    }

    public void startEscalating(long chatId) {
        setPhase(chatId, TurnPhaseKind.ESCALATING, null, null);
    }

    public void setPhase(long chatId, TurnPhaseKind phase, Integer round, String toolName) {
        if (chatId <= 0 || phase == null) {
            return;
        }
        activePhases.put(chatId, new ActiveTurnPhase(phase, round, toolName, clock.instant()));
        publishSnapshotChanged(chatId);
    }

    public void clearPhase(long chatId) {
        if (chatId <= 0) {
            return;
        }
        if (activePhases.remove(chatId) != null) {
            publishSnapshotChanged(chatId);
        }
    }

    public void recordNoop(long chatId, String reason, Instant at) {
        if (chatId <= 0) {
            return;
        }
        Instant effectiveAt = at != null ? at : clock.instant();
        String normalized = (reason == null || reason.isBlank()) ? "unspecified" : reason.strip();
        synchronized (this) {
            ChatHistoryEntry prev = history.get(chatId);
            history.put(
                    chatId,
                    new ChatHistoryEntry(
                            normalized,
                            effectiveAt,
                            prev == null ? null : prev.lastError(),
                            prev == null ? null : prev.lastErrorAt(),
                            prev == null ? null : prev.lastInterruption(),
                            prev == null ? null : prev.lastInterruptionAt(),
                            prev == null ? List.of() : prev.recentEvents()));
        }
        publishSnapshotChanged(chatId);
    }

    public void recordError(long chatId, String errorMessage, Instant at) {
        recordError(chatId, "turn_error", errorMessage, at);
    }

    public void recordError(long chatId, String code, String errorMessage, Instant at) {
        if (chatId <= 0) {
            return;
        }
        Instant effectiveAt = at != null ? at : clock.instant();
        String normalizedCode = (code == null || code.isBlank()) ? "turn_error" : code.strip();
        String normalized = (errorMessage == null || errorMessage.isBlank())
                ? "Unhandled turn error"
                : errorMessage.strip();
        TurnEvent event = new TurnEvent(TurnEventKind.ERROR, normalizedCode, normalized, effectiveAt);
        synchronized (this) {
            ChatHistoryEntry prev = history.get(chatId);
            history.put(
                    chatId,
                    new ChatHistoryEntry(
                            prev == null ? null : prev.lastNoopReason(),
                            prev == null ? null : prev.lastNoopAt(),
                            normalized,
                            effectiveAt,
                            prev == null ? null : prev.lastInterruption(),
                            prev == null ? null : prev.lastInterruptionAt(),
                            prependRecentEvent(prev == null ? null : prev.recentEvents(), event)));
        }
        publishSnapshotChanged(chatId);
    }

    /**
     * Records a benign turn interruption (peer preemption, operator cancel, shutdown, human takeover)
     * into both the unresolved {@code last_interruption} banner and the bounded {@code recent_events}
     * ring buffer (ADR 0010 §2).
     */
    public void recordInterruption(long chatId, String code, String message, Instant at) {
        if (chatId <= 0) {
            return;
        }
        Instant effectiveAt = at != null ? at : clock.instant();
        String normalizedCode = (code == null || code.isBlank()) ? "interrupted" : code.strip();
        String normalizedMessage = (message == null || message.isBlank())
                ? "Turn interrupted"
                : message.strip();
        TurnEvent event = new TurnEvent(
                TurnEventKind.INTERRUPTION, normalizedCode, normalizedMessage, effectiveAt);
        synchronized (this) {
            ChatHistoryEntry prev = history.get(chatId);
            history.put(
                    chatId,
                    new ChatHistoryEntry(
                            prev == null ? null : prev.lastNoopReason(),
                            prev == null ? null : prev.lastNoopAt(),
                            prev == null ? null : prev.lastError(),
                            prev == null ? null : prev.lastErrorAt(),
                            normalizedMessage,
                            effectiveAt,
                            prependRecentEvent(prev == null ? null : prev.recentEvents(), event)));
        }
        publishSnapshotChanged(chatId);
    }

    /**
     * Clears unresolved top-level {@code last_error} and {@code last_interruption} banners once a
     * subsequent turn completes cleanly, while preserving {@code recent_events} history (ADR 0010 §2).
     */
    public void clearUnresolvedAlerts(long chatId) {
        if (chatId <= 0) {
            return;
        }
        synchronized (this) {
            ChatHistoryEntry prev = history.get(chatId);
            if (prev == null) {
                return;
            }
            if (prev.lastError() == null
                    && prev.lastErrorAt() == null
                    && prev.lastInterruption() == null
                    && prev.lastInterruptionAt() == null) {
                return;
            }
            history.put(
                    chatId,
                    new ChatHistoryEntry(
                            prev.lastNoopReason(),
                            prev.lastNoopAt(),
                            null,
                            null,
                            null,
                            null,
                            prev.recentEvents()));
        }
        publishSnapshotChanged(chatId);
    }

    private void publishSnapshotChanged(long chatId) {
        if (liveMonitorEventBus != null) {
            liveMonitorEventBus.publishSnapshotChanged(chatId);
        }
    }

    private static List<TurnEvent> prependRecentEvent(List<TurnEvent> existing, TurnEvent event) {
        // ADR 0010 §2: Bounded per-chat in-memory ring buffer (cap 10), stored newest-first.
        List<TurnEvent> next = new ArrayList<>(
                Math.min(DEFAULT_MAX_RECENT_EVENTS, (existing == null ? 0 : existing.size()) + 1));
        next.add(event);
        if (existing != null) {
            for (int i = 0; i < existing.size() && next.size() < DEFAULT_MAX_RECENT_EVENTS; i++) {
                next.add(existing.get(i));
            }
        }
        return List.copyOf(next);
    }

    public Optional<ActiveTurnPhase> activePhase(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(activePhases.get(chatId));
    }

    public Map<Long, ActiveTurnPhase> activePhases() {
        return Map.copyOf(activePhases);
    }

    public Optional<ChatActivity> findByChatId(long chatId) {
        if (chatId <= 0) {
            return Optional.empty();
        }
        ActiveTurnPhase phase = activePhases.get(chatId);
        ChatHistoryEntry entry;
        synchronized (this) {
            entry = history.get(chatId);
        }
        if (phase == null && entry == null) {
            return Optional.empty();
        }
        return Optional.of(new ChatActivity(
                chatId,
                phase,
                entry == null ? null : entry.lastNoopReason(),
                entry == null ? null : entry.lastNoopAt(),
                entry == null ? null : entry.lastError(),
                entry == null ? null : entry.lastErrorAt(),
                entry == null ? null : entry.lastInterruption(),
                entry == null ? null : entry.lastInterruptionAt(),
                entry == null ? List.of() : entry.recentEvents()));
    }

    public synchronized int size() {
        return history.size();
    }

    public int maxEntries() {
        return maxEntries;
    }

    private record ChatHistoryEntry(
            String lastNoopReason,
            Instant lastNoopAt,
            String lastError,
            Instant lastErrorAt,
            String lastInterruption,
            Instant lastInterruptionAt,
            List<TurnEvent> recentEvents) {}

    public enum TurnEventKind {
        INTERRUPTION("interruption"),
        ERROR("error");

        private final String wireValue;

        TurnEventKind(String wireValue) {
            this.wireValue = wireValue;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TurnEvent(
            @JsonProperty("kind") TurnEventKind kind,
            @JsonProperty("code") String code,
            @JsonProperty("message") String message,
            @JsonProperty("at") Instant at) {}

    public enum TurnPhaseKind {
        READING_CHAT,
        PROCESSING_MEDIA,
        CALLING_LLM,
        EXECUTING_TOOL,
        ESCALATING
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActiveTurnPhase(
            @JsonProperty("phase") TurnPhaseKind phase,
            @JsonProperty("round") Integer round,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("started_at") Instant startedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChatActivity(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("active_phase") ActiveTurnPhase activePhase,
            @JsonProperty("last_noop_reason") String lastNoopReason,
            @JsonProperty("last_noop_at") Instant lastNoopAt,
            @JsonProperty("last_error") String lastError,
            @JsonProperty("last_error_at") Instant lastErrorAt,
            @JsonProperty("last_interruption") String lastInterruption,
            @JsonProperty("last_interruption_at") Instant lastInterruptionAt,
            @JsonProperty("recent_events") List<TurnEvent> recentEvents) {

        public ChatActivity {
            recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
        }

        public ChatActivity(
                long chatId,
                ActiveTurnPhase activePhase,
                String lastNoopReason,
                Instant lastNoopAt,
                String lastError,
                Instant lastErrorAt) {
            this(
                    chatId,
                    activePhase,
                    lastNoopReason,
                    lastNoopAt,
                    lastError,
                    lastErrorAt,
                    null,
                    null,
                    List.of());
        }
    }
}
