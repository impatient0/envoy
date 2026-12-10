package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Entity-grouped authentic owner sticker, recurring inline-emoji, and owner-chosen reaction usage
 * occurrences with surrounding context windows returned by {@code /mcp/ro}
 * {@code get_sticker_emoji_context} (Cadence Protocol {@code v1.8} §5, {@code v1.9}, ADR 0013 §1, ADR 0015 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StickerEmojiContextResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("sample_size_sticker_msgs") int sampleSizeStickerMsgs,
        @JsonProperty("sample_size_reaction_msgs") int sampleSizeReactionMsgs,
        @JsonProperty("latest_owner_msg_id") Long latestOwnerMsgId,
        @JsonProperty("stickers") List<StickerContextEntry> stickers,
        @JsonProperty("emojis") List<EmojiContextEntry> emojis,
        @JsonProperty("reactions") List<ReactionContextEntry> reactions) {

    public StickerEmojiContextResponse {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
        reactions = reactions == null ? List.of() : List.copyOf(reactions);
    }

    @JsonCreator
    static StickerEmojiContextResponse fromJson(
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("sample_size_sticker_msgs") Integer sampleSizeStickerMsgs,
            @JsonProperty("sample_size_reaction_msgs") Integer sampleSizeReactionMsgs,
            @JsonProperty("latest_owner_msg_id") Long latestOwnerMsgId,
            @JsonProperty("stickers") List<StickerContextEntry> stickers,
            @JsonProperty("emojis") List<EmojiContextEntry> emojis,
            @JsonProperty("reactions") List<ReactionContextEntry> reactions) {
        return new StickerEmojiContextResponse(
                chatId,
                sampleSizeStickerMsgs == null ? 0 : sampleSizeStickerMsgs,
                sampleSizeReactionMsgs == null ? 0 : sampleSizeReactionMsgs,
                latestOwnerMsgId,
                stickers,
                emojis,
                reactions);
    }

    public StickerEmojiContextResponse(
            long chatId,
            int sampleSizeStickerMsgs,
            Long latestOwnerMsgId,
            List<StickerContextEntry> stickers,
            List<EmojiContextEntry> emojis) {
        this(chatId, sampleSizeStickerMsgs, 0, latestOwnerMsgId, stickers, emojis, List.of());
    }

    public static StickerEmojiContextResponse empty(long chatId) {
        return new StickerEmojiContextResponse(chatId, 0, 0, null, List.of(), List.of(), List.of());
    }

    /**
     * Single owner sticker grouped by opaque connector-stable {@code sticker_id}.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StickerContextEntry(
            @JsonProperty("sticker_id") String stickerId,
            @JsonProperty("sticker_set_name") String stickerSetName,
            @JsonProperty("sticker_emoji") String stickerEmoji,
            @JsonProperty("animated") boolean animated,
            @JsonProperty("owner_send_count") int ownerSendCount,
            @JsonProperty("sample_msg_id") Long sampleMsgId,
            @JsonProperty("samples") List<ContextWindow> samples) {

        public StickerContextEntry {
            samples = samples == null ? List.of() : List.copyOf(samples);
        }
    }

    /**
     * Single recurring inline owner emoji with surrounding usage context windows.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EmojiContextEntry(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("owner_send_count") int ownerSendCount,
            @JsonProperty("samples") List<ContextWindow> samples) {

        public EmojiContextEntry {
            samples = samples == null ? List.of() : List.copyOf(samples);
        }
    }

    /**
     * Single owner-chosen reaction emoji with surrounding usage context windows (Cadence Protocol {@code v1.9}).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReactionContextEntry(
            @JsonProperty("emoji") String emoji,
            @JsonProperty("owner_reaction_count") int ownerReactionCount,
            @JsonProperty("samples") List<ContextWindow> samples) {

        public ReactionContextEntry {
            samples = samples == null ? List.of() : List.copyOf(samples);
        }
    }

    /**
     * Ordered sequence of preceding context messages ending in the target owner occurrence.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ContextWindow(
            @JsonProperty("messages") List<StyleCandidateMessage> messages) {

        public ContextWindow {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }
}
