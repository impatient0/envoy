package com.impatient0.envoy.honcho;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized Honcho v3.6.2 REST client and passive sync configuration under {@code envoy.honcho}.
 */
@ConfigurationProperties(prefix = "envoy.honcho")
public class HonchoProperties {

    private boolean enabled = false;
    private String baseUrl = "http://127.0.0.1:8000";
    private String apiKey = "";
    private String workspaceId = "envoy";
    private String ownerPeerId = "owner";
    private String envoyPeerId = "envoy_proxy";
    private Duration connectTimeout = Duration.ofSeconds(3);
    private Duration requestTimeout = Duration.ofSeconds(10);
    private Duration chatTimeout = Duration.ofSeconds(45);
    private Duration syncInterval = Duration.ofSeconds(60);
    private Duration syncInitialDelay = Duration.ofSeconds(60);
    private int maxConclusions = 25;
    private String chatReasoningLevel = "low";
    private int inboxPageLimit = 100;
    private int readChatPageLimit = 100;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://127.0.0.1:8000" : baseUrl.strip();
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey == null ? "" : apiKey.strip();
    }

    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(String workspaceId) {
        this.workspaceId = (workspaceId == null || workspaceId.isBlank()) ? "envoy" : workspaceId.strip();
    }

    public String getOwnerPeerId() {
        return ownerPeerId;
    }

    public void setOwnerPeerId(String ownerPeerId) {
        this.ownerPeerId = (ownerPeerId == null || ownerPeerId.isBlank()) ? "owner" : ownerPeerId.strip();
    }

    public String getEnvoyPeerId() {
        return envoyPeerId;
    }

    public void setEnvoyPeerId(String envoyPeerId) {
        this.envoyPeerId = (envoyPeerId == null || envoyPeerId.isBlank()) ? "envoy_proxy" : envoyPeerId.strip();
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
    }

    public Duration getChatTimeout() {
        return chatTimeout;
    }

    public void setChatTimeout(Duration chatTimeout) {
        this.chatTimeout = chatTimeout == null ? Duration.ofSeconds(45) : chatTimeout;
    }

    public Duration getSyncInterval() {
        return syncInterval;
    }

    public void setSyncInterval(Duration syncInterval) {
        this.syncInterval = syncInterval == null ? Duration.ofSeconds(60) : syncInterval;
    }

    public Duration getSyncInitialDelay() {
        return syncInitialDelay;
    }

    public void setSyncInitialDelay(Duration syncInitialDelay) {
        this.syncInitialDelay = syncInitialDelay == null ? Duration.ofSeconds(60) : syncInitialDelay;
    }

    public int getMaxConclusions() {
        return maxConclusions;
    }

    public void setMaxConclusions(int maxConclusions) {
        this.maxConclusions = maxConclusions <= 0 ? 25 : maxConclusions;
    }

    public String getChatReasoningLevel() {
        return chatReasoningLevel;
    }

    public void setChatReasoningLevel(String chatReasoningLevel) {
        this.chatReasoningLevel =
                (chatReasoningLevel == null || chatReasoningLevel.isBlank()) ? "low" : chatReasoningLevel.strip();
    }

    public int getInboxPageLimit() {
        return inboxPageLimit;
    }

    public void setInboxPageLimit(int inboxPageLimit) {
        this.inboxPageLimit = inboxPageLimit <= 0 ? 100 : inboxPageLimit;
    }

    public int getReadChatPageLimit() {
        return readChatPageLimit;
    }

    public void setReadChatPageLimit(int readChatPageLimit) {
        this.readChatPageLimit = readChatPageLimit <= 0 ? 100 : readChatPageLimit;
    }

    @Override
    public String toString() {
        return "HonchoProperties["
                + "enabled=" + enabled
                + ", baseUrl=" + baseUrl
                + ", apiKey=" + (hasApiKey() ? "[REDACTED]" : "<unset>")
                + ", workspaceId=" + workspaceId
                + ", ownerPeerId=" + ownerPeerId
                + ", envoyPeerId=" + envoyPeerId
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + ", chatTimeout=" + chatTimeout
                + ", syncInterval=" + syncInterval
                + ", maxConclusions=" + maxConclusions
                + ", chatReasoningLevel=" + chatReasoningLevel
                + "]";
    }
}
