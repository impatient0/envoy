package com.impatient0.envoy.policy;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Envoy's declarative policy YAML engine (ADR 0004 §1).
 */
@ConfigurationProperties(prefix = "envoy.policy")
public class PolicyProperties {

    private String configPath = "config/policies.yaml";

    public String getConfigPath() {
        return configPath;
    }

    public void setConfigPath(String configPath) {
        this.configPath = configPath;
    }
}
