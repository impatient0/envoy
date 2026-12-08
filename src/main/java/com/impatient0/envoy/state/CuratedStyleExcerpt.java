package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import java.util.List;

/**
 * Single curated and verbatim-reconstructed style excerpt persisted inside
 * {@code chat_style_profiles.curated_json} (ADR 0012 §3.3).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedStyleExcerpt(
        @JsonProperty("snippet_id") String snippetId,
        @JsonProperty("slot") String slot,
        @JsonProperty("why") String why,
        @JsonProperty("messages") List<StyleCandidateMessage> messages) {

    public CuratedStyleExcerpt {
        messages = messages == null ? List.of() : List.copyOf(messages);
    }
}
