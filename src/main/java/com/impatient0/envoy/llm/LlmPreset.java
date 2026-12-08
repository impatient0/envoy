package com.impatient0.envoy.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Supported LLM upstream wire presets across three protocols: OpenAI Chat Completions,
 * Anthropic Messages, and native Google Gemini {@code generateContent} (ADR 0002, ADR 0003).
 */
public enum LlmPreset {
    OPENROUTER("openrouter", Protocol.OPENAI_COMPLETIONS),
    ANTHROPIC("anthropic", Protocol.ANTHROPIC_MESSAGES),
    GOOGLE("google", Protocol.GOOGLE_GEMINI),
    MOONSHOT("moonshot", Protocol.OPENAI_COMPLETIONS),
    AITUNNEL("aitunnel", Protocol.OPENAI_COMPLETIONS);

    public enum Protocol {
        OPENAI_COMPLETIONS,
        ANTHROPIC_MESSAGES,
        GOOGLE_GEMINI
    }

    private final String configValue;
    private final Protocol protocol;

    LlmPreset(String configValue, Protocol protocol) {
        this.configValue = configValue;
        this.protocol = protocol;
    }

    @JsonValue
    public String configValue() {
        return configValue;
    }

    public Protocol protocol() {
        return protocol;
    }

    public boolean supportsExplicitCacheControl() {
        return this == OPENROUTER || this == ANTHROPIC || this == AITUNNEL;
    }

    @JsonCreator
    public static LlmPreset fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("LLM preset must not be blank");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (LlmPreset preset : values()) {
            if (preset.configValue.equals(normalized)) {
                return preset;
            }
        }
        throw new IllegalArgumentException("Unknown LLM preset: '" + raw + "'");
    }
}
