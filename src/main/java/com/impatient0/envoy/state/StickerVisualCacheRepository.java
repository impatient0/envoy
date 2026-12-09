package com.impatient0.envoy.state;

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

/**
 * Jdbi 3 repository for {@code sticker_visual_cache} (ADR 0013 §2).
 */
@RegisterConstructorMapper(StickerVisualEntry.class)
public interface StickerVisualCacheRepository {

    @SqlQuery("""
            SELECT sticker_id, sticker_set_name, sticker_emoji, animated,
                   visual_summary, vision_model, created_at, updated_at
            FROM sticker_visual_cache
            WHERE sticker_id = :stickerId
            """)
    Optional<StickerVisualEntry> findByStickerId(@Bind("stickerId") String stickerId);

    @SqlQuery("""
            SELECT sticker_id, sticker_set_name, sticker_emoji, animated,
                   visual_summary, vision_model, created_at, updated_at
            FROM sticker_visual_cache
            WHERE sticker_id IN (<stickerIds>)
            """)
    List<StickerVisualEntry> findByStickerIdList(@BindList("stickerIds") Collection<String> stickerIds);

    default List<StickerVisualEntry> findByStickerIds(Collection<String> stickerIds) {
        if (stickerIds == null || stickerIds.isEmpty()) {
            return List.of();
        }
        Set<String> uniqueIds = new LinkedHashSet<>();
        for (String id : stickerIds) {
            if (id != null && !id.isBlank()) {
                uniqueIds.add(id.strip());
            }
        }
        if (uniqueIds.isEmpty()) {
            return List.of();
        }
        return findByStickerIdList(uniqueIds);
    }

    @SqlUpdate("""
            INSERT INTO sticker_visual_cache (
                sticker_id, sticker_set_name, sticker_emoji, animated,
                visual_summary, vision_model, created_at, updated_at
            ) VALUES (
                :stickerId, :stickerSetName, :stickerEmoji, :animated,
                :visualSummary, :visionModel, :createdAt, :updatedAt
            )
            ON CONFLICT(sticker_id) DO UPDATE SET
                sticker_set_name = excluded.sticker_set_name,
                sticker_emoji = excluded.sticker_emoji,
                animated = excluded.animated,
                visual_summary = excluded.visual_summary,
                vision_model = excluded.vision_model,
                updated_at = excluded.updated_at
            """)
    void upsert(@BindMethods StickerVisualEntry entry);

    @SqlUpdate("DELETE FROM sticker_visual_cache WHERE sticker_id = :stickerId")
    int deleteByStickerId(@Bind("stickerId") String stickerId);
}
