package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Validated per-chat sticker and emoji pragmatics bundle combining
 * {@code chat_pragmatics_profiles.stickers_json} and {@code emojis_json} (ADR 0013 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedPragmaticsProfile(
        @JsonProperty("stickers") List<CuratedStickerEntry> stickers,
        @JsonProperty("emojis") List<CuratedEmojiEntry> emojis) {

    public CuratedPragmaticsProfile {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
    }
}
