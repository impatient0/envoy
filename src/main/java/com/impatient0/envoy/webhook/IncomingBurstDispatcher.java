package com.impatient0.envoy.webhook;

/**
 * Hand-off seam from {@link IncomingBurstSettler} to Envoy's macro-availability scheduler
 * (or directly to {@link com.impatient0.envoy.runner.DialogActorCoordinator} in web slice tests).
 */
@FunctionalInterface
public interface IncomingBurstDispatcher {

    /**
     * Accepts a settled inbound webhook burst asynchronously without blocking on turn or LLM execution.
     *
     * @return {@code true} if accepted, {@code false} if Envoy is shutting down.
     */
    boolean submitIncomingBurst(IncomingBurstWebhookPayload payload);

    /**
     * Notifies the downstream scheduler of an explicit {@code human_takeover} signal so pending
     * {@code incoming_burst} wakes and burst-pressure state for {@code payload.chatId()} are cleared
     * immediately (ADR 0005 §1).
     */
    default void onHumanTakeover(HumanTakeoverWebhookPayload payload) {}
}
