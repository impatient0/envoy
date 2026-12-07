package com.impatient0.envoy.state;

import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jdbi.v3.sqlobject.SqlObject;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindList;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(MediaArtifact.class)
public interface MediaArtifactRepository extends SqlObject {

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

    /**
     * Batch-aggregates STT transcript character lengths per {@code chat_id} for contacts returned
     * by {@code get_inbox_status(volume_window_days)} (ADR 0010 §5).
     *
     * <p>Uses {@code msg_id >= min_msg_id} when a non-null {@code volume_min_msg_id} is supplied so
     * transcripts align to the connector's exact message window, and falls back to
     * {@code created_at >= since} only when {@code volume_min_msg_id} is {@code null}.
     */
    default Map<Long, Long> sumTranscriptCharsByChatId(Map<Long, Long> minMsgIdByChatId, Instant since) {
        if (minMsgIdByChatId == null || minMsgIdByChatId.isEmpty()) {
            return Map.of();
        }
        Objects.requireNonNull(since, "since must not be null");
        List<Map.Entry<Long, Long>> entries = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : minMsgIdByChatId.entrySet()) {
            if (entry.getKey() != null && entry.getKey() > 0) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty()) {
            return Map.of();
        }

        // Batch in bounded chunks to stay well below SQLite's bind-parameter limit (ADR 0010 §5).
        final int chunkSize = 200;
        Map<Long, Long> totals = new LinkedHashMap<>();
        withHandle(handle -> {
            for (int start = 0; start < entries.size(); start += chunkSize) {
                int end = Math.min(entries.size(), start + chunkSize);
                List<Map.Entry<Long, Long>> chunk = entries.subList(start, end);
                StringBuilder valuesSql = new StringBuilder();
                for (int i = 0; i < chunk.size(); i++) {
                    if (i > 0) {
                        valuesSql.append(", ");
                    }
                    valuesSql.append("(:c").append(i).append(", :m").append(i).append(")");
                }
                String sql = """
                        WITH chat_bounds(chat_id, min_msg_id) AS (
                            VALUES %s
                        )
                        SELECT ma.chat_id AS chat_id,
                               COALESCE(SUM(LENGTH(COALESCE(ma.transcript, ''))), 0) AS transcript_chars
                        FROM media_artifacts ma
                        JOIN chat_bounds cb ON ma.chat_id = cb.chat_id
                        WHERE (cb.min_msg_id IS NOT NULL AND ma.msg_id >= cb.min_msg_id)
                           OR (
                               cb.min_msg_id IS NULL
                               AND unixepoch(ma.created_at, 'subsec') >= unixepoch(:since, 'subsec')
                           )
                        GROUP BY ma.chat_id
                        """.formatted(valuesSql);
                var query = handle.createQuery(sql).bind("since", since);
                for (int i = 0; i < chunk.size(); i++) {
                    Map.Entry<Long, Long> entry = chunk.get(i);
                    query.bind("c" + i, entry.getKey());
                    Long minMsgId = entry.getValue();
                    if (minMsgId == null) {
                        query.bindNull("m" + i, Types.BIGINT);
                    } else {
                        query.bind("m" + i, minMsgId);
                    }
                }
                query.map((rs, ctx) -> Map.entry(rs.getLong("chat_id"), rs.getLong("transcript_chars")))
                        .forEach(pair -> totals.put(pair.getKey(), pair.getValue()));
            }
            return null;
        });
        return Map.copyOf(totals);
    }
}
