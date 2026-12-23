package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.llm.LlmContentPart;
import com.impatient0.envoy.llm.LlmMessage;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.PolicyLoader;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.PolicyResolver;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CacheSessionTest {

    @Test
    void estimatesMultimodalImageAndAudioMessagesSafelyWithoutBase64Explosion() {
        CacheSession.SessionFingerprint fingerprint = new CacheSession.SessionFingerprint(
                "friend",
                PolicyMode.AUTONOMOUS.yamlValue(),
                "google/gemini-3-flash",
                "personal",
                CacheTtl.FIVE_MINUTES.yamlValue(),
                "curator",
                List.of(),
                List.of());

        CacheSession session = RunnerFixtures.cacheSession(
                101L,
                "s-101",
                "tg-chat-101",
                fingerprint,
                null,
                "Block 1",
                "Block 2",
                1L,
                1L,
                1700000000L,
                Map.of(),
                List.of(),
                Instant.now());
        int baseline = session.estimatedTokens();

        String largeBase64 = "A".repeat(400_000);
        session.appendHistoryMessage(new LlmMessage(
                LlmMessage.Role.USER,
                List.of(
                        new LlmContentPart.TextPart("photo"),
                        new LlmContentPart.ImagePart("image/jpeg", largeBase64)),
                true,
                null, List.of()));
        int afterImage = session.estimatedTokens();
        assertThat(afterImage - baseline).isBetween(1200, 1220);

        session.appendHistoryMessage(new LlmMessage(
                LlmMessage.Role.USER,
                List.of(new LlmContentPart.AudioPart("ogg", largeBase64)),
                false,
                null, List.of()));
        int afterAudio = session.estimatedTokens();
        assertThat(afterAudio - afterImage).isBetween(256, 8200);
        // Appended messages must never retain stale cache breakpoints.
        assertThat(session.appendOnlyHistory()).allMatch(m -> !m.cacheBreakpoint());
    }

    @Test
    void latchesTurn1RealApiBaselineAndExpiresOnlyAfterDynamicContextBudgetIsExceeded() {
        CacheSession.SessionFingerprint fingerprint = new CacheSession.SessionFingerprint(
                "friend",
                PolicyMode.AUTONOMOUS.yamlValue(),
                "google/gemini-3-flash",
                "personal",
                CacheTtl.FIVE_MINUTES.yamlValue(),
                "curator",
                List.of(),
                List.of());

        Instant created = Instant.parse("2026-11-28T10:00:00Z");
        CacheSession session = RunnerFixtures.cacheSession(
                202L,
                "s-202",
                "tg-chat-202",
                fingerprint,
                null,
                "Block 1",
                "Block 2",
                1L,
                1L,
                1700000000L,
                Map.of(),
                List.of(LlmMessage.userText("Привет! ".repeat(50))),
                created);

        int initialEstimate = session.estimatedTokens();
        assertThat(session.wakeBaselineTokens()).isEqualTo(initialEstimate);
        assertThat(initialEstimate).isGreaterThan(150);

        CacheSessionStore store = new CacheSessionStore();
        store.put(session);

        // Turn 1 reports 12,000 actual input tokens (including tool schemas + Block 1/2), larger than a 5,000 dynamic budget.
        // Baseline latches to 12,000 so Turn 1 never self-evicts.
        session.recordTurnCompleted(created.plusSeconds(10), 12_000);
        assertThat(session.turnCount()).isEqualTo(1);
        assertThat(session.wakeBaselineTokens()).isEqualTo(12_000);
        assertThat(session.estimatedTokens()).isEqualTo(12_000);
        assertThat(store.getValid(202L, fingerprint, Duration.ofMinutes(5), 40, 5_000, created.plusSeconds(20)))
                .isPresent();

        // Turn 2 grows to 15,000 (+3,000 dynamic < 5,000): baseline remains latched at 12,000 and session stays valid.
        session.recordTurnCompleted(created.plusSeconds(30), 15_000);
        assertThat(session.turnCount()).isEqualTo(2);
        assertThat(session.wakeBaselineTokens()).isEqualTo(12_000);
        assertThat(session.estimatedTokens()).isEqualTo(15_000);
        assertThat(store.getValid(202L, fingerprint, Duration.ofMinutes(5), 40, 5_000, created.plusSeconds(40)))
                .isPresent();

        // Turn 3 hits 17,000 (12,000 + 5,000): session expires cleanly from store.
        session.recordTurnCompleted(created.plusSeconds(50), 17_000);
        assertThat(store.getValid(202L, fingerprint, Duration.ofMinutes(5), 40, 5_000, created.plusSeconds(60)))
                .isEmpty();
        assertThat(store.activeCount()).isZero();
    }

    @Test
    void sessionFingerprintDistinguishesOneShotFlag() {
        ResolvedPolicy policy = PolicyResolver.forStaticCatalog(new PolicyLoader().load(Path.of("config/policies.yaml")))
                .resolve(101L, List.of("friend"));
        Instant now = Instant.parse("2026-11-30T01:00:00Z");
        com.impatient0.envoy.state.Directive regular = new com.impatient0.envoy.state.Directive(
                "d1", null, 101L, "Alice", "Tell Alice", "Done", false,
                "active", null, null, null, false, false, null, now, now, null);
        com.impatient0.envoy.state.Directive oneShot = new com.impatient0.envoy.state.Directive(
                "d1", null, 101L, "Alice", "Tell Alice", "Done", true,
                "active", null, null, null, false, false, null, now, now, null);

        assertThat(CacheSession.SessionFingerprint.of(policy, List.of(regular)))
                .isNotEqualTo(CacheSession.SessionFingerprint.of(policy, List.of(oneShot)));

        // ADR 0022 §2: temporaryAutonomy participates in active directive fingerprint; resolving invalidates once.
        com.impatient0.envoy.state.Directive tempAuto = new com.impatient0.envoy.state.Directive(
                "d1", null, 101L, "Alice", "Tell Alice", "Done", false,
                "active", null, null, null, false, true, now.plusSeconds(600), now, now, null);
        assertThat(CacheSession.SessionFingerprint.of(policy, List.of(regular)))
                .isNotEqualTo(CacheSession.SessionFingerprint.of(policy, List.of(tempAuto)));
        assertThat(CacheSession.SessionFingerprint.of(policy, List.of(tempAuto)))
                .isNotEqualTo(CacheSession.SessionFingerprint.of(policy, List.of()));

        // ADR 0017 §2: style_profile participates in SessionFingerprint so changing it rotates warm sessions.
        ResolvedPolicy offPolicy = PolicyFixtures.resolvedPolicyBuilder(policy)
                .styleProfile("off")
                .build();
        ResolvedPolicy libPolicy = PolicyFixtures.resolvedPolicyBuilder(policy)
                .styleProfile("library:casual")
                .build();
        assertThat(CacheSession.SessionFingerprint.of(policy, List.of()))
                .isNotEqualTo(CacheSession.SessionFingerprint.of(offPolicy, List.of()))
                .isNotEqualTo(CacheSession.SessionFingerprint.of(libPolicy, List.of()));
    }

    @Test
    void evictAllClearsEveryActiveSessionAndReturnsCount() {
        CacheSession.SessionFingerprint fingerprint = new CacheSession.SessionFingerprint(
                "friend",
                PolicyMode.AUTONOMOUS.yamlValue(),
                "google/gemini-3-flash",
                "personal",
                CacheTtl.FIVE_MINUTES.yamlValue(),
                "curator",
                List.of(),
                List.of());
        Instant now = Instant.parse("2026-12-14T00:00:00Z");
        CacheSessionStore store = new CacheSessionStore();
        assertThat(store.evictAll()).isZero();

        store.put(RunnerFixtures.cacheSession(
                101L, "s-1", "tg-1", fingerprint, null, "b1", "b2", 1L, 1L, 10L, Map.of(), List.of(), now));
        store.put(RunnerFixtures.cacheSession(
                102L, "s-2", "tg-2", fingerprint, null, "b1", "b2", 1L, 1L, 10L, Map.of(), List.of(), now));
        assertThat(store.activeCount()).isEqualTo(2);

        assertThat(store.evictAll()).isEqualTo(2);
        assertThat(store.activeCount()).isZero();
        assertThat(store.activeChatIds()).isEmpty();
        assertThat(store.evictAll()).isZero();
    }
}
