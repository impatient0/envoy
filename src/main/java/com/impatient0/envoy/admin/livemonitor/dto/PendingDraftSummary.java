package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PendingDraftSummary(
        @JsonProperty("draft_id") String draftId,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("bubbles") List<String> bubbles,
        @JsonProperty("notes") String notes,
        @JsonProperty("trigger_msg_id") Long triggerMsgId,
        @JsonProperty("created_at") Instant createdAt) {}
