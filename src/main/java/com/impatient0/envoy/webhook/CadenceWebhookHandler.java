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

    /**
     * Accepts a validated {@code daemon_activity} live-motor webhook event (Cadence Protocol v1.5 §3.4,
     * ADR 0010 §3).
     *
     * @return {@code true} if accepted, {@code false} if Envoy is shutting down.
     */
    default boolean submitDaemonActivity(DaemonActivityWebhookPayload payload) {
        return true;
    }
}
