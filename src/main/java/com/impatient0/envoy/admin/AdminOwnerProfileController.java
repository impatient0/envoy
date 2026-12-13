package com.impatient0.envoy.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.impatient0.envoy.runner.OwnerProfileService;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileMutationResult;
import com.impatient0.envoy.runner.OwnerProfileService.OwnerProfileSnapshot;
import java.time.Instant;
import java.util.Objects;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated Admin REST endpoints for reading, overriding, and resetting the Block 1 Owner
 * Profile in SQLite {@code config_overrides} with opt-in cache session eviction (ADR 0019 §2).
 */
@RestController
@RequestMapping("/admin/api/owner-profile")
public class AdminOwnerProfileController {

    private static final String ADMIN_ACTOR = "admin";

    private final OwnerProfileService ownerProfileService;

    public AdminOwnerProfileController(OwnerProfileService ownerProfileService) {
        this.ownerProfileService = Objects.requireNonNull(
                ownerProfileService, "ownerProfileService must not be null");
    }

    @GetMapping
    public OwnerProfileResponse getOwnerProfile() {
        return toResponse(ownerProfileService.inspect());
    }

    @PutMapping
    public OwnerProfileMutationResponse updateOwnerProfile(
            @RequestBody(required = false) UpdateOwnerProfileRequest request) {
        if (request == null || request.content() == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        boolean evict = Boolean.TRUE.equals(request.evictActiveSessions());
        return toMutationResponse(ownerProfileService.saveOverride(request.content(), evict, ADMIN_ACTOR));
    }

    @DeleteMapping
    public OwnerProfileMutationResponse resetOwnerProfile(
            @RequestParam(value = "evict_active_sessions", defaultValue = "false") boolean evictActiveSessions) {
        return toMutationResponse(ownerProfileService.resetOverride(evictActiveSessions));
    }

    private static OwnerProfileResponse toResponse(OwnerProfileSnapshot snapshot) {
        return new OwnerProfileResponse(
                snapshot.effectiveContent(),
                snapshot.baselineContent(),
                snapshot.baselineExists(),
                snapshot.overridden(),
                snapshot.source(),
                snapshot.updatedAt(),
                snapshot.updatedBy(),
                snapshot.estimatedTokens(),
                snapshot.activeCacheSessions());
    }

    private static OwnerProfileMutationResponse toMutationResponse(OwnerProfileMutationResult result) {
        return new OwnerProfileMutationResponse(
                result.effectiveContent(),
                result.baselineContent(),
                result.baselineExists(),
                result.overridden(),
                result.source(),
                result.updatedAt(),
                result.updatedBy(),
                result.estimatedTokens(),
                result.activeCacheSessions(),
                result.evictedSessions());
    }

    public record UpdateOwnerProfileRequest(
            @JsonProperty("content") String content,
            @JsonProperty("evict_active_sessions") Boolean evictActiveSessions) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OwnerProfileResponse(
            @JsonProperty("effective_content") String effectiveContent,
            @JsonProperty("baseline_content") String baselineContent,
            @JsonProperty("baseline_exists") boolean baselineExists,
            @JsonProperty("overridden") boolean overridden,
            @JsonProperty("source") String source,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("updated_by") String updatedBy,
            @JsonProperty("estimated_tokens") int estimatedTokens,
            @JsonProperty("active_cache_sessions") int activeCacheSessions) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OwnerProfileMutationResponse(
            @JsonProperty("effective_content") String effectiveContent,
            @JsonProperty("baseline_content") String baselineContent,
            @JsonProperty("baseline_exists") boolean baselineExists,
            @JsonProperty("overridden") boolean overridden,
            @JsonProperty("source") String source,
            @JsonProperty("updated_at") Instant updatedAt,
            @JsonProperty("updated_by") String updatedBy,
            @JsonProperty("estimated_tokens") int estimatedTokens,
            @JsonProperty("active_cache_sessions") int activeCacheSessions,
            @JsonProperty("evicted_sessions") int evictedSessions) {}
}
