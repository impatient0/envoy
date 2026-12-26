package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.state.CuratedPragmaticsProfile;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.util.List;
import tools.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ExtractionPreview(
        @JsonProperty("curated") CuratedStyleProfile curated,
        @JsonProperty("metrics") StyleMetrics metrics,
        @JsonProperty("pragmatics") CuratedPragmaticsProfile pragmatics,
        @JsonProperty("source_meta") JsonNode sourceMeta,
        @JsonProperty("curated_model") String curatedModel,
        @JsonProperty("redactions") List<RedactionHighlight> redactions,
        @JsonProperty("warnings") List<String> warnings) {

    public ExtractionPreview {
        redactions = redactions == null ? List.of() : List.copyOf(redactions);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
