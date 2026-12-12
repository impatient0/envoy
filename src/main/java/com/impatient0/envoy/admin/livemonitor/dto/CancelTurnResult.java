package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record CancelTurnResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("cancelled_burst") boolean cancelledBurst,
        @JsonProperty("cancelled_wakes") int cancelledWakes,
        @JsonProperty("cancelled_in_flight_turn") boolean cancelledInFlightTurn,
        @JsonProperty("cancelled_outbound_job") boolean cancelledOutboundJob,
        @JsonProperty("outbound_cancel_error") String outboundCancelError) {}
