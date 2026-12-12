package com.impatient0.envoy.testsupport;

import com.impatient0.envoy.policy.AvailabilityWindow;
import com.impatient0.envoy.policy.CacheTtl;
import com.impatient0.envoy.policy.EarlyReadMode;
import com.impatient0.envoy.policy.MediaRules;
import com.impatient0.envoy.policy.PickupCurve;
import com.impatient0.envoy.policy.PolicyCatalog;
import com.impatient0.envoy.policy.PolicyMode;
import com.impatient0.envoy.policy.ReasoningEffort;
import com.impatient0.envoy.policy.ResolvedPolicy;
import com.impatient0.envoy.policy.TakeoverCooldown;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Test-only builders and defaults for {@link PolicyCatalog} records and {@link ResolvedPolicy},
 * keeping test convenience out of {@code src/main} constructors.
 */
public final class PolicyFixtures {

    private PolicyFixtures() {}

    public static DefaultsBuilder defaultsBuilder() {
        return new DefaultsBuilder(PolicyCatalog.Defaults.standard());
    }

    public static DefaultsBuilder defaultsBuilder(PolicyCatalog.Defaults base) {
        return new DefaultsBuilder(Objects.requireNonNull(base, "base must not be null"));
    }

    public static StyleCuratorBuilder styleCuratorBuilder() {
        return new StyleCuratorBuilder(PolicyCatalog.Defaults.StyleCurator.standard());
    }

    public static StyleCuratorBuilder styleCuratorBuilder(PolicyCatalog.Defaults.StyleCurator base) {
        return new StyleCuratorBuilder(Objects.requireNonNull(base, "base must not be null"));
    }

    public static PolicyPatchBuilder policyPatchBuilder() {
        return new PolicyPatchBuilder();
    }

    public static ResolvedPolicyBuilder resolvedPolicyBuilder(ResolvedPolicy base) {
        return new ResolvedPolicyBuilder(Objects.requireNonNull(base, "base must not be null"));
    }

    public static PolicyCatalog catalogWithStandardDefaults(
            Map<String, List<String>> toolpacks,
            Map<String, PolicyCatalog.PrimaryProfile> primaryProfiles,
            Map<String, PolicyCatalog.ModifierOverlay> modifiers,
            Map<Long, PolicyCatalog.PolicyPatch> chatOverrides) {
        return new PolicyCatalog(
                PolicyCatalog.Defaults.standard(),
                toolpacks,
                primaryProfiles,
                modifiers,
                chatOverrides);
    }

    public static PolicyCatalog withDefaults(PolicyCatalog base, PolicyCatalog.Defaults defaults) {
        return new PolicyCatalog(
                defaults,
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                base.chatOverrides());
    }

    public static PolicyCatalog withChatOverride(
            PolicyCatalog base, long chatId, PolicyCatalog.PolicyPatch patch) {
        Map<Long, PolicyCatalog.PolicyPatch> next = new LinkedHashMap<>(base.chatOverrides());
        next.put(chatId, patch);
        return new PolicyCatalog(
                base.defaults(),
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                next);
    }

    public static final class DefaultsBuilder {
        private List<AvailabilityWindow> availabilityWindows;
        private boolean allowEmergencyQuietHoursBypass;
        private Duration availabilityJitter;
        private PolicyCatalog.Defaults.BurstSettle burstSettle;
        private PolicyCatalog.Defaults.Focus focus;
        private Duration urgentMinDelay;
        private Duration urgentMaxDelay;
        private Duration emergencyMinDelay;
        private Duration emergencyMaxDelay;
        private PolicyCatalog.Defaults.SemanticClassifier semanticClassifier;
        private Duration recentInChatWindow;
        private Integer styleSampleTurns;
        private String sttModel;
        private boolean sttExtractTone;
        private String visionSummaryModel;
        private int initialHistoryBudgetTokens;
        private int dynamicContextBudgetTokens;
        private boolean allowUntaggedActiveMode;
        private double typingPatience;
        private TakeoverCooldown takeoverCooldown;
        private PolicyCatalog.Defaults.StyleCurator styleCurator;
        private int coldStartMultiturnOwnerTurns;

        private DefaultsBuilder(PolicyCatalog.Defaults base) {
            this.availabilityWindows = base.availabilityWindows();
            this.allowEmergencyQuietHoursBypass = base.allowEmergencyQuietHoursBypass();
            this.availabilityJitter = base.availabilityJitter();
            this.burstSettle = base.burstSettle();
            this.focus = base.focus();
            this.urgentMinDelay = base.urgentMinDelay();
            this.urgentMaxDelay = base.urgentMaxDelay();
            this.emergencyMinDelay = base.emergencyMinDelay();
            this.emergencyMaxDelay = base.emergencyMaxDelay();
            this.semanticClassifier = base.semanticClassifier();
            this.recentInChatWindow = base.recentInChatWindow();
            this.styleSampleTurns = base.styleSampleTurns();
            this.sttModel = base.sttModel();
            this.sttExtractTone = base.sttExtractTone();
            this.visionSummaryModel = base.visionSummaryModel();
            this.initialHistoryBudgetTokens = base.initialHistoryBudgetTokens();
            this.dynamicContextBudgetTokens = base.dynamicContextBudgetTokens();
            this.allowUntaggedActiveMode = base.allowUntaggedActiveMode();
            this.typingPatience = base.typingPatience();
            this.takeoverCooldown = base.takeoverCooldown();
            this.styleCurator = base.styleCurator();
            this.coldStartMultiturnOwnerTurns = base.coldStartMultiturnOwnerTurns();
        }

        public DefaultsBuilder availabilityWindows(List<AvailabilityWindow> availabilityWindows) {
            this.availabilityWindows = availabilityWindows;
            return this;
        }

        public DefaultsBuilder allowEmergencyQuietHoursBypass(boolean allowEmergencyQuietHoursBypass) {
            this.allowEmergencyQuietHoursBypass = allowEmergencyQuietHoursBypass;
            return this;
        }

        public DefaultsBuilder availabilityJitter(Duration availabilityJitter) {
            this.availabilityJitter = availabilityJitter;
            return this;
        }

        public DefaultsBuilder burstSettle(PolicyCatalog.Defaults.BurstSettle burstSettle) {
            this.burstSettle = burstSettle;
            return this;
        }

        public DefaultsBuilder focus(PolicyCatalog.Defaults.Focus focus) {
            this.focus = focus;
            return this;
        }

        public DefaultsBuilder urgentMinDelay(Duration urgentMinDelay) {
            this.urgentMinDelay = urgentMinDelay;
            return this;
        }

        public DefaultsBuilder urgentMaxDelay(Duration urgentMaxDelay) {
            this.urgentMaxDelay = urgentMaxDelay;
            return this;
        }

        public DefaultsBuilder emergencyMinDelay(Duration emergencyMinDelay) {
            this.emergencyMinDelay = emergencyMinDelay;
            return this;
        }

        public DefaultsBuilder emergencyMaxDelay(Duration emergencyMaxDelay) {
            this.emergencyMaxDelay = emergencyMaxDelay;
            return this;
        }

        public DefaultsBuilder semanticClassifier(PolicyCatalog.Defaults.SemanticClassifier semanticClassifier) {
            this.semanticClassifier = semanticClassifier;
            return this;
        }

        public DefaultsBuilder recentInChatWindow(Duration recentInChatWindow) {
            this.recentInChatWindow = recentInChatWindow;
            return this;
        }

        public DefaultsBuilder styleSampleTurns(Integer styleSampleTurns) {
            this.styleSampleTurns = styleSampleTurns;
            return this;
        }

        public DefaultsBuilder sttModel(String sttModel) {
            this.sttModel = sttModel;
            return this;
        }

        public DefaultsBuilder sttExtractTone(boolean sttExtractTone) {
            this.sttExtractTone = sttExtractTone;
            return this;
        }

        public DefaultsBuilder visionSummaryModel(String visionSummaryModel) {
            this.visionSummaryModel = visionSummaryModel;
            return this;
        }

        public DefaultsBuilder initialHistoryBudgetTokens(int initialHistoryBudgetTokens) {
            this.initialHistoryBudgetTokens = initialHistoryBudgetTokens;
            return this;
        }

        public DefaultsBuilder dynamicContextBudgetTokens(int dynamicContextBudgetTokens) {
            this.dynamicContextBudgetTokens = dynamicContextBudgetTokens;
            return this;
        }

        public DefaultsBuilder allowUntaggedActiveMode(boolean allowUntaggedActiveMode) {
            this.allowUntaggedActiveMode = allowUntaggedActiveMode;
            return this;
        }

        public DefaultsBuilder typingPatience(double typingPatience) {
            this.typingPatience = typingPatience;
            return this;
        }

        public DefaultsBuilder takeoverCooldown(TakeoverCooldown takeoverCooldown) {
            this.takeoverCooldown = takeoverCooldown;
            return this;
        }

        public DefaultsBuilder styleCurator(PolicyCatalog.Defaults.StyleCurator styleCurator) {
            this.styleCurator = styleCurator;
            return this;
        }

        public DefaultsBuilder coldStartMultiturnOwnerTurns(int coldStartMultiturnOwnerTurns) {
            this.coldStartMultiturnOwnerTurns = coldStartMultiturnOwnerTurns;
            return this;
        }

        public PolicyCatalog.Defaults build() {
            return new PolicyCatalog.Defaults(
                    availabilityWindows,
                    allowEmergencyQuietHoursBypass,
                    availabilityJitter,
                    burstSettle,
                    focus,
                    urgentMinDelay,
                    urgentMaxDelay,
                    emergencyMinDelay,
                    emergencyMaxDelay,
                    semanticClassifier,
                    recentInChatWindow,
                    styleSampleTurns,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    allowUntaggedActiveMode,
                    typingPatience,
                    takeoverCooldown,
                    styleCurator,
                    coldStartMultiturnOwnerTurns);
        }
    }

    public static final class StyleCuratorBuilder {
        private String model;
        private ReasoningEffort reasoningEffort;
        private int maxCandidateSnippets;
        private Duration maxPromptGap;
        private int targetExcerpts;
        private int refreshMinNewTurns;
        private Duration refreshInterval;
        private String instructions;
        private int maxExchangeTurns;
        private boolean pragmaticsEnabled;
        private int maxStickersPerChat;
        private int maxEmojisPerChat;
        private int maxReactionsPerChat;

        private StyleCuratorBuilder(PolicyCatalog.Defaults.StyleCurator base) {
            this.model = base.model();
            this.reasoningEffort = base.reasoningEffort();
            this.maxCandidateSnippets = base.maxCandidateSnippets();
            this.maxPromptGap = base.maxPromptGap();
            this.targetExcerpts = base.targetExcerpts();
            this.refreshMinNewTurns = base.refreshMinNewTurns();
            this.refreshInterval = base.refreshInterval();
            this.instructions = base.instructions();
            this.maxExchangeTurns = base.maxExchangeTurns();
            this.pragmaticsEnabled = base.pragmaticsEnabled();
            this.maxStickersPerChat = base.maxStickersPerChat();
            this.maxEmojisPerChat = base.maxEmojisPerChat();
            this.maxReactionsPerChat = base.maxReactionsPerChat();
        }

        public StyleCuratorBuilder model(String model) {
            this.model = model;
            return this;
        }

        public StyleCuratorBuilder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public StyleCuratorBuilder maxCandidateSnippets(int maxCandidateSnippets) {
            this.maxCandidateSnippets = maxCandidateSnippets;
            return this;
        }

        public StyleCuratorBuilder maxPromptGap(Duration maxPromptGap) {
            this.maxPromptGap = maxPromptGap;
            return this;
        }

        public StyleCuratorBuilder targetExcerpts(int targetExcerpts) {
            this.targetExcerpts = targetExcerpts;
            return this;
        }

        public StyleCuratorBuilder refreshMinNewTurns(int refreshMinNewTurns) {
            this.refreshMinNewTurns = refreshMinNewTurns;
            return this;
        }

        public StyleCuratorBuilder refreshInterval(Duration refreshInterval) {
            this.refreshInterval = refreshInterval;
            return this;
        }

        public StyleCuratorBuilder instructions(String instructions) {
            this.instructions = instructions;
            return this;
        }

        public StyleCuratorBuilder maxExchangeTurns(int maxExchangeTurns) {
            this.maxExchangeTurns = maxExchangeTurns;
            return this;
        }

        public StyleCuratorBuilder pragmaticsEnabled(boolean pragmaticsEnabled) {
            this.pragmaticsEnabled = pragmaticsEnabled;
            return this;
        }

        public StyleCuratorBuilder maxStickersPerChat(int maxStickersPerChat) {
            this.maxStickersPerChat = maxStickersPerChat;
            return this;
        }

        public StyleCuratorBuilder maxEmojisPerChat(int maxEmojisPerChat) {
            this.maxEmojisPerChat = maxEmojisPerChat;
            return this;
        }

        public StyleCuratorBuilder maxReactionsPerChat(int maxReactionsPerChat) {
            this.maxReactionsPerChat = maxReactionsPerChat;
            return this;
        }

        public PolicyCatalog.Defaults.StyleCurator build() {
            return new PolicyCatalog.Defaults.StyleCurator(
                    model,
                    reasoningEffort,
                    maxCandidateSnippets,
                    maxPromptGap,
                    targetExcerpts,
                    refreshMinNewTurns,
                    refreshInterval,
                    instructions,
                    maxExchangeTurns,
                    pragmaticsEnabled,
                    maxStickersPerChat,
                    maxEmojisPerChat,
                    maxReactionsPerChat);
        }
    }

    public static final class PolicyPatchBuilder {
        private PolicyMode mode;
        private Boolean honchoSync;
        private List<String> allowedHonchoScopes;
        private String toolpack;
        private String model;
        private ReasoningEffort reasoningEffort;
        private CacheTtl cacheTtl;
        private Duration sessionIdleTtl;
        private List<String> coldStartVoiceNotes;
        private List<String> instructions;
        private PickupCurve.Patch pickupCurve;
        private MediaRules.Patch mediaRules;
        private EarlyReadMode earlyReadBeforeLlm;
        private Integer styleSampleTurns;
        private String sttModel;
        private Boolean sttExtractTone;
        private String visionSummaryModel;
        private Integer initialHistoryBudgetTokens;
        private Integer dynamicContextBudgetTokens;
        private Double typingPatience;
        private PolicyCatalog.FocusPatch focus;
        private TakeoverCooldown.Patch takeoverCooldown;

        private PolicyPatchBuilder() {}

        public PolicyPatchBuilder mode(PolicyMode mode) {
            this.mode = mode;
            return this;
        }

        public PolicyPatchBuilder honchoSync(Boolean honchoSync) {
            this.honchoSync = honchoSync;
            return this;
        }

        public PolicyPatchBuilder allowedHonchoScopes(List<String> allowedHonchoScopes) {
            this.allowedHonchoScopes = allowedHonchoScopes;
            return this;
        }

        public PolicyPatchBuilder toolpack(String toolpack) {
            this.toolpack = toolpack;
            return this;
        }

        public PolicyPatchBuilder model(String model) {
            this.model = model;
            return this;
        }

        public PolicyPatchBuilder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public PolicyPatchBuilder cacheTtl(CacheTtl cacheTtl) {
            this.cacheTtl = cacheTtl;
            return this;
        }

        public PolicyPatchBuilder sessionIdleTtl(Duration sessionIdleTtl) {
            this.sessionIdleTtl = sessionIdleTtl;
            return this;
        }

        public PolicyPatchBuilder coldStartVoiceNotes(List<String> coldStartVoiceNotes) {
            this.coldStartVoiceNotes = coldStartVoiceNotes;
            return this;
        }

        public PolicyPatchBuilder instructions(List<String> instructions) {
            this.instructions = instructions;
            return this;
        }

        public PolicyPatchBuilder pickupCurve(PickupCurve.Patch pickupCurve) {
            this.pickupCurve = pickupCurve;
            return this;
        }

        public PolicyPatchBuilder mediaRules(MediaRules.Patch mediaRules) {
            this.mediaRules = mediaRules;
            return this;
        }

        public PolicyPatchBuilder earlyReadBeforeLlm(EarlyReadMode earlyReadBeforeLlm) {
            this.earlyReadBeforeLlm = earlyReadBeforeLlm;
            return this;
        }

        public PolicyPatchBuilder styleSampleTurns(Integer styleSampleTurns) {
            this.styleSampleTurns = styleSampleTurns;
            return this;
        }

        public PolicyPatchBuilder sttModel(String sttModel) {
            this.sttModel = sttModel;
            return this;
        }

        public PolicyPatchBuilder sttExtractTone(Boolean sttExtractTone) {
            this.sttExtractTone = sttExtractTone;
            return this;
        }

        public PolicyPatchBuilder visionSummaryModel(String visionSummaryModel) {
            this.visionSummaryModel = visionSummaryModel;
            return this;
        }

        public PolicyPatchBuilder initialHistoryBudgetTokens(Integer initialHistoryBudgetTokens) {
            this.initialHistoryBudgetTokens = initialHistoryBudgetTokens;
            return this;
        }

        public PolicyPatchBuilder dynamicContextBudgetTokens(Integer dynamicContextBudgetTokens) {
            this.dynamicContextBudgetTokens = dynamicContextBudgetTokens;
            return this;
        }

        public PolicyPatchBuilder typingPatience(Double typingPatience) {
            this.typingPatience = typingPatience;
            return this;
        }

        public PolicyPatchBuilder focus(PolicyCatalog.FocusPatch focus) {
            this.focus = focus;
            return this;
        }

        public PolicyPatchBuilder takeoverCooldown(TakeoverCooldown.Patch takeoverCooldown) {
            this.takeoverCooldown = takeoverCooldown;
            return this;
        }

        public PolicyCatalog.PolicyPatch build() {
            return new PolicyCatalog.PolicyPatch(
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
                    takeoverCooldown);
        }
    }

    public static final class ResolvedPolicyBuilder {
        private long chatId;
        private String primaryTag;
        private List<String> appliedModifiers;
        private boolean chatOverrideApplied;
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

        private ResolvedPolicyBuilder(ResolvedPolicy base) {
            this.chatId = base.chatId();
            this.primaryTag = base.primaryTag();
            this.appliedModifiers = base.appliedModifiers();
            this.chatOverrideApplied = base.chatOverrideApplied();
            this.mode = base.mode();
            this.honchoSync = base.honchoSync();
            this.allowedHonchoScopes = base.allowedHonchoScopes();
            this.toolpack = base.toolpack();
            this.model = base.model();
            this.reasoningEffort = base.reasoningEffort();
            this.cacheTtl = base.cacheTtl();
            this.sessionIdleTtl = base.sessionIdleTtl();
            this.coldStartVoiceNotes = base.coldStartVoiceNotes();
            this.instructions = base.instructions();
            this.pickupCurve = base.pickupCurve();
            this.mediaRules = base.mediaRules();
            this.earlyReadBeforeLlm = base.earlyReadBeforeLlm();
            this.styleSampleTurns = base.styleSampleTurns();
            this.sttModel = base.sttModel();
            this.sttExtractTone = base.sttExtractTone();
            this.visionSummaryModel = base.visionSummaryModel();
            this.initialHistoryBudgetTokens = base.initialHistoryBudgetTokens();
            this.dynamicContextBudgetTokens = base.dynamicContextBudgetTokens();
            this.typingPatience = base.typingPatience();
            this.focus = base.focus();
            this.takeoverCooldown = base.takeoverCooldown();
        }

        public ResolvedPolicyBuilder chatId(long chatId) {
            this.chatId = chatId;
            return this;
        }

        public ResolvedPolicyBuilder primaryTag(String primaryTag) {
            this.primaryTag = primaryTag;
            return this;
        }

        public ResolvedPolicyBuilder appliedModifiers(List<String> appliedModifiers) {
            this.appliedModifiers = appliedModifiers;
            return this;
        }

        public ResolvedPolicyBuilder chatOverrideApplied(boolean chatOverrideApplied) {
            this.chatOverrideApplied = chatOverrideApplied;
            return this;
        }

        public ResolvedPolicyBuilder mode(PolicyMode mode) {
            this.mode = mode;
            return this;
        }

        public ResolvedPolicyBuilder honchoSync(boolean honchoSync) {
            this.honchoSync = honchoSync;
            return this;
        }

        public ResolvedPolicyBuilder allowedHonchoScopes(List<String> allowedHonchoScopes) {
            this.allowedHonchoScopes = allowedHonchoScopes;
            return this;
        }

        public ResolvedPolicyBuilder toolpack(String toolpack) {
            this.toolpack = toolpack;
            return this;
        }

        public ResolvedPolicyBuilder model(String model) {
            this.model = model;
            return this;
        }

        public ResolvedPolicyBuilder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public ResolvedPolicyBuilder cacheTtl(CacheTtl cacheTtl) {
            this.cacheTtl = cacheTtl;
            return this;
        }

        public ResolvedPolicyBuilder sessionIdleTtl(Duration sessionIdleTtl) {
            this.sessionIdleTtl = sessionIdleTtl;
            return this;
        }

        public ResolvedPolicyBuilder coldStartVoiceNotes(List<String> coldStartVoiceNotes) {
            this.coldStartVoiceNotes = coldStartVoiceNotes;
            return this;
        }

        public ResolvedPolicyBuilder instructions(List<String> instructions) {
            this.instructions = instructions;
            return this;
        }

        public ResolvedPolicyBuilder pickupCurve(PickupCurve pickupCurve) {
            this.pickupCurve = pickupCurve;
            return this;
        }

        public ResolvedPolicyBuilder mediaRules(MediaRules mediaRules) {
            this.mediaRules = mediaRules;
            return this;
        }

        public ResolvedPolicyBuilder earlyReadBeforeLlm(EarlyReadMode earlyReadBeforeLlm) {
            this.earlyReadBeforeLlm = earlyReadBeforeLlm;
            return this;
        }

        public ResolvedPolicyBuilder styleSampleTurns(Integer styleSampleTurns) {
            this.styleSampleTurns = styleSampleTurns;
            return this;
        }

        public ResolvedPolicyBuilder sttModel(String sttModel) {
            this.sttModel = sttModel;
            return this;
        }

        public ResolvedPolicyBuilder sttExtractTone(boolean sttExtractTone) {
            this.sttExtractTone = sttExtractTone;
            return this;
        }

        public ResolvedPolicyBuilder visionSummaryModel(String visionSummaryModel) {
            this.visionSummaryModel = visionSummaryModel;
            return this;
        }

        public ResolvedPolicyBuilder initialHistoryBudgetTokens(int initialHistoryBudgetTokens) {
            this.initialHistoryBudgetTokens = initialHistoryBudgetTokens;
            return this;
        }

        public ResolvedPolicyBuilder dynamicContextBudgetTokens(int dynamicContextBudgetTokens) {
            this.dynamicContextBudgetTokens = dynamicContextBudgetTokens;
            return this;
        }

        public ResolvedPolicyBuilder typingPatience(double typingPatience) {
            this.typingPatience = typingPatience;
            return this;
        }

        public ResolvedPolicyBuilder focus(PolicyCatalog.Defaults.Focus focus) {
            this.focus = focus;
            return this;
        }

        public ResolvedPolicyBuilder takeoverCooldown(TakeoverCooldown takeoverCooldown) {
            this.takeoverCooldown = takeoverCooldown;
            return this;
        }

        public ResolvedPolicy build() {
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
                    takeoverCooldown);
        }
    }
}
