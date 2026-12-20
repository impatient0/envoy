package com.impatient0.envoy.runner;

/**
 * Wake-up Tier 2 contact dossier snapshot pinned in Block 2 (contact card + representation,
 * owner-in-chat card, and permitted shared owner representation; ADR 0003 §1, §3, ADR 0022 §4).
 */
public record ContactMemorySnapshot(
        String peerCard,
        String representation,
        String ownerCardInChat,
        String sharedOwnerRepresentation) {

    public boolean isEmpty() {
        return (peerCard == null || peerCard.isBlank())
                && (representation == null || representation.isBlank())
                && (ownerCardInChat == null || ownerCardInChat.isBlank())
                && (sharedOwnerRepresentation == null || sharedOwnerRepresentation.isBlank());
    }
}
