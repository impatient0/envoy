package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Decouples {@link DialogTurnRunner} from {@code com.impatient0.envoy.mission} when recording
 * validated standing-directive outcomes (ADR 0004 §5).
 */
@FunctionalInterface
public interface DirectiveOutcomeRecorder {

    Result recordOutcome(
            String directiveId,
            String status,
            String summary,
            Long evidenceMsgId,
            String evidenceQuote);

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(
            @JsonProperty("directive_id") String directiveId,
            @JsonProperty("mission_id") String missionId,
            @JsonProperty("status") String status,
            @JsonProperty("mission_status") String missionStatus,
            @JsonProperty("mission_completed") boolean missionCompleted) {}
}
