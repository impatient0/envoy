package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record DeleteResult(
        @JsonProperty("slug") String slug,
        @JsonProperty("cleared_override_count") int clearedOverrideCount,
        @JsonProperty("remaining_yaml_references") List<ScopeReference> remainingYamlReferences) {

    public DeleteResult {
        remainingYamlReferences =
                remainingYamlReferences == null ? List.of() : List.copyOf(remainingYamlReferences);
    }
}
