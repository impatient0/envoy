package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Immutable effective policy resolved for a single {@code chat_id} and contact tag set (ADR 0004 §1, ADR 0005).
 */
public record ResolvedPolicy(
        long chatId,
        String primaryTag,
        List<String> appliedModifiers,
        boolean chatOverrideApplied,
        PolicyMode mode,
        boolean honchoSync,
        List<String> allowedHonchoScopes,
        String toolpack,
        String model,
        ReasoningEffort reasoningEffort,
        CacheTtl cacheTtl,
        Duration sessionIdleTtl,
        List<String> coldStartVoiceNotes,
        List<String> instructions,
        PickupCurve pickupCurve,
        MediaRules mediaRules,
        Integer styleSampleTurns,
        String sttModel,
        boolean sttExtractTone,
        String visionSummaryModel,
        int initialHistoryBudgetTokens,
        int dynamicContextBudgetTokens,
        double typingPatience,
        PolicyCatalog.Defaults.Focus focus,
        TakeoverCooldown takeoverCooldown,
        String styleProfile) {

    public ResolvedPolicy {
        Objects.requireNonNull(primaryTag, "primaryTag must not be null");
        appliedModifiers = List.copyOf(Objects.requireNonNull(appliedModifiers, "appliedModifiers must not be null"));
        Objects.requireNonNull(mode, "mode must not be null");
        allowedHonchoScopes = List.copyOf(Objects.requireNonNull(allowedHonchoScopes, "allowedHonchoScopes must not be null"));
        Objects.requireNonNull(model, "model must not be null");
        Objects.requireNonNull(reasoningEffort, "reasoningEffort must not be null");
        Objects.requireNonNull(cacheTtl, "cacheTtl must not be null");
        Objects.requireNonNull(sessionIdleTtl, "sessionIdleTtl must not be null");
        coldStartVoiceNotes = List.copyOf(Objects.requireNonNull(coldStartVoiceNotes, "coldStartVoiceNotes must not be null"));
        instructions = instructions == null ? List.of() : List.copyOf(instructions);
        Objects.requireNonNull(pickupCurve, "pickupCurve must not be null");
        Objects.requireNonNull(mediaRules, "mediaRules must not be null");
        if (styleSampleTurns != null && styleSampleTurns <= 0) {
            throw new PolicyValidationException("styleSampleTurns must be positive when specified");
        }
        if (sttModel == null || sttModel.isBlank()) {
            throw new PolicyValidationException("sttModel must not be blank");
        }
        sttModel = sttModel.trim();
        if (visionSummaryModel == null || visionSummaryModel.isBlank()) {
            throw new PolicyValidationException("visionSummaryModel must not be blank");
        }
        visionSummaryModel = visionSummaryModel.trim();
        if (initialHistoryBudgetTokens < PolicyCatalog.Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS) {
            throw new PolicyValidationException(
                    "initialHistoryBudgetTokens must be >= " + PolicyCatalog.Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS);
        }
        if (dynamicContextBudgetTokens < PolicyCatalog.Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS) {
            throw new PolicyValidationException(
                    "dynamicContextBudgetTokens must be >= " + PolicyCatalog.Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS);
        }
        if (!Double.isFinite(typingPatience) || typingPatience < 0.0 || typingPatience > 1.0) {
            throw new PolicyValidationException("typingPatience must be in [0.0, 1.0]");
        }
        Objects.requireNonNull(focus, "focus must not be null");
        Objects.requireNonNull(takeoverCooldown, "takeoverCooldown must not be null");
        styleProfile = PolicyCatalog.validateAndNormalizeStyleProfile(styleProfile, "styleProfile");
    }

    public List<AvailabilityWindow> availabilityWindows() {
        return pickupCurve.availabilityWindows();
    }

    public boolean allowEmergencyQuietHoursBypass() {
        return pickupCurve.allowEmergencyQuietHoursBypass();
    }

    /**
     * Returns a copy of this policy with {@code mode} replaced (used for read-time temporary autonomy
     * elevation without mutating base policy configuration or SQLite overrides; ADR 0022 §2).
     */
    public ResolvedPolicy withMode(PolicyMode effectiveMode) {
        Objects.requireNonNull(effectiveMode, "effectiveMode must not be null");
        if (effectiveMode == mode) {
            return this;
        }
        return new ResolvedPolicy(
                chatId,
                primaryTag,
                appliedModifiers,
                chatOverrideApplied,
                effectiveMode,
                honchoSync,
                allowedHonchoScopes,
                toolpack,
                model,
                reasoningEffort,
                cacheTtl,
                sessionIdleTtl,
                coldStartVoiceNotes,
                instructions,
                pickupCurve,
                mediaRules,
                styleSampleTurns,
                sttModel,
                sttExtractTone,
                visionSummaryModel,
                initialHistoryBudgetTokens,
                dynamicContextBudgetTokens,
                typingPatience,
                focus,
                takeoverCooldown,
                styleProfile);
    }

    /**
     * Resolves the 3-tier behavioral takeover blackout cooldown for {@code triggerReason}
     * ({@code outgoing_message}, {@code read_receipt}, or {@code draft}); unknown triggers fall
     * back safely to {@link Duration#ZERO} (ADR 0011 §2).
     */
    public Duration takeoverCooldownFor(String triggerReason) {
        return takeoverCooldown.forTriggerReason(triggerReason);
    }
}
