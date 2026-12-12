package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SendHumanMessageResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("origin") String origin,
        @JsonProperty("cancelled_jobs") int cancelledJobs,
        @JsonProperty("cancelled_burst") boolean cancelledBurst,
        @JsonProperty("cancelled_wakes") int cancelledWakes,
        @JsonProperty("auto_unpaused") boolean autoUnpaused) {}
