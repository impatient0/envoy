package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Validated per-chat curated sticker usage entry serialized into
 * {@code chat_pragmatics_profiles.stickers_json} (ADR 0013 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedStickerEntry(
        @JsonProperty("sticker_id") String stickerId,
        @JsonProperty("sticker_set_name") String stickerSetName,
        @JsonProperty("sticker_emoji") String stickerEmoji,
        @JsonProperty("animated") boolean animated,
        @JsonProperty("owner_send_count") int ownerSendCount,
        @JsonProperty("when_to_use") String whenToUse,
        @JsonProperty("tone") String tone,
        @JsonProperty("disabled") boolean disabled) {

    @JsonCreator
    static CuratedStickerEntry fromJson(
            @JsonProperty("sticker_id") String stickerId,
            @JsonProperty("sticker_set_name") String stickerSetName,
            @JsonProperty("sticker_emoji") String stickerEmoji,
            @JsonProperty("animated") Boolean animated,
            @JsonProperty("owner_send_count") Integer ownerSendCount,
            @JsonProperty("when_to_use") String whenToUse,
            @JsonProperty("tone") String tone,
            @JsonProperty("disabled") Boolean disabled) {
        return new CuratedStickerEntry(
                stickerId,
                stickerSetName,
                stickerEmoji,
                Boolean.TRUE.equals(animated),
                ownerSendCount == null ? 0 : ownerSendCount,
                whenToUse,
                tone,
                Boolean.TRUE.equals(disabled));
    }

    public CuratedStickerEntry withDisabled(boolean nextDisabled) {
        return new CuratedStickerEntry(
                stickerId,
                stickerSetName,
                stickerEmoji,
                animated,
                ownerSendCount,
                whenToUse,
                tone,
                nextDisabled);
    }
}
