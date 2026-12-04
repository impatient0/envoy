package com.impatient0.envoy.policy;

/**
 * Downstream preprocessing route chosen by the metadata-only media gate (ADR 0004 §2).
 */
public enum MediaRoute {
    NONE,
    STATIC_IMAGE_VISION,
    STICKER_EMOJI_ONLY,
    AUDIO_STT,
    VIDEO_KEYFRAMES,
    DOCUMENT_TEXT,
    ESCALATION_THUMBNAIL
}
