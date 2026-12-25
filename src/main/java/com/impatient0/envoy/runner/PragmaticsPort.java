package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Narrow runner-facing SPI for per-chat sticker, emoji, and reaction pragmatics lookup, visual
 * cache reads, and cold-wake background curation (ADR 0013 §2–§3, ADR 0015 §2).
 */
public interface PragmaticsPort {

    boolean isEnabledFor(ResolvedPolicy policy);

    Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(long chatId);

    Optional<CompletableFuture<StickerEmojiPragmaticsService.PragmaticsCurationResult>>
            maybeTriggerBackgroundCurationOnColdWake(long chatId, ResolvedPolicy policy);

    Map<String, String> findVisualSummaries(Collection<String> stickerIds);

    static PragmaticsPort noop() {
        return NoopPragmaticsPort.INSTANCE;
    }

    final class NoopPragmaticsPort implements PragmaticsPort {

        private static final NoopPragmaticsPort INSTANCE = new NoopPragmaticsPort();

        private NoopPragmaticsPort() {}

        @Override
        public boolean isEnabledFor(ResolvedPolicy policy) {
            return false;
        }

        @Override
        public Optional<ResolvedPragmaticsProfile> resolvePragmaticsForBlock2(long chatId) {
            return Optional.empty();
        }

        @Override
        public Optional<CompletableFuture<StickerEmojiPragmaticsService.PragmaticsCurationResult>>
                maybeTriggerBackgroundCurationOnColdWake(long chatId, ResolvedPolicy policy) {
            return Optional.empty();
        }

        @Override
        public Map<String, String> findVisualSummaries(Collection<String> stickerIds) {
            return Map.of();
        }
    }
}
