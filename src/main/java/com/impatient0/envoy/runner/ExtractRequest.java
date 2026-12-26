package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record ExtractRequest(
        @JsonProperty("source_chat_ids") List<Long> sourceChatIds,
        @JsonProperty("lookback_days") Integer lookbackDays,
        @JsonProperty("include_excerpts") Boolean includeExcerpts,
        @JsonProperty("include_pragmatics") Boolean includePragmatics,
        @JsonProperty("include_stickers") Boolean includeStickers,
        @JsonProperty("instructions") String instructions) {}
