package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;

public record StickerHintUpdate(
        @JsonProperty("sticker_id") String stickerId,
        @JsonProperty("when_to_use") String whenToUse,
        @JsonProperty("tone") String tone,
        @JsonProperty("disabled") Boolean disabled) {}
