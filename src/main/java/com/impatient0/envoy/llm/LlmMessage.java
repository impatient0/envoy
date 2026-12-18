package com.impatient0.envoy.llm;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Single conversation message in Block 3 (append-only Tier 1 history) or Block 4 (volatile uncached suffix).
 */
public record LlmMessage(
        Role role,
        List<LlmContentPart> parts,
        boolean cacheBreakpoint,
        String reasoningContent,
        List<Map<String, Object>> reasoningDetails) {

    public enum Role {
        USER,
        ASSISTANT,
        TOOL_RESULT
    }

    public LlmMessage {
        Objects.requireNonNull(role, "role must not be null");
        parts = List.copyOf(Objects.requireNonNull(parts, "parts must not be null"));
        reasoningDetails = reasoningDetails == null ? List.of() : List.copyOf(reasoningDetails);
    }

    public static LlmMessage userText(String text) {
        return new LlmMessage(Role.USER, List.of(new LlmContentPart.TextPart(text)), false, null, List.of());
    }

    public static LlmMessage assistantText(String text) {
        return new LlmMessage(Role.ASSISTANT, List.of(new LlmContentPart.TextPart(text)), false, null, List.of());
    }

    public LlmMessage withCacheBreakpoint(boolean breakpoint) {
        return new LlmMessage(role, parts, breakpoint, reasoningContent, reasoningDetails);
    }
}
