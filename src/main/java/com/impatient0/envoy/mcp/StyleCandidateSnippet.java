package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Gap-bounded multi-turn conversation snippet for style grounding
 * ({@code tg-cadence} {@code StyleCandidateSnippet}, Cadence Protocol {@code v1.7}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleCandidateSnippet(
        @JsonProperty("snippet_id") String snippetId,
        @JsonProperty("kind") String kind,
        @JsonProperty("messages") List<StyleCandidateMessage> messages) {

    public StyleCandidateSnippet {
        messages = messages == null ? List.of() : List.copyOf(messages);
    }
}
