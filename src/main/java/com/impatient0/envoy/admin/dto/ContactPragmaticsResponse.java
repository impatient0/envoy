package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.state.CuratedEmojiEntry;
import com.impatient0.envoy.state.CuratedReactionEntry;
import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactPragmaticsResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("available") boolean available,
        @JsonProperty("status") String status,
        @JsonProperty("stickers") List<PragmaticsStickerView> stickers,
        @JsonProperty("emojis") List<CuratedEmojiEntry> emojis,
        @JsonProperty("reactions") List<CuratedReactionEntry> reactions,
        @JsonProperty("source_sample_msgs") int sourceSampleMsgs,
        @JsonProperty("source_latest_msg_id") Long sourceLatestMsgId,
        @JsonProperty("curated_model") String curatedModel,
        @JsonProperty("curated_at") Instant curatedAt,
        @JsonProperty("pinned") boolean pinned,
        @JsonProperty("updated_at") Instant updatedAt) {}
