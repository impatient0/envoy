package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.Optional;

/**
 * SPI for Tier 2 wake-up contact dossiers and on-demand Tier 3 {@code recall_memory(question, subject?)} lookups
 * (implemented by M2.2 Honcho; ADR 0022 §4).
 */
public interface ContactMemoryProvider {

    /**
     * Returns {@code true} when a memory backend is configured and available for wake-up dossiers and recall lookups.
     */
    default boolean isAvailable() {
        return true;
    }

    Optional<ContactMemorySnapshot> loadOnWake(long chatId, String externalPeerId, ResolvedPolicy policy);

    String recallMemory(
            long chatId,
            String externalPeerId,
            ResolvedPolicy policy,
            String question,
            MemoryRecallSubject subject);

    static ContactMemoryProvider noop() {
        return new ContactMemoryProvider() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public Optional<ContactMemorySnapshot> loadOnWake(
                    long chatId, String externalPeerId, ResolvedPolicy policy) {
                return Optional.empty();
            }

            @Override
            public String recallMemory(
                    long chatId,
                    String externalPeerId,
                    ResolvedPolicy policy,
                    String question,
                    MemoryRecallSubject subject) {
                return "Long-term memory recall is not enabled yet in this runtime.";
            }
        };
    }
}
