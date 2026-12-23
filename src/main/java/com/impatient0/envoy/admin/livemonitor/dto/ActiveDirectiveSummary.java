package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ActiveDirectiveSummary(
        @JsonProperty("directive_id") String directiveId,
        @JsonProperty("mission_id") String missionId,
        @JsonProperty("instruction") String instruction,
        @JsonProperty("definition_of_done") String definitionOfDone,
        @JsonProperty("one_shot") boolean oneShot,
        @JsonProperty("wrap_up_only") boolean wrapUpOnly,
        @JsonProperty("temporary_autonomy") boolean temporaryAutonomy,
        @JsonProperty("deadline_at") Instant deadlineAt,
        @JsonProperty("created_at") Instant createdAt) {}
