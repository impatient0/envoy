package com.impatient0.envoy.admin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory per-IP sliding-window rate limiter for {@code POST /admin/api/auth/login}
 * (5 failed attempts within 60 seconds -> HTTP 429; ADR 0007 §5).
 */
public class AdminLoginRateLimiter {

    public static final int DEFAULT_MAX_FAILED_ATTEMPTS = 5;
    public static final Duration DEFAULT_WINDOW = Duration.ofSeconds(60);
    private static final int PRUNE_THRESHOLD_ENTRIES = 1024;

    private final Clock clock;
    private final int maxFailedAttempts;
    private final Duration window;
    private final ConcurrentHashMap<String, Deque<Instant>> failuresByIp = new ConcurrentHashMap<>();

    public AdminLoginRateLimiter(Clock clock) {
        this(clock, DEFAULT_MAX_FAILED_ATTEMPTS, DEFAULT_WINDOW);
    }

    public AdminLoginRateLimiter(Clock clock, int maxFailedAttempts, Duration window) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (maxFailedAttempts <= 0) {
            throw new IllegalArgumentException("maxFailedAttempts must be positive");
        }
        this.window = Objects.requireNonNull(window, "window must not be null");
        if (window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }
        this.maxFailedAttempts = maxFailedAttempts;
    }

    public boolean isBlocked(String clientIp) {
        String key = normalizeKey(clientIp);
        Deque<Instant> timestamps = failuresByIp.get(key);
        if (timestamps == null) {
            return false;
        }
        Instant cutoff = clock.instant().minus(window);
        synchronized (timestamps) {
            pruneOld(timestamps, cutoff);
            if (timestamps.isEmpty()) {
                failuresByIp.remove(key, timestamps);
                return false;
            }
            return timestamps.size() >= maxFailedAttempts;
        }
    }

    public void recordFailure(String clientIp) {
        String key = normalizeKey(clientIp);
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);
        Deque<Instant> timestamps = failuresByIp.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            pruneOld(timestamps, cutoff);
            timestamps.addLast(now);
        }
        if (failuresByIp.size() > PRUNE_THRESHOLD_ENTRIES) {
            pruneStaleEntries(cutoff);
        }
    }

    public void recordSuccess(String clientIp) {
        failuresByIp.remove(normalizeKey(clientIp));
    }

    private void pruneStaleEntries(Instant cutoff) {
        for (var entry : failuresByIp.entrySet()) {
            Deque<Instant> timestamps = entry.getValue();
            synchronized (timestamps) {
                pruneOld(timestamps, cutoff);
                if (timestamps.isEmpty()) {
                    failuresByIp.remove(entry.getKey(), timestamps);
                }
            }
        }
    }

    private static void pruneOld(Deque<Instant> timestamps, Instant cutoff) {
        while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
            timestamps.removeFirst();
        }
    }

    private static String normalizeKey(String clientIp) {
        return (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.strip();
    }
}
