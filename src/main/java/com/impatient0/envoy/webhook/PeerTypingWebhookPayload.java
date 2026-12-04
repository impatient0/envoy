package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Signed raw {@code peer_typing} webhook payload emitted by {@code tg-cadence} (Cadence Protocol v1.1 §3.2, ADR 0005 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PeerTypingWebhookPayload(
        @JsonProperty("event") String event,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("typing") boolean typing,
        @JsonProperty("expires_in_sec") double expiresInSec) {}
