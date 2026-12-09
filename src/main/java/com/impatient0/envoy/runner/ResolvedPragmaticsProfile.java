package com.impatient0.envoy.runner;

import com.impatient0.envoy.state.CuratedEmojiEntry;
import java.util.List;

/**
 * Non-blocking Block 2 / runtime pragmatics view combining enabled per-chat curated stickers
 * enriched with cached global {@code visual_summary} descriptions and curated emoji register
 * notes (ADR 0013 §2–§3).
 */
public record ResolvedPragmaticsProfile(
        List<ResolvedSticker> stickers,
        List<CuratedEmojiEntry> emojis) {

    public ResolvedPragmaticsProfile {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
    }

    public boolean isEmpty() {
        return stickers.isEmpty() && emojis.isEmpty();
    }

    /**
     * Single enabled curated sticker enriched with its cached global visual description (if available).
     */
    public record ResolvedSticker(
            String stickerId,
            String stickerSetName,
            String stickerEmoji,
            boolean animated,
            int ownerSendCount,
            String visualSummary,
            String whenToUse,
            String tone) {}
}
