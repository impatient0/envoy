package com.impatient0.envoy.eval;

import java.util.Locale;

/**
 * Prompt-format arms for {@link HistoricalReplayEvaluator} (ADR 0014 §6).
 * Following Slice E2d promotion, {@link #BASELINE} matches production Block 1-4 assembly
 * (hygiene, tool-call Block 2 excerpts, warm-turn compact delivered echoes, and bounded-tail
 * multi-turn cold-start history), while {@link #FLAT_COLD_START} disables cold-start multi-turn
 * splitting ({@code cold_start_multiturn_owner_turns = 0}) for future model A/B comparisons.
 */
public enum PromptFormatVariant {

    /**
     * Exact production Block 1-4 assembly using the policy's {@code defaults.cold_start_multiturn_owner_turns}.
     */
    BASELINE("baseline"),

    /**
     * Production Block 1-4 assembly with cold-start multi-turn splitting disabled ({@code N = 0}).
     */
    FLAT_COLD_START("flat_cold_start");

    private final String id;

    PromptFormatVariant(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public boolean usesFlatColdStart() {
        return this == FLAT_COLD_START;
    }

    public static PromptFormatVariant parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("prompt variant must not be blank");
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        for (PromptFormatVariant v : values()) {
            if (v.id.equals(normalized)) {
                return v;
            }
        }
        throw new IllegalArgumentException(
                "Unknown --prompt-variant '" + raw + "' (expected baseline|flat_cold_start)");
    }
}
