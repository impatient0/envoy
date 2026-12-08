package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted row in {@code chat_style_profiles} storing LLM-curated style excerpts,
 * deterministic connector metrics, and curation lifecycle state (ADR 0012 §3.1).
 */
public record ChatStyleProfile(
        long chatId,
        String curatedJson,
        String metricsJson,
        String status,
        int sourceSampleTurns,
        Long sourceLatestMsgId,
        String curatedModel,
        Instant curatedAt,
        boolean pinned,
        Instant updatedAt) {

    @JdbiConstructor
    public ChatStyleProfile {}
}
