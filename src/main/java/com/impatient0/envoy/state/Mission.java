package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

public record Mission(
        String missionId,
        String objective,
        String definitionOfDone,
        String completionMode,
        Integer quorumCount,
        String urgency,
        boolean notifyOnProgress,
        String contextNotes,
        String status,
        Instant deadlineAt,
        String reportSummary,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt) {

    @JdbiConstructor
    public Mission {}

    public Mission(
            String missionId,
            String objective,
            String contextNotes,
            String status,
            Instant deadlineAt,
            String reportSummary,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {
        this(
                missionId,
                objective,
                "infer from objective",
                "collect_all",
                null,
                "normal",
                false,
                contextNotes,
                status,
                deadlineAt,
                reportSummary,
                createdAt,
                updatedAt,
                completedAt);
    }
}
