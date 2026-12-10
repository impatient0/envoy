package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Validated per-chat curated owner reaction pragmatics entry serialized into
 * {@code chat_pragmatics_profiles.reactions_json} (ADR 0015 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedReactionEntry(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("owner_reaction_count") int ownerReactionCount,
        @JsonProperty("when_to_use") String whenToUse) {}
