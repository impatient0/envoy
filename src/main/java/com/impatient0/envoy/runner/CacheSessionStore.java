package com.impatient0.envoy.runner;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry of active per-{@code chat_id} {@link CacheSession} instances with idle/ceiling expiration (ADR 0003 §1).
 */
public final class CacheSessionStore {

    private final ConcurrentHashMap<Long, CacheSession> sessions = new ConcurrentHashMap<>();

    public Optional<CacheSession> getValid(
            long chatId,
            CacheSession.SessionFingerprint fingerprint,
            Duration idleTtl,
            int maxTurns,
            int dynamicContextBudgetTokens,
            Instant now) {
        CacheSession existing = sessions.get(chatId);
        if (existing == null) {
            return Optional.empty();
        }
        boolean expired = now.isAfter(existing.lastActiveAt().plus(idleTtl))
                || existing.turnCount() >= maxTurns
                || existing.estimatedTokens() >= (long) existing.wakeBaselineTokens() + dynamicContextBudgetTokens
                || !existing.fingerprint().equals(fingerprint);
        if (expired) {
            sessions.remove(chatId, existing);
            return Optional.empty();
        }
        return Optional.of(existing);
    }

    public Optional<CacheSession> peek(long chatId) {
        return Optional.ofNullable(sessions.get(chatId));
    }

    public boolean hasRecentSessionWithin(long chatId, Duration activeWindow, Instant now) {
        if (activeWindow == null || activeWindow.isNegative() || activeWindow.isZero()) {
            return false;
        }
        CacheSession existing = sessions.get(chatId);
        if (existing == null) {
            return false;
        }
        return !now.isAfter(existing.lastActiveAt().plus(activeWindow));
    }

    public void put(CacheSession session) {
        sessions.put(session.chatId(), session);
    }

    public void evict(long chatId) {
        sessions.remove(chatId);
    }

    /**
     * Evicts all active {@link CacheSession} entries and returns the number evicted (ADR 0019 §2).
     */
    public int evictAll() {
        int evicted = 0;
        for (Long chatId : List.copyOf(sessions.keySet())) {
            if (sessions.remove(chatId) != null) {
                evicted++;
            }
        }
        return evicted;
    }

    public int activeCount() {
        return sessions.size();
    }

    public Set<Long> activeChatIds() {
        return Set.copyOf(sessions.keySet());
    }
}
