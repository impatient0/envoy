package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import java.util.List;
import java.util.Objects;

/**
 * Escalation payload produced by LLM {@code escalate_to_owner} calls or deterministic media/safety gates (ADR 0004 §4, ADR 0006 §4).
 */
public record EscalationRequest(
        long chatId,
        String displayName,
        ResolvedPolicy policy,
        int unreadCount,
        String reason,
        String summary,
        String suggestedReply,
        List<String> softStallBubbles,
        double typingPatience,
        MediaThumbnail mediaThumbnail,
        boolean recentlyInChat) {

    public EscalationRequest {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        softStallBubbles = softStallBubbles == null ? List.of() : List.copyOf(softStallBubbles);
    }

    public EscalationRequest(
            long chatId,
            String displayName,
            ResolvedPolicy policy,
            int unreadCount,
            String reason,
            String summary,
            String suggestedReply,
            List<String> softStallBubbles) {
        this(
                chatId,
                displayName,
                policy,
                unreadCount,
                reason,
                summary,
                suggestedReply,
                softStallBubbles,
                1.0,
                null,
                false);
    }

    public EscalationRequest(
            long chatId,
            String displayName,
            ResolvedPolicy policy,
            int unreadCount,
            String reason,
            String summary,
            String suggestedReply,
            List<String> softStallBubbles,
            double typingPatience,
            MediaThumbnail mediaThumbnail) {
        this(
                chatId,
                displayName,
                policy,
                unreadCount,
                reason,
                summary,
                suggestedReply,
                softStallBubbles,
                typingPatience,
                mediaThumbnail,
                false);
    }

    /**
     * Optional inline thumbnail preview ({@code ?thumb_only=true}) for M4.1 oversized-media escalations.
     */
    public record MediaThumbnail(String mimeType, String base64Data) {

        public MediaThumbnail {
            Objects.requireNonNull(mimeType, "mimeType must not be null");
            Objects.requireNonNull(base64Data, "base64Data must not be null");
        }
    }
}
