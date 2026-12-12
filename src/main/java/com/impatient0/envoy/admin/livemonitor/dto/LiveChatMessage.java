package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.MediaMetadata;
import com.impatient0.envoy.mcp.MessageReaction;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record LiveChatMessage(
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("sender_id") Long senderId,
        @JsonProperty("is_outgoing") boolean isOutgoing,
        @JsonProperty("origin") String origin,
        @JsonProperty("text") String text,
        @JsonProperty("media_type") String mediaType,
        @JsonProperty("media_meta") MediaMetadata mediaMeta,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId,
        @JsonProperty("timestamp") long timestamp,
        @JsonProperty("edited_at") Long editedAt,
        @JsonProperty("deleted_at") Long deletedAt,
        @JsonProperty("reactions") List<MessageReaction> reactions,
        @JsonProperty("ingested_at") long ingestedAt,
        @JsonProperty("media_enrichment") MediaEnrichment mediaEnrichment) {}
