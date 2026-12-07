package com.impatient0.envoy.state;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight thread-safe event bus bridging Envoy runtime state transitions (webhooks, turn phases,
 * scheduled wakes, shadow drafts, contact settings) to Live Monitor SSE subscribers (ADR 0010 §3).
 */
public final class LiveMonitorEventBus {

    public interface Listener {

        default void onSnapshotChanged(long chatId) {}

        default void onMessagesHint(long chatId, long latestMsgId) {}
    }

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void publishSnapshotChanged(long chatId) {
        if (chatId <= 0 || listeners.isEmpty()) {
            return;
        }
        for (Listener listener : listeners) {
            try {
                listener.onSnapshotChanged(chatId);
            } catch (RuntimeException ignored) {
                // Best-effort SSE notification must never disrupt runtime state transitions.
            }
        }
    }

    public void publishMessagesHint(long chatId, long latestMsgId) {
        if (chatId <= 0 || latestMsgId <= 0 || listeners.isEmpty()) {
            return;
        }
        for (Listener listener : listeners) {
            try {
                listener.onMessagesHint(chatId, latestMsgId);
            } catch (RuntimeException ignored) {
                // Best-effort SSE notification must never disrupt webhook/turn execution.
            }
        }
    }
}
