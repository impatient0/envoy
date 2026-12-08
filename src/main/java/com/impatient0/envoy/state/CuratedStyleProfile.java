package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Validated, verbatim-reconstructed curated style payload serialized into
 * {@code chat_style_profiles.curated_json} (ADR 0012 §3.3).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedStyleProfile(
        @JsonProperty("pragmatic_notes") List<String> pragmaticNotes,
        @JsonProperty("excerpts") List<CuratedStyleExcerpt> excerpts,
        @JsonProperty("top_emojis") List<String> topEmojis,
        @JsonProperty("top_reactions") List<String> topReactions) {

    public CuratedStyleProfile {
        pragmaticNotes = pragmaticNotes == null ? List.of() : List.copyOf(pragmaticNotes);
        excerpts = excerpts == null ? List.of() : List.copyOf(excerpts);
        topEmojis = topEmojis == null ? List.of() : List.copyOf(topEmojis);
        topReactions = topReactions == null ? List.of() : List.copyOf(topReactions);
    }
}
