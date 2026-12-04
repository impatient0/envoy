package com.impatient0.envoy.media;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded subprocess SPI for extracting audio tracks (from {@code video_note}/{@code video}) and
 * resized JPEG keyframes (from {@code video}/{@code gif}) (ADR 0004 §2).
 */
public interface VideoMediaProcessor {

    Optional<ExtractedAudio> extractAudio(byte[] mediaBytes, String inputExt) throws InterruptedException;

    List<byte[]> extractKeyframes(byte[] mediaBytes, String inputExt, Double durationSec)
            throws InterruptedException;

    record ExtractedAudio(byte[] bytes, String format, String mimeType) {
        public ExtractedAudio {
            Objects.requireNonNull(bytes, "bytes must not be null");
            if (format == null || format.isBlank()) {
                throw new IllegalArgumentException("format must not be blank");
            }
            if (mimeType == null || mimeType.isBlank()) {
                throw new IllegalArgumentException("mimeType must not be blank");
            }
        }
    }

    final class MediaProcessingException extends RuntimeException {
        public MediaProcessingException(String message) {
            super(message);
        }

        public MediaProcessingException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
