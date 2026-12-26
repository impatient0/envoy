package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PragmaticsStickerView(
        @JsonProperty("sticker_id") String stickerId,
        @JsonProperty("sticker_set_name") String stickerSetName,
        @JsonProperty("sticker_emoji") String stickerEmoji,
        @JsonProperty("animated") boolean animated,
        @JsonProperty("owner_send_count") int ownerSendCount,
        @JsonProperty("visual_summary") String visualSummary,
        @JsonProperty("when_to_use") String whenToUse,
        @JsonProperty("tone") String tone,
        @JsonProperty("disabled") boolean disabled) {}
