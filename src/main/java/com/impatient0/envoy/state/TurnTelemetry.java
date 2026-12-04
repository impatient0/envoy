package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted per-turn LLM, cost, and focus/pacing telemetry in {@code turn_telemetry} (Flyway V1 + V5; ADR 0003 §2).
 */
public record TurnTelemetry(
        Long id,
        long chatId,
        String sessionKey,
        String policyProfile,
        String model,
        String cacheTtl,
        String terminalAction,
        int inputTokens,
        int outputTokens,
        int cacheCreationInputTokens,
        int cacheReadInputTokens,
        Double costRub,
        long latencyMs,
        Instant createdAt,
        Double costUsd,
        int reasoningTokens,
        int toolRounds,
        Double focusAfter,
        Double holdInChatSec,
        String pacingDwell,
        Double pacingPatience,
        Boolean pacingLlmClassified) {

    @JdbiConstructor
    public TurnTelemetry {}

    public TurnTelemetry(
            Long id,
            long chatId,
            String sessionKey,
            String policyProfile,
            String model,
            String cacheTtl,
            String terminalAction,
            int inputTokens,
            int outputTokens,
            int cacheCreationInputTokens,
            int cacheReadInputTokens,
            Double costRub,
            long latencyMs,
            Instant createdAt) {
        this(
                id,
                chatId,
                sessionKey,
                policyProfile,
                model,
                cacheTtl,
                terminalAction,
                inputTokens,
                outputTokens,
                cacheCreationInputTokens,
                cacheReadInputTokens,
                costRub,
                latencyMs,
                createdAt,
                null,
                0,
                0,
                null,
                null,
                null,
                null,
                null);
    }
}
