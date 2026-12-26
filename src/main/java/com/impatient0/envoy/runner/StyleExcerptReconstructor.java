package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.MessageReaction;
import com.impatient0.envoy.mcp.StyleCandidateMessage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Shared anti-hallucination verbatim excerpt reconstruction logic for per-chat style curation and
 * multi-chat style-library extraction (ADR 0012 §3.3, ADR 0013 §2, ADR 0015 §3.2, ADR 0017 §4).
 */
final class StyleExcerptReconstructor {

    private static final Set<String> KNOWN_SLOTS = Set.of(
            "multi_bubble_reply",
            "owner_opener",
            "quote_reply",
            "reaction",
            "concise_or_reaction");

    private StyleExcerptReconstructor() {}

    static <S, T> List<T> reconstruct(
            List<CandidateExcerptSelection> candidates,
            Map<String, S> rawBySnippetId,
            Function<S, SnippetSource> sourceExtractor,
            Predicate<StyleCandidateMessage> actionableOwnerPredicate,
            boolean reactionToolAllowed,
            int cap,
            Function<SelectedExcerpt<S>, Optional<T>> acceptExcerpt) {
        List<T> reconstructed = reconstructPass(
                candidates,
                rawBySnippetId,
                sourceExtractor,
                actionableOwnerPredicate,
                reactionToolAllowed,
                cap,
                false,
                acceptExcerpt);
        if (reconstructed.isEmpty()) {
            // Fail-open fallback: if every valid candidate was a dangling quote_reply, retain them
            // rather than failing curation/extraction to empty.
            reconstructed = reconstructPass(
                    candidates,
                    rawBySnippetId,
                    sourceExtractor,
                    actionableOwnerPredicate,
                    reactionToolAllowed,
                    cap,
                    true,
                    acceptExcerpt);
        }
        return reconstructed;
    }

    private static <S, T> List<T> reconstructPass(
            List<CandidateExcerptSelection> candidates,
            Map<String, S> rawBySnippetId,
            Function<S, SnippetSource> sourceExtractor,
            Predicate<StyleCandidateMessage> actionableOwnerPredicate,
            boolean reactionToolAllowed,
            int cap,
            boolean allowDanglingQuoteReply,
            Function<SelectedExcerpt<S>, Optional<T>> acceptExcerpt) {
        List<T> accepted = new ArrayList<>();
        Set<String> seenSnippets = new HashSet<>();
        // ADR 0013 §2: deduplicate selected owner msg_ids across excerpts (scoped per source chat)
        // so overlapping multi-turn candidates never emit duplicate owner turns in Block 2.
        Set<ChatMsgKey> seenOwnerKeys = new HashSet<>();
        // ADR 0015 §3.2: deduplicate pure reaction-only excerpts by reacted target msg_id.
        Set<ChatMsgKey> seenReactedTargetKeys = new HashSet<>();

        for (CandidateExcerptSelection candidate : candidates) {
            if (accepted.size() >= cap) {
                break;
            }
            if (candidate == null
                    || candidate.snippetId() == null
                    || candidate.snippetId().isBlank()
                    || candidate.msgIds() == null
                    || candidate.msgIds().isEmpty()) {
                continue;
            }
            String snippetId = candidate.snippetId().strip();
            if (seenSnippets.contains(snippetId)) {
                continue;
            }
            S rawEntry = rawBySnippetId.get(snippetId);
            if (rawEntry == null) {
                continue;
            }
            SnippetSource rawSnippet = sourceExtractor.apply(rawEntry);
            if (rawSnippet == null || rawSnippet.messages().isEmpty()) {
                continue;
            }

            // Build per-snippet msg_id index strictly from rawSnippet.messages() to reject out-of-snippet IDs.
            Set<Long> snippetMsgIds = new HashSet<>();
            for (StyleCandidateMessage m : rawSnippet.messages()) {
                if (m != null) {
                    snippetMsgIds.add(m.msgId());
                }
            }
            Set<Long> requestedIds = new HashSet<>();
            for (Long msgId : candidate.msgIds()) {
                if (msgId != null && snippetMsgIds.contains(msgId)) {
                    requestedIds.add(msgId);
                }
            }
            if (requestedIds.isEmpty()) {
                continue;
            }

            // Reconstruct strictly in chronological rawSnippet order directly from raw connector rows.
            List<StyleCandidateMessage> verbatimMessages = new ArrayList<>();
            Set<ChatMsgKey> excerptOwnerKeys = new HashSet<>();
            List<ChatMsgKey> excerptChosenReactionKeys = new ArrayList<>();
            boolean hasOwner = false;
            boolean hasActionableOwner = false;
            for (StyleCandidateMessage rawMsg : rawSnippet.messages()) {
                if (rawMsg == null || !requestedIds.contains(rawMsg.msgId())) {
                    continue;
                }
                boolean isOwner = "owner".equalsIgnoreCase(rawMsg.role());
                ChatMsgKey key = new ChatMsgKey(rawSnippet.chatScope(), rawMsg.msgId());
                if (isOwner && (seenOwnerKeys.contains(key) || !excerptOwnerKeys.add(key))) {
                    continue;
                }
                verbatimMessages.add(rawMsg);
                if (isOwner) {
                    hasOwner = true;
                    if (actionableOwnerPredicate.test(rawMsg)) {
                        hasActionableOwner = true;
                    }
                }
                if (hasOwnerChosenReaction(rawMsg)) {
                    excerptChosenReactionKeys.add(key);
                }
            }

            boolean validOwnerTurn = hasOwner && hasActionableOwner;
            boolean hasFreshReactionTarget = reactionToolAllowed
                    && excerptChosenReactionKeys.stream().anyMatch(key -> !seenReactedTargetKeys.contains(key));
            boolean validReactionOnlyTurn = !hasOwner && hasFreshReactionTarget;
            if (verbatimMessages.isEmpty() || (!validOwnerTurn && !validReactionOnlyTurn)) {
                continue;
            }

            String slot = normalizeSlot(candidate.slot(), rawSnippet.kind());
            if (!allowDanglingQuoteReply && isDanglingQuoteReply(slot, verbatimMessages)) {
                continue;
            }

            String why = (candidate.why() == null || candidate.why().isBlank()) ? null : candidate.why().strip();
            Optional<T> finalized = acceptExcerpt.apply(new SelectedExcerpt<>(
                    candidate.candidateIndex(), rawEntry, snippetId, slot, why, verbatimMessages));
            if (finalized.isEmpty()) {
                continue;
            }

            seenSnippets.add(snippetId);
            seenOwnerKeys.addAll(excerptOwnerKeys);
            seenReactedTargetKeys.addAll(excerptChosenReactionKeys);
            accepted.add(finalized.get());
        }
        return accepted;
    }

    static boolean isStickerOnly(StyleCandidateMessage msg) {
        return "sticker".equalsIgnoreCase(msg.mediaType())
                && (msg.text() == null || msg.text().isBlank());
    }

    static boolean isDanglingQuoteReply(String slot, List<StyleCandidateMessage> verbatimMessages) {
        if (!"quote_reply".equals(slot)) {
            return false;
        }
        boolean hasPeer = false;
        Set<Long> excerptMsgIds = new HashSet<>(verbatimMessages.size());
        for (StyleCandidateMessage msg : verbatimMessages) {
            excerptMsgIds.add(msg.msgId());
            if ("peer".equalsIgnoreCase(msg.role())) {
                hasPeer = true;
            }
        }
        if (!hasPeer) {
            return true;
        }
        for (StyleCandidateMessage msg : verbatimMessages) {
            if ("owner".equalsIgnoreCase(msg.role())
                    && msg.replyToMsgId() != null
                    && excerptMsgIds.contains(msg.replyToMsgId())) {
                return false;
            }
        }
        return true;
    }

    static boolean hasOwnerChosenReaction(StyleCandidateMessage msg) {
        if (msg == null || msg.reactions() == null || msg.reactions().isEmpty()) {
            return false;
        }
        for (MessageReaction reaction : msg.reactions()) {
            if (reaction != null && reaction.chosen()) {
                return true;
            }
        }
        return false;
    }

    static String normalizeSlot(String rawSlot, String rawSnippetKind) {
        if (rawSlot != null && !rawSlot.isBlank()) {
            String normalized = rawSlot.strip().toLowerCase(Locale.ROOT);
            if (KNOWN_SLOTS.contains(normalized)) {
                return normalized;
            }
        }
        String kind = rawSnippetKind == null ? "" : rawSnippetKind.strip().toLowerCase(Locale.ROOT);
        return switch (kind) {
            case "owner_initiated" -> "owner_opener";
            case "quote_reply" -> "quote_reply";
            case "reaction" -> "reaction";
            case "reaction_or_short" -> "concise_or_reaction";
            default -> "multi_bubble_reply";
        };
    }

    private record ChatMsgKey(int chatScope, long msgId) {}

    record CandidateExcerptSelection(
            int candidateIndex,
            String snippetId,
            List<Long> msgIds,
            String slot,
            String why) {}

    record SnippetSource(int chatScope, String kind, List<StyleCandidateMessage> messages) {}

    record SelectedExcerpt<S>(
            int candidateIndex,
            S rawSource,
            String snippetId,
            String slot,
            String why,
            List<StyleCandidateMessage> verbatimMessages) {}
}
