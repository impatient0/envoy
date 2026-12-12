package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record GlobalLiveSummary(
        @JsonProperty("timestamp") Instant timestamp,
        @JsonProperty("active_chats") List<ActiveChatSummary> activeChats,
        @JsonProperty("pending_wakes") List<PendingWakeSummary> pendingWakes,
        @JsonProperty("pending_drafts") List<PendingDraftSummary> pendingDrafts) {}
