package com.impatient0.envoy.scheduler;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Infrastructure and lifecycle configuration for Envoy's persistent macro-availability scheduler
 * under {@code envoy.scheduler} (ADR 0004 §1, §3). Behavioral defaults live in {@code config/policies.yaml}.
 */
@ConfigurationProperties(prefix = "envoy.scheduler")
public class SchedulerProperties {

    private boolean enabled = true;
    private Duration pollInterval = Duration.ofSeconds(5);
    private Duration tokenRefreshMargin = Duration.ofSeconds(60);
    private int tokenTtlSec = 900;
    private Duration proactiveTakeoverDeferDelay = Duration.ofMinutes(2);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = (pollInterval == null || pollInterval.isNegative() || pollInterval.isZero())
                ? Duration.ofSeconds(5)
                : pollInterval;
    }

    public Duration getTokenRefreshMargin() {
        return tokenRefreshMargin;
    }

    public void setTokenRefreshMargin(Duration tokenRefreshMargin) {
        this.tokenRefreshMargin = (tokenRefreshMargin == null || tokenRefreshMargin.isNegative())
                ? Duration.ZERO
                : tokenRefreshMargin;
    }

    public int getTokenTtlSec() {
        return tokenTtlSec;
    }

    public void setTokenTtlSec(int tokenTtlSec) {
        this.tokenTtlSec = tokenTtlSec > 0 ? tokenTtlSec : 900;
    }

    public Duration getProactiveTakeoverDeferDelay() {
        return proactiveTakeoverDeferDelay;
    }

    public void setProactiveTakeoverDeferDelay(Duration proactiveTakeoverDeferDelay) {
        this.proactiveTakeoverDeferDelay = (proactiveTakeoverDeferDelay == null
                        || proactiveTakeoverDeferDelay.isNegative()
                        || proactiveTakeoverDeferDelay.isZero())
                ? Duration.ofMinutes(2)
                : proactiveTakeoverDeferDelay;
    }
}
