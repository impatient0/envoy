package com.impatient0.envoy.runner;

import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Execution context passed to {@link TurnHandler} on a per-{@code chat_id} virtual thread.
 */
public final class DialogTurnContext {

    /**
     * Typed reason for an in-flight turn cancellation (ADR 0010 §2, ADR 0011 §3).
     */
    public enum CancelReason {
        PEER_PREEMPTED,
        OPERATOR_CANCELLED,
        HUMAN_TAKEOVER,
        SHUTDOWN
    }

    private final long chatId;
    private final DialogTurnTrigger trigger;
    private final IncomingBurstWebhookPayload latestBurst;
    private final List<IncomingBurstWebhookPayload> coalescedBursts;
    private final BooleanSupplier cancelledSignal;
    private final BooleanSupplier markCommittedSignal;
    private final BooleanSupplier committedSignal;
    private final Supplier<CancelReason> cancelReasonSignal;
    private final AtomicBoolean fallbackCommitted = new AtomicBoolean(false);
    private final AtomicReference<DialogTurnTrigger.WakeTerminalStatus> wakeOutcome = new AtomicReference<>();

    public DialogTurnContext(
            long chatId,
            IncomingBurstWebhookPayload latestBurst,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal) {
        this(
                new DialogTurnTrigger.IncomingBurstTrigger(
                        Objects.requireNonNull(latestBurst, "latestBurst must not be null")),
                coalescedBursts,
                cancelledSignal);
        if (chatId != latestBurst.chatId()) {
            throw new IllegalArgumentException("chatId must match latestBurst.chatId()");
        }
    }

    public DialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal) {
        this(trigger, coalescedBursts, cancelledSignal, null, null);
    }

    public DialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal,
            BooleanSupplier markCommittedSignal,
            BooleanSupplier committedSignal) {
        this(trigger, coalescedBursts, cancelledSignal, markCommittedSignal, committedSignal, null);
    }

    public DialogTurnContext(
            DialogTurnTrigger trigger,
            List<IncomingBurstWebhookPayload> coalescedBursts,
            BooleanSupplier cancelledSignal,
            BooleanSupplier markCommittedSignal,
            BooleanSupplier committedSignal,
            Supplier<CancelReason> cancelReasonSignal) {
        this.trigger = Objects.requireNonNull(trigger, "trigger must not be null");
        this.chatId = trigger.chatId();
        this.latestBurst = trigger instanceof DialogTurnTrigger.IncomingBurstTrigger incoming
                ? incoming.payload()
                : null;
        this.coalescedBursts = coalescedBursts == null ? List.of() : List.copyOf(coalescedBursts);
        this.cancelledSignal = Objects.requireNonNull(cancelledSignal, "cancelledSignal must not be null");
        this.markCommittedSignal = markCommittedSignal;
        this.committedSignal = committedSignal;
        this.cancelReasonSignal = cancelReasonSignal;
    }

    public long chatId() {
        return chatId;
    }

    public DialogTurnTrigger trigger() {
        return trigger;
    }

    /**
     * Latest inbound webhook payload when triggered by an immediate {@link DialogTurnTrigger.IncomingBurstTrigger},
     * or {@code null} for scheduled delayed/proactive wakes.
     */
    public IncomingBurstWebhookPayload latestBurst() {
        return latestBurst;
    }

    /**
     * All immediate bursts coalesced into this turn in arrival order (oldest first, {@link #latestBurst()} last).
     */
    public List<IncomingBurstWebhookPayload> coalescedBursts() {
        return coalescedBursts;
    }

    /**
     * Returns {@code true} if this turn was superseded by a newer burst, operator cancel, or coordinator shutdown.
     */
    public boolean isCancelled() {
        return cancelledSignal.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    /**
     * Returns the typed {@link CancelReason} when supplied by {@link DialogActorCoordinator}, or {@code null}
     * if the turn has not been cancelled with a typed reason.
     */
    public CancelReason cancelReason() {
        return cancelReasonSignal != null ? cancelReasonSignal.get() : null;
    }

    /**
     * Marks this turn as having entered terminal write commitment so pre-commit peer-message
     * preemption will not interrupt the in-flight write or Soft-Stall drain (ADR 0002 §3, ADR 0005 §1).
     *
     * @return {@code true} if commitment succeeded; {@code false} if the turn was already cancelled.
     */
    public boolean markCommitted() {
        if (markCommittedSignal != null) {
            return markCommittedSignal.getAsBoolean();
        }
        synchronized (fallbackCommitted) {
            if (isCancelled()) {
                return false;
            }
            fallbackCommitted.set(true);
            return true;
        }
    }

    /**
     * Returns {@code true} once this turn has entered terminal write commitment.
     */
    public boolean isCommitted() {
        if (committedSignal != null) {
            return committedSignal.getAsBoolean();
        }
        return fallbackCommitted.get();
    }

    public void markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus status) {
        if (status != null) {
            wakeOutcome.compareAndSet(null, status);
        }
    }

    public DialogTurnTrigger.WakeTerminalStatus wakeOutcome() {
        return wakeOutcome.get();
    }
}
