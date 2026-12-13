package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministically resolves primary profile, composable modifiers, and per-chat overrides (ADR 0004 §1, ADR 0005).
 */
public final class PolicyResolver {

    private static final Comparator<PolicyCatalog.PrimaryProfile> PRIMARY_SELECTOR =
            Comparator.comparingInt(PolicyCatalog.PrimaryProfile::priority).reversed()
                    .thenComparing(PolicyCatalog.PrimaryProfile::name);

    private static final Comparator<PolicyCatalog.ModifierOverlay> MODIFIER_ORDER =
            Comparator.comparingInt(PolicyCatalog.ModifierOverlay::priority)
                    .thenComparing(PolicyCatalog.ModifierOverlay::name);

    private final PolicyCatalogProvider catalogProvider;

    public PolicyResolver(PolicyCatalogProvider catalogProvider) {
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider must not be null");
    }

    public static PolicyResolver forStaticCatalog(PolicyCatalog catalog) {
        return new PolicyResolver(
                PolicyCatalogProvider.staticCatalog(Objects.requireNonNull(catalog, "catalog must not be null")));
    }

    public PolicyCatalogProvider catalogProvider() {
        return catalogProvider;
    }

    /**
     * Returns the chat-level {@code mode} override active in the current {@link PolicyCatalog}
     * (from YAML {@code chat_overrides} or SQLite {@code policy_overrides}), or {@code null} if unset.
     */
    public PolicyMode activeChatModeOverride(long chatId) {
        PolicyCatalog.PolicyPatch patch = catalogProvider.current().chatOverrides().get(chatId);
        return patch == null ? null : patch.mode();
    }

    /**
     * Resolves effective policy for {@code chatId} across {@code untagged} -> primary/modifiers ->
     * {@code chat_overrides} (merged with SQLite {@code policy_overrides}) (ADR 0004 §1, ADR 0007 §1).
     */
    public ResolvedPolicy resolve(long chatId, Collection<String> contactTags) {
        PolicyCatalog catalog = catalogProvider.current();
        Set<String> normalizedTags = normalizeTags(contactTags);

        // ADR 0004 §1: Highest primary priority wins (lexicographical tie-break), falling back to fail-closed untagged.
        List<PolicyCatalog.PrimaryProfile> matchedPrimaries = normalizedTags.stream()
                .map(catalog.primaryProfiles()::get)
                .filter(Objects::nonNull)
                .toList();
        PolicyCatalog.PrimaryProfile primary = matchedPrimaries.stream()
                .min(PRIMARY_SELECTOR)
                .orElseGet(catalog::untaggedProfile);

        // ADR 0004 §1: Apply matching modifiers in ascending priority order so higher-priority modifiers win.
        List<PolicyCatalog.ModifierOverlay> modifiers = normalizedTags.stream()
                .map(catalog.modifiers()::get)
                .filter(Objects::nonNull)
                .sorted(MODIFIER_ORDER)
                .toList();

        PolicyAccumulator state = PolicyAccumulator.from(catalog.defaults(), primary);
        List<String> appliedModifierNames = new ArrayList<>(modifiers.size());
        for (PolicyCatalog.ModifierOverlay modifier : modifiers) {
            appliedModifierNames.add(modifier.name());
            state.apply(modifier.patch());
        }

        PolicyCatalog.PolicyPatch chatOverride = catalog.chatOverrides().get(chatId);
        boolean chatOverrideApplied = chatOverride != null;
        if (chatOverride != null) {
            state.apply(chatOverride);
        }

        // ADR 0004 §3: Three-tier availability_windows (union across ALL matching tags) and
        // allow_emergency_quiet_hours_bypass (disjunctive OR across ALL matching tags), overridden per chat_id.
        List<AvailabilityWindow> resolvedWindows = resolveAvailabilityWindows(
                catalog, matchedPrimaries, primary, modifiers, chatOverride);
        boolean resolvedEmergencyBypass = resolveEmergencyBypass(
                catalog, matchedPrimaries, primary, modifiers, chatOverride);
        state.pickupCurve = state.pickupCurve.withAvailability(resolvedWindows, resolvedEmergencyBypass);

        return state.toResolvedPolicy(chatId, primary.name(), appliedModifierNames, chatOverrideApplied);
    }

    private List<AvailabilityWindow> resolveAvailabilityWindows(
            PolicyCatalog catalog,
            List<PolicyCatalog.PrimaryProfile> matchedPrimaries,
            PolicyCatalog.PrimaryProfile fallbackPrimary,
            List<PolicyCatalog.ModifierOverlay> modifiers,
            PolicyCatalog.PolicyPatch chatOverride) {
        if (chatOverride != null
                && chatOverride.pickupCurve() != null
                && chatOverride.pickupCurve().availabilityWindows() != null) {
            return chatOverride.pickupCurve().availabilityWindows();
        }
        List<AvailabilityWindow> collected = new ArrayList<>();
        List<PolicyCatalog.PrimaryProfile> primariesToInspect = matchedPrimaries.isEmpty()
                ? List.of(fallbackPrimary)
                : matchedPrimaries;
        for (PolicyCatalog.PrimaryProfile profile : primariesToInspect) {
            if (profile.explicitAvailabilityWindows()) {
                collected.addAll(profile.pickupCurve().availabilityWindows());
            }
        }
        for (PolicyCatalog.ModifierOverlay modifier : modifiers) {
            PickupCurve.Patch patch = modifier.patch().pickupCurve();
            if (patch != null && patch.availabilityWindows() != null) {
                collected.addAll(patch.availabilityWindows());
            }
        }
        return collected.isEmpty()
                ? catalog.defaultAvailabilityWindows()
                : AvailabilityWindow.union(collected);
    }

    private boolean resolveEmergencyBypass(
            PolicyCatalog catalog,
            List<PolicyCatalog.PrimaryProfile> matchedPrimaries,
            PolicyCatalog.PrimaryProfile fallbackPrimary,
            List<PolicyCatalog.ModifierOverlay> modifiers,
            PolicyCatalog.PolicyPatch chatOverride) {
        if (chatOverride != null
                && chatOverride.pickupCurve() != null
                && chatOverride.pickupCurve().allowEmergencyQuietHoursBypass() != null) {
            return chatOverride.pickupCurve().allowEmergencyQuietHoursBypass();
        }
        boolean anySpecified = false;
        boolean anyTrue = false;
        List<PolicyCatalog.PrimaryProfile> primariesToInspect = matchedPrimaries.isEmpty()
                ? List.of(fallbackPrimary)
                : matchedPrimaries;
        for (PolicyCatalog.PrimaryProfile profile : primariesToInspect) {
            if (profile.explicitAllowEmergencyQuietHoursBypass()) {
                anySpecified = true;
                anyTrue |= profile.pickupCurve().allowEmergencyQuietHoursBypass();
            }
        }
        for (PolicyCatalog.ModifierOverlay modifier : modifiers) {
            PickupCurve.Patch patch = modifier.patch().pickupCurve();
            if (patch != null && patch.allowEmergencyQuietHoursBypass() != null) {
                anySpecified = true;
                anyTrue |= patch.allowEmergencyQuietHoursBypass();
            }
        }
        return anySpecified ? anyTrue : catalog.defaultAllowEmergencyQuietHoursBypass();
    }

    private static Set<String> normalizeTags(Collection<String> contactTags) {
        if (contactTags == null || contactTags.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String tag : contactTags) {
            if (tag != null && !tag.isBlank()) {
                normalized.add(tag.trim());
            }
        }
        return normalized;
    }

    private static final class PolicyAccumulator {
        private PolicyMode mode;
        private boolean honchoSync;
        private List<String> allowedHonchoScopes;
        private String toolpack;
        private String model;
        private ReasoningEffort reasoningEffort;
        private CacheTtl cacheTtl;
        private Duration sessionIdleTtl;
        private List<String> coldStartVoiceNotes;
        private List<String> instructions;
        private PickupCurve pickupCurve;
        private MediaRules mediaRules;
        private EarlyReadMode earlyReadBeforeLlm;
        private Integer styleSampleTurns;
        private String sttModel;
        private boolean sttExtractTone;
        private String visionSummaryModel;
        private int initialHistoryBudgetTokens;
        private int dynamicContextBudgetTokens;
        private double typingPatience;
        private PolicyCatalog.Defaults.Focus focus;
        private TakeoverCooldown takeoverCooldown;
        private String styleProfile;

        private PolicyAccumulator(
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
                EarlyReadMode earlyReadBeforeLlm,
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
            this.mode = mode;
            this.honchoSync = honchoSync;
            this.allowedHonchoScopes = allowedHonchoScopes;
            this.toolpack = toolpack;
            this.model = model;
            this.reasoningEffort = reasoningEffort;
            this.cacheTtl = cacheTtl;
            this.sessionIdleTtl = sessionIdleTtl;
            this.coldStartVoiceNotes = coldStartVoiceNotes;
            this.instructions = new ArrayList<>(instructions);
            this.pickupCurve = pickupCurve;
            this.mediaRules = mediaRules;
            this.earlyReadBeforeLlm = earlyReadBeforeLlm;
            this.styleSampleTurns = styleSampleTurns;
            this.sttModel = sttModel;
            this.sttExtractTone = sttExtractTone;
            this.visionSummaryModel = visionSummaryModel;
            this.initialHistoryBudgetTokens = initialHistoryBudgetTokens;
            this.dynamicContextBudgetTokens = dynamicContextBudgetTokens;
            this.typingPatience = typingPatience;
            this.focus = focus;
            this.takeoverCooldown = takeoverCooldown;
            this.styleProfile = styleProfile;
        }

        static PolicyAccumulator from(PolicyCatalog.Defaults defaults, PolicyCatalog.PrimaryProfile primary) {
            // ADR 0008 §1: Merge defaults.focus -> primary.focus before modifier and chat overlays.
            PolicyCatalog.Defaults.Focus primaryFocus = defaults.focus().applyPatch(primary.focus());
            // ADR 0011 §2: Merge defaults.takeover_cooldown -> primary.takeover_cooldown before modifier and chat overlays.
            TakeoverCooldown primaryTakeoverCooldown =
                    defaults.takeoverCooldown().applyPatch(primary.takeoverCooldown());
            return new PolicyAccumulator(
                    primary.mode(),
                    primary.honchoSync(),
                    primary.allowedHonchoScopes(),
                    primary.toolpack(),
                    primary.model(),
                    primary.reasoningEffort(),
                    primary.cacheTtl(),
                    primary.sessionIdleTtl(),
                    primary.coldStartVoiceNotes(),
                    primary.instructions(),
                    primary.pickupCurve(),
                    primary.mediaRules(),
                    primary.earlyReadBeforeLlm(),
                    primary.styleSampleTurns(),
                    primary.sttModel(),
                    primary.sttExtractTone(),
                    primary.visionSummaryModel(),
                    primary.initialHistoryBudgetTokens(),
                    primary.dynamicContextBudgetTokens(),
                    primary.typingPatience(),
                    primaryFocus,
                    primaryTakeoverCooldown,
                    primary.styleProfile());
        }

        void apply(PolicyCatalog.PolicyPatch patch) {
            if (patch.mode() != null) {
                mode = patch.mode();
            }
            if (patch.honchoSync() != null) {
                honchoSync = patch.honchoSync();
            }
            if (patch.allowedHonchoScopes() != null) {
                allowedHonchoScopes = patch.allowedHonchoScopes();
            }
            if (patch.toolpack() != null) {
                toolpack = patch.toolpack();
            }
            if (patch.model() != null) {
                model = patch.model();
            }
            if (patch.reasoningEffort() != null) {
                reasoningEffort = patch.reasoningEffort();
            }
            if (patch.cacheTtl() != null) {
                cacheTtl = patch.cacheTtl();
            }
            if (patch.sessionIdleTtl() != null) {
                sessionIdleTtl = patch.sessionIdleTtl();
            }
            if (patch.coldStartVoiceNotes() != null) {
                coldStartVoiceNotes = patch.coldStartVoiceNotes();
            }
            if (patch.instructions() != null && !patch.instructions().isEmpty()) {
                // Instructions compose additively (primary -> modifiers -> chat_override) for Block 2 isolation.
                Set<String> merged = new LinkedHashSet<>(instructions);
                merged.addAll(patch.instructions());
                instructions = new ArrayList<>(merged);
            }
            if (patch.pickupCurve() != null) {
                pickupCurve = pickupCurve.applyPatch(patch.pickupCurve());
            }
            if (patch.mediaRules() != null) {
                mediaRules = mediaRules.applyPatch(patch.mediaRules());
            }
            if (patch.earlyReadBeforeLlm() != null) {
                earlyReadBeforeLlm = patch.earlyReadBeforeLlm();
            }
            if (patch.styleSampleTurns() != null) {
                styleSampleTurns = patch.styleSampleTurns();
            }
            if (patch.sttModel() != null) {
                sttModel = patch.sttModel();
            }
            if (patch.sttExtractTone() != null) {
                sttExtractTone = patch.sttExtractTone();
            }
            if (patch.visionSummaryModel() != null) {
                visionSummaryModel = patch.visionSummaryModel();
            }
            if (patch.initialHistoryBudgetTokens() != null) {
                initialHistoryBudgetTokens = patch.initialHistoryBudgetTokens();
            }
            if (patch.dynamicContextBudgetTokens() != null) {
                dynamicContextBudgetTokens = patch.dynamicContextBudgetTokens();
            }
            if (patch.typingPatience() != null) {
                typingPatience = patch.typingPatience();
            }
            if (patch.focus() != null) {
                focus = focus.applyPatch(patch.focus());
            }
            if (patch.takeoverCooldown() != null) {
                takeoverCooldown = takeoverCooldown.applyPatch(patch.takeoverCooldown());
            }
            if (patch.styleProfile() != null) {
                styleProfile = patch.styleProfile();
            }
        }

        ResolvedPolicy toResolvedPolicy(
                long chatId, String primaryTag, List<String> appliedModifiers, boolean chatOverrideApplied) {
            return new ResolvedPolicy(
                    chatId,
                    primaryTag,
                    appliedModifiers,
                    chatOverrideApplied,
                    mode,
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
                    earlyReadBeforeLlm,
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
    }
}
