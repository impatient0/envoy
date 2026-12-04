package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted row in {@code chat_settings} storing Envoy-owned per-chat tags,
 * Honcho external peer links, and autonomy pause state (ADR 0006 §2, ADR 0007 §1).
 */
public record ChatSettings(
        long chatId,
        String tagsJson,
        String externalPeerId,
        boolean autonomyPaused,
        String autonomyPausedReason,
        Instant pausedAt,
        Instant createdAt,
        Instant updatedAt) {

    @JdbiConstructor
    public ChatSettings {}
}
