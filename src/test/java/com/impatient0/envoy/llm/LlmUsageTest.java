package com.impatient0.envoy.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class LlmUsageTest {

    @Test
    void zeroAndFiveArgConstructorDefaultCostUsdToNullAndReasoningTokensToZero() {
        assertThat(LlmUsage.ZERO.inputTokens()).isZero();
        assertThat(LlmUsage.ZERO.outputTokens()).isZero();
        assertThat(LlmUsage.ZERO.cacheCreationInputTokens()).isZero();
        assertThat(LlmUsage.ZERO.cacheReadInputTokens()).isZero();
        assertThat(LlmUsage.ZERO.costRub()).isNull();
        assertThat(LlmUsage.ZERO.costUsd()).isNull();
        assertThat(LlmUsage.ZERO.reasoningTokens()).isZero();

        LlmUsage fiveArg = new LlmUsage(100, 20, 50, 30, 0.75);
        assertThat(fiveArg.inputTokens()).isEqualTo(100);
        assertThat(fiveArg.outputTokens()).isEqualTo(20);
        assertThat(fiveArg.cacheCreationInputTokens()).isEqualTo(50);
        assertThat(fiveArg.cacheReadInputTokens()).isEqualTo(30);
        assertThat(fiveArg.costRub()).isEqualTo(0.75);
        assertThat(fiveArg.costUsd()).isNull();
        assertThat(fiveArg.reasoningTokens()).isZero();
    }

    @Test
    void plusAggregatesTokensReasoningTokensAndNullableCostsSafely() {
        LlmUsage a = new LlmUsage(100, 40, 20, 80, null, 0.0015, 12);
        LlmUsage b = new LlmUsage(50, 25, 0, 120, 0.30, 0.0025, 8);
        LlmUsage c = new LlmUsage(10, 5, 0, 0, null, null, 0);

        assertThat(a.plus(null)).isEqualTo(a);
        assertThat(c.plus(LlmUsage.ZERO).costRub()).isNull();
        assertThat(c.plus(LlmUsage.ZERO).costUsd()).isNull();

        LlmUsage ab = a.plus(b);
        assertThat(ab.inputTokens()).isEqualTo(150);
        assertThat(ab.outputTokens()).isEqualTo(65);
        assertThat(ab.cacheCreationInputTokens()).isEqualTo(20);
        assertThat(ab.cacheReadInputTokens()).isEqualTo(200);
        assertThat(ab.costRub()).isCloseTo(0.30, within(1e-9));
        assertThat(ab.costUsd()).isCloseTo(0.0040, within(1e-9));
        assertThat(ab.reasoningTokens()).isEqualTo(20);

        LlmUsage ac = a.plus(c);
        assertThat(ac.costRub()).isNull();
        assertThat(ac.costUsd()).isCloseTo(0.0015, within(1e-9));
        assertThat(ac.reasoningTokens()).isEqualTo(12);

        assertThat(LlmUsage.ZERO.totalInputTokens()).isZero();
        assertThat(a.totalInputTokens()).isEqualTo(200);
        assertThat(ab.totalInputTokens()).isEqualTo(370);
        assertThat(LlmUsage.totalInputTokens(150L, 20L, 200L)).isEqualTo(370L);
    }
}
