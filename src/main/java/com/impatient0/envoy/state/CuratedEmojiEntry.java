package com.impatient0.envoy.state;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Validated per-chat curated emoji pragmatic register entry serialized into
 * {@code chat_pragmatics_profiles.emojis_json} (ADR 0013 §2).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CuratedEmojiEntry(
        @JsonProperty("emoji") String emoji,
        @JsonProperty("owner_send_count") int ownerSendCount,
        @JsonProperty("meaning_and_register") String meaningAndRegister) {}
