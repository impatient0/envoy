package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ClearTakeoverBlackoutResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("cleared") boolean cleared,
        @JsonProperty("reclamped_wakes") int reclampedWakes) {}
