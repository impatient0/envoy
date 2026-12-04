package com.impatient0.envoy.runner;

/**
 * Wake-up Tier 2 contact dossier snapshot pinned in Block 2 (Honcho {@code peer_card} + {@code representation}; ADR 0003 §1, §3).
 */
public record ContactMemorySnapshot(
        String peerCard,
        String representation) {

    public boolean isEmpty() {
        return (peerCard == null || peerCard.isBlank())
                && (representation == null || representation.isBlank());
    }
}
