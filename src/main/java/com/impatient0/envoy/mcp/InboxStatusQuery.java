package com.impatient0.envoy.mcp;

import java.util.List;

/**
 * Optional filter and pagination arguments for {@code get_inbox_status} (Cadence Protocol v1.5 §4.2).
 */
public record InboxStatusQuery(
        Integer limit,
        String cursor,
        Boolean unreadOnly,
        List<Long> chatIds,
        Long since,
        Boolean includePreview,
        Integer previewChars,
        Integer volumeWindowDays) {

    public static final int MIN_VOLUME_WINDOW_DAYS = 1;
    public static final int MAX_VOLUME_WINDOW_DAYS = 90;

    public InboxStatusQuery {
        validateVolumeWindowDays(volumeWindowDays);
    }

    public InboxStatusQuery(
            Integer limit,
            String cursor,
            Boolean unreadOnly,
            List<Long> chatIds,
            Long since,
            Boolean includePreview,
            Integer previewChars) {
        this(limit, cursor, unreadOnly, chatIds, since, includePreview, previewChars, null);
    }

    public static InboxStatusQuery defaults() {
        return new InboxStatusQuery(null, null, null, null, null, null, null, null);
    }

    public static void validateVolumeWindowDays(Integer volumeWindowDays) {
        if (volumeWindowDays != null
                && (volumeWindowDays < MIN_VOLUME_WINDOW_DAYS || volumeWindowDays > MAX_VOLUME_WINDOW_DAYS)) {
            throw new IllegalArgumentException(
                    "volumeWindowDays must be in ["
                            + MIN_VOLUME_WINDOW_DAYS
                            + ", "
                            + MAX_VOLUME_WINDOW_DAYS
                            + "]: "
                            + volumeWindowDays);
        }
    }
}
