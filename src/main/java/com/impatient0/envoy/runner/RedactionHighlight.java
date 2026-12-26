package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;

public record RedactionHighlight(
        @JsonProperty("snippet_id") String snippetId,
        @JsonProperty("msg_id") long msgId,
        @JsonProperty("start") int start,
        @JsonProperty("end") int end,
        @JsonProperty("original_start") int originalStart,
        @JsonProperty("original_end") int originalEnd,
        @JsonProperty("original_text") String originalText,
        @JsonProperty("replacement") String replacement) {}
