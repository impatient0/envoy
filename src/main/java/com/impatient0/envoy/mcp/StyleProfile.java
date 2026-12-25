package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Per-dialog authentic owner style profile ({@code tg-cadence} {@code StyleProfile},
 * Cadence Protocol {@code v1.7}, ADR 0012 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleProfile(
        @JsonProperty("sample_size_turns") int sampleSizeTurns,
        @JsonProperty("latest_owner_msg_id") Long latestOwnerMsgId,
        @JsonProperty("top_emojis") List<String> topEmojis,
        @JsonProperty("top_reactions") List<String> topReactions,
        @JsonProperty("metrics") StyleMetrics metrics,
        @JsonProperty("candidates") List<StyleCandidateSnippet> candidates) {

    public StyleProfile {
        topEmojis = topEmojis == null ? List.of() : List.copyOf(topEmojis);
        topReactions = topReactions == null ? List.of() : List.copyOf(topReactions);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    public static StyleProfile empty() {
        return new StyleProfile(0, null, List.of(), List.of(), null, List.of());
    }
}
