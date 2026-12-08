package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Deterministic numeric summary of authentic owner style habits
 * ({@code tg-cadence} {@code StyleMetrics}, Cadence Protocol {@code v1.7}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StyleMetrics(
        @JsonProperty("mean_bubbles") double meanBubbles,
        @JsonProperty("median_bubble_chars") double medianBubbleChars,
        @JsonProperty("lowercase_frac") double lowercaseFrac,
        @JsonProperty("trailing_period_frac") double trailingPeriodFrac,
        @JsonProperty("emoji_rate") double emojiRate,
        @JsonProperty("sticker_share") double stickerShare,
        @JsonProperty("reaction_rate") double reactionRate) {}
