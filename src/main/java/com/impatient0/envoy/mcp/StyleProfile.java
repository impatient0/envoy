package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Per-dialog authentic owner style profile ({@code tg-cadence} {@code StyleProfile}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleProfile(
        @JsonProperty("sample_size_turns") int sampleSizeTurns,
        @JsonProperty("descriptors") List<String> descriptors,
        @JsonProperty("top_emojis") List<String> topEmojis,
        @JsonProperty("top_reactions") List<String> topReactions,
        @JsonProperty("sample_turns") List<StyleSampleTurn> sampleTurns) {

    public StyleProfile {
        descriptors = descriptors == null ? List.of() : List.copyOf(descriptors);
        topEmojis = topEmojis == null ? List.of() : List.copyOf(topEmojis);
        topReactions = topReactions == null ? List.of() : List.copyOf(topReactions);
        sampleTurns = sampleTurns == null ? List.of() : List.copyOf(sampleTurns);
    }
}
