package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ForceWakeResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("dispatched") boolean dispatched,
        @JsonProperty("source") ForceWakeSource source,
        @JsonProperty("wake_id") Long wakeId,
        @JsonProperty("steering_hint_applied") boolean steeringHintApplied) {}
