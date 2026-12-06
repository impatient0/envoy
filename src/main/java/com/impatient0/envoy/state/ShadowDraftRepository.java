package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(ShadowDraft.class)
public interface ShadowDraftRepository {

    @SqlUpdate("""
            INSERT INTO shadow_drafts (
                draft_id, chat_id, bubbles_json, notes, status, trigger_msg_id, created_at, resolved_at
            ) VALUES (
                :draftId, :chatId, :bubblesJson, :notes, :status, :triggerMsgId, :createdAt, :resolvedAt
            )
            """)
    void insert(@BindMethods ShadowDraft draft);

    @SqlQuery("""
            SELECT draft_id, chat_id, bubbles_json, notes, status, trigger_msg_id, created_at, resolved_at
            FROM shadow_drafts
            WHERE draft_id = :draftId
            """)
    Optional<ShadowDraft> findById(@Bind("draftId") String draftId);

    @SqlQuery("""
            SELECT draft_id, chat_id, bubbles_json, notes, status, trigger_msg_id, created_at, resolved_at
            FROM shadow_drafts
            WHERE chat_id = :chatId AND status = 'pending'
            ORDER BY created_at DESC
            """)
    List<ShadowDraft> findPendingByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT draft_id, chat_id, bubbles_json, notes, status, trigger_msg_id, created_at, resolved_at
            FROM shadow_drafts
            WHERE status = 'pending'
            ORDER BY created_at DESC
            """)
    List<ShadowDraft> findAllPending();

    @SqlQuery("""
            SELECT COUNT(*)
            FROM shadow_drafts
            WHERE status = 'pending'
            """)
    long countPending();

    @SqlUpdate("""
            UPDATE shadow_drafts
            SET status = :status, resolved_at = :resolvedAt
            WHERE draft_id = :draftId AND status = 'pending'
            """)
    int resolve(
            @Bind("draftId") String draftId,
            @Bind("status") String status,
            @Bind("resolvedAt") Instant resolvedAt);
}
