package com.impatient0.envoy.admin.livemonitor.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MediaEnrichment(
        @JsonProperty("media_type") String mediaType,
        @JsonProperty("mime_type") String mimeType,
        @JsonProperty("duration_sec") Double durationSec,
        @JsonProperty("transcript") String transcript,
        @JsonProperty("tone_note") String toneNote,
        @JsonProperty("summary_text") String summaryText,
        @JsonProperty("extracted_text") String extractedText) {}
