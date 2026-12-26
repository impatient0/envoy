package com.impatient0.envoy.runner;

import com.impatient0.envoy.runner.StyleProfileCuratorService.CurationOutcome;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;

/**
 * Per-{@code chat_id} virtual-thread coalescing coordinator for async style and pragmatics
 * curation runs (ADR 0012 §3.5, ADR 0013 §2).
 *
 * <p>Uses a CAS {@link ConcurrentHashMap} entry per chat so concurrent background triggers share
 * one in-flight run, while a manual refresh promotes the in-flight run (bypassing
 * {@code refresh_min_new_turns} and forcing {@link CacheSession} eviction) and re-launches or
 * evicts after completion if the background run had already passed those gates.
 */
final class PerChatCurationCoordinator<R> {

    private final Logger log;
    private final String curationLabel;
    private final String threadNamePrefix;
    private final CacheSessionStore sessionStore;
    private final Function<R, CurationOutcome> outcomeExtractor;
    private final Predicate<R> sessionEvictedExtractor;
    private final UnaryOperator<R> withSessionEvicted;
    private final BiFunction<Long, String, R> failureFactory;
    private final LongConsumer markFailed;
    private final ConcurrentHashMap<Long, InFlightRun<R>> inFlightByChat = new ConcurrentHashMap<>();

    PerChatCurationCoordinator(
            Logger log,
            String curationLabel,
            String threadNamePrefix,
            CacheSessionStore sessionStore,
            Function<R, CurationOutcome> outcomeExtractor,
            Predicate<R> sessionEvictedExtractor,
            UnaryOperator<R> withSessionEvicted,
            BiFunction<Long, String, R> failureFactory,
            LongConsumer markFailed) {
        this.log = Objects.requireNonNull(log, "log must not be null");
        this.curationLabel = Objects.requireNonNull(curationLabel, "curationLabel must not be null");
        this.threadNamePrefix = Objects.requireNonNull(threadNamePrefix, "threadNamePrefix must not be null");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore must not be null");
        this.outcomeExtractor = Objects.requireNonNull(outcomeExtractor, "outcomeExtractor must not be null");
        this.sessionEvictedExtractor =
                Objects.requireNonNull(sessionEvictedExtractor, "sessionEvictedExtractor must not be null");
        this.withSessionEvicted =
                Objects.requireNonNull(withSessionEvicted, "withSessionEvicted must not be null");
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory must not be null");
        this.markFailed = Objects.requireNonNull(markFailed, "markFailed must not be null");
    }

    CompletableFuture<R> launchCoalesced(
            long chatId, boolean manual, Function<InFlightRun<R>, R> task) {
        Objects.requireNonNull(task, "task must not be null");
        while (true) {
            InFlightRun<R> existing = inFlightByChat.get(chatId);
            if (existing != null) {
                if (manual) {
                    existing.evictOnSuccess().set(true);
                    existing.forceBypassMinTurns().set(true);
                    // Existing background run may have already passed the skip or eviction check;
                    // enforce both invariants once it completes (after it has been removed from inFlightByChat).
                    return existing.future().thenCompose(res -> {
                        CurationOutcome outcome = outcomeExtractor.apply(res);
                        if (outcome == CurationOutcome.SKIPPED) {
                            return launchCoalesced(chatId, true, task);
                        }
                        if (outcome == CurationOutcome.READY && !sessionEvictedExtractor.test(res)) {
                            sessionStore.evict(chatId);
                            return CompletableFuture.completedFuture(withSessionEvicted.apply(res));
                        }
                        return CompletableFuture.completedFuture(res);
                    });
                }
                return existing.future();
            }

            CompletableFuture<R> future = new CompletableFuture<>();
            InFlightRun<R> created = new InFlightRun<>(
                    future,
                    new AtomicBoolean(manual),
                    new AtomicBoolean(manual));
            if (inFlightByChat.putIfAbsent(chatId, created) == null) {
                Thread.ofVirtual()
                        .name(threadNamePrefix + chatId)
                        .start(() -> executeAndComplete(chatId, created, task));
                return future;
            }
        }
    }

    private void executeAndComplete(
            long chatId, InFlightRun<R> run, Function<InFlightRun<R>, R> task) {
        R result = null;
        try {
            result = task.apply(run);
        } catch (Throwable ex) {
            log.warn("Unexpected error during {} curation for chat_id={}: {}",
                    curationLabel, chatId, ex.getMessage(), ex);
            try {
                markFailed.accept(chatId);
            } catch (RuntimeException dbEx) {
                log.debug("Failed to record {} curation failure for chat_id={}: {}",
                        curationLabel, chatId, dbEx.getMessage());
            }
            result = failureFactory.apply(chatId, ex.getMessage());
        } finally {
            // Remove from inFlightByChat strictly before completing the future so waiters and
            // synchronous thenCompose follow-ups never coalesce onto an already-finished run.
            inFlightByChat.remove(chatId, run);
            run.future().complete(
                    result != null
                            ? result
                            : failureFactory.apply(chatId, "unexpected termination"));
        }
    }

    record InFlightRun<R>(
            CompletableFuture<R> future,
            AtomicBoolean forceBypassMinTurns,
            AtomicBoolean evictOnSuccess) {}
}
