package com.impatient0.envoy.runner;

import com.impatient0.envoy.mcp.AbortedDraftSummary;
import com.impatient0.envoy.webhook.IncomingBurstWebhookPayload;
import com.impatient0.envoy.webhook.WebhookBurstMessage;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Sealed hierarchy of triggers capable of waking a per-{@code chat_id} dialog turn (ADR 0004 §3).
 */
public sealed interface DialogTurnTrigger permits
        DialogTurnTrigger.IncomingBurstTrigger,
        DialogTurnTrigger.DelayedBurstTrigger,
        DialogTurnTrigger.ProactiveWakeTrigger {

    long chatId();

    enum WakeTerminalStatus {
        COMPLETED("completed"),
        CANCELLED("cancelled"),
        FAILED("failed"),
        /**
         * In-memory signal to reschedule a dispatched proactive wake back to {@code pending}
         * after a transient {@code human_active_in_chat_recently} guard (ADR 0004 §3).
         */
        DEFERRED("pending");

        private final String dbValue;

        WakeTerminalStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }
    }

    /**
     * Immediate inbound {@code incoming_burst} webhook turn (active conversation bypass or scheduler disabled).
     */
    record IncomingBurstTrigger(IncomingBurstWebhookPayload payload) implements DialogTurnTrigger {

        public IncomingBurstTrigger {
            Objects.requireNonNull(payload, "payload must not be null");
        }

        @Override
        public long chatId() {
            return payload.chatId();
        }
    }

    /**
     * Delayed incoming-burst wake fired from a persisted {@code scheduled_wakes} row.
     * Redacts {@code cachedDialogToken} in {@link #toString()}.
     */
    record DelayedBurstTrigger(
            long wakeId,
            long chatId,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            List<WebhookBurstMessage> burstMessages,
            AbortedDraftSummary abortedDraft,
            String proactivePayloadJson,
            Consumer<WakeTerminalStatus> completionCallback) implements DialogTurnTrigger {

        public DelayedBurstTrigger {
            burstMessages = burstMessages == null ? List.of() : List.copyOf(burstMessages);
            completionCallback = completionCallback == null ? status -> {} : completionCallback;
        }

        @Override
        public String toString() {
            return "DelayedBurstTrigger["
                    + "wakeId=" + wakeId
                    + ", chatId=" + chatId
                    + ", dialogMcpUrl=" + dialogMcpUrl
                    + ", cachedDialogToken=" + (cachedDialogToken == null ? "null" : "[REDACTED]")
                    + ", tokenExpiresAt=" + tokenExpiresAt
                    + ", burstMessagesCount=" + burstMessages.size()
                    + "]";
        }
    }

    /**
     * Proactive mission/directive wake fired from a persisted {@code scheduled_wakes} row.
     * Redacts {@code cachedDialogToken} in {@link #toString()}.
     */
    record ProactiveWakeTrigger(
            long wakeId,
            long chatId,
            String reason,
            String payloadJson,
            String dialogMcpUrl,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            Consumer<WakeTerminalStatus> completionCallback) implements DialogTurnTrigger {

        public ProactiveWakeTrigger {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("reason must not be blank");
            }
            completionCallback = completionCallback == null ? status -> {} : completionCallback;
        }

        @Override
        public String toString() {
            return "ProactiveWakeTrigger["
                    + "wakeId=" + wakeId
                    + ", chatId=" + chatId
                    + ", reason=" + reason
                    + ", dialogMcpUrl=" + dialogMcpUrl
                    + ", cachedDialogToken=" + (cachedDialogToken == null ? "null" : "[REDACTED]")
                    + ", tokenExpiresAt=" + tokenExpiresAt
                    + "]";
        }
    }
}
