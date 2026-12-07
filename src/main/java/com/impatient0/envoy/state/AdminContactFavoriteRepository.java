package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.jdbi.v3.sqlobject.transaction.Transaction;

/**
 * Persists ordered pinned/favorite contact IDs for the Admin Dashboard in {@code admin_contact_favorites}
 * (Flyway V7). Kept separate from {@code chat_settings} so pinning an unconfigured contact never creates a
 * {@code chat_settings} row or alters policy configuration state.
 */
public interface AdminContactFavoriteRepository {

    @SqlQuery("""
            SELECT chat_id
            FROM admin_contact_favorites
            ORDER BY position ASC, chat_id ASC
            """)
    List<Long> findAllChatIdsOrdered();

    @SqlUpdate("DELETE FROM admin_contact_favorites")
    void deleteAll();

    @SqlUpdate("""
            INSERT INTO admin_contact_favorites (chat_id, position, updated_at)
            VALUES (:chatId, :position, :updatedAt)
            """)
    void insert(@Bind("chatId") long chatId, @Bind("position") int position, @Bind("updatedAt") Instant updatedAt);

    @Transaction
    default void replaceAll(List<Long> orderedChatIds, Instant updatedAt) {
        deleteAll();
        for (int i = 0; i < orderedChatIds.size(); i++) {
            insert(orderedChatIds.get(i), i, updatedAt);
        }
    }
}
