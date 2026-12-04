package com.impatient0.envoy.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Response payload for {@code search_chat_history}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SearchChatHistoryResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("query") String query,
        @JsonProperty("matches") List<SearchMatch> matches) {

    public SearchChatHistoryResponse {
        matches = matches == null ? List.of() : List.copyOf(matches);
    }
}
