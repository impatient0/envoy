package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleProfile;
import tools.jackson.databind.JsonNode;

public record ValidatedSavePayload(
        String name,
        String description,
        CuratedStyleProfile curated,
        StyleMetrics metrics,
        CuratedPragmaticsProfile pragmatics,
        JsonNode sourceMeta,
        String curatedModel) {}
