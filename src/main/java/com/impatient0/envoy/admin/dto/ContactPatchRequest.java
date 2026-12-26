package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record ContactPatchRequest(
        @JsonProperty("tags") List<String> tags,
        @JsonProperty("external_peer_id") String externalPeerId,
        @JsonProperty("clear_external_peer_id") Boolean clearExternalPeerId,
        @JsonProperty("mode_override") String modeOverride,
        @JsonProperty("clear_mode_override") Boolean clearModeOverride) {}
