package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.StyleMetrics;
import com.impatient0.envoy.state.CuratedStyleProfile;
import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContactStyleProfileResponse(
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("available") boolean available,
        @JsonProperty("status") String status,
        @JsonProperty("curated") CuratedStyleProfile curated,
        @JsonProperty("metrics") StyleMetrics metrics,
        @JsonProperty("source_sample_turns") int sourceSampleTurns,
        @JsonProperty("source_latest_msg_id") Long sourceLatestMsgId,
        @JsonProperty("curated_model") String curatedModel,
        @JsonProperty("curated_at") Instant curatedAt,
        @JsonProperty("pinned") boolean pinned,
        @JsonProperty("updated_at") Instant updatedAt) {}
