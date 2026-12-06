package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe bounded in-memory tracker for live per-{@code chat_id} turn phases, last {@code noop}
 * reasons, and last turn error/cancellation messages (ADR 0009 §3).
 *
 * <p>Historical {@code noop}/error entries use a bounded LRU map (default cap {@code 200}, matching
 * {@link LastPromptSnapshotStore}), while active turn phases live separately until cleared in
 * {@code finally} so long-running turns are never evicted by background traffic.
 */
public final class ChatActivityTracker {

    public static final int DEFAULT_MAX_ENTRIES = 200;

    private final int maxEntries;
    private final Clock clock;
    private final ConcurrentHashMap<Long, ActiveTurnPhase> activePhases = new ConcurrentHashMap<>();
    private final LinkedHashMap<Long, ChatHistoryEntry> history;

    public ChatActivityTracker() {
        this(DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public ChatActivityTracker(Clock clock) {
        this(DEFAULT_MAX_ENTRIES, clock);
    }

    public ChatActivityTracker(int maxEntries, Clock clock) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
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
    }

    public void clearPhase(long chatId) {
        if (chatId <= 0) {
            return;
        }
        activePhases.remove(chatId);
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
                            prev == null ? null : prev.lastErrorAt()));
        }
    }

    public void recordError(long chatId, String errorMessage, Instant at) {
        if (chatId <= 0) {
            return;
        }
        Instant effectiveAt = at != null ? at : clock.instant();
        String normalized = (errorMessage == null || errorMessage.isBlank())
                ? "Unhandled turn error"
                : errorMessage.strip();
        synchronized (this) {
            ChatHistoryEntry prev = history.get(chatId);
            history.put(
                    chatId,
                    new ChatHistoryEntry(
                            prev == null ? null : prev.lastNoopReason(),
                            prev == null ? null : prev.lastNoopAt(),
                            normalized,
                            effectiveAt));
        }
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
                entry == null ? null : entry.lastErrorAt()));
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
            Instant lastErrorAt) {}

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
            @JsonProperty("last_error_at") Instant lastErrorAt) {}
}
