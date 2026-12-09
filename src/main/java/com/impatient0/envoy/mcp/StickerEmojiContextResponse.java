package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Entity-grouped authentic owner sticker and recurring inline-emoji usage occurrences with
 * surrounding context windows returned by {@code /mcp/ro} {@code get_sticker_emoji_context}
 * (Cadence Protocol {@code v1.8} §5, ADR 0013 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StickerEmojiContextResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("sample_size_sticker_msgs") int sampleSizeStickerMsgs,
        @JsonProperty("latest_owner_msg_id") Long latestOwnerMsgId,
        @JsonProperty("stickers") List<StickerContextEntry> stickers,
        @JsonProperty("emojis") List<EmojiContextEntry> emojis) {

    public StickerEmojiContextResponse {
        stickers = stickers == null ? List.of() : List.copyOf(stickers);
        emojis = emojis == null ? List.of() : List.copyOf(emojis);
    }

    public static StickerEmojiContextResponse empty(long chatId) {
        return new StickerEmojiContextResponse(chatId, 0, null, List.of(), List.of());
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
