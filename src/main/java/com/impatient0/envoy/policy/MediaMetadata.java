package com.impatient0.envoy.policy;

/**
 * Metadata-only media descriptor matching {@code tg-cadence} {@code MediaMetadata} (ADR 0004 §2).
 */
public record MediaMetadata(
        String mediaType,
        Double durationSec,
        Long sizeBytes,
        String mimeType,
        String fileName,
        String stickerEmoji) {

    public static MediaMetadata of(
            String mediaType, Double durationSec, Long sizeBytes, String mimeType, String fileName) {
        return new MediaMetadata(mediaType, durationSec, sizeBytes, mimeType, fileName, null);
    }
}
