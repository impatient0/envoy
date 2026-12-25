package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Response payload for {@code get_inbox_status} on {@code /mcp} and {@code /mcp/ro}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record InboxStatusResponse(
        @JsonProperty("owner_status") String ownerStatus,
        @JsonProperty("owner_active_recently") boolean ownerActiveRecently,
        @JsonProperty("last_human_activity_at") Long lastHumanActivityAt,
        @JsonProperty("dialogs") List<InboxDialogSummary> dialogs,
        @JsonProperty("next_cursor") String nextCursor) {

    public InboxStatusResponse {
        dialogs = dialogs == null ? List.of() : List.copyOf(dialogs);
    }

    public static InboxStatusResponse empty(String ownerStatus) {
        return new InboxStatusResponse(ownerStatus, false, null, List.of(), null);
    }
}
