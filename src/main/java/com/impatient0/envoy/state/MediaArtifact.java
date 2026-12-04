package com.impatient0.envoy.state;

import java.time.Instant;

public record MediaArtifact(
        long chatId,
        long msgId,
        String mediaType,
        String mimeType,
        Long sizeBytes,
        Double durationSec,
        String transcript,
        String toneNote,
        String summaryText,
        String extractedText,
        String provider,
        Instant createdAt,
        Instant updatedAt) {}
