package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ReactionHintUpdate(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("when_to_use") String whenToUse,
        @JsonProperty("disabled") Boolean disabled) {}
