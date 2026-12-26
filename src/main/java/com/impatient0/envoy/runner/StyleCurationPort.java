package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Narrow runner-facing SPI for per-chat curated style lookup and cold-wake background curation
 * (ADR 0012 §3).
 */
public interface StyleCurationPort {

    boolean isEnabledFor(ResolvedPolicy policy);

    Optional<ResolvedStyleProfile> resolveCuratedForBlock2(long chatId);

    Optional<CompletableFuture<StyleProfileCuratorService.CurationResult>> maybeTriggerBackgroundCurationOnColdWake(
            long chatId, ResolvedPolicy policy, StyleProfile initialProfileOrNull);

    static StyleCurationPort noop() {
        return NoopStyleCurationPort.INSTANCE;
    }

    final class NoopStyleCurationPort implements StyleCurationPort {

        private static final NoopStyleCurationPort INSTANCE = new NoopStyleCurationPort();

        private NoopStyleCurationPort() {}

        @Override
        public boolean isEnabledFor(ResolvedPolicy policy) {
            return false;
        }

        @Override
        public Optional<ResolvedStyleProfile> resolveCuratedForBlock2(long chatId) {
            return Optional.empty();
        }

        @Override
        public Optional<CompletableFuture<StyleProfileCuratorService.CurationResult>>
                maybeTriggerBackgroundCurationOnColdWake(
                        long chatId, ResolvedPolicy policy, StyleProfile initialProfileOrNull) {
            return Optional.empty();
        }
    }
}
