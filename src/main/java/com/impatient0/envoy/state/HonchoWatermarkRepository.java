package com.impatient0.envoy.state;

import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(HonchoWatermark.class)
public interface HonchoWatermarkRepository {

    @SqlUpdate("""
            INSERT INTO honcho_watermarks (
                chat_id, honcho_peer_id, honcho_session_id, last_synced_msg_id, last_synced_at, updated_at
            ) VALUES (
                :chatId, :honchoPeerId, :honchoSessionId, :lastSyncedMsgId, :lastSyncedAt, :updatedAt
            )
            ON CONFLICT(chat_id) DO UPDATE SET
                honcho_peer_id = excluded.honcho_peer_id,
                honcho_session_id = excluded.honcho_session_id,
                last_synced_msg_id = excluded.last_synced_msg_id,
                last_synced_at = excluded.last_synced_at,
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods HonchoWatermark watermark);

    @SqlQuery("""
            SELECT chat_id, honcho_peer_id, honcho_session_id, last_synced_msg_id, last_synced_at, updated_at
            FROM honcho_watermarks
            WHERE chat_id = :chatId
            """)
    Optional<HonchoWatermark> findByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT chat_id, honcho_peer_id, honcho_session_id, last_synced_msg_id, last_synced_at, updated_at
            FROM honcho_watermarks
            ORDER BY chat_id
            """)
    List<HonchoWatermark> findAll();
}
