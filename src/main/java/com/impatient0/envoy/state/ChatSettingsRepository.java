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
 * Jdbi 3 repository for Envoy-owned per-chat settings in {@code chat_settings} (ADR 0006 §2, ADR 0007 §1).
 */
@RegisterConstructorMapper(ChatSettings.class)
public interface ChatSettingsRepository {

    @SqlQuery("""
            SELECT chat_id, tags_json, external_peer_id,
                   autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
            FROM chat_settings
            WHERE chat_id = :chatId
            """)
    Optional<ChatSettings> findByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT chat_id, tags_json, external_peer_id,
                   autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
            FROM chat_settings
            ORDER BY chat_id ASC
            """)
    List<ChatSettings> findAll();

    @SqlUpdate("""
            INSERT INTO chat_settings (
                chat_id, tags_json, external_peer_id,
                autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
            ) VALUES (
                :chatId, :tagsJson, :externalPeerId,
                :autonomyPaused, :autonomyPausedReason, :pausedAt, :createdAt, :updatedAt
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                tags_json = excluded.tags_json,
                external_peer_id = excluded.external_peer_id,
                autonomy_paused = excluded.autonomy_paused,
                autonomy_paused_reason = excluded.autonomy_paused_reason,
                paused_at = excluded.paused_at,
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods ChatSettings settings);

    @SqlUpdate("""
            INSERT INTO chat_settings (
                chat_id, tags_json, external_peer_id,
                autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
            ) VALUES (
                :chatId, :tagsJson, :externalPeerId,
                0, NULL, NULL, :now, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                tags_json = excluded.tags_json,
                external_peer_id = excluded.external_peer_id,
                updated_at = excluded.updated_at
            """)
    void upsertConfiguration(
            @Bind("chatId") long chatId,
            @Bind("tagsJson") String tagsJson,
            @Bind("externalPeerId") String externalPeerId,
            @Bind("now") Instant now);

    @SqlUpdate("""
            INSERT INTO chat_settings (
                chat_id, tags_json, external_peer_id,
                autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at
            ) VALUES (
                :chatId, '[]', NULL,
                1, :reason, :pausedAt, :now, :now
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                autonomy_paused = 1,
                autonomy_paused_reason = excluded.autonomy_paused_reason,
                paused_at = excluded.paused_at,
                updated_at = excluded.updated_at
            """)
    void pauseChat(
            @Bind("chatId") long chatId,
            @Bind("reason") String reason,
            @Bind("pausedAt") Instant pausedAt,
            @Bind("now") Instant now);

    @SqlUpdate("""
            UPDATE chat_settings
            SET autonomy_paused = 0,
                autonomy_paused_reason = NULL,
                paused_at = NULL,
                updated_at = :now
            WHERE chat_id = :chatId
              AND (autonomy_paused = 1 OR autonomy_paused_reason IS NOT NULL OR paused_at IS NOT NULL)
            """)
    int clearPauseLatch(@Bind("chatId") long chatId, @Bind("now") Instant now);
}
