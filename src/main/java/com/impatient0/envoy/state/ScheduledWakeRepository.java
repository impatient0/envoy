package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(ScheduledWake.class)
public interface ScheduledWakeRepository {

    @SqlQuery("""
            INSERT INTO scheduled_wakes (
                chat_id, reason, wake_at, raw_wake_at, status, urgency,
                cached_dialog_token, token_expires_at, payload_json,
                created_at, updated_at
            ) VALUES (
                :chatId, :reason, :wakeAt, COALESCE(:rawWakeAt, :wakeAt), :status, :urgency,
                :cachedDialogToken, :tokenExpiresAt, :payloadJson,
                :createdAt, :updatedAt
            )
            RETURNING id
            """)
    long insert(@BindMethods ScheduledWake wake);

    @SqlQuery("""
            SELECT id, chat_id, reason, wake_at, COALESCE(raw_wake_at, wake_at) AS raw_wake_at,
                   status, urgency, cached_dialog_token, token_expires_at, payload_json,
                   created_at, updated_at
            FROM scheduled_wakes
            WHERE id = :id
            """)
    Optional<ScheduledWake> findById(@Bind("id") long id);

    @SqlQuery("""
            SELECT id, chat_id, reason, wake_at, COALESCE(raw_wake_at, wake_at) AS raw_wake_at,
                   status, urgency, cached_dialog_token, token_expires_at, payload_json,
                   created_at, updated_at
            FROM scheduled_wakes
            WHERE chat_id = :chatId AND status = 'pending'
            ORDER BY wake_at ASC
            """)
    List<ScheduledWake> findPendingByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT id, chat_id, reason, wake_at, COALESCE(raw_wake_at, wake_at) AS raw_wake_at,
                   status, urgency, cached_dialog_token, token_expires_at, payload_json,
                   created_at, updated_at
            FROM scheduled_wakes
            WHERE status = 'pending'
            ORDER BY wake_at ASC
            """)
    List<ScheduledWake> findAllPending();

    @SqlQuery("""
            SELECT id, chat_id, reason, wake_at, COALESCE(raw_wake_at, wake_at) AS raw_wake_at,
                   status, urgency, cached_dialog_token, token_expires_at, payload_json,
                   created_at, updated_at
            FROM scheduled_wakes
            WHERE chat_id = :chatId AND reason = :reason AND status = 'pending'
            ORDER BY wake_at ASC
            """)
    List<ScheduledWake> findPendingByChatIdAndReason(@Bind("chatId") long chatId, @Bind("reason") String reason);

    @SqlQuery("""
            SELECT id, chat_id, reason, wake_at, COALESCE(raw_wake_at, wake_at) AS raw_wake_at,
                   status, urgency, cached_dialog_token, token_expires_at, payload_json,
                   created_at, updated_at
            FROM scheduled_wakes
            WHERE status = 'pending' AND wake_at <= :now
            ORDER BY wake_at ASC
            """)
    List<ScheduledWake> findDuePending(@Bind("now") Instant now);

    @SqlQuery("""
            SELECT COUNT(*)
            FROM scheduled_wakes
            WHERE status = 'pending'
            """)
    long countPending();

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'dispatched', updated_at = :updatedAt
            WHERE id = :id AND status = 'pending'
            """)
    int claimPending(@Bind("id") long id, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'pending', updated_at = :updatedAt
            WHERE id = :id AND status = 'dispatched'
            """)
    int resetDispatchedToPending(@Bind("id") long id, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'pending',
                wake_at = :wakeAt,
                raw_wake_at = :rawWakeAt,
                updated_at = :updatedAt
            WHERE id = :id AND status = 'dispatched'
            """)
    int rescheduleDispatchedToPending(
            @Bind("id") long id,
            @Bind("wakeAt") Instant wakeAt,
            @Bind("rawWakeAt") Instant rawWakeAt,
            @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'cancelled', updated_at = :updatedAt
            WHERE chat_id = :chatId AND reason = :reason AND status = 'pending'
            """)
    int cancelPendingByChatIdAndReason(
            @Bind("chatId") long chatId, @Bind("reason") String reason, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'cancelled', updated_at = :updatedAt
            WHERE chat_id = :chatId AND reason != 'incoming_burst' AND status = 'pending'
            """)
    int cancelPendingProactiveByChatId(@Bind("chatId") long chatId, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = 'cancelled', updated_at = :updatedAt
            WHERE chat_id = :chatId AND status = 'pending'
            """)
    int cancelAllPendingByChatId(@Bind("chatId") long chatId, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET wake_at = :wakeAt,
                raw_wake_at = COALESCE(:rawWakeAt, raw_wake_at, wake_at),
                urgency = :urgency,
                cached_dialog_token = COALESCE(:cachedDialogToken, cached_dialog_token),
                token_expires_at = COALESCE(:tokenExpiresAt, token_expires_at),
                payload_json = COALESCE(:payloadJson, payload_json),
                updated_at = :updatedAt
            WHERE id = :id
            """)
    int coalesceWake(
            @Bind("id") long id,
            @Bind("wakeAt") Instant wakeAt,
            @Bind("rawWakeAt") Instant rawWakeAt,
            @Bind("urgency") String urgency,
            @Bind("cachedDialogToken") String cachedDialogToken,
            @Bind("tokenExpiresAt") Instant tokenExpiresAt,
            @Bind("payloadJson") String payloadJson,
            @Bind("updatedAt") Instant updatedAt);

    default int coalesceWake(
            long id,
            Instant wakeAt,
            String urgency,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            String payloadJson,
            Instant updatedAt) {
        return coalesceWake(
                id, wakeAt, wakeAt, urgency, cachedDialogToken, tokenExpiresAt, payloadJson, updatedAt);
    }

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET wake_at = :wakeAt, updated_at = :updatedAt
            WHERE id = :id AND status = 'pending'
            """)
    int updatePendingWakeAt(
            @Bind("id") long id, @Bind("wakeAt") Instant wakeAt, @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE scheduled_wakes
            SET status = :status, updated_at = :updatedAt
            WHERE id = :id
            """)
    int updateStatus(@Bind("id") long id, @Bind("status") String status, @Bind("updatedAt") Instant updatedAt);
}
