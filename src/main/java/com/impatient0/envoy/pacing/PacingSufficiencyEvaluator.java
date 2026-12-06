package com.impatient0.envoy.pacing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import java.util.Objects;

/**
 * Two-level warning-only statistical sufficiency evaluator for Pacing Workbench samples (ADR 0008 §3).
 * Never hard-blocks Auto-Fit when {@code >= 1} clean human reply pair exists.
 */
public final class PacingSufficiencyEvaluator {

    public static final int CONTACT_INSUFFICIENT_PAIRS = 15;
    public static final int CONTACT_GOOD_PAIRS = 40;

    public static final int PROFILE_INSUFFICIENT_CHATS = 2;
    public static final int PROFILE_GOOD_CHATS = 4;
    public static final int PROFILE_INSUFFICIENT_PAIRS = 30;
    public static final int PROFILE_GOOD_PAIRS = 80;

    public static final int GLOBAL_INSUFFICIENT_CHATS = 3;
    public static final int GLOBAL_GOOD_CHATS = 6;
    public static final int GLOBAL_INSUFFICIENT_PAIRS = 60;
    public static final int GLOBAL_GOOD_PAIRS = 150;

    public static final String LEVEL_GOOD = "good";
    public static final String LEVEL_LOW_CONFIDENCE = "low_confidence";
    public static final String LEVEL_INSUFFICIENT = "insufficient";

    public SufficiencyReport evaluate(ScopeType scopeType, int chats, int cleanReplyPairs) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        int safeChats = Math.max(0, chats);
        int safePairs = Math.max(0, cleanReplyPairs);

        return switch (scopeType) {
            case CHAT -> evaluateContact(safeChats, safePairs);
            case PRIMARY_PROFILE -> evaluatePooled(
                    "profile",
                    safeChats,
                    safePairs,
                    PROFILE_INSUFFICIENT_CHATS,
                    PROFILE_GOOD_CHATS,
                    PROFILE_INSUFFICIENT_PAIRS,
                    PROFILE_GOOD_PAIRS);
            case DEFAULTS -> evaluatePooled(
                    "global",
                    safeChats,
                    safePairs,
                    GLOBAL_INSUFFICIENT_CHATS,
                    GLOBAL_GOOD_CHATS,
                    GLOBAL_INSUFFICIENT_PAIRS,
                    GLOBAL_GOOD_PAIRS);
            case MODIFIER -> throw new IllegalArgumentException(
                    "Pacing workbench does not support scope_type 'modifier'");
        };
    }

    private static SufficiencyReport evaluateContact(int chats, int pairs) {
        if (pairs < CONTACT_INSUFFICIENT_PAIRS) {
            return new SufficiencyReport(
                    LEVEL_INSUFFICIENT,
                    false,
                    "Insufficient data — auto-fit not recommended ("
                            + pairs + " clean reply pairs; need ≥ " + CONTACT_INSUFFICIENT_PAIRS + " minimum)",
                    chats,
                    pairs);
        }
        if (pairs < CONTACT_GOOD_PAIRS) {
            return new SufficiencyReport(
                    LEVEL_LOW_CONFIDENCE,
                    true,
                    "Low confidence — fit quality may be low ("
                            + pairs + " clean reply pairs; ≥ " + CONTACT_GOOD_PAIRS + " recommended)",
                    chats,
                    pairs);
        }
        return new SufficiencyReport(LEVEL_GOOD, true, null, chats, pairs);
    }

    private static SufficiencyReport evaluatePooled(
            String scopeLabel,
            int chats,
            int pairs,
            int minChats,
            int goodChats,
            int minPairs,
            int goodPairs) {
        if (chats < minChats || pairs < minPairs) {
            return new SufficiencyReport(
                    LEVEL_INSUFFICIENT,
                    false,
                    "Insufficient data — auto-fit not recommended ("
                            + formatShortfall(scopeLabel, "needs", chats, minChats, pairs, minPairs) + ")",
                    chats,
                    pairs);
        }
        if (chats < goodChats || pairs < goodPairs) {
            return new SufficiencyReport(
                    LEVEL_LOW_CONFIDENCE,
                    true,
                    "Low confidence — fit quality may be low ("
                            + formatShortfall(scopeLabel, "recommends", chats, goodChats, pairs, goodPairs) + ")",
                    chats,
                    pairs);
        }
        return new SufficiencyReport(LEVEL_GOOD, true, null, chats, pairs);
    }

    private static String formatShortfall(
            String scopeLabel, String verb, int chats, int targetChats, int pairs, int targetPairs) {
        boolean lowChats = chats < targetChats;
        boolean lowPairs = pairs < targetPairs;
        String chatLabel = chats == 1 ? "1 chat" : chats + " chats";
        String pairLabel = pairs == 1 ? "1 clean reply pair" : pairs + " clean reply pairs";
        if (lowChats && lowPairs) {
            return chatLabel + ", " + pairLabel + "; " + scopeLabel + " " + verb
                    + " ≥ " + targetChats + " chats and ≥ " + targetPairs + " pairs";
        }
        if (lowChats) {
            return chatLabel + "; " + scopeLabel + " " + verb + " ≥ " + targetChats + " chats";
        }
        return pairLabel + "; " + scopeLabel + " " + verb + " ≥ " + targetPairs + " pairs";
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SufficiencyReport(
            @JsonProperty("level") String level,
            @JsonProperty("auto_fit_recommended") boolean autoFitRecommended,
            @JsonProperty("warning_message") String warningMessage,
            @JsonProperty("chats") int chats,
            @JsonProperty("clean_reply_pairs") int cleanReplyPairs) {}
}
