package com.impatient0.envoy.state;

import java.time.Instant;

public record ShadowDraft(
        String draftId,
        long chatId,
        String bubblesJson,
        String notes,
        String status,
        Long triggerMsgId,
        Instant createdAt,
        Instant resolvedAt) {}
