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
 * Jdbi 3 repository for {@code chat_pragmatics_profiles} (ADR 0013 §2).
 */
@RegisterConstructorMapper(ChatPragmaticsProfile.class)
public interface ChatPragmaticsProfileRepository {

    String STATUS_READY = "ready";
    String STATUS_REFRESHING = "refreshing";
    String STATUS_FAILED = "failed";

    @SqlQuery("""
            SELECT chat_id, stickers_json, emojis_json, reactions_json, status,
                   source_sample_msgs, source_latest_msg_id,
                   curated_model, curated_at, pinned, updated_at
            FROM chat_pragmatics_profiles
            WHERE chat_id = :chatId
            """)
    Optional<ChatPragmaticsProfile> findByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT chat_id, stickers_json, emojis_json, reactions_json, status,
                   source_sample_msgs, source_latest_msg_id,
                   curated_model, curated_at, pinned, updated_at
            FROM chat_pragmatics_profiles
            ORDER BY chat_id ASC
            """)
    List<ChatPragmaticsProfile> findAll();

    @SqlUpdate("""
            INSERT INTO chat_pragmatics_profiles (
                chat_id, stickers_json, emojis_json, reactions_json, status,
                source_sample_msgs, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, :stickersJson, :emojisJson, :reactionsJson, :status,
                :sourceSampleMsgs, :sourceLatestMsgId,
                :curatedModel, :curatedAt, :pinned, :updatedAt
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                stickers_json = excluded.stickers_json,
                emojis_json = excluded.emojis_json,
                reactions_json = excluded.reactions_json,
                status = excluded.status,
                source_sample_msgs = excluded.source_sample_msgs,
                source_latest_msg_id = excluded.source_latest_msg_id,
                curated_model = excluded.curated_model,
                curated_at = excluded.curated_at,
                pinned = excluded.pinned,
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods ChatPragmaticsProfile profile);

    /**
     * Marks a chat as {@code refreshing} while preserving any existing {@code stickers_json},
     * {@code emojis_json}, {@code reactions_json}, and {@code pinned} fields (ADR 0013 §2, ADR 0015 §2).
     */
    @SqlUpdate("""
            INSERT INTO chat_pragmatics_profiles (
                chat_id, stickers_json, emojis_json, reactions_json, status,
                source_sample_msgs, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, NULL, NULL, NULL, 'refreshing',
                0, NULL, NULL, NULL, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                status = 'refreshing',
                updated_at = excluded.updated_at
            """)
    void markRefreshing(@Bind("chatId") long chatId, @Bind("now") Instant now);

    /**
     * Persists a newly curated {@code ready} pragmatics profile while preserving any existing {@code pinned} flag.
     */
    @SqlUpdate("""
            INSERT INTO chat_pragmatics_profiles (
                chat_id, stickers_json, emojis_json, reactions_json, status,
                source_sample_msgs, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, :stickersJson, :emojisJson, :reactionsJson, 'ready',
                :sourceSampleMsgs, :sourceLatestMsgId,
                :curatedModel, :curatedAt, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                stickers_json = excluded.stickers_json,
                emojis_json = excluded.emojis_json,
                reactions_json = excluded.reactions_json,
                status = 'ready',
                source_sample_msgs = excluded.source_sample_msgs,
                source_latest_msg_id = excluded.source_latest_msg_id,
                curated_model = excluded.curated_model,
                curated_at = excluded.curated_at,
                updated_at = excluded.updated_at
            """)
    void saveReady(
            @Bind("chatId") long chatId,
            @Bind("stickersJson") String stickersJson,
            @Bind("emojisJson") String emojisJson,
            @Bind("reactionsJson") String reactionsJson,
            @Bind("sourceSampleMsgs") int sourceSampleMsgs,
            @Bind("sourceLatestMsgId") Long sourceLatestMsgId,
            @Bind("curatedModel") String curatedModel,
            @Bind("curatedAt") Instant curatedAt,
            @Bind("now") Instant now);

    default void saveReady(
            long chatId,
            String stickersJson,
            String emojisJson,
            int sourceSampleMsgs,
            Long sourceLatestMsgId,
            String curatedModel,
            Instant curatedAt,
            Instant now) {
        saveReady(
                chatId,
                stickersJson,
                emojisJson,
                null,
                sourceSampleMsgs,
                sourceLatestMsgId,
                curatedModel,
                curatedAt,
                now);
    }

    /**
     * Records {@code status = 'failed'} without overwriting any prior {@code ready} pragmatics profile
     * (ADR 0013 §2 fail-open guarantee).
     */
    @SqlUpdate("""
            INSERT INTO chat_pragmatics_profiles (
                chat_id, stickers_json, emojis_json, reactions_json, status,
                source_sample_msgs, source_latest_msg_id,
                curated_model, curated_at, pinned, updated_at
            ) VALUES (
                :chatId, NULL, NULL, NULL, 'failed',
                0, NULL, NULL, NULL, 0, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                status = 'failed',
                updated_at = excluded.updated_at
            """)
    void markFailed(@Bind("chatId") long chatId, @Bind("now") Instant now);

    /**
     * Restores {@code status = 'ready'} when a background staleness check determines the LLM call
     * should be skipped (fewer than {@code refresh_min_new_turns} new sticker/emoji/reaction messages).
     */
    @SqlUpdate("""
            UPDATE chat_pragmatics_profiles
            SET status = 'ready',
                updated_at = :now
            WHERE chat_id = :chatId
              AND (stickers_json IS NOT NULL OR emojis_json IS NOT NULL OR reactions_json IS NOT NULL)
              AND status = 'refreshing'
            """)
    int restoreReadyIfCurated(@Bind("chatId") long chatId, @Bind("now") Instant now);

    @SqlUpdate("DELETE FROM chat_pragmatics_profiles WHERE chat_id = :chatId")
    int deleteByChatId(@Bind("chatId") long chatId);
}
