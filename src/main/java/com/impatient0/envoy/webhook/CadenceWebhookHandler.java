package com.impatient0.envoy.webhook;

/**
 * Hand-off seam from {@link TgCadenceWebhookController} to Envoy's raw event settler and takeover handler
 * (Cadence Protocol v1.1 §3, ADR 0005 §1).
 */
public interface CadenceWebhookHandler {

    /**
     * Accepts a validated raw {@code peer_message} webhook event asynchronously.
     *
     * @return {@code true} if accepted, {@code false} if Envoy is shutting down.
     */
    boolean submitPeerMessage(PeerMessageWebhookPayload payload);

    /**
     * Accepts a validated raw {@code peer_typing} webhook event asynchronously.
     *
     * @return {@code true} if accepted, {@code false} if Envoy is shutting down.
     */
    boolean submitPeerTyping(PeerTypingWebhookPayload payload);

    /**
     * Accepts a validated raw {@code human_takeover} webhook event asynchronously.
     *
     * @return {@code true} if accepted, {@code false} if Envoy is shutting down.
     */
    boolean submitHumanTakeover(HumanTakeoverWebhookPayload payload);
}
