package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Parsed domain view of Envoy-owned per-chat contact settings and pause state (ADR 0006 §2, ADR 0007 §1).
 * Per-chat {@code mode} overrides live in {@code policy_overrides} and resolve uniformly via {@code PolicyCatalog}.
 */
public record ContactSettings(
        long chatId,
        boolean configured,
        List<String> tags,
        String externalPeerId,
        boolean autonomyPaused,
        String autonomyPausedReason,
        Instant pausedAt,
        Instant createdAt,
        Instant updatedAt) {

    public ContactSettings {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    public static ContactSettings defaultFor(long chatId) {
        return new ContactSettings(
                chatId,
                false,
                List.of(),
                null,
                false,
                null,
                null,
                null,
                null);
    }

    public boolean hasTags() {
        return !tags.isEmpty();
    }

    public ContactSettings withTags(List<String> nextTags) {
        return new ContactSettings(
                chatId,
                configured,
                Objects.requireNonNull(nextTags, "tags must not be null"),
                externalPeerId,
                autonomyPaused,
                autonomyPausedReason,
                pausedAt,
                createdAt,
                updatedAt);
    }
}
