package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.LastPromptSnapshotStore.LastPromptSnapshot;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactPromptResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("available") boolean available,
        @JsonProperty("snapshot") LastPromptSnapshot snapshot) {}
