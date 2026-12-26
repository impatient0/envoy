package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import com.impatient0.envoy.runner.StyleExcerptReconstructor.CandidateExcerptSelection;
import com.impatient0.envoy.runner.StyleExcerptReconstructor.SnippetSource;
import com.impatient0.envoy.testsupport.McpFixtures;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StyleExcerptReconstructorTest {

    @Test
    void scopesOwnerAndReactionDeduplicationPerChatScopeAndRejectsFailedAcceptsWithoutConsumingKeys() {
        StyleCandidateMessage peer1 = McpFixtures.styleCandidateMessage(
                10L, "peer", 100L, "nice", null, null, null, List.of(new MessageReaction("🔥", 1, true)));
        StyleCandidateMessage owner1 = McpFixtures.styleCandidateMessage(
                11L, "owner", 110L, "secret name", 10L, null, null, List.of());

        Map<String, SnippetSource> sources = Map.of(
                "fail_first", new SnippetSource(0, "quote_reply", List.of(peer1, owner1)),
                "chat0_dup", new SnippetSource(0, "quote_reply", List.of(peer1, owner1)),
                "chat1_same_ids", new SnippetSource(1, "quote_reply", List.of(peer1, owner1)),
                "chat0_reaction", new SnippetSource(0, "reaction", List.of(peer1)),
                "chat1_reaction", new SnippetSource(1, "reaction", List.of(peer1)));

        List<CandidateExcerptSelection> candidates = List.of(
                new CandidateExcerptSelection(0, "fail_first", List.of(10L, 11L), "quote_reply", "rejected"),
                new CandidateExcerptSelection(1, "chat0_dup", List.of(10L, 11L), "quote_reply", "kept"),
                new CandidateExcerptSelection(2, "chat1_same_ids", List.of(10L, 11L), "quote_reply", "other chat"),
                new CandidateExcerptSelection(3, "chat0_reaction", List.of(10L), "reaction", "dup reaction"),
                new CandidateExcerptSelection(4, "chat1_reaction", List.of(10L), "reaction", "dup reaction 1"));

        List<String> accepted = StyleExcerptReconstructor.reconstruct(
                candidates,
                sources,
                s -> s,
                msg -> true,
                true,
                10,
                selected -> "fail_first".equals(selected.snippetId())
                        ? Optional.empty()
                        : Optional.of(selected.snippetId()));

        // fail_first returned empty so it must not consume chat0's owner or reaction keys.
        assertThat(accepted).containsExactly("chat0_dup", "chat1_same_ids");
    }

    @Test
    void fallsBackToDanglingQuoteReplyOnlyWhenNoNonDanglingExcerptMatches() {
        StyleCandidateMessage ownerDangling = McpFixtures.styleCandidateMessage(
                20L, "owner", 100L, "yes", 999L, null, null, List.of());
        Map<String, SnippetSource> sources = Map.of(
                "dangling", new SnippetSource(0, "quote_reply", List.of(ownerDangling)));

        List<CandidateExcerptSelection> candidates = List.of(
                new CandidateExcerptSelection(0, "dangling", List.of(20L), "quote_reply", "only option"));

        List<String> accepted = StyleExcerptReconstructor.reconstruct(
                candidates,
                sources,
                s -> s,
                msg -> true,
                false,
                5,
                selected -> Optional.of(selected.snippetId() + ":" + selected.slot()));

        assertThat(accepted).containsExactly("dangling:quote_reply");
    }

    @Test
    void normalizeSlotMapsKnownSlotsAndFallbackKinds() {
        assertThat(StyleExcerptReconstructor.normalizeSlot(" OWNER_OPENER ", "reply"))
                .isEqualTo("owner_opener");
        assertThat(StyleExcerptReconstructor.normalizeSlot("unknown", "owner_initiated"))
                .isEqualTo("owner_opener");
        assertThat(StyleExcerptReconstructor.normalizeSlot(null, "reaction_or_short"))
                .isEqualTo("concise_or_reaction");
        assertThat(StyleExcerptReconstructor.normalizeSlot("", "reaction"))
                .isEqualTo("reaction");
        assertThat(StyleExcerptReconstructor.normalizeSlot(null, "other"))
                .isEqualTo("multi_bubble_reply");
    }
}
