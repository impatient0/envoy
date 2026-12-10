package com.impatient0.envoy.eval;

import java.util.Locale;

/**
 * Isolated A/B dialog representation variants for {@link HistoricalReplayEvaluator} (ADR 0014 §3).
 * All non-baseline arms stay strictly behind {@code ReplayEvalCli} flags until promoted in Slice E2d.
 */
public enum PromptFormatVariant {

    /**
     * Exact production Block 1-4 assembly (with E2a parity fixes).
     */
    BASELINE("baseline"),

    /**
     * Hygiene & attribution baseline: strips em-dashes in Block 1/2, surfaces reaction chosen attribution,
     * enriches grounded Block 2 excerpt stickers, and renders mid-turn read_chat in compact enriched Block 3 lines.
     */
    V1_CLEAN("v1_clean"),

    /**
     * v1_clean plus structured tool-call shapes for owner turns inside Block 2 Verbatim style excerpts.
     */
    V2_B2_TOOL_EXCERPTS("v2_b2_tool_excerpts"),

    /**
     * v1_clean plus compact [delivered #id] markers in Turn k+1 &lt;new_messages&gt; replacing Turn k's echo.
     */
    V3_B3_COMPACT_ECHO("v3_b3_compact_echo"),

    /**
     * v1_clean plus cold-start Block 3 split into alternating USER and synthetic ASSISTANT+TOOL_RESULT turns.
     */
    V4_B3_MULTITURN_TOOLS("v4_b3_multiturn_tools");

    private final String id;

    PromptFormatVariant(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public boolean isCleanHygiene() {
        return this != BASELINE;
    }

    public boolean usesBlock2ToolExcerpts() {
        return this == V2_B2_TOOL_EXCERPTS;
    }

    public boolean usesBlock3CompactEcho() {
        return this == V3_B3_COMPACT_ECHO;
    }

    public boolean usesBlock3MultiTurnTools() {
        return this == V4_B3_MULTITURN_TOOLS;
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
                "Unknown --prompt-variant '" + raw + "' (expected baseline|v1_clean|v2_b2_tool_excerpts|v3_b3_compact_echo|v4_b3_multiturn_tools)");
    }
}
