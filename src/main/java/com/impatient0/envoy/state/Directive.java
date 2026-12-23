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
        boolean temporaryAutonomy,
        Instant deadlineAt,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt) {

    @JdbiConstructor
    public Directive {}
}
