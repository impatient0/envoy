package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Emoji reaction aggregate on a mirrored message ({@code tg-cadence} {@code MessageReaction}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MessageReaction(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("count") int count,
        @JsonProperty("chosen") boolean chosen) {}
