package com.impatient0.envoy.media;

import java.util.Objects;

/**
 * Narrow runner-facing SPI for inbound turn media processing (ADR 0004 §2).
 */
@FunctionalInterface
public interface TurnMediaProcessor {

    InboundMediaPipeline.TurnMediaPlan processTurnMedia(InboundMediaPipeline.TurnMediaInput input)
            throws InterruptedException;

    static TurnMediaProcessor noop() {
        return input -> {
            Objects.requireNonNull(input, "input must not be null");
            return InboundMediaPipeline.TurnMediaPlan.empty();
        };
    }
}
