package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

/**
 * Persisted row in {@code sticker_visual_cache} storing a reusable cross-chat vision summary
 * keyed by connector-opaque {@code sticker_id} (ADR 0013 §2).
 */
public record StickerVisualEntry(
        String stickerId,
        String stickerSetName,
        String stickerEmoji,
        boolean animated,
        String visualSummary,
        String visionModel,
        Instant createdAt,
        Instant updatedAt) {

    @JdbiConstructor
    public StickerVisualEntry {}
}
