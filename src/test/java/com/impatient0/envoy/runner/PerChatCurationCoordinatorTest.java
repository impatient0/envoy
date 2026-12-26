package com.impatient0.envoy.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PerChatCurationCoordinatorTest {

    private record TestResult(long chatId, CurationOutcome outcome, boolean sessionEvicted, String detail) {}

    private static PerChatCurationCoordinator<TestResult> newCoordinator(
            CacheSessionStore sessionStore, AtomicInteger failedMarks) {
        return new PerChatCurationCoordinator<>(
                LoggerFactory.getLogger(PerChatCurationCoordinatorTest.class),
                "test",
                "test-curator-",
                sessionStore,
                TestResult::outcome,
                TestResult::sessionEvicted,
                res -> new TestResult(res.chatId(), res.outcome(), true, res.detail()),
                (id, detail) -> new TestResult(id, CurationOutcome.FAILED, false, detail),
                id -> failedMarks.incrementAndGet());
    }

    @Test
    void coalescesConcurrentBackgroundCallsAndPromotesManualEviction() throws Exception {
        CacheSessionStore sessionStore = mock(CacheSessionStore.class);
        AtomicInteger failedMarks = new AtomicInteger();
        PerChatCurationCoordinator<TestResult> coordinator = newCoordinator(sessionStore, failedMarks);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        AtomicBoolean sawBypass = new AtomicBoolean();
        AtomicBoolean sawEvictFlag = new AtomicBoolean();

        CompletableFuture<TestResult> bg1 = coordinator.launchCoalesced(42L, false, run -> {
            runs.incrementAndGet();
            entered.countDown();
            await(release);
            sawBypass.set(run.forceBypassMinTurns().get());
            sawEvictFlag.set(run.evictOnSuccess().get());
            return new TestResult(42L, CurationOutcome.READY, false, null);
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<TestResult> bg2 = coordinator.launchCoalesced(42L, false, run -> {
            runs.incrementAndGet();
            return new TestResult(42L, CurationOutcome.READY, false, "should not run");
        });
        CompletableFuture<TestResult> manual = coordinator.launchCoalesced(42L, true, run -> {
            runs.incrementAndGet();
            return new TestResult(42L, CurationOutcome.READY, true, "should not rerun");
        });

        release.countDown();
        assertThat(bg1).isSameAs(bg2);
        TestResult bgResult = bg1.get(5, TimeUnit.SECONDS);
        TestResult manualResult = manual.get(5, TimeUnit.SECONDS);

        assertThat(runs.get()).isEqualTo(1);
        assertThat(sawBypass.get()).isTrue();
        assertThat(sawEvictFlag.get()).isTrue();
        assertThat(bgResult.sessionEvicted()).isFalse();
        assertThat(manualResult.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(manualResult.sessionEvicted()).isTrue();
        verify(sessionStore, times(1)).evict(42L);
        assertThat(failedMarks.get()).isZero();
    }

    @Test
    void manualJoinRelaunchesWhenInFlightBackgroundRunReturnsSkipped() throws Exception {
        CacheSessionStore sessionStore = mock(CacheSessionStore.class);
        PerChatCurationCoordinator<TestResult> coordinator = newCoordinator(sessionStore, new AtomicInteger());

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();

        CompletableFuture<TestResult> bg = coordinator.launchCoalesced(77L, false, run -> {
            runs.incrementAndGet();
            entered.countDown();
            await(release);
            return new TestResult(77L, CurationOutcome.SKIPPED, false, "stale");
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<TestResult> manual = coordinator.launchCoalesced(77L, true, run -> {
            runs.incrementAndGet();
            assertThat(run.forceBypassMinTurns().get()).isTrue();
            assertThat(run.evictOnSuccess().get()).isTrue();
            return new TestResult(77L, CurationOutcome.READY, true, "manual-ok");
        });

        release.countDown();
        assertThat(bg.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(CurationOutcome.SKIPPED);
        TestResult manualRes = manual.get(5, TimeUnit.SECONDS);
        assertThat(manualRes.outcome()).isEqualTo(CurationOutcome.READY);
        assertThat(manualRes.detail()).isEqualTo("manual-ok");
        assertThat(runs.get()).isEqualTo(2);
    }

    @Test
    void exceptionAndNullResultMarkFailureAndClearInFlightEntry() throws Exception {
        CacheSessionStore sessionStore = mock(CacheSessionStore.class);
        AtomicInteger failedMarks = new AtomicInteger();
        PerChatCurationCoordinator<TestResult> coordinator = newCoordinator(sessionStore, failedMarks);

        TestResult failed = coordinator.launchCoalesced(99L, false, run -> {
            throw new IllegalStateException("boom");
        }).get(5, TimeUnit.SECONDS);
        assertThat(failed.outcome()).isEqualTo(CurationOutcome.FAILED);
        assertThat(failed.detail()).isEqualTo("boom");
        assertThat(failedMarks.get()).isEqualTo(1);

        TestResult nullRes = coordinator.launchCoalesced(99L, false, run -> null)
                .get(5, TimeUnit.SECONDS);
        assertThat(nullRes.outcome()).isEqualTo(CurationOutcome.FAILED);
        assertThat(nullRes.detail()).isEqualTo("unexpected termination");

        TestResult recovered = coordinator.launchCoalesced(
                99L, false, run -> new TestResult(99L, CurationOutcome.READY, false, "ok"))
                .get(5, TimeUnit.SECONDS);
        assertThat(recovered.outcome()).isEqualTo(CurationOutcome.READY);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting on latch");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
