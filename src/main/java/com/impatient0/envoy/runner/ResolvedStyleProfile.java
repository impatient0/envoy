package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.StyleCandidateSnippet;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.mcp.StyleProfile;
import com.impatient0.envoy.state.CuratedStyleExcerpt;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Unified Block 2 style representation shared between LLM-curated per-chat profiles
 * ({@code chat_style_profiles}), reusable library reference templates ({@code style_library_profiles}),
 * and the mechanical {@code get_style_profile} fallback (ADR 0012 §3.4, ADR 0017 §3).
 */
public record ResolvedStyleProfile(
        boolean curated,
        String librarySlug,
        String libraryName,
        int sampleSizeTurns,
        StyleMetrics metrics,
        List<String> topEmojis,
        List<String> topReactions,
        List<String> pragmaticNotes,
        List<CuratedStyleExcerpt> excerpts) {

    public ResolvedStyleProfile {
        librarySlug = (librarySlug == null || librarySlug.isBlank()) ? null : librarySlug.strip();
        libraryName = (libraryName == null || libraryName.isBlank()) ? null : libraryName.strip();
        topEmojis = topEmojis == null ? List.of() : List.copyOf(topEmojis);
        topReactions = topReactions == null ? List.of() : List.copyOf(topReactions);
        pragmaticNotes = pragmaticNotes == null ? List.of() : List.copyOf(pragmaticNotes);
        excerpts = excerpts == null ? List.of() : List.copyOf(excerpts);
    }

    public boolean isLibraryTemplate() {
        return librarySlug != null;
    }

    public static ResolvedStyleProfile fromCurated(
            int sampleSizeTurns, StyleMetrics metrics, CuratedStyleProfile curated) {
        if (curated == null) {
            return null;
        }
        return new ResolvedStyleProfile(
                true,
                null,
                null,
                sampleSizeTurns,
                metrics,
                curated.topEmojis(),
                curated.topReactions(),
                curated.pragmaticNotes(),
                curated.excerpts());
    }

    public static ResolvedStyleProfile fromLibrary(
            String librarySlug,
            String libraryName,
            int sampleSizeTurns,
            StyleMetrics metrics,
            CuratedStyleProfile curated) {
        if (curated == null || librarySlug == null || librarySlug.isBlank()) {
            return null;
        }
        return new ResolvedStyleProfile(
                true,
                librarySlug,
                libraryName,
                sampleSizeTurns,
                metrics,
                curated.topEmojis(),
                curated.topReactions(),
                curated.pragmaticNotes(),
                curated.excerpts());
    }

    /**
     * Converts a raw Cadence Protocol {@code v1.7} {@link StyleProfile} into the unified Block 2
     * mechanical fallback view, bounded to {@code maxExamples} snippets (ADR 0012 §3.4).
     */
    public static ResolvedStyleProfile fromMechanical(StyleProfile raw, Integer maxExamples) {
        if (raw == null) {
            return null;
        }
        List<StyleCandidateSnippet> rawCandidates = raw.candidates();
        int limit = (maxExamples != null && maxExamples > 0)
                ? Math.min(maxExamples, rawCandidates.size())
                : rawCandidates.size();
        List<CuratedStyleExcerpt> fallbackExcerpts = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            StyleCandidateSnippet snippet = rawCandidates.get(i);
            if (snippet == null || snippet.messages().isEmpty()) {
                continue;
            }
            fallbackExcerpts.add(new CuratedStyleExcerpt(
                    snippet.snippetId(),
                    mapCandidateKindToSlot(snippet),
                    null,
                    snippet.messages()));
        }
        return new ResolvedStyleProfile(
                false,
                null,
                null,
                raw.sampleSizeTurns(),
                raw.metrics(),
                raw.topEmojis(),
                raw.topReactions(),
                List.of(),
                fallbackExcerpts);
    }

    private static String mapCandidateKindToSlot(StyleCandidateSnippet snippet) {
        String kind = snippet.kind() == null ? "" : snippet.kind().strip().toLowerCase(Locale.ROOT);
        return switch (kind) {
            case "owner_initiated" -> "owner_opener";
            case "quote_reply" -> "quote_reply";
            case "reaction_or_short" -> "concise_or_reaction";
            case "reply" -> {
                long ownerCount = snippet.messages().stream()
                        .filter(m -> "owner".equalsIgnoreCase(m.role()))
                        .count();
                yield ownerCount > 1 ? "multi_bubble_reply" : "reply";
            }
            default -> kind.isEmpty() ? "reply" : kind;
        };
    }
}
