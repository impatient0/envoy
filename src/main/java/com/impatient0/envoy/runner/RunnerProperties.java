package com.impatient0.envoy.runner;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Runtime configuration for Envoy's per-dialog 4-block prompt assembler, {@link CacheSession} lifecycle,
 * and two-mode stealth escalation (ADR 0004 §4).
 */
@ConfigurationProperties(prefix = "envoy.runner")
public class RunnerProperties {

    public static final List<String> DEFAULT_SOFT_STALL_ALLOWED_REASONS = List.of(
            "large_video",
            "oversized_media",
            "unsupported_media",
            "vision_unsupported",
            "capability_limit",
            "tool_unavailable",
            "owner_lookup_required");

    private String ownerProfilePath = "config/owner-profile.md";
    private String timezone = "+03:00";
    private int maxInitialHistoryMessages = 250;
    private int maxSessionTurns = 40;
    private int maxToolRounds = 5;
    private List<String> softStallAllowedReasons = DEFAULT_SOFT_STALL_ALLOWED_REASONS;
    private Duration softStallPollInterval = Duration.ofSeconds(1);
    private Duration softStallDrainTimeout = Duration.ofSeconds(60);

    public String getOwnerProfilePath() {
        return ownerProfilePath;
    }

    public void setOwnerProfilePath(String ownerProfilePath) {
        this.ownerProfilePath = ownerProfilePath;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public ZoneId resolvedZoneId() {
        if (timezone == null || timezone.isBlank()) {
            return ZoneId.of("+03:00");
        }
        return ZoneId.of(timezone.trim());
    }

    public int getMaxInitialHistoryMessages() {
        return maxInitialHistoryMessages;
    }

    public void setMaxInitialHistoryMessages(int maxInitialHistoryMessages) {
        if (maxInitialHistoryMessages <= 0) {
            throw new IllegalArgumentException("envoy.runner.max-initial-history-messages must be positive");
        }
        this.maxInitialHistoryMessages = maxInitialHistoryMessages;
    }

    public int getMaxSessionTurns() {
        return maxSessionTurns;
    }

    public void setMaxSessionTurns(int maxSessionTurns) {
        this.maxSessionTurns = maxSessionTurns;
    }

    public int getMaxToolRounds() {
        return maxToolRounds;
    }

    public void setMaxToolRounds(int maxToolRounds) {
        this.maxToolRounds = maxToolRounds;
    }

    public List<String> getSoftStallAllowedReasons() {
        return softStallAllowedReasons;
    }

    public void setSoftStallAllowedReasons(List<String> softStallAllowedReasons) {
        if (softStallAllowedReasons == null) {
            this.softStallAllowedReasons = List.of();
            return;
        }
        this.softStallAllowedReasons = softStallAllowedReasons.stream()
                .filter(reason -> reason != null && !reason.isBlank())
                .map(reason -> reason.strip().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    public Duration getSoftStallPollInterval() {
        return softStallPollInterval;
    }

    public void setSoftStallPollInterval(Duration softStallPollInterval) {
        this.softStallPollInterval = (softStallPollInterval == null || softStallPollInterval.isNegative())
                ? Duration.ofSeconds(1)
                : softStallPollInterval;
    }

    public Duration getSoftStallDrainTimeout() {
        return softStallDrainTimeout;
    }

    public void setSoftStallDrainTimeout(Duration softStallDrainTimeout) {
        this.softStallDrainTimeout = (softStallDrainTimeout == null
                        || softStallDrainTimeout.isNegative()
                        || softStallDrainTimeout.isZero())
                ? Duration.ofSeconds(60)
                : softStallDrainTimeout;
    }
}
