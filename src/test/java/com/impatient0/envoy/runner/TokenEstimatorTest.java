package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TokenEstimatorTest {

    @Test
    void returnsZeroForNullOrEmptyAndEstimatesScriptSpecificRates() {
        assertThat(TokenEstimator.estimateTokens(null)).isZero();
        assertThat(TokenEstimator.estimateTokens("")).isZero();

        // Pure ASCII letters/digits/spaces (~0.25 tok/char)
        String ascii = "abcd ".repeat(20); // 100 chars -> 25 tokens
        assertThat(TokenEstimator.estimateTokens(ascii)).isEqualTo(25);

        // Pure Cyrillic (~0.50 tok/char)
        String cyrillic = "Привет".repeat(10); // 60 chars -> 30 tokens
        assertThat(TokenEstimator.estimateTokens(cyrillic)).isEqualTo(30);

        // Punctuation/brackets/newlines (~0.50 tok/char)
        String punct = "{}[]\n!".repeat(4); // 24 chars -> 12 tokens
        assertThat(TokenEstimator.estimateTokens(punct)).isEqualTo(12);

        // CJK & Emoji (~1.0 tok/codepoint)
        assertThat(TokenEstimator.estimateTokens("你好世界")).isEqualTo(4);
        assertThat(TokenEstimator.estimateTokens("안녕하세요")).isEqualTo(5);
        assertThat(TokenEstimator.estimateTokens("😀🔥🚀")).isEqualTo(3);

        // Mixed Russian + ASCII + Emoji:
        // "Привет" (6 * 0.5 = 3.0) + " " (0.25) + "world" (5 * 0.25 = 1.25) + "!" (0.5) + "😀" (1.0) = 6.0 tokens
        assertThat(TokenEstimator.estimateTokens("Привет world!😀")).isEqualTo(6);
    }
}
