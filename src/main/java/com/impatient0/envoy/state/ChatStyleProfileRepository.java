package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

/**
 * Jdbi 3 repository for {@code chat_style_profiles} (ADR 0012 §3.1).
 */
@RegisterConstructorMapper(ChatStyleProfile.class)
public interface ChatStyleProfileRepository {

    String STATUS_READY = "ready";
    String STATUS_REFRESHING = "refreshing";
    String STATUS_FAILED = "failed";

    @SqlQuery("""
            SELECT chat_id, curated_json, metrics_json, status,
                   source_sample_turns, source_latest_msg_id,
                   curated_model, curated_at, pinned, updated_at
            FROM chat_style_profiles
            WHERE chat_id = :chatId
            """)
    Optional<ChatStyleProfile> findByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT chat_id, curated_json, metrics_json, status,
                   source_sample_turns, source_latest_msg_id,
                   curated_model, curated_at, pinned, updated_at
            FROM chat_style_profiles
            ORDER BY chat_id ASC
            """)
    List<ChatStyleProfile> findAll();

    @SqlUpdate("""
            INSERT INTO chat_style_profiles (
                chat_id, curated_json, metrics_json, status,
                source_sample_turns, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, :curatedJson, :metricsJson, :status,
                :sourceSampleTurns, :sourceLatestMsgId,
                :curatedModel, :curatedAt, :pinned, :updatedAt
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                curated_json = excluded.curated_json,
                metrics_json = excluded.metrics_json,
                status = excluded.status,
                source_sample_turns = excluded.source_sample_turns,
                source_latest_msg_id = excluded.source_latest_msg_id,
                curated_model = excluded.curated_model,
                curated_at = excluded.curated_at,
                pinned = excluded.pinned,
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods ChatStyleProfile profile);

    /**
     * Marks a chat as {@code refreshing} while preserving any existing {@code curated_json},
     * {@code metrics_json}, and {@code pinned} fields (ADR 0012 §3.3).
     */
    @SqlUpdate("""
            INSERT INTO chat_style_profiles (
                chat_id, curated_json, metrics_json, status,
                source_sample_turns, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, NULL, NULL, 'refreshing',
                0, NULL, NULL, NULL, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                status = 'refreshing',
                updated_at = excluded.updated_at
            """)
    void markRefreshing(@Bind("chatId") long chatId, @Bind("now") Instant now);

    /**
     * Persists a newly curated {@code ready} profile while preserving any existing {@code pinned} flag.
     */
    @SqlUpdate("""
            INSERT INTO chat_style_profiles (
                chat_id, curated_json, metrics_json, status,
                source_sample_turns, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, :curatedJson, :metricsJson, 'ready',
                :sourceSampleTurns, :sourceLatestMsgId,
                :curatedModel, :curatedAt, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                curated_json = excluded.curated_json,
                metrics_json = excluded.metrics_json,
                status = 'ready',
                source_sample_turns = excluded.source_sample_turns,
                source_latest_msg_id = excluded.source_latest_msg_id,
                curated_model = excluded.curated_model,
                curated_at = excluded.curated_at,
                updated_at = excluded.updated_at
            """)
    void saveReady(
            @Bind("chatId") long chatId,
            @Bind("curatedJson") String curatedJson,
            @Bind("metricsJson") String metricsJson,
            @Bind("sourceSampleTurns") int sourceSampleTurns,
            @Bind("sourceLatestMsgId") Long sourceLatestMsgId,
            @Bind("curatedModel") String curatedModel,
            @Bind("curatedAt") Instant curatedAt,
            @Bind("now") Instant now);

    /**
     * Records {@code status = 'failed'} without overwriting any prior {@code ready} curated profile
     * (ADR 0012 §3.3 fail-open guarantee).
     */
    @SqlUpdate("""
            INSERT INTO chat_style_profiles (
                chat_id, curated_json, metrics_json, status,
                source_sample_turns, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, NULL, NULL, 'failed',
                0, NULL, NULL, NULL, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                status = 'failed',
                updated_at = excluded.updated_at
            """)
    void markFailed(@Bind("chatId") long chatId, @Bind("now") Instant now);

    /**
     * Restores {@code status = 'ready'} when a background staleness check determines the LLM call
     * should be skipped (fewer than {@code refresh_min_new_turns} new turns).
     */
    @SqlUpdate("""
            UPDATE chat_style_profiles
            SET status = 'ready',
                updated_at = :now
            WHERE chat_id = :chatId
              AND curated_json IS NOT NULL
              AND status = 'refreshing'
            """)
    int restoreReadyIfCurated(@Bind("chatId") long chatId, @Bind("now") Instant now);

    @SqlUpdate("DELETE FROM chat_style_profiles WHERE chat_id = :chatId")
    int deleteByChatId(@Bind("chatId") long chatId);
}
