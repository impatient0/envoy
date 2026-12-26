package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mission.ContactControlService;
import com.impatient0.envoy.policy.PolicyOverrideService;

public record ContactDetailResponse(
        @JsonProperty("contact") ContactControlService.ContactSummary contact,
        @JsonProperty("provenance") PolicyOverrideService.ResolvedChatProvenance provenance,
        @JsonProperty("effective_honcho_peer_id") String effectiveHonchoPeerId,
        @JsonProperty("default_honcho_peer_id") String defaultHonchoPeerId) {}
