package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

public record ScheduledWake(
        Long id,
        long chatId,
        String reason,
        Instant wakeAt,
        Instant rawWakeAt,
        String status,
        String urgency,
        String cachedDialogToken,
        Instant tokenExpiresAt,
        String payloadJson,
        Instant createdAt,
        Instant updatedAt) {

    @JdbiConstructor
    public ScheduledWake {
        if (rawWakeAt == null) {
            rawWakeAt = wakeAt;
        }
    }

    public ScheduledWake(
            Long id,
            long chatId,
            String reason,
            Instant wakeAt,
            String status,
            String urgency,
            String cachedDialogToken,
            Instant tokenExpiresAt,
            String payloadJson,
            Instant createdAt,
            Instant updatedAt) {
        this(
                id,
                chatId,
                reason,
                wakeAt,
                wakeAt,
                status,
                urgency,
                cachedDialogToken,
                tokenExpiresAt,
                payloadJson,
                createdAt,
                updatedAt);
    }

    @Override
    public String toString() {
        return "ScheduledWake[id=" + id
                + ", chatId=" + chatId
                + ", reason=" + reason
                + ", wakeAt=" + wakeAt
                + ", rawWakeAt=" + rawWakeAt
                + ", status=" + status
                + ", urgency=" + urgency
                + ", cachedDialogToken=" + (cachedDialogToken == null ? "null" : "[REDACTED]")
                + ", tokenExpiresAt=" + tokenExpiresAt
                + ", createdAt=" + createdAt
                + ", updatedAt=" + updatedAt
                + "]";
    }
}
