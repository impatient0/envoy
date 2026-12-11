package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted per-turn LLM, cost, focus/pacing, and ordered write-action telemetry in
 * {@code turn_telemetry} (Flyway V1 + V5 + V11; ADR 0003 §2, ADR 0016 §4).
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
        Boolean pacingLlmClassified,
        String executedActionsJson) {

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
            Instant createdAt,
            Double costUsd,
            int reasoningTokens,
            int toolRounds,
            Double focusAfter,
            Double holdInChatSec,
            String pacingDwell,
            Double pacingPatience,
            Boolean pacingLlmClassified) {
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
                costUsd,
                reasoningTokens,
                toolRounds,
                focusAfter,
                holdInChatSec,
                pacingDwell,
                pacingPatience,
                pacingLlmClassified,
                null);
    }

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
                null,
                null);
    }
}
