package com.impatient0.envoy.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.ReasoningEffort;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class LlmRequestTest {

    @Test
    void canonicalConstructorAllowsNullRequestTimeout() {
        LlmRequest request = new LlmRequest(
                42L,
                "tg-chat-42",
                "moonshotai/kimi-k3.1-pro",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("rules", true)),
                List.of(LlmMessage.userText("hi")),
                512,
                null);

        assertThat(request.requestTimeout()).isNull();
        assertThat(request.isCachingEnabled()).isTrue();
    }

    @Test
    void nullCacheTtlExplicitlyDisablesCachingForOneShotCalls() {
        LlmRequest request = new LlmRequest(
                42L,
                "pacing-42",
                "google:gemini-4-hydrogen",
                null,
                ReasoningEffort.NONE,
                List.of(),
                List.of(new PromptBlock("classifier rules", false)),
                List.of(LlmMessage.userText("hi")),
                48,
                null);

        assertThat(request.cacheTtl()).isNull();
        assertThat(request.isCachingEnabled()).isFalse();
    }

    @Test
    void tenArgConstructorRetainsPositiveRequestTimeoutAndRejectsZeroOrNegative() {
        LlmRequest request = new LlmRequest(
                42L,
                "tg-chat-42",
                "moonshotai/kimi-k3.1-pro",
                CacheTtl.FIVE_MINUTES,
                ReasoningEffort.NONE,
                List.of(),
                List.of(),
                List.of(LlmMessage.userText("hi")),
                256,
                Duration.ofSeconds(20));

        assertThat(request.requestTimeout()).isEqualTo(Duration.ofSeconds(20));

        assertThatThrownBy(() -> new LlmRequest(
                        42L,
                        "tg-chat-42",
                        "moonshotai/kimi-k3.1-pro",
                        CacheTtl.FIVE_MINUTES,
                        ReasoningEffort.NONE,
                        List.of(),
                        List.of(),
                        List.of(LlmMessage.userText("hi")),
                        256,
                        Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestTimeout");

        assertThatThrownBy(() -> new LlmRequest(
                        42L,
                        "tg-chat-42",
                        "moonshotai/kimi-k3.1-pro",
                        CacheTtl.FIVE_MINUTES,
                        ReasoningEffort.NONE,
                        List.of(),
                        List.of(),
                        List.of(LlmMessage.userText("hi")),
                        256,
                        Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestTimeout");
    }
}
