package com.impatient0.envoy.mcp;

import java.util.List;

/**
 * Optional filter and pagination arguments for {@code get_inbox_status} (Cadence Protocol v1.2 §4.2).
 */
public record InboxStatusQuery(
        Integer limit,
        String cursor,
        Boolean unreadOnly,
        List<Long> chatIds,
        Long since,
        Boolean includePreview,
        Integer previewChars) {

    public static InboxStatusQuery defaults() {
        return new InboxStatusQuery(null, null, null, null, null, null, null);
    }
}
