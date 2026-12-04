package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.mission.EnvoyStatusService;
import com.impatient0.envoy.policy.PolicyOverrideService;
import java.time.Instant;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operational status endpoint ({@code GET /admin/api/status}) extending {@link EnvoyStatusService}
 * with active/quarantined override counts and {@code ui_enabled} (ADR 0007 §5).
 */
@RestController
@RequestMapping("/admin/api")
public class AdminStatusController {

    private final EnvoyStatusService envoyStatusService;
    private final PolicyOverrideService policyOverrideService;
    private final EnvoyAdminProperties adminProperties;

    public AdminStatusController(
            EnvoyStatusService envoyStatusService,
            PolicyOverrideService policyOverrideService,
            EnvoyAdminProperties adminProperties) {
        this.envoyStatusService = Objects.requireNonNull(envoyStatusService, "envoyStatusService must not be null");
        this.policyOverrideService = Objects.requireNonNull(
                policyOverrideService, "policyOverrideService must not be null");
        this.adminProperties = Objects.requireNonNull(adminProperties, "adminProperties must not be null");
    }

    @GetMapping("/status")
    public AdminStatusResponse status() {
        EnvoyStatusService.EnvoyStatusSnapshot snapshot = envoyStatusService.getEnvoyStatus();
        int activeOverridesCount = policyOverrideService.activeOverridesCount();
        int quarantinedOverridesCount = policyOverrideService.quarantineWarnings().size();
        return new AdminStatusResponse(
                snapshot.timestamp(),
                snapshot.activeCacheSessions(),
                snapshot.activeDialogActors(),
                snapshot.pendingWakes(),
                snapshot.pendingShadowDrafts(),
                snapshot.activeMissions(),
                snapshot.telemetry24h(),
                activeOverridesCount,
                quarantinedOverridesCount,
                adminProperties.uiEnabled());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AdminStatusResponse(
            @JsonProperty("timestamp") Instant timestamp,
            @JsonProperty("active_cache_sessions") int activeCacheSessions,
            @JsonProperty("active_dialog_actors") int activeDialogActors,
            @JsonProperty("pending_wakes") long pendingWakes,
            @JsonProperty("pending_shadow_drafts") long pendingShadowDrafts,
            @JsonProperty("active_missions") long activeMissions,
            @JsonProperty("telemetry_24h") EnvoyStatusService.Telemetry24h telemetry24h,
            @JsonProperty("policy_overrides_count") int policyOverridesCount,
            @JsonProperty("quarantined_overrides_count") int quarantinedOverridesCount,
            @JsonProperty("ui_enabled") boolean uiEnabled) {}
}
