package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ComposeHoldResult(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("active") boolean active,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("ttl_sec") long ttlSec,
        @JsonProperty("cancelled_in_flight_turn") boolean cancelledInFlightTurn) {}
