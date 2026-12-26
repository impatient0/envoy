package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.EmojiHintUpdate;
import com.impatient0.envoy.runner.ReactionHintUpdate;
import com.impatient0.envoy.runner.StickerHintUpdate;
import java.util.List;

public record PragmaticsUpdateRequest(
        @JsonProperty("stickers") List<StickerHintUpdate> stickers,
        @JsonProperty("emojis") List<EmojiHintUpdate> emojis,
        @JsonProperty("reactions") List<ReactionHintUpdate> reactions,
        @JsonProperty("pinned") Boolean pinned) {}
