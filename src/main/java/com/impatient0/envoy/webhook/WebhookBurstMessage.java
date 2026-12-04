package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mcp.MediaMetadata;

/**
 * Single incoming peer message entry in a debounced {@code tg-cadence} webhook burst.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookBurstMessage(
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("text") String text,
        @JsonProperty("reply_to_msg_id") Long replyToMsgId,
        @JsonProperty("media_type") String mediaType,
        @JsonProperty("media_meta") MediaMetadata mediaMeta,
        @JsonProperty("timestamp") String timestamp,
        @JsonProperty("edited") boolean edited,
        @JsonProperty("previous_text") String previousText) {}
