package com.impatient0.envoy.llm;

import java.util.Objects;

/**
 * Ordered system prompt block (Block 1 global static prefix or Block 2 session-pinned per-chat prefix).
 */
public record PromptBlock(String text, boolean cacheable) {

    public PromptBlock {
        Objects.requireNonNull(text, "text must not be null");
    }
}
