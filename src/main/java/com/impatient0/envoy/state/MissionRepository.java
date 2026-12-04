package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(Mission.class)
public interface MissionRepository {

    @SqlUpdate("""
            INSERT INTO missions (
                mission_id, objective, definition_of_done, completion_mode, quorum_count,
                urgency, notify_on_progress, context_notes, status, deadline_at,
                report_summary, created_at, updated_at, completed_at
            ) VALUES (
                :missionId, :objective, :definitionOfDone, :completionMode, :quorumCount,
                :urgency, :notifyOnProgress, :contextNotes, :status, :deadlineAt,
                :reportSummary, :createdAt, :updatedAt, :completedAt
            )
            """)
    void insert(@BindMethods Mission mission);

    @SqlQuery("""
            SELECT mission_id, objective, definition_of_done, completion_mode, quorum_count,
                   urgency, notify_on_progress, context_notes, status, deadline_at,
                   report_summary, created_at, updated_at, completed_at
            FROM missions
            WHERE mission_id = :missionId
            """)
    Optional<Mission> findById(@Bind("missionId") String missionId);

    @SqlQuery("""
            SELECT mission_id, objective, definition_of_done, completion_mode, quorum_count,
                   urgency, notify_on_progress, context_notes, status, deadline_at,
                   report_summary, created_at, updated_at, completed_at
            FROM missions
            ORDER BY created_at DESC
            """)
    List<Mission> findAll();

    @SqlQuery("""
            SELECT mission_id, objective, definition_of_done, completion_mode, quorum_count,
                   urgency, notify_on_progress, context_notes, status, deadline_at,
                   report_summary, created_at, updated_at, completed_at
            FROM missions
            WHERE status = :status
            ORDER BY created_at DESC
            """)
    List<Mission> findByStatus(@Bind("status") String status);

    @SqlQuery("""
            SELECT mission_id, objective, definition_of_done, completion_mode, quorum_count,
                   urgency, notify_on_progress, context_notes, status, deadline_at,
                   report_summary, created_at, updated_at, completed_at
            FROM missions
            WHERE status = 'active'
              AND deadline_at IS NOT NULL
              AND deadline_at <= :now
            ORDER BY deadline_at ASC
            """)
    List<Mission> findActiveWithDeadlineBefore(@Bind("now") Instant now);

    @SqlQuery("""
            SELECT COUNT(*)
            FROM missions
            WHERE status = :status
            """)
    long countByStatus(@Bind("status") String status);

    @SqlUpdate("""
            UPDATE missions
            SET status = :status,
                report_summary = COALESCE(:reportSummary, report_summary),
                updated_at = :updatedAt,
                completed_at = :completedAt
            WHERE mission_id = :missionId
            """)
    int updateStatus(
            @Bind("missionId") String missionId,
            @Bind("status") String status,
            @Bind("reportSummary") String reportSummary,
            @Bind("updatedAt") Instant updatedAt,
            @Bind("completedAt") Instant completedAt);

    @SqlUpdate("""
            UPDATE missions
            SET status = 'active',
                deadline_at = COALESCE(:deadlineAt, deadline_at),
                urgency = COALESCE(:urgency, urgency),
                report_summary = NULL,
                updated_at = :updatedAt,
                completed_at = NULL
            WHERE mission_id = :missionId
            """)
    int reopenForContinuation(
            @Bind("missionId") String missionId,
            @Bind("deadlineAt") Instant deadlineAt,
            @Bind("urgency") String urgency,
            @Bind("updatedAt") Instant updatedAt);
}
