package com.impatient0.envoy.runner;

import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
     * Extracts the stripped, non-blank grounded {@code sticker_id} set from a resolved pragmatics
     * profile (ADR 0013 §3, ADR 0014 §2).
     */
    public static Set<String> extractGroundedStickerIds(ResolvedPragmaticsProfile pragmatics) {
        if (pragmatics == null || pragmatics.stickers().isEmpty()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ResolvedSticker sticker : pragmatics.stickers()) {
            if (sticker != null && sticker.stickerId() != null && !sticker.stickerId().isBlank()) {
                ids.add(sticker.stickerId().strip());
            }
        }
        return ids.isEmpty() ? Set.of() : Collections.unmodifiableSet(ids);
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
