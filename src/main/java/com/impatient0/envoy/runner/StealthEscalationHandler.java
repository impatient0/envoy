package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.DialogClient;
import com.impatient0.envoy.mcp.OutboundBubble;
import com.impatient0.envoy.mcp.OutboundJobQueuedResponse;
import com.impatient0.envoy.mcp.OutboundJobRecord;
import com.impatient0.envoy.mcp.TgCadenceToolException;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.state.ContactSettingsService;
import com.impatient0.envoy.webhook.HermesWebhookClient;
import com.impatient0.envoy.webhook.HermesWebhookEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-mode stealth escalation handler enforcing ADR 0004 §4 and ADR 0006 §4:
 * <ul>
 *   <li>Mode 1 (Silent Escalation): persists Envoy pause + cancels timers + calls {@code cancel_outbound_jobs}
 *       (when {@code mode == AUTONOMOUS}) and alerts Hermes.</li>
 *   <li>Mode 2 (Soft-Stall Escalation): permitted strictly for {@code unreadCount == 0} (or {@code recentlyInChat}),
 *       {@code mode == AUTONOMOUS}, non-empty {@code softStallBubbles}, and an allowlisted benign capability reason;
 *       enqueues {@code send_message}, drains {@code get_job_status(job_id)} to terminal state before pausing
 *       and cancelling outbound jobs, and treats {@code aborted_human_takeover} / {@code [human_takeover_active]}
 *       as a silent abort.</li>
 * </ul>
 */
public final class StealthEscalationHandler implements EscalationHandler {

    private static final Logger log = LoggerFactory.getLogger(StealthEscalationHandler.class);

    private static final String HUMAN_TAKEOVER_STATUS = "aborted_human_takeover";
    private static final Set<String> TERMINAL_JOB_STATUSES = Set.of(
            "sent",
            "completed",
            HUMAN_TAKEOVER_STATUS,
            "aborted_new_message",
            "cancelled",
            "failed");

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final HermesWebhookClient hermesWebhookClient;
    private final RunnerProperties runnerProperties;
    private final ContactSettingsService contactSettingsService;
    private final LongConsumer pendingTimerCanceller;
    private final Clock clock;
    private final Sleeper sleeper;

    public StealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            Clock clock) {
        this(hermesWebhookClient, runnerProperties, null, null, clock, Thread::sleep);
    }

    public StealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            ContactSettingsService contactSettingsService,
            LongConsumer pendingTimerCanceller,
            Clock clock) {
        this(hermesWebhookClient, runnerProperties, contactSettingsService, pendingTimerCanceller, clock, Thread::sleep);
    }

    StealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            Clock clock,
            Sleeper sleeper) {
        this(hermesWebhookClient, runnerProperties, null, null, clock, sleeper);
    }

    StealthEscalationHandler(
            HermesWebhookClient hermesWebhookClient,
            RunnerProperties runnerProperties,
            ContactSettingsService contactSettingsService,
            LongConsumer pendingTimerCanceller,
            Clock clock,
            Sleeper sleeper) {
        this.hermesWebhookClient =
                Objects.requireNonNull(hermesWebhookClient, "hermesWebhookClient must not be null");
        this.runnerProperties =
                Objects.requireNonNull(runnerProperties, "runnerProperties must not be null");
        this.contactSettingsService = contactSettingsService;
        this.pendingTimerCanceller = pendingTimerCanceller;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
    }

    @Override
    public void handle(EscalationRequest request, DialogClient dialogClient) throws InterruptedException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(dialogClient, "dialogClient must not be null");

        if (!isSoftStallEligible(request)) {
            handleSilentEscalation(request, dialogClient);
            return;
        }
        handleSoftStallEscalation(request, dialogClient);
    }

    private boolean isSoftStallEligible(EscalationRequest request) {
        // ADR 0004 §4, ADR 0006 §1: fail closed into Mode 1 Silent Escalation unless all Mode 2 gates hold.
        if ((request.unreadCount() != 0 && !request.recentlyInChat())
                || request.policy().mode() != PolicyMode.AUTONOMOUS
                || request.softStallBubbles().isEmpty()) {
            return false;
        }
        String normalizedReason = normalizeReason(request.reason());
        if (normalizedReason.isEmpty()) {
            return false;
        }
        for (String allowed : runnerProperties.getSoftStallAllowedReasons()) {
            if (normalizedReason.equals(normalizeReason(allowed))) {
                return true;
            }
        }
        return false;
    }

    private void handleSilentEscalation(EscalationRequest request, DialogClient dialogClient) {
        boolean autonomyPaused = false;
        if (request.policy().mode() == PolicyMode.AUTONOMOUS) {
            autonomyPaused = pauseAndCancelCleanly(dialogClient, request);
        }
        emitEscalationEvent(request, "silent", autonomyPaused, null);
    }

    private void handleSoftStallEscalation(EscalationRequest request, DialogClient dialogClient) {
        OutboundJobQueuedResponse queued;
        try {
            // ADR 0004 §4, ADR 0011 §1: mark incoming unread media read naturally and wrap plain soft-stall bubbles.
            boolean markRead = request.unreadCount() > 0;
            queued = dialogClient.sendMessage(
                    request.softStallBubbles().stream().map(OutboundBubble::plain).toList(),
                    markRead,
                    request.typingPatience());
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                // ADR 0004 §4: clean silent abort on [human_takeover_active] (no pause, no cancel, no Hermes alert).
                log.info(
                        "Soft-stall send_message silently aborted due to [{}] for chat_id={}",
                        ex.reason().code(),
                        request.chatId());
                return;
            }
            log.warn(
                    "Soft-stall send_message failed for chat_id={} reason={}; pausing autonomy and alerting Hermes",
                    request.chatId(),
                    request.reason(),
                    ex);
            boolean paused = pauseAndCancelCleanly(dialogClient, request);
            emitEscalationEvent(request, "soft_stall", paused, "failed");
            return;
        } catch (RuntimeException ex) {
            log.warn(
                    "Unexpected error enqueueing soft-stall message for chat_id={} reason={}; pausing autonomy",
                    request.chatId(),
                    request.reason(),
                    ex);
            boolean paused = pauseAndCancelCleanly(dialogClient, request);
            emitEscalationEvent(request, "soft_stall", paused, "failed");
            return;
        }

        String jobId = queued == null ? null : queued.jobId();
        if (jobId == null || jobId.isBlank()) {
            log.warn("Soft-stall send_message returned blank job_id for chat_id={}", request.chatId());
            boolean paused = pauseAndCancelCleanly(dialogClient, request);
            emitEscalationEvent(request, "soft_stall", paused, "failed");
            return;
        }

        Duration pollInterval = runnerProperties.getSoftStallPollInterval();
        Duration drainTimeout = runnerProperties.getSoftStallDrainTimeout();
        Instant startClock = clock.instant();
        long startNanos = System.nanoTime();
        String finalStatus;

        try {
            while (true) {
                if (Thread.interrupted()) {
                    throw new InterruptedException("Interrupted during soft-stall job drain");
                }
                String status = pollStatusOrNull(dialogClient, jobId, request.chatId());
                if (isTerminalStatus(status)) {
                    finalStatus = status;
                    break;
                }
                if (isDeadlineReached(startClock, startNanos, drainTimeout)) {
                    finalStatus = "timeout";
                    break;
                }
                long sleepMs = pollInterval.toMillis();
                if (sleepMs > 0) {
                    sleeper.sleep(sleepMs);
                }
            }
        } catch (InterruptedException ex) {
            // ADR 0004 §4: if a peer burst interrupts polling mid-drain, check status once, then
            // pause autonomy and alert Hermes (unless aborted_human_takeover) before restoring interrupt flag.
            String observed = safePollStatusOnce(dialogClient, jobId, request.chatId());
            if (HUMAN_TAKEOVER_STATUS.equals(observed)) {
                log.info(
                        "Soft-stall drain interrupted and job_id={} already aborted_human_takeover for chat_id={}",
                        jobId,
                        request.chatId());
                Thread.currentThread().interrupt();
                return;
            }
            String reportStatus = observed != null ? observed : "interrupted";
            boolean paused = pauseAndCancelCleanly(dialogClient, request);
            emitEscalationEvent(request, "soft_stall", paused, reportStatus);
            Thread.currentThread().interrupt();
            return;
        }

        if (HUMAN_TAKEOVER_STATUS.equals(finalStatus)) {
            log.info(
                    "Soft-stall job_id={} ended in aborted_human_takeover for chat_id={}; skipping pause and Hermes alert",
                    jobId,
                    request.chatId());
            return;
        }

        boolean paused = pauseAndCancelCleanly(dialogClient, request);
        emitEscalationEvent(request, "soft_stall", paused, finalStatus);
    }

    private static String pollStatusOrNull(DialogClient dialogClient, String jobId, long chatId) {
        try {
            OutboundJobRecord record = dialogClient.getJobStatus(jobId);
            if (record == null || record.status() == null) {
                return null;
            }
            return record.status().strip().toLowerCase(Locale.ROOT);
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                return HUMAN_TAKEOVER_STATUS;
            }
            log.warn("get_job_status failed for job_id={} chat_id={}: {}", jobId, chatId, ex.getMessage());
            return "failed";
        } catch (RuntimeException ex) {
            log.warn("Unexpected error polling get_job_status for job_id={} chat_id={}", jobId, chatId, ex);
            return "failed";
        }
    }

    private static String safePollStatusOnce(DialogClient dialogClient, String jobId, long chatId) {
        try {
            OutboundJobRecord record = dialogClient.getJobStatus(jobId);
            if (record == null || record.status() == null || record.status().isBlank()) {
                return null;
            }
            return record.status().strip().toLowerCase(Locale.ROOT);
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                return HUMAN_TAKEOVER_STATUS;
            }
            log.debug("Interrupt-recovery get_job_status failed for job_id={} chat_id={}: {}", jobId, chatId, ex.getMessage());
            return null;
        } catch (RuntimeException ex) {
            log.debug("Interrupt-recovery get_job_status failed for job_id={} chat_id={}", jobId, chatId, ex);
            return null;
        }
    }

    private boolean pauseAndCancelCleanly(DialogClient dialogClient, EscalationRequest request) {
        // ADR 0006 §4: Persist pause in Envoy chat_settings, cancel Envoy timers, then cancel_outbound_jobs.
        boolean pausedInEnvoy = false;
        String pauseReason = (request.reason() == null || request.reason().isBlank())
                ? "escalated"
                : request.reason().strip();
        if (contactSettingsService != null) {
            try {
                contactSettingsService.pauseChat(request.chatId(), pauseReason);
                pausedInEnvoy = true;
            } catch (RuntimeException ex) {
                log.warn(
                        "Failed to persist pauseChat for chat_id={} reason={}: {}",
                        request.chatId(),
                        pauseReason,
                        ex.getMessage());
            }
        }
        if (pendingTimerCanceller != null) {
            try {
                pendingTimerCanceller.accept(request.chatId());
            } catch (RuntimeException ex) {
                log.warn(
                        "Failed to cancel pending Envoy timers for chat_id={}: {}",
                        request.chatId(),
                        ex.getMessage());
            }
        }
        try {
            dialogClient.cancelOutboundJobs(request.reason());
            return contactSettingsService != null ? pausedInEnvoy : true;
        } catch (TgCadenceToolException ex) {
            if (ex.isSilentAbort()) {
                log.info(
                        "cancel_outbound_jobs reported [{}] for chat_id={}; continuing cleanly",
                        ex.reason().code(),
                        request.chatId());
                return contactSettingsService != null && pausedInEnvoy;
            }
            log.warn(
                    "cancel_outbound_jobs failed for chat_id={} reason={}: {}",
                    request.chatId(),
                    request.reason(),
                    ex.getMessage());
            return contactSettingsService != null && pausedInEnvoy;
        } catch (RuntimeException ex) {
            log.warn(
                    "Unexpected error calling cancel_outbound_jobs for chat_id={} reason={}",
                    request.chatId(),
                    request.reason(),
                    ex);
            return contactSettingsService != null && pausedInEnvoy;
        }
    }

    private void emitEscalationEvent(
            EscalationRequest request,
            String mode,
            boolean autonomyPaused,
            String softStallStatus) {
        HermesWebhookEvent.MediaThumbnail thumbnail = request.mediaThumbnail() == null
                ? null
                : new HermesWebhookEvent.MediaThumbnail(
                        request.mediaThumbnail().mimeType(),
                        request.mediaThumbnail().base64Data());
        HermesWebhookEvent.EscalationEvent event = HermesWebhookEvent.EscalationEvent.of(
                clock.instant(),
                request.chatId(),
                request.displayName(),
                request.policy().primaryTag(),
                mode,
                request.reason(),
                request.summary(),
                request.suggestedReply(),
                request.unreadCount(),
                autonomyPaused,
                softStallStatus,
                thumbnail);
        hermesWebhookClient.emit(event);
    }

    private static boolean isTerminalStatus(String status) {
        return status != null && TERMINAL_JOB_STATUSES.contains(status);
    }

    private boolean isDeadlineReached(Instant startClock, long startNanos, Duration drainTimeout) {
        Duration clockElapsed = Duration.between(startClock, clock.instant());
        Duration wallElapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
        Duration elapsed = clockElapsed.compareTo(wallElapsed) >= 0 ? clockElapsed : wallElapsed;
        return elapsed.compareTo(drainTimeout) >= 0;
    }

    private static String normalizeReason(String reason) {
        return reason == null ? "" : reason.strip().toLowerCase(Locale.ROOT);
    }
}
