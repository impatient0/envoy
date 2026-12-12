package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PendingWakeSummary(
        @JsonProperty("id") Long id,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("reason") String reason,
        @JsonProperty("urgency") String urgency,
        @JsonProperty("wake_at") Instant wakeAt,
        @JsonProperty("raw_wake_at") Instant rawWakeAt,
        @JsonProperty("quiet_hours_clamped") boolean quietHoursClamped,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("clamp_reason") WakeClampReason clampReason) {}
