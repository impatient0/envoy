package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleProfile;
import tools.jackson.databind.JsonNode;

public record SaveRequest(
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("curated") CuratedStyleProfile curated,
        @JsonProperty("metrics") StyleMetrics metrics,
        @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
        @JsonProperty("source_meta") JsonNode sourceMeta,
        @JsonProperty("curated_model") String curatedModel) {}
