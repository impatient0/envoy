package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SessionEvictResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("evicted") boolean evicted) {}
