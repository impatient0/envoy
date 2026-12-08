package com.impatient0.envoy.webhook;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Signed raw {@code human_takeover} webhook payload emitted by {@code tg-cadence}
 * (Cadence Protocol v1.1–v1.6 §3.3, ADR 0005 §1, ADR 0011 §1).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record HumanTakeoverWebhookPayload(
        @JsonProperty("event") String event,
        @JsonProperty("chat_id") long chatId,
        @JsonProperty("trigger_reason") String triggerReason,
        @JsonProperty("last_human_activity_at") long lastHumanActivityAt,
        @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {

    @JsonCreator
    static HumanTakeoverWebhookPayload fromJson(
            @JsonProperty("event") String event,
            @JsonProperty("chat_id") long chatId,
            @JsonProperty("trigger_reason") String triggerReason,
            @JsonProperty("last_human_activity_at") long lastHumanActivityAt,
            @JsonProperty("human_takeover_until") Long humanTakeoverUntil) {
        return new HumanTakeoverWebhookPayload(
                event, chatId, triggerReason, lastHumanActivityAt, humanTakeoverUntil);
    }

    public HumanTakeoverWebhookPayload(
            String event,
            long chatId,
            String triggerReason,
            long lastHumanActivityAt) {
        this(event, chatId, triggerReason, lastHumanActivityAt, null);
    }
}
