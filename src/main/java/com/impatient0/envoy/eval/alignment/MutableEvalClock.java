package com.impatient0.envoy.eval.alignment;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * Mutable synthetic {@link Clock} for zero-sleep closed-loop alignment trials (ADR 0023 §1).
 */
public final class MutableEvalClock extends Clock {

    private final ZoneId zone;
    private volatile Instant current;

    public MutableEvalClock(Instant initial, ZoneId zone) {
        this.current = Objects.requireNonNull(initial, "initial instant must not be null");
        this.zone = Objects.requireNonNullElse(zone, ZoneOffset.UTC);
    }

    public void set(Instant next) {
        this.current = Objects.requireNonNull(next, "next instant must not be null");
    }

    public Instant advanceSeconds(long seconds) {
        if (seconds < 0) {
            throw new IllegalArgumentException("seconds must be >= 0");
        }
        Instant next = this.current.plusSeconds(seconds);
        this.current = next;
        return next;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId targetZone) {
        return new MutableEvalClock(current, targetZone);
    }

    @Override
    public Instant instant() {
        return current;
    }
}
