package com.impatient0.envoy.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record PauseRequest(@JsonProperty("reason") String reason) {}
