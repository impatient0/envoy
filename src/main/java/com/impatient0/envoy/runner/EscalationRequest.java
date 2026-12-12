package com.impatient0.envoy.runner;

import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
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
        HermesWebhookEvent.MediaThumbnail mediaThumbnail,
        boolean recentlyInChat) {

    public EscalationRequest {
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        softStallBubbles = softStallBubbles == null ? List.of() : List.copyOf(softStallBubbles);
    }
}
