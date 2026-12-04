package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Metadata-only media representation mirrored from {@code tg-cadence} {@code MediaMetadata}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MediaMetadata(
        @JsonProperty("duration_sec") Double durationSec,
        @JsonProperty("file_name") String fileName,
        @JsonProperty("mime_type") String mimeType,
        @JsonProperty("sticker_emoji") String stickerEmoji,
        @JsonProperty("size_bytes") Long sizeBytes) {}
