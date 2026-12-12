package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Validated per-chat curated owner reaction pragmatics entry serialized into
 * {@code chat_pragmatics_profiles.reactions_json} (ADR 0015 §2, §4).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedReactionEntry(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("owner_reaction_count") int ownerReactionCount,
        @JsonProperty("when_to_use") String whenToUse,
        @JsonProperty("disabled") boolean disabled) {

    @JsonCreator
    static CuratedReactionEntry fromJson(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("owner_reaction_count") int ownerReactionCount,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("disabled") Boolean disabled) {
        return new CuratedReactionEntry(
                emoji, ownerReactionCount, whenToUse, Boolean.TRUE.equals(disabled));
    }

    public CuratedReactionEntry withDisabled(boolean nextDisabled) {
        return new CuratedReactionEntry(emoji, ownerReactionCount, whenToUse, nextDisabled);
    }
}
