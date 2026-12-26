package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;

public record EmojiHintUpdate(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("meaning_and_register") String meaningAndRegister,
        @JsonProperty("disabled") Boolean disabled) {}
