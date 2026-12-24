package com.impatient0.envoy.webhook;

import java.util.Objects;

/**
 * Narrow outbound sink for signed Hermes V2 webhook events ({@code POST /webhooks/envoy};
 * ADR 0004 §4, ADR 0006 §4, AGENTS.md).
 */
@FunctionalInterface
public interface HermesEventSink {

    /**
     * Emits a webhook event to the owner control plane.
     *
     * @return {@code true} if accepted/delivered; {@code false} if unconfigured, disabled, or delivery failed.
     */
    boolean emit(HermesWebhookEvent event);

    /**
     * Returns a no-op sink that validates non-null events and reports undelivered ({@code false}),
     * matching {@link HermesWebhookClient}'s unconfigured return semantics.
     */
    static HermesEventSink noop() {
        return event -> {
            Objects.requireNonNull(event, "event must not be null");
            return false;
        };
    }
}
