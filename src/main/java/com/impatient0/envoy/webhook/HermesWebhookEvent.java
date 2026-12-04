package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Typed outbound event payloads signed and delivered to Hermes {@code /webhooks/envoy} (ADR 0002 §3, ADR 0004 §4, §5).
 */
public sealed interface HermesWebhookEvent
        permits HermesWebhookEvent.EscalationEvent,
                HermesWebhookEvent.ShadowDraftEvent,
                HermesWebhookEvent.MissionCompletedEvent,
                HermesWebhookEvent.DirectiveResolvedEvent {

    String event();

    Instant timestamp();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MediaThumbnail(
            @JsonProperty("mime_type") String mimeType,
            @JsonProperty("base64") String base64) {

        public MediaThumbnail {
            Objects.requireNonNull(mimeType, "mimeType must not be null");
            Objects.requireNonNull(base64, "base64 must not be null");
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record EscalationEvent(
            @JsonProperty("event") String event,
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("mode") String mode,
            @JsonProperty("reason") String reason,
            @JsonProperty("summary") String summary,
            @JsonProperty("suggested_reply") String suggestedReply,
            @JsonProperty("unread_count") int unreadCount,
            @JsonProperty("autonomy_paused") boolean autonomyPaused,
            @JsonProperty("soft_stall_status") String softStallStatus,
            @JsonProperty("media_thumbnail") MediaThumbnail mediaThumbnail)
            implements HermesWebhookEvent {

        public EscalationEvent {
            event = (event == null || event.isBlank()) ? "escalation" : event;
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(mode, "mode must not be null");
            Objects.requireNonNull(reason, "reason must not be null");
            summary = summary == null ? "" : summary;
        }

        public static EscalationEvent of(
                Instant timestamp,
                long chatId,
                String displayName,
                String policyProfile,
                String mode,
                String reason,
                String summary,
                String suggestedReply,
                int unreadCount,
                boolean autonomyPaused,
                String softStallStatus,
                MediaThumbnail mediaThumbnail) {
            return new EscalationEvent(
                    "escalation",
                    timestamp,
                    chatId,
                    displayName,
                    policyProfile,
                    mode,
                    reason,
                    summary,
                    suggestedReply,
                    unreadCount,
                    autonomyPaused,
                    softStallStatus,
                    mediaThumbnail);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ShadowDraftEvent(
            @JsonProperty("event") String event,
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("draft_id") String draftId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("policy_profile") String policyProfile,
            @JsonProperty("bubbles") List<String> bubbles,
            @JsonProperty("notes") String notes,
            @JsonProperty("trigger_msg_id") Long triggerMsgId)
            implements HermesWebhookEvent {

        public ShadowDraftEvent {
            event = (event == null || event.isBlank()) ? "shadow_draft" : event;
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(draftId, "draftId must not be null");
            bubbles = bubbles == null ? List.of() : List.copyOf(bubbles);
        }

        public static ShadowDraftEvent of(
                Instant timestamp,
                String draftId,
                long chatId,
                String displayName,
                String policyProfile,
                List<String> bubbles,
                String notes,
                Long triggerMsgId) {
            return new ShadowDraftEvent(
                    "shadow_draft",
                    timestamp,
                    draftId,
                    chatId,
                    displayName,
                    policyProfile,
                    bubbles,
                    notes,
                    triggerMsgId);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MissionDirectiveResult(
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("status") String status,
            @JsonProperty("outcome_summary") String outcomeSummary,
            @JsonProperty("evidence_msg_id") Long evidenceMsgId,
            @JsonProperty("evidence_quote") String evidenceQuote,
            @JsonProperty("resolved_at") Instant resolvedAt) {

        public MissionDirectiveResult {
            Objects.requireNonNull(directiveId, "directiveId must not be null");
            Objects.requireNonNull(status, "status must not be null");
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MissionCompletedEvent(
            @JsonProperty("event") String event,
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("objective") String objective,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("outcome") String outcome,
            @JsonProperty("summary") String summary,
            @JsonProperty("deadline_at") Instant deadlineAt,
            @JsonProperty("completed_at") Instant completedAt,
            @JsonProperty("results") List<MissionDirectiveResult> results)
            implements HermesWebhookEvent {

        public MissionCompletedEvent {
            event = (event == null || event.isBlank()) ? "mission_completed" : event;
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(missionId, "missionId must not be null");
            Objects.requireNonNull(objective, "objective must not be null");
            Objects.requireNonNull(outcome, "outcome must not be null");
            summary = summary == null ? "" : summary;
            results = results == null ? List.of() : List.copyOf(results);
        }

        public static MissionCompletedEvent of(
                Instant timestamp,
                String missionId,
                String objective,
                String definitionOfDone,
                String outcome,
                String summary,
                Instant deadlineAt,
                Instant completedAt,
                List<MissionDirectiveResult> results) {
            return new MissionCompletedEvent(
                    "mission_completed",
                    timestamp,
                    missionId,
                    objective,
                    definitionOfDone,
                    outcome,
                    summary,
                    deadlineAt,
                    completedAt,
                    results);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DirectiveResolvedEvent(
            @JsonProperty("event") String event,
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("instruction") String instruction,
            @JsonProperty("definition_of_done") String definitionOfDone,
            @JsonProperty("status") String status,
            @JsonProperty("outcome_summary") String outcomeSummary,
            @JsonProperty("evidence_msg_id") Long evidenceMsgId,
            @JsonProperty("evidence_quote") String evidenceQuote,
            @JsonProperty("resolved_at") Instant resolvedAt)
            implements HermesWebhookEvent {

        public DirectiveResolvedEvent {
            event = (event == null || event.isBlank()) ? "directive_resolved" : event;
            Objects.requireNonNull(timestamp, "timestamp must not be null");
            Objects.requireNonNull(directiveId, "directiveId must not be null");
            Objects.requireNonNull(instruction, "instruction must not be null");
            Objects.requireNonNull(status, "status must not be null");
        }

        public static DirectiveResolvedEvent of(
                Instant timestamp,
                String directiveId,
                String missionId,
                long chatId,
                String displayName,
                String instruction,
                String definitionOfDone,
                String status,
                String outcomeSummary,
                Long evidenceMsgId,
                String evidenceQuote,
                Instant resolvedAt) {
            return new DirectiveResolvedEvent(
                    "directive_resolved",
                    timestamp,
                    directiveId,
                    missionId,
                    chatId,
                    displayName,
                    instruction,
                    definitionOfDone,
                    status,
                    outcomeSummary,
                    evidenceMsgId,
                    evidenceQuote,
                    resolvedAt);
        }
    }
}
