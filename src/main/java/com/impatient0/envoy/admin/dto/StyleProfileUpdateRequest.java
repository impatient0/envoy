package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.StyleProfileCuratorService;
import java.util.List;

public record StyleProfileUpdateRequest(
        @JsonProperty("pragmatic_notes") List<String> pragmaticNotes,
        @JsonProperty("excerpts") List<StyleProfileCuratorService.ExcerptSelection> excerpts,
        @JsonProperty("pinned") Boolean pinned) {}
