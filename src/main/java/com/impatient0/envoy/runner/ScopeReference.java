package com.impatient0.envoy.runner;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;

public record ScopeReference(
        @JsonProperty("scope_type") ScopeType scopeType,
        @JsonProperty("scope_key") String scopeKey,
        @JsonProperty("source") String source) {

    public static final String SOURCE_SQLITE_OVERRIDE = "sqlite_override";
    public static final String SOURCE_POLICIES_YAML = "policies_yaml";

    public String scopeLabel() {
        return scopeType.dbValue() + ":" + scopeKey;
    }
}
