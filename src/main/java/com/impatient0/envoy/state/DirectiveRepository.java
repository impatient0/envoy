package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(Directive.class)
public interface DirectiveRepository {

    @SqlUpdate("""
            INSERT INTO directives (
                directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                deadline_at, created_at, updated_at, resolved_at
            ) VALUES (
                :directiveId, :missionId, :chatId, :displayName, :instruction, :definitionOfDone,
                :oneShot, :status, :outcomeSummary, :evidenceMsgId, :evidenceQuote, :wrapUpOnly,
                :deadlineAt, :createdAt, :updatedAt, :resolvedAt
            )
            """)
    void insert(@BindMethods Directive directive);

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE directive_id = :directiveId
            """)
    Optional<Directive> findById(@Bind("directiveId") String directiveId);

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE chat_id = :chatId AND status = 'active'
            ORDER BY created_at ASC
            """)
    List<Directive> findActiveByChatId(@Bind("chatId") long chatId);

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE status = 'active'
            ORDER BY created_at ASC
            """)
    List<Directive> findAllActive();

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE mission_id = :missionId
            ORDER BY created_at ASC
            """)
    List<Directive> findByMissionId(@Bind("missionId") String missionId);

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE mission_id = :missionId AND status = 'active'
            ORDER BY created_at ASC
            """)
    List<Directive> findActiveByMissionId(@Bind("missionId") String missionId);

    @SqlQuery("""
            SELECT directive_id, mission_id, chat_id, display_name, instruction, definition_of_done,
                   one_shot, status, outcome_summary, evidence_msg_id, evidence_quote, wrap_up_only,
                   deadline_at, created_at, updated_at, resolved_at
            FROM directives
            WHERE mission_id IS NULL
              AND status = 'active'
              AND deadline_at IS NOT NULL
              AND deadline_at <= :now
            ORDER BY deadline_at ASC
            """)
    List<Directive> findActiveStandaloneWithDeadlineBefore(@Bind("now") Instant now);

    @SqlUpdate("""
            UPDATE directives
            SET status = :status,
                outcome_summary = :outcomeSummary,
                updated_at = :updatedAt,
                resolved_at = :resolvedAt
            WHERE directive_id = :directiveId
            """)
    int resolve(
            @Bind("directiveId") String directiveId,
            @Bind("status") String status,
            @Bind("outcomeSummary") String outcomeSummary,
            @Bind("updatedAt") Instant updatedAt,
            @Bind("resolvedAt") Instant resolvedAt);

    @SqlUpdate("""
            UPDATE directives
            SET status = :status,
                outcome_summary = :outcomeSummary,
                evidence_msg_id = :evidenceMsgId,
                evidence_quote = :evidenceQuote,
                updated_at = :updatedAt,
                resolved_at = :resolvedAt
            WHERE directive_id = :directiveId AND status = 'active'
            """)
    int resolveWithEvidence(
            @Bind("directiveId") String directiveId,
            @Bind("status") String status,
            @Bind("outcomeSummary") String outcomeSummary,
            @Bind("evidenceMsgId") Long evidenceMsgId,
            @Bind("evidenceQuote") String evidenceQuote,
            @Bind("updatedAt") Instant updatedAt,
            @Bind("resolvedAt") Instant resolvedAt);

    @SqlUpdate("""
            UPDATE directives
            SET wrap_up_only = 1,
                instruction = :instruction,
                definition_of_done = :definitionOfDone,
                updated_at = :updatedAt
            WHERE directive_id = :directiveId AND status = 'active'
            """)
    int convertToWrapUp(
            @Bind("directiveId") String directiveId,
            @Bind("instruction") String instruction,
            @Bind("definitionOfDone") String definitionOfDone,
            @Bind("updatedAt") Instant updatedAt);

    @SqlUpdate("""
            UPDATE directives
            SET status = :status,
                outcome_summary = :outcomeSummary,
                updated_at = :updatedAt,
                resolved_at = :resolvedAt
            WHERE mission_id = :missionId AND chat_id = :chatId AND status = 'active'
            """)
    int resolveActiveByMissionAndChatId(
            @Bind("missionId") String missionId,
            @Bind("chatId") long chatId,
            @Bind("status") String status,
            @Bind("outcomeSummary") String outcomeSummary,
            @Bind("updatedAt") Instant updatedAt,
            @Bind("resolvedAt") Instant resolvedAt);
}
