package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Validated per-chat sticker, emoji, and reaction pragmatics bundle combining
 * {@code chat_pragmatics_profiles.stickers_json}, {@code emojis_json}, and {@code reactions_json}
 * (ADR 0013 §2, ADR 0015 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedPragmaticsProfile(
        @JsonProperty("stickers") List<CuratedStickerEntry> stickers,
        @JsonProperty("emojis") List<CuratedEmojiEntry> emojis,
        @JsonProperty("reactions") List<CuratedReactionEntry> reactions) {

    @JsonCreator
    public CuratedPragmaticsProfile {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
    }

    public CuratedPragmaticsProfile(
            List<CuratedStickerEntry> stickers,
            List<CuratedEmojiEntry> emojis) {
        this(stickers, emojis, List.of());
    }
}
