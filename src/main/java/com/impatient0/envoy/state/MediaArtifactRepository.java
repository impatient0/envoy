package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindList;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(MediaArtifact.class)
public interface MediaArtifactRepository {

    @SqlUpdate("""
            INSERT INTO media_artifacts (
                chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec,
                transcript, tone_note, summary_text, extracted_text, provider,
                created_at, updated_at
            ) VALUES (
                :chatId, :msgId, :mediaType, :mimeType, :sizeBytes, :durationSec,
                :transcript, :toneNote, :summaryText, :extractedText, :provider,
                :createdAt, :updatedAt
            )
            ON CONFLICT(chat_id, msg_id) DO UPDATE SET
                media_type = excluded.media_type,
                mime_type = excluded.mime_type,
                size_bytes = excluded.size_bytes,
                duration_sec = excluded.duration_sec,
                transcript = COALESCE(excluded.transcript, media_artifacts.transcript),
                tone_note = COALESCE(excluded.tone_note, media_artifacts.tone_note),
                summary_text = COALESCE(excluded.summary_text, media_artifacts.summary_text),
                extracted_text = COALESCE(excluded.extracted_text, media_artifacts.extracted_text),
                provider = COALESCE(excluded.provider, media_artifacts.provider),
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods MediaArtifact artifact);

    @SqlQuery("""
            SELECT chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec,
                   transcript, tone_note, summary_text, extracted_text, provider,
                   created_at, updated_at
            FROM media_artifacts
            WHERE chat_id = :chatId AND msg_id = :msgId
            """)
    Optional<MediaArtifact> findByChatIdAndMsgId(@Bind("chatId") long chatId, @Bind("msgId") long msgId);

    @SqlQuery("""
            SELECT chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec,
                   transcript, tone_note, summary_text, extracted_text, provider,
                   created_at, updated_at
            FROM media_artifacts
            WHERE chat_id = :chatId AND msg_id IN (<msgIds>)
            """)
    List<MediaArtifact> findByChatIdAndMsgIdList(
            @Bind("chatId") long chatId, @BindList("msgIds") Collection<Long> msgIds);

    default List<MediaArtifact> findByChatIdAndMsgIds(long chatId, Collection<Long> msgIds) {
        if (msgIds == null || msgIds.isEmpty()) {
            return List.of();
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : msgIds) {
            if (id != null) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return List.of();
        }
        return findByChatIdAndMsgIdList(chatId, uniqueIds);
    }

    @SqlUpdate("""
            UPDATE media_artifacts
            SET summary_text = :summaryText, updated_at = :updatedAt
            WHERE chat_id = :chatId AND msg_id = :msgId
            """)
    int updateSummary(
            @Bind("chatId") long chatId,
            @Bind("msgId") long msgId,
            @Bind("summaryText") String summaryText,
            @Bind("updatedAt") Instant updatedAt);
}
