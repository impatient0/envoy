package com.impatient0.envoy.policy;

import java.util.Objects;

/**
 * Result of evaluating media metadata against a resolved policy prior to any download (ADR 0004 §2).
 */
public record MediaEvaluation(MediaAction action, MediaRoute route, String reason) {

    public MediaEvaluation {
        Objects.requireNonNull(action, "action must not be null");
        Objects.requireNonNull(route, "route must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
    }
}
