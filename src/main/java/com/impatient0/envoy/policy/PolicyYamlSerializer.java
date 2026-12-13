package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Serializes a {@link PolicyCatalog} back into canonical {@code policies.yaml} YAML syntax
 * so effective merged catalogs round-trip cleanly through {@link PolicyLoader#loadYaml(String)}
 * (ADR 0007 §2).
 */
public final class PolicyYamlSerializer {

    private final YAMLMapper yamlMapper;

    public PolicyYamlSerializer() {
        this.yamlMapper = YAMLMapper.builder().build();
    }

    public String toYaml(PolicyCatalog catalog) {
        Objects.requireNonNull(catalog, "catalog must not be null");
        PoliciesConfigYaml.Root root = toYamlRoot(catalog);
        try {
            return yamlMapper.writeValueAsString(root);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize PolicyCatalog to YAML", ex);
        }
    }

    PoliciesConfigYaml.Root toYamlRoot(PolicyCatalog catalog) {
        PoliciesConfigYaml.DefaultsYaml defaults = toDefaultsYaml(catalog.defaults());

        Map<String, PoliciesConfigYaml.ToolpackYaml> toolpacks = new LinkedHashMap<>();
        catalog.toolpacks().forEach((name, tools) ->
                toolpacks.put(name, new PoliciesConfigYaml.ToolpackYaml(List.copyOf(tools))));

        Map<String, PoliciesConfigYaml.PrimaryProfileYaml> primaryProfiles = new LinkedHashMap<>();
        catalog.primaryProfiles().forEach((name, profile) ->
                primaryProfiles.put(name, toPrimaryProfileYaml(profile)));

        Map<String, PoliciesConfigYaml.ModifierYaml> modifiers = new LinkedHashMap<>();
        catalog.modifiers().forEach((name, mod) ->
                modifiers.put(name, toModifierYaml(mod)));

        Map<Long, PoliciesConfigYaml.PolicyPatchYaml> chatOverrides = new LinkedHashMap<>();
        catalog.chatOverrides().forEach((chatId, patch) ->
                chatOverrides.put(chatId, toPolicyPatchYaml(patch)));

        return new PoliciesConfigYaml.Root(
                defaults,
                toolpacks,
                primaryProfiles,
                modifiers,
                chatOverrides);
    }

    private static PoliciesConfigYaml.DefaultsYaml toDefaultsYaml(PolicyCatalog.Defaults d) {
        return new PoliciesConfigYaml.DefaultsYaml(
                d.allowUntaggedActiveMode(),
                d.typingPatience(),
                formatWindows(d.availabilityWindows()),
                d.allowEmergencyQuietHoursBypass(),
                formatDuration(d.availabilityJitter()),
                new PoliciesConfigYaml.TakeoverCooldownYaml(
                        formatDuration(d.takeoverCooldown().outgoingMessage()),
                        formatDuration(d.takeoverCooldown().readReceipt()),
                        formatDuration(d.takeoverCooldown().draft())),
                new PoliciesConfigYaml.BurstSettleYaml(
                        formatDuration(d.burstSettle().baseMin()),
                        formatDuration(d.burstSettle().baseMax()),
                        formatDuration(d.burstSettle().typingExtend()),
                        formatDuration(d.burstSettle().maxWait()),
                        formatDuration(d.burstSettle().mediaGrace())),
                new PoliciesConfigYaml.FocusYaml(
                        formatDuration(d.focus().halfLife()),
                        d.focus().peerMessageBoost(),
                        d.focus().ackBoost(),
                        d.focus().inChatReconcileFocus(),
                        d.focus().pickupExponent(),
                        formatDuration(d.focus().warmMinDelay()),
                        formatDuration(d.focus().warmMaxDelay()),
                        formatDuration(d.focus().highFocusMeanHold()),
                        formatDuration(d.focus().lowFocusMeanHold()),
                        formatDuration(d.focus().maxHold()),
                        d.focus().holdShape(),
                        formatDuration(d.focus().lowFocusMeanOffline()),
                        formatDuration(d.focus().highFocusMeanOffline()),
                        formatDuration(d.focus().minOffline()),
                        formatDuration(d.focus().maxOffline()),
                        formatDuration(d.focus().earlyReadHeadroom()),
                        formatDuration(d.focus().readBeatMin()),
                        formatDuration(d.focus().readBeatMax()),
                        d.focus().readBeatCps()),
                formatDuration(d.urgentMinDelay()),
                formatDuration(d.urgentMaxDelay()),
                formatDuration(d.emergencyMinDelay()),
                formatDuration(d.emergencyMaxDelay()),
                new PoliciesConfigYaml.SemanticClassifierYaml(
                        d.semanticClassifier().model(),
                        formatDuration(d.semanticClassifier().timeout()),
                        d.semanticClassifier().maxTokens(),
                        d.semanticClassifier().urgencyEnabled(),
                        d.semanticClassifier().pacingEnabled(),
                        formatDuration(d.semanticClassifier().pacingTimeout()),
                        new PoliciesConfigYaml.LabelWeightsYaml(
                                d.semanticClassifier().dwellBoosts().low(),
                                d.semanticClassifier().dwellBoosts().normal(),
                                d.semanticClassifier().dwellBoosts().high()),
                        new PoliciesConfigYaml.LabelWeightsYaml(
                                d.semanticClassifier().patienceValues().low(),
                                d.semanticClassifier().patienceValues().normal(),
                                d.semanticClassifier().patienceValues().high())),
                d.styleProfile(),
                new PoliciesConfigYaml.StyleCuratorYaml(
                        d.styleCurator().model(),
                        d.styleCurator().reasoningEffort(),
                        d.styleCurator().maxCandidateSnippets(),
                        formatDuration(d.styleCurator().maxPromptGap()),
                        d.styleCurator().targetExcerpts(),
                        d.styleCurator().refreshMinNewTurns(),
                        formatDuration(d.styleCurator().refreshInterval()),
                        d.styleCurator().instructions(),
                        d.styleCurator().maxExchangeTurns(),
                        d.styleCurator().pragmaticsEnabled(),
                        d.styleCurator().maxStickersPerChat(),
                        d.styleCurator().maxEmojisPerChat(),
                        d.styleCurator().maxReactionsPerChat()),
                formatDuration(d.recentInChatWindow()),
                d.styleSampleTurns(),
                d.sttModel(),
                d.sttExtractTone(),
                d.visionSummaryModel(),
                d.initialHistoryBudgetTokens(),
                d.dynamicContextBudgetTokens(),
                d.coldStartMultiturnOwnerTurns());
    }

    private static PoliciesConfigYaml.PrimaryProfileYaml toPrimaryProfileYaml(PolicyCatalog.PrimaryProfile p) {
        return new PoliciesConfigYaml.PrimaryProfileYaml(
                p.description(),
                p.priority(),
                p.mode(),
                p.honchoSync(),
                p.allowedHonchoScopes(),
                p.toolpack(),
                p.model(),
                p.reasoningEffort(),
                p.cacheTtl(),
                formatDuration(p.sessionIdleTtl()),
                p.coldStartVoiceNotes(),
                p.instructions(),
                new PoliciesConfigYaml.PickupCurveYaml(
                        formatDuration(p.pickupCurve().minDelay()),
                        formatDuration(p.pickupCurve().maxDelay()),
                        p.pickupCurve().urgencyMultiplier(),
                        p.explicitAvailabilityWindows() ? formatWindows(p.pickupCurve().availabilityWindows()) : null,
                        p.explicitAllowEmergencyQuietHoursBypass()
                                ? p.pickupCurve().allowEmergencyQuietHoursBypass()
                                : null),
                toMediaRulesYaml(p.mediaRules()),
                p.earlyReadBeforeLlm(),
                p.styleSampleTurns(),
                p.sttModel(),
                p.sttExtractTone(),
                p.visionSummaryModel(),
                p.initialHistoryBudgetTokens(),
                p.dynamicContextBudgetTokens(),
                p.typingPatience(),
                toFocusPatchYaml(p.focus()),
                toTakeoverCooldownPatchYaml(p.takeoverCooldown()),
                p.explicitStyleProfile() ? p.styleProfile() : null);
    }

    private static PoliciesConfigYaml.ModifierYaml toModifierYaml(PolicyCatalog.ModifierOverlay m) {
        PolicyCatalog.PolicyPatch p = m.patch();
        return new PoliciesConfigYaml.ModifierYaml(
                m.description(),
                m.priority(),
                p.mode(),
                p.honchoSync(),
                p.allowedHonchoScopes(),
                p.toolpack(),
                p.model(),
                p.reasoningEffort(),
                p.cacheTtl(),
                formatDurationNullable(p.sessionIdleTtl()),
                p.coldStartVoiceNotes(),
                p.instructions(),
                toPickupCurvePatchYaml(p.pickupCurve()),
                toMediaRulesPatchYaml(p.mediaRules()),
                p.earlyReadBeforeLlm(),
                p.styleSampleTurns(),
                p.sttModel(),
                p.sttExtractTone(),
                p.visionSummaryModel(),
                p.initialHistoryBudgetTokens(),
                p.dynamicContextBudgetTokens(),
                p.typingPatience(),
                toFocusPatchYaml(p.focus()),
                toTakeoverCooldownPatchYaml(p.takeoverCooldown()),
                p.styleProfile());
    }

    private static PoliciesConfigYaml.PolicyPatchYaml toPolicyPatchYaml(PolicyCatalog.PolicyPatch p) {
        return new PoliciesConfigYaml.PolicyPatchYaml(
                p.mode(),
                p.honchoSync(),
                p.allowedHonchoScopes(),
                p.toolpack(),
                p.model(),
                p.reasoningEffort(),
                p.cacheTtl(),
                formatDurationNullable(p.sessionIdleTtl()),
                p.coldStartVoiceNotes(),
                p.instructions(),
                toPickupCurvePatchYaml(p.pickupCurve()),
                toMediaRulesPatchYaml(p.mediaRules()),
                p.earlyReadBeforeLlm(),
                p.styleSampleTurns(),
                p.sttModel(),
                p.sttExtractTone(),
                p.visionSummaryModel(),
                p.initialHistoryBudgetTokens(),
                p.dynamicContextBudgetTokens(),
                p.typingPatience(),
                toFocusPatchYaml(p.focus()),
                toTakeoverCooldownPatchYaml(p.takeoverCooldown()),
                p.styleProfile());
    }

    private static PoliciesConfigYaml.TakeoverCooldownYaml toTakeoverCooldownPatchYaml(TakeoverCooldown.Patch t) {
        // ADR 0011 §2: Emit sparse takeover_cooldown blocks on non-defaults tiers only when at least one field is set.
        if (t == null || t.isEmpty()) {
            return null;
        }
        return new PoliciesConfigYaml.TakeoverCooldownYaml(
                formatDurationNullable(t.outgoingMessage()),
                formatDurationNullable(t.readReceipt()),
                formatDurationNullable(t.draft()));
    }

    private static PoliciesConfigYaml.FocusPatchYaml toFocusPatchYaml(PolicyCatalog.FocusPatch f) {
        // ADR 0008 §1: Emit sparse focus blocks on non-defaults tiers only when at least one promoted field is set.
        if (f == null || f.isEmpty()) {
            return null;
        }
        return new PoliciesConfigYaml.FocusPatchYaml(
                formatDurationNullable(f.halfLife()),
                f.peerMessageBoost(),
                f.pickupExponent(),
                formatDurationNullable(f.warmMinDelay()),
                formatDurationNullable(f.warmMaxDelay()),
                formatDurationNullable(f.highFocusMeanHold()),
                formatDurationNullable(f.lowFocusMeanHold()));
    }

    private static PoliciesConfigYaml.PickupCurveYaml toPickupCurvePatchYaml(PickupCurve.Patch p) {
        if (p == null) {
            return null;
        }
        return new PoliciesConfigYaml.PickupCurveYaml(
                formatDurationNullable(p.minDelay()),
                formatDurationNullable(p.maxDelay()),
                p.urgencyMultiplier(),
                p.availabilityWindows() == null ? null : formatWindows(p.availabilityWindows()),
                p.allowEmergencyQuietHoursBypass());
    }

    private static PoliciesConfigYaml.MediaRulesYaml toMediaRulesYaml(MediaRules m) {
        return new PoliciesConfigYaml.MediaRulesYaml(
                m.unknownMediaAction(),
                toMediaRuleYaml(m.photo()),
                toMediaRuleYaml(m.voice()),
                toMediaRuleYaml(m.audio()),
                toMediaRuleYaml(m.videoNote()),
                toMediaRuleYaml(m.video()),
                toMediaRuleYaml(m.gif()),
                new PoliciesConfigYaml.StickerRuleYaml(
                        m.sticker().staticAction(),
                        m.sticker().animatedAction(),
                        m.sticker().maxSizeBytes(),
                        m.sticker().exceedAction()),
                new PoliciesConfigYaml.DocumentRuleYaml(
                        m.document().action(),
                        m.document().maxSizeBytes(),
                        m.document().allowedExtensions(),
                        m.document().allowedMimeTypes(),
                        m.document().exceedAction(),
                        m.document().disallowedAction()));
    }

    private static PoliciesConfigYaml.MediaRuleYaml toMediaRuleYaml(MediaRules.MediaRule r) {
        return new PoliciesConfigYaml.MediaRuleYaml(
                r.action(), r.maxDurationSec(), r.maxSizeBytes(), r.exceedAction());
    }

    private static PoliciesConfigYaml.MediaRulesYaml toMediaRulesPatchYaml(MediaRules.Patch p) {
        if (p == null) {
            return null;
        }
        return new PoliciesConfigYaml.MediaRulesYaml(
                p.unknownMediaAction(),
                toMediaRulePatchYaml(p.photo()),
                toMediaRulePatchYaml(p.voice()),
                toMediaRulePatchYaml(p.audio()),
                toMediaRulePatchYaml(p.videoNote()),
                toMediaRulePatchYaml(p.video()),
                toMediaRulePatchYaml(p.gif()),
                p.sticker() == null
                        ? null
                        : new PoliciesConfigYaml.StickerRuleYaml(
                                p.sticker().staticAction(),
                                p.sticker().animatedAction(),
                                p.sticker().maxSizeBytes(),
                                p.sticker().exceedAction()),
                p.document() == null
                        ? null
                        : new PoliciesConfigYaml.DocumentRuleYaml(
                                p.document().action(),
                                p.document().maxSizeBytes(),
                                p.document().allowedExtensions(),
                                p.document().allowedMimeTypes(),
                                p.document().exceedAction(),
                                p.document().disallowedAction()));
    }

    private static PoliciesConfigYaml.MediaRuleYaml toMediaRulePatchYaml(MediaRules.MediaRulePatch p) {
        if (p == null) {
            return null;
        }
        return new PoliciesConfigYaml.MediaRuleYaml(
                p.action(), p.maxDurationSec(), p.maxSizeBytes(), p.exceedAction());
    }

    private static List<String> formatWindows(List<AvailabilityWindow> windows) {
        return windows.stream().map(AvailabilityWindow::toString).toList();
    }

    private static String formatDurationNullable(Duration d) {
        return d == null ? null : formatDuration(d);
    }

    static String formatDuration(Duration d) {
        if (d.isZero()) {
            return "0s";
        }
        if (d.toMillisPart() != 0) {
            return d.toMillis() + "ms";
        }
        long seconds = d.toSeconds();
        if (seconds % 86_400L == 0) {
            return (seconds / 86_400L) + "d";
        }
        if (seconds % 3_600L == 0) {
            return (seconds / 3_600L) + "h";
        }
        if (seconds % 60L == 0) {
            return (seconds / 60L) + "m";
        }
        return seconds + "s";
    }
}
