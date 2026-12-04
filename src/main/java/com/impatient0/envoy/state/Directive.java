package com.impatient0.envoy.state;

import java.time.Instant;
import org.jdbi.v3.core.mapper.reflect.JdbiConstructor;

public record Directive(
        String directiveId,
        String missionId,
        long chatId,
        String displayName,
        String instruction,
        String definitionOfDone,
        boolean oneShot,
        String status,
        String outcomeSummary,
        Long evidenceMsgId,
        String evidenceQuote,
        boolean wrapUpOnly,
        Instant deadlineAt,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt) {

    @JdbiConstructor
    public Directive {}

    public Directive(
            String directiveId,
            String missionId,
            long chatId,
            String displayName,
            String instruction,
            String definitionOfDone,
            String status,
            String outcomeSummary,
            Long evidenceMsgId,
            String evidenceQuote,
            boolean wrapUpOnly,
            Instant deadlineAt,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt) {
        this(
                directiveId,
                missionId,
                chatId,
                displayName,
                instruction,
                definitionOfDone,
                false,
                status,
                outcomeSummary,
                evidenceMsgId,
                evidenceQuote,
                wrapUpOnly,
                deadlineAt,
                createdAt,
                updatedAt,
                resolvedAt);
    }

    public Directive(
            String directiveId,
            String missionId,
            long chatId,
            String instruction,
            String status,
            String outcomeSummary,
            Instant deadlineAt,
            Instant createdAt,
            Instant updatedAt,
            Instant resolvedAt) {
        this(
                directiveId,
                missionId,
                chatId,
                null,
                instruction,
                "infer from objective",
                false,
                status,
                outcomeSummary,
                null,
                null,
                false,
                deadlineAt,
                createdAt,
                updatedAt,
                resolvedAt);
    }
}
