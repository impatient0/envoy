package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.testsupport.StateWebhookFixtures;
import com.impatient0.envoy.testsupport.RunnerFixtures;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DialogActorCoordinatorTest {

    private static IncomingBurstWebhookPayload burst(long chatId, long msgId, String text) {
        return StateWebhookFixtures.incomingBurst(
                "incoming_burst",
                chatId,
                "Peer " + chatId,
                null,
                1,
                List.of(new WebhookBurstMessage(
                        msgId, text, null, null, null, "2026-11-25T18:00:00Z", false, null)),
                null);
    }

    @Test
    void executesDistinctChatsConcurrentlyOnVirtualThreads() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch releaseBoth = new CountDownLatch(1);
        List<Boolean> virtualFlags = new CopyOnWriteArrayList<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            virtualFlags.add(Thread.currentThread().isVirtual());
            bothStarted.countDown();
            releaseBoth.await(5, TimeUnit.SECONDS);
        })) {
            assertThat(coordinator.submit(burst(101L, 1L, "hello 101"))).isTrue();
            assertThat(coordinator.submit(burst(202L, 1L, "hello 202"))).isTrue();

            assertThat(bothStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(virtualFlags).containsExactly(true, true);
            releaseBoth.countDown();
        }
    }

    @Test
    void serializesTurnsPerChatAndCancelsSupersededTurnWhileCoalescingBursts() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch firstInterrupted = new CountDownLatch(1);
        CountDownLatch releaseFirstCleanup = new CountDownLatch(1);
        CountDownLatch secondFinished = new CountDownLatch(1);

        AtomicInteger concurrentExecutionsForSameChat = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        List<List<Long>> executedBurstMsgIds = new CopyOnWriteArrayList<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            int active = concurrentExecutionsForSameChat.incrementAndGet();
            maxConcurrent.accumulateAndGet(active, Math::max);
            try {
                if (ctx.latestBurst().burstMessages().getFirst().msgId() == 1L) {
                    firstStarted.countDown();
                    try {
                        Thread.sleep(5_000);
                    } catch (InterruptedException ex) {
                        assertThat(ctx.isCancelled()).isTrue();
                        firstInterrupted.countDown();
                        // Hold briefly so two follow-up bursts coalesce before turn 1 exits.
                        releaseFirstCleanup.await(3, TimeUnit.SECONDS);
                        throw ex;
                    }
                } else {
                    List<Long> msgIds = ctx.coalescedBursts().stream()
                            .map(b -> b.burstMessages().getFirst().msgId())
                            .toList();
                    executedBurstMsgIds.add(msgIds);
                    secondFinished.countDown();
                }
            } finally {
                concurrentExecutionsForSameChat.decrementAndGet();
            }
        })) {
            coordinator.submit(burst(555L, 1L, "first"));
            assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();

            // Supersede turn 1 with burst 2.
            coordinator.submit(burst(555L, 2L, "second"));
            assertThat(firstInterrupted.await(3, TimeUnit.SECONDS)).isTrue();

            // Submit burst 3 while turn 1 is winding down so burst 2 and 3 coalesce.
            coordinator.submit(burst(555L, 3L, "third"));
            releaseFirstCleanup.countDown();

            assertThat(secondFinished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(maxConcurrent.get()).isEqualTo(1);
            assertThat(executedBurstMsgIds).containsExactly(List.of(2L, 3L));
        }
    }

    @Test
    void shutdownInterruptsInFlightTurnsAndDrainsActorThreads() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);

        DialogActorCoordinator coordinator = new DialogActorCoordinator(ctx -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ex) {
                interrupted.countDown();
                throw ex;
            }
        }, Duration.ofSeconds(3));

        coordinator.submit(burst(777L, 1L, "blocking"));
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

        coordinator.close();

        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(coordinator.activeThreadCount()).isZero();
        assertThat(coordinator.activeActorCount()).isZero();
        assertThat(coordinator.submit(burst(777L, 2L, "after close"))).isFalse();
    }

    @Test
    void deliversWakeCallbacksAndDoesNotCancelActiveTurnForProactiveWake() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch proactiveDone = new CountDownLatch(1);
        CountDownLatch delayedCancelledDone = new CountDownLatch(1);
        AtomicReference<DialogTurnTrigger.WakeTerminalStatus> proactiveStatus = new AtomicReference<>();
        AtomicReference<DialogTurnTrigger.WakeTerminalStatus> delayedStatus = new AtomicReference<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            if (ctx.trigger() instanceof DialogTurnTrigger.IncomingBurstTrigger) {
                firstStarted.countDown();
                releaseFirst.await(3, TimeUnit.SECONDS);
                assertThat(ctx.isCancelled()).isFalse();
            } else if (ctx.trigger() instanceof DialogTurnTrigger.ProactiveWakeTrigger) {
                ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);
            } else if (ctx.trigger() instanceof DialogTurnTrigger.DelayedBurstTrigger) {
                ctx.markWakeOutcome(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            }
        })) {
            coordinator.submit(burst(888L, 1L, "active burst"));
            assertThat(firstStarted.await(3, TimeUnit.SECONDS)).isTrue();

            var proactive = new DialogTurnTrigger.ProactiveWakeTrigger(
                    10L,
                    888L,
                    "mission_outreach",
                    "{\"mission_id\":\"m1\"}",
                    "http://127.0.0.1:8765/mcp/dialog",
                    "secret-proactive-tok",
                    Instant.now().plusSeconds(300),
                    status -> {
                        proactiveStatus.set(status);
                        proactiveDone.countDown();
                    });
            assertThat(proactive.toString()).doesNotContain("secret-proactive-tok").contains("[REDACTED]");
            assertThat(coordinator.submit(proactive)).isTrue();

            // Proactive wake must wait behind active incoming burst rather than cancelling it.
            Thread.sleep(50);
            assertThat(proactiveDone.getCount()).isEqualTo(1);
            releaseFirst.countDown();

            assertThat(proactiveDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(proactiveStatus.get()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.COMPLETED);

            var delayed = RunnerFixtures.delayedBurstTrigger(
                    11L,
                    889L,
                    "http://127.0.0.1:8765/mcp/dialog",
                    "secret-delayed-tok",
                    Instant.now().plusSeconds(300),
                    List.of(),
                    null,
                    status -> {
                        delayedStatus.set(status);
                        delayedCancelledDone.countDown();
                    });
            assertThat(delayed.toString()).doesNotContain("secret-delayed-tok").contains("[REDACTED]");
            assertThat(coordinator.submit(delayed)).isTrue();

            assertThat(delayedCancelledDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(delayedStatus.get()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
        }
    }

    @Test
    void inspectsActiveAndPendingChatsAndGranularlyCancelsSingleChatWithoutAffectingOthers() throws Exception {
        CountDownLatch chat1Started = new CountDownLatch(1);
        CountDownLatch chat2Started = new CountDownLatch(1);
        CountDownLatch chat1Interrupted = new CountDownLatch(1);
        CountDownLatch releaseChat2 = new CountDownLatch(1);
        CountDownLatch chat2Done = new CountDownLatch(1);
        CountDownLatch queuedWakeCancelled = new CountDownLatch(1);
        CountDownLatch chat1PostCancelDone = new CountDownLatch(1);
        AtomicReference<DialogTurnTrigger.WakeTerminalStatus> queuedWakeStatus = new AtomicReference<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            if (ctx.chatId() == 101L) {
                if (ctx.trigger() instanceof DialogTurnTrigger.ProactiveWakeTrigger p
                        && "post_cancel".equals(p.reason())) {
                    chat1PostCancelDone.countDown();
                    return;
                }
                chat1Started.countDown();
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ex) {
                    chat1Interrupted.countDown();
                    throw ex;
                }
            } else if (ctx.chatId() == 202L) {
                chat2Started.countDown();
                releaseChat2.await(5, TimeUnit.SECONDS);
                chat2Done.countDown();
            }
        })) {
            assertThat(coordinator.isRunning(101L)).isFalse();
            assertThat(coordinator.activeChatIds()).isEmpty();
            assertThat(coordinator.pendingCount(101L)).isZero();
            assertThat(coordinator.cancelChat(101L)).isFalse();

            coordinator.submit(burst(101L, 1L, "chat 1 active"));
            coordinator.submit(burst(202L, 1L, "chat 2 active"));
            assertThat(chat1Started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(chat2Started.await(3, TimeUnit.SECONDS)).isTrue();

            var queuedProactive = new DialogTurnTrigger.ProactiveWakeTrigger(
                    55L,
                    101L,
                    "queued_outreach",
                    null,
                    "http://127.0.0.1:8765/mcp/dialog",
                    null,
                    null,
                    status -> {
                        queuedWakeStatus.set(status);
                        queuedWakeCancelled.countDown();
                    });
            coordinator.submit(queuedProactive);

            assertThat(coordinator.isRunning(101L)).isTrue();
            assertThat(coordinator.isRunning(202L)).isTrue();
            assertThat(coordinator.activeChatIds()).containsExactlyInAnyOrder(101L, 202L);
            assertThat(coordinator.pendingCount(101L)).isEqualTo(1);
            assertThat(coordinator.pendingCount(202L)).isZero();

            // Granularly cancel chat 101; chat 202 and coordinator remain completely healthy.
            assertThat(coordinator.cancelChat(101L)).isTrue();
            assertThat(chat1Interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(queuedWakeCancelled.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(queuedWakeStatus.get()).isEqualTo(DialogTurnTrigger.WakeTerminalStatus.CANCELLED);
            assertThat(coordinator.pendingCount(101L)).isZero();
            assertThat(coordinator.isRunning(202L)).isTrue();

            releaseChat2.countDown();
            assertThat(chat2Done.await(3, TimeUnit.SECONDS)).isTrue();

            // Coordinator still accepts new turns for chat 101 after granular cancellation.
            assertThat(coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    0L, 101L, "post_cancel", null, "http://127.0.0.1:8765/mcp/dialog", null, null)))
                    .isTrue();
            assertThat(chat1PostCancelDone.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void cancelIfPreemptibleCancelsPreCommitTurnWithoutDroppingQueuedTriggersAndRespectsCommittedLock()
            throws Exception {
        CountDownLatch preCommitStarted = new CountDownLatch(1);
        CountDownLatch preCommitInterrupted = new CountDownLatch(1);
        CountDownLatch queuedProactiveDone = new CountDownLatch(1);
        CountDownLatch committedStarted = new CountDownLatch(1);
        CountDownLatch releaseCommitted = new CountDownLatch(1);
        CountDownLatch committedFinishedCleanly = new CountDownLatch(1);
        CountDownLatch followUpBurstDone = new CountDownLatch(1);
        AtomicReference<Boolean> committedSawInterrupt = new AtomicReference<>(false);
        AtomicReference<Boolean> markCommittedAfterCancel = new AtomicReference<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            if (ctx.chatId() == 910L) {
                if (ctx.trigger() instanceof DialogTurnTrigger.ProactiveWakeTrigger) {
                    queuedProactiveDone.countDown();
                    return;
                }
                preCommitStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ex) {
                    assertThat(ctx.isCancelled()).isTrue();
                    markCommittedAfterCancel.set(ctx.markCommitted());
                    assertThat(ctx.cancelReason()).isEqualTo(DialogTurnContext.CancelReason.PEER_PREEMPTED);
                    preCommitInterrupted.countDown();
                    throw ex;
                }
            } else if (ctx.chatId() == 911L) {
                long msgId = ctx.latestBurst().burstMessages().getFirst().msgId();
                if (msgId == 1L) {
                    assertThat(ctx.markCommitted()).isTrue();
                    assertThat(ctx.isCommitted()).isTrue();
                    committedStarted.countDown();
                    try {
                        releaseCommitted.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        committedSawInterrupt.set(true);
                        throw ex;
                    }
                    assertThat(ctx.isCancelled()).isFalse();
                    committedFinishedCleanly.countDown();
                } else {
                    followUpBurstDone.countDown();
                }
            }
        })) {
            // 1. Pre-commit turn is cancelled by cancelIfPreemptible while queued trigger is preserved.
            coordinator.submit(burst(910L, 1L, "pre-commit"));
            assertThat(preCommitStarted.await(3, TimeUnit.SECONDS)).isTrue();
            coordinator.submit(RunnerFixtures.proactiveWakeTrigger(
                    1L, 910L, "queued", null, "http://127.0.0.1:8765/mcp/dialog", null, null));

            assertThat(coordinator.cancelIfPreemptible(910L)).isTrue();
            assertThat(preCommitInterrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(markCommittedAfterCancel.get()).isFalse();
            assertThat(queuedProactiveDone.await(3, TimeUnit.SECONDS)).isTrue();

            // 2. Committed turn ignores both cancelIfPreemptible and incoming burst enqueue, finishing cleanly
            // before executing the follow-up burst.
            coordinator.submit(burst(911L, 1L, "committed"));
            assertThat(committedStarted.await(3, TimeUnit.SECONDS)).isTrue();

            assertThat(coordinator.cancelIfPreemptible(911L)).isFalse();
            coordinator.submit(burst(911L, 2L, "follow-up"));
            Thread.sleep(40);
            assertThat(followUpBurstDone.getCount()).isEqualTo(1);

            releaseCommitted.countDown();
            assertThat(committedFinishedCleanly.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(committedSawInterrupt.get()).isFalse();
            assertThat(followUpBurstDone.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void exposesTypedCancelReasonForPeerPreemptionOperatorCancelAndShutdown() throws Exception {
        CountDownLatch enqueueStarted = new CountDownLatch(1);
        CountDownLatch enqueueCancelled = new CountDownLatch(1);
        AtomicReference<DialogTurnContext.CancelReason> enqueueReason = new AtomicReference<>();

        CountDownLatch operatorStarted = new CountDownLatch(1);
        CountDownLatch operatorCancelled = new CountDownLatch(1);
        AtomicReference<DialogTurnContext.CancelReason> operatorReason = new AtomicReference<>();

        CountDownLatch shutdownStarted = new CountDownLatch(1);
        CountDownLatch shutdownCancelled = new CountDownLatch(1);
        AtomicReference<DialogTurnContext.CancelReason> shutdownReason = new AtomicReference<>();

        try (DialogActorCoordinator coordinator = RunnerFixtures.dialogActorCoordinator(ctx -> {
            long chatId = ctx.chatId();
            if (chatId == 950L) {
                if (ctx.latestBurst() != null && ctx.latestBurst().burstMessages().getFirst().msgId() == 1L) {
                    enqueueStarted.countDown();
                    try {
                        Thread.sleep(5_000);
                    } catch (InterruptedException ex) {
                        enqueueReason.set(ctx.cancelReason());
                        enqueueCancelled.countDown();
                        throw ex;
                    }
                }
            } else if (chatId == 951L) {
                operatorStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ex) {
                    operatorReason.set(ctx.cancelReason());
                    operatorCancelled.countDown();
                    throw ex;
                }
            } else if (chatId == 952L) {
                shutdownStarted.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ex) {
                    shutdownReason.set(ctx.cancelReason());
                    shutdownCancelled.countDown();
                    throw ex;
                }
            }
        })) {
            // 1. Incoming peer burst preempts pre-commit turn with PEER_PREEMPTED.
            coordinator.submit(burst(950L, 1L, "first"));
            assertThat(enqueueStarted.await(3, TimeUnit.SECONDS)).isTrue();
            coordinator.submit(burst(950L, 2L, "second"));
            assertThat(enqueueCancelled.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(enqueueReason.get()).isEqualTo(DialogTurnContext.CancelReason.PEER_PREEMPTED);

            // 2. cancelChat sets OPERATOR_CANCELLED.
            coordinator.submit(burst(951L, 1L, "operator"));
            assertThat(operatorStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.cancelChat(951L)).isTrue();
            assertThat(operatorCancelled.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(operatorReason.get()).isEqualTo(DialogTurnContext.CancelReason.OPERATOR_CANCELLED);

            // 3. close() sets SHUTDOWN.
            coordinator.submit(burst(952L, 1L, "shutdown"));
            assertThat(shutdownStarted.await(3, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(shutdownCancelled.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(shutdownReason.get()).isEqualTo(DialogTurnContext.CancelReason.SHUTDOWN);
    }
}
