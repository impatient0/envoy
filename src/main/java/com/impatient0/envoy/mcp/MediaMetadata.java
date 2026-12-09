package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Metadata-only media representation mirrored from {@code tg-cadence} {@code MediaMetadata}
 * (extended in Cadence Protocol {@code v1.8} with opaque stable sticker metadata, ADR 0013 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MediaMetadata(
        @JsonProperty("duration_sec") Double durationSec,
        @JsonProperty("file_name") String fileName,
        @JsonProperty("mime_type") String mimeType,
        @JsonProperty("sticker_emoji") String stickerEmoji,
        @JsonProperty("size_bytes") Long sizeBytes,
        @JsonProperty("sticker_id") String stickerId,
        @JsonProperty("sticker_set_name") String stickerSetName,
        @JsonProperty("sticker_animated") Boolean stickerAnimated) {

    public MediaMetadata(
            Double durationSec,
            String fileName,
            String mimeType,
            String stickerEmoji,
            Long sizeBytes) {
        this(durationSec, fileName, mimeType, stickerEmoji, sizeBytes, null, null, null);
    }
}
