package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

public record StyleLibrarySummary(
        @JsonProperty("slug") String slug,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("curated_model") String curatedModel,
        @JsonProperty("note_count") int noteCount,
        @JsonProperty("excerpt_count") int excerptCount,
        @JsonProperty("sticker_count") int stickerCount,
        @JsonProperty("emoji_count") int emojiCount,
        @JsonProperty("reaction_count") int reactionCount,
        @JsonProperty("referencing_scopes") List<ScopeReference> referencingScopes,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt) {

    public StyleLibrarySummary {
        referencingScopes = referencingScopes == null ? List.of() : List.copyOf(referencingScopes);
    }
}
