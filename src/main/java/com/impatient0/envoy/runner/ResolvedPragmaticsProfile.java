package com.impatient0.envoy.runner;

import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import java.util.List;

/**
 * Non-blocking Block 2 / runtime pragmatics view combining enabled per-chat curated stickers
 * enriched with cached global {@code visual_summary} descriptions, curated emoji register notes,
 * and curated reaction pragmatics triggers (ADR 0013 §2–§3, ADR 0015 §2–§3).
 */
public record ResolvedPragmaticsProfile(
        List<ResolvedSticker> stickers,
        List<CuratedEmojiEntry> emojis,
        List<CuratedReactionEntry> reactions,
        boolean reactionsCurated,
        String librarySlug) {

    public ResolvedPragmaticsProfile {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
        librarySlug = (librarySlug == null || librarySlug.isBlank()) ? null : librarySlug.strip();
    }

    public boolean isLibraryTemplate() {
        return librarySlug != null;
    }

    public boolean isEmpty() {
        return stickers.isEmpty() && emojis.isEmpty() && reactions.isEmpty();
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
