package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;

@RegisterConstructorMapper(TurnTelemetry.class)
public interface TurnTelemetryRepository {

    @SqlQuery("""
            INSERT INTO turn_telemetry (
                chat_id, session_key, policy_profile, model, cache_ttl, terminal_action,
                input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens,
                cost_rub, latency_ms, created_at,
                cost_usd, reasoning_tokens, tool_rounds, focus_after, hold_in_chat_sec,
                pacing_dwell, pacing_patience, pacing_llm_classified, executed_actions_json
            ) VALUES (
                :chatId, :sessionKey, :policyProfile, :model, :cacheTtl, :terminalAction,
                :inputTokens, :outputTokens, :cacheCreationInputTokens, :cacheReadInputTokens,
                :costRub, :latencyMs, :createdAt,
                :costUsd, :reasoningTokens, :toolRounds, :focusAfter, :holdInChatSec,
                :pacingDwell, :pacingPatience, :pacingLlmClassified, :executedActionsJson
            )
            RETURNING id
            """)
    long insert(@BindMethods TurnTelemetry telemetry);

    @SqlQuery("""
            SELECT id, chat_id, session_key, policy_profile, model, cache_ttl, terminal_action,
                   input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens,
                   cost_rub, latency_ms, created_at,
                   cost_usd, reasoning_tokens, tool_rounds, focus_after, hold_in_chat_sec,
                   pacing_dwell, pacing_patience, pacing_llm_classified, executed_actions_json
            FROM turn_telemetry
            WHERE id = :id
            """)
    Optional<TurnTelemetry> findById(@Bind("id") long id);

    @SqlQuery("""
            SELECT id, chat_id, session_key, policy_profile, model, cache_ttl, terminal_action,
                   input_tokens, output_tokens, cache_creation_input_tokens, cache_read_input_tokens,
                   cost_rub, latency_ms, created_at,
                   cost_usd, reasoning_tokens, tool_rounds, focus_after, hold_in_chat_sec,
                   pacing_dwell, pacing_patience, pacing_llm_classified, executed_actions_json
            FROM turn_telemetry
            WHERE chat_id = :chatId
            ORDER BY created_at DESC, id DESC
            LIMIT :limit
            """)
    List<TurnTelemetry> findRecentByChatId(@Bind("chatId") long chatId, @Bind("limit") int limit);

    @SqlQuery("""
            SELECT COALESCE(SUM(cost_rub), 0.0)
            FROM turn_telemetry
            WHERE created_at >= :since
            """)
    double sumCostRubSince(@Bind("since") Instant since);

    @RegisterConstructorMapper(TurnTelemetrySummary.class)
    @SqlQuery("""
            SELECT COUNT(*) AS turn_count,
                   COALESCE(SUM(input_tokens), 0) AS input_tokens,
                   COALESCE(SUM(output_tokens), 0) AS output_tokens,
                   COALESCE(SUM(cache_creation_input_tokens), 0) AS cache_creation_input_tokens,
                   COALESCE(SUM(cache_read_input_tokens), 0) AS cache_read_input_tokens,
                   COALESCE(SUM(reasoning_tokens), 0) AS reasoning_tokens,
                   COALESCE(SUM(cost_rub), 0.0) AS cost_rub,
                   COALESCE(SUM(cost_usd), 0.0) AS cost_usd
            FROM turn_telemetry
            WHERE created_at >= :since
            """)
    TurnTelemetrySummary summarizeSince(@Bind("since") Instant since);

    record TurnTelemetrySummary(
            long turnCount,
            long inputTokens,
            long outputTokens,
            long cacheCreationInputTokens,
            long cacheReadInputTokens,
            long reasoningTokens,
            double costRub,
            double costUsd) {

        @JdbiConstructor
        public TurnTelemetrySummary {}

        public TurnTelemetrySummary(
                long turnCount,
                long inputTokens,
                long outputTokens,
                long cacheCreationInputTokens,
                long cacheReadInputTokens,
                double costRub) {
            this(
                    turnCount,
                    inputTokens,
                    outputTokens,
                    cacheCreationInputTokens,
                    cacheReadInputTokens,
                    0L,
                    costRub,
                    0.0);
        }
    }
}
