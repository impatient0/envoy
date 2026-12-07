package com.impatient0.envoy.runner;

import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Routes incoming {@code tg-cadence} bursts into keyed per-{@code chat_id} virtual-thread actors.
 * Different chats run concurrently; within a single {@code chat_id}, turns serialize strictly and
 * newer bursts interrupt any superseded in-flight turn while coalescing pending bursts (ADR 0002 §1, §3).
 */
public class DialogActorCoordinator implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DialogActorCoordinator.class);
    private static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

    private final TurnHandler turnHandler;
    private final Duration shutdownTimeout;
    private final ConcurrentHashMap<Long, ChatActor> actors = new ConcurrentHashMap<>();
    private final Set<Thread> activeThreads = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public DialogActorCoordinator(TurnHandler turnHandler) {
        this(turnHandler, DEFAULT_SHUTDOWN_TIMEOUT);
    }

    public DialogActorCoordinator(TurnHandler turnHandler, Duration shutdownTimeout) {
        this.turnHandler = Objects.requireNonNull(turnHandler, "turnHandler must not be null");
        this.shutdownTimeout = shutdownTimeout == null ? DEFAULT_SHUTDOWN_TIMEOUT : shutdownTimeout;
    }

    /**
     * Enqueues an immediate inbound webhook burst into the keyed {@code chat_id} mailbox.
     *
     * @return {@code true} if accepted, {@code false} if the coordinator is shutting down.
     */
    public boolean submit(IncomingBurstWebhookPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        return submit(new DialogTurnTrigger.IncomingBurstTrigger(payload));
    }

    /**
     * Enqueues a generalized {@link DialogTurnTrigger} into the keyed {@code chat_id} mailbox
     * without blocking on turn execution.
     *
     * @return {@code true} if accepted, {@code false} if the coordinator is shutting down.
     */
    public boolean submit(DialogTurnTrigger trigger) {
        Objects.requireNonNull(trigger, "trigger must not be null");
        if (closed) {
            return false;
        }
        long chatId = trigger.chatId();
        while (!closed) {
            ChatActor actor = actors.computeIfAbsent(chatId, ChatActor::new);
            EnqueueOutcome outcome = actor.enqueue(trigger);
            if (outcome == EnqueueOutcome.RETIRED) {
                actors.remove(chatId, actor);
                continue;
            }
            if (outcome == EnqueueOutcome.CLOSED) {
                return false;
            }
            if (outcome == EnqueueOutcome.START_NEW) {
                startActorThread(actor);
            }
            return true;
        }
        return false;
    }

    public int activeActorCount() {
        return actors.size();
    }

    public int activeThreadCount() {
        return activeThreads.size();
    }

    /**
     * Returns {@code true} if {@code chatId} currently has an active (non-retired) actor thread running.
     */
    public boolean isRunning(long chatId) {
        ChatActor actor = actors.get(chatId);
        return actor != null && actor.isRunningSnapshot();
    }

    /**
     * Returns an immutable snapshot of {@code chat_id}s currently executing in the coordinator.
     */
    public Set<Long> activeChatIds() {
        Set<Long> result = new LinkedHashSet<>();
        for (Map.Entry<Long, ChatActor> entry : actors.entrySet()) {
            if (entry.getValue().isRunningSnapshot()) {
                result.add(entry.getKey());
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Returns the number of queued (not yet started) triggers waiting behind an active turn for {@code chatId}.
     */
    public int pendingCount(long chatId) {
        ChatActor actor = actors.get(chatId);
        return actor == null ? 0 : actor.pendingCount();
    }

    /**
     * Granularly cancels any in-flight turn and queued triggers for {@code chatId} without affecting
     * other chats or shutting down the coordinator (ADR 0009 §3).
     *
     * @return {@code true} if an active turn or at least one queued trigger was cancelled.
     */
    public boolean cancelChat(long chatId) {
        ChatActor actor = actors.get(chatId);
        if (actor == null) {
            return false;
        }
        return actor.cancelPendingAndActive();
    }

    /**
     * Cancels any active in-flight turn for {@code chatId} only if it has not yet entered terminal
     * write commitment, preserving queued triggers (ADR 0002 §3, ADR 0005 §1).
     *
     * @return {@code true} if an active pre-commit turn was cancelled.
     */
    public boolean cancelIfPreemptible(long chatId) {
        return cancelIfPreemptible(chatId, DialogTurnContext.CancelReason.PEER_PREEMPTED);
    }

    /**
     * Cancels any active pre-commit in-flight turn for {@code chatId} with an explicit typed
     * {@link DialogTurnContext.CancelReason}, preserving queued triggers (ADR 0010 §2, §4).
     *
     * @return {@code true} if an active pre-commit turn was cancelled.
     */
    public boolean cancelIfPreemptible(long chatId, DialogTurnContext.CancelReason reason) {
        Objects.requireNonNull(reason, "reason must not be null");
        ChatActor actor = actors.get(chatId);
        if (actor == null) {
            return false;
        }
        return actor.cancelActiveIfPreemptible(reason);
    }

    private void startActorThread(ChatActor actor) {
        Thread thread = Thread.ofVirtual()
                .name("envoy-chat-" + actor.chatId + "-actor")
                .unstarted(() -> {
                    try {
                        actor.runLoop();
                    } finally {
                        activeThreads.remove(Thread.currentThread());
                    }
                });
        activeThreads.add(thread);
        if (closed) {
            activeThreads.remove(thread);
            actor.shutdown();
            return;
        }
        thread.start();
    }

    @PreDestroy
    @Override
    public void close() {
        closed = true;
        for (ChatActor actor : actors.values()) {
            actor.shutdown();
        }
        long deadlineNanos = System.nanoTime() + shutdownTimeout.toNanos();
        for (Thread thread : List.copyOf(activeThreads)) {
            thread.interrupt();
        }
        for (Thread thread : List.copyOf(activeThreads)) {
            long remainingMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            if (System.nanoTime() >= deadlineNanos) {
                break;
            }
            try {
                thread.join(remainingMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private enum EnqueueOutcome {
        START_NEW,
        ENQUEUED,
        RETIRED,
        CLOSED
    }

    private static final class TurnExecution {
        private final Thread thread;
        private boolean cancelled;
        private DialogTurnContext.CancelReason cancelReason;
        private boolean committed;

        TurnExecution(Thread thread) {
            this.thread = thread;
        }

        synchronized void cancel(DialogTurnContext.CancelReason reason) {
            Objects.requireNonNull(reason, "reason must not be null");
            if (!cancelled) {
                cancelled = true;
                cancelReason = reason;
            }
            thread.interrupt();
        }

        synchronized boolean cancelIfPreemptible(DialogTurnContext.CancelReason reason) {
            Objects.requireNonNull(reason, "reason must not be null");
            if (committed) {
                return false;
            }
            if (!cancelled) {
                cancelled = true;
                cancelReason = reason;
            }
            thread.interrupt();
            return true;
        }

        synchronized boolean markCommitted() {
            if (cancelled || (!committed && Thread.currentThread().isInterrupted())) {
                return false;
            }
            committed = true;
            return true;
        }

        synchronized boolean isCancelled() {
            return cancelled;
        }

        synchronized DialogTurnContext.CancelReason cancelReason() {
            return cancelReason;
        }

        synchronized boolean isCommitted() {
            return committed;
        }
    }

    private final class ChatActor {
        private final long chatId;
        private final List<DialogTurnTrigger> pending = new ArrayList<>();
        private boolean running;
        private boolean retired;
        private TurnExecution activeTurn;

        ChatActor(long chatId) {
            this.chatId = chatId;
        }

        synchronized EnqueueOutcome enqueue(DialogTurnTrigger trigger) {
            if (closed) {
                return EnqueueOutcome.CLOSED;
            }
            if (retired) {
                return EnqueueOutcome.RETIRED;
            }
            pending.add(trigger);
            if (activeTurn != null && !(trigger instanceof DialogTurnTrigger.ProactiveWakeTrigger)) {
                // Supersede the in-flight turn on the same chat_id immediately when new peer input arrives,
                // unless it has already entered terminal write commitment (ADR 0002 §3, ADR 0005 §1, ADR 0010 §2).
                activeTurn.cancelIfPreemptible(DialogTurnContext.CancelReason.PEER_PREEMPTED);
            }
            if (!running) {
                running = true;
                return EnqueueOutcome.START_NEW;
            }
            return EnqueueOutcome.ENQUEUED;
        }

        synchronized boolean cancelActiveIfPreemptible(DialogTurnContext.CancelReason reason) {
            return activeTurn != null && activeTurn.cancelIfPreemptible(reason);
        }

        synchronized boolean isRunningSnapshot() {
            return running && !retired;
        }

        synchronized int pendingCount() {
            return pending.size();
        }

        boolean cancelPendingAndActive() {
            List<DialogTurnTrigger> dropped;
            boolean hadActive;
            synchronized (this) {
                dropped = List.copyOf(pending);
                pending.clear();
                hadActive = activeTurn != null;
                if (activeTurn != null) {
                    activeTurn.cancel(DialogTurnContext.CancelReason.OPERATOR_CANCELLED);
                }
            }
            for (DialogTurnTrigger trigger : dropped) {
                notifyWakeOutcome(trigger, DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            }
            return hadActive || !dropped.isEmpty();
        }

        synchronized void shutdown() {
            retired = true;
            List<DialogTurnTrigger> dropped = List.copyOf(pending);
            pending.clear();
            for (DialogTurnTrigger trigger : dropped) {
                notifyWakeOutcome(trigger, DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            }
            if (activeTurn != null) {
                activeTurn.cancel(DialogTurnContext.CancelReason.SHUTDOWN);
            }
        }

        void runLoop() {
            try {
                while (!closed) {
                    DialogTurnTrigger trigger;
                    List<IncomingBurstWebhookPayload> coalescedBursts;
                    TurnExecution turn;
                    synchronized (this) {
                        // Clear any prior interrupt while holding monitor and before publishing activeTurn.
                        Thread.interrupted();
                        if (closed || retired || pending.isEmpty()) {
                            running = false;
                            retired = true;
                            actors.remove(chatId, this);
                            return;
                        }
                        DialogTurnTrigger head = pending.getFirst();
                        if (head instanceof DialogTurnTrigger.IncomingBurstTrigger) {
                            coalescedBursts = new ArrayList<>();
                            while (!pending.isEmpty()
                                    && pending.getFirst() instanceof DialogTurnTrigger.IncomingBurstTrigger incoming) {
                                pending.removeFirst();
                                coalescedBursts.add(incoming.payload());
                            }
                            trigger = new DialogTurnTrigger.IncomingBurstTrigger(coalescedBursts.getLast());
                        } else {
                            trigger = pending.removeFirst();
                            coalescedBursts = List.of();
                        }
                        turn = new TurnExecution(Thread.currentThread());
                        activeTurn = turn;
                    }

                    DialogTurnContext context = new DialogTurnContext(
                            trigger,
                            coalescedBursts,
                            turn::isCancelled,
                            turn::markCommitted,
                            turn::isCommitted,
                            turn::cancelReason);
                    DialogTurnTrigger.WakeTerminalStatus finalWakeStatus =
                            DialogTurnTrigger.WakeTerminalStatus.COMPLETED;
                    try {
                        turnHandler.handle(context);
                        if (context.wakeOutcome() != null) {
                            finalWakeStatus = context.wakeOutcome();
                        } else if (context.isCancelled()) {
                            finalWakeStatus = DialogTurnTrigger.WakeTerminalStatus.CANCELLED;
                        }
                    } catch (InterruptedException ex) {
                        log.debug("Dialog turn interrupted for chat_id={}", chatId);
                        finalWakeStatus = DialogTurnTrigger.WakeTerminalStatus.CANCELLED;
                    } catch (RuntimeException | Error ex) {
                        log.error("Unhandled failure in dialog turn for chat_id={}", chatId, ex);
                        finalWakeStatus = DialogTurnTrigger.WakeTerminalStatus.FAILED;
                    } finally {
                        synchronized (this) {
                            activeTurn = null;
                            Thread.interrupted();
                        }
                        notifyWakeOutcome(trigger, finalWakeStatus);
                    }
                }
            } finally {
                List<DialogTurnTrigger> remaining;
                synchronized (this) {
                    activeTurn = null;
                    running = false;
                    retired = true;
                    remaining = List.copyOf(pending);
                    pending.clear();
                    actors.remove(chatId, this);
                }
                for (DialogTurnTrigger trigger : remaining) {
                    notifyWakeOutcome(trigger, DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
                }
            }
        }

        private void notifyWakeOutcome(
                DialogTurnTrigger trigger, DialogTurnTrigger.WakeTerminalStatus status) {
            try {
                switch (trigger) {
                    case DialogTurnTrigger.DelayedBurstTrigger delayed ->
                            delayed.completionCallback().accept(status);
                    case DialogTurnTrigger.ProactiveWakeTrigger proactive ->
                            proactive.completionCallback().accept(status);
                    case DialogTurnTrigger.IncomingBurstTrigger ignored -> {}
                }
            } catch (RuntimeException ex) {
                log.warn("Wake completion callback failed for chat_id={}", chatId, ex);
            }
        }
    }
}
