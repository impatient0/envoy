package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Validated, immutable in-memory representation of {@code config/policies.yaml} (ADR 0004 §1, ADR 0005).
 */
public record PolicyCatalog(
        Defaults defaults,
        Map<String, List<String>> toolpacks,
        Map<String, PrimaryProfile> primaryProfiles,
        Map<String, ModifierOverlay> modifiers,
        Map<Long, PolicyPatch> chatOverrides) {

    public static final String UNTAGGED_PROFILE = "untagged";
    public static final List<AvailabilityWindow> FALLBACK_AVAILABILITY_WINDOWS =
            List.of(AvailabilityWindow.parse("08:00-23:30"));

    public PolicyCatalog {
        Objects.requireNonNull(defaults, "defaults must not be null");
        toolpacks = Map.copyOf(Objects.requireNonNull(toolpacks, "toolpacks must not be null"));
        primaryProfiles = Map.copyOf(Objects.requireNonNull(primaryProfiles, "primaryProfiles must not be null"));
        modifiers = Map.copyOf(Objects.requireNonNull(modifiers, "modifiers must not be null"));
        chatOverrides = Map.copyOf(Objects.requireNonNull(chatOverrides, "chatOverrides must not be null"));
    }

    public PolicyCatalog(
            List<AvailabilityWindow> defaultAvailabilityWindows,
            boolean defaultAllowEmergencyQuietHoursBypass,
            Map<String, List<String>> toolpacks,
            Map<String, PrimaryProfile> primaryProfiles,
            Map<String, ModifierOverlay> modifiers,
            Map<Long, PolicyPatch> chatOverrides) {
        this(
                Defaults.standard()
                        .withAvailabilityDefaults(
                                defaultAvailabilityWindows, defaultAllowEmergencyQuietHoursBypass),
                toolpacks,
                primaryProfiles,
                modifiers,
                chatOverrides);
    }

    public PolicyCatalog(
            Map<String, List<String>> toolpacks,
            Map<String, PrimaryProfile> primaryProfiles,
            Map<String, ModifierOverlay> modifiers,
            Map<Long, PolicyPatch> chatOverrides) {
        this(Defaults.standard(), toolpacks, primaryProfiles, modifiers, chatOverrides);
    }

    public List<AvailabilityWindow> defaultAvailabilityWindows() {
        return defaults.availabilityWindows();
    }

    public boolean defaultAllowEmergencyQuietHoursBypass() {
        return defaults.allowEmergencyQuietHoursBypass();
    }

    public PrimaryProfile untaggedProfile() {
        PrimaryProfile profile = primaryProfiles.get(UNTAGGED_PROFILE);
        if (profile == null) {
            throw new PolicyValidationException("Mandatory primary profile 'untagged' is missing");
        }
        return profile;
    }

    /**
     * Typed global behavioral defaults owned by {@code config/policies.yaml} (ADR 0004 §1–§3, ADR 0005, ADR 0006 §3).
     */
    public record Defaults(
            List<AvailabilityWindow> availabilityWindows,
            boolean allowEmergencyQuietHoursBypass,
            Duration availabilityJitter,
            BurstSettle burstSettle,
            Focus focus,
            Duration urgentMinDelay,
            Duration urgentMaxDelay,
            Duration emergencyMinDelay,
            Duration emergencyMaxDelay,
            SemanticClassifier semanticClassifier,
            Duration recentInChatWindow,
            Integer styleSampleTurns,
            String sttModel,
            boolean sttExtractTone,
            String visionSummaryModel,
            int initialHistoryBudgetTokens,
            int dynamicContextBudgetTokens,
            boolean allowUntaggedActiveMode,
            double typingPatience,
            TakeoverCooldown takeoverCooldown,
            StyleCurator styleCurator,
            int coldStartMultiturnOwnerTurns) {

        public static final Duration DEFAULT_AVAILABILITY_JITTER = Duration.ofMinutes(20);
        public static final Duration DEFAULT_URGENT_MIN_DELAY = Duration.ofSeconds(1);
        public static final Duration DEFAULT_URGENT_MAX_DELAY = Duration.ofSeconds(60);
        // ADR 0004 §1, §3: dedicated near-zero delay window for EMERGENCY urgency classifications.
        public static final Duration DEFAULT_EMERGENCY_MIN_DELAY = Duration.ZERO;
        public static final Duration DEFAULT_EMERGENCY_MAX_DELAY = Duration.ofSeconds(5);
        public static final Duration DEFAULT_RECENT_IN_CHAT_WINDOW = Duration.ofSeconds(10);
        public static final int DEFAULT_STYLE_SAMPLE_TURNS = 8;
        public static final String DEFAULT_STT_MODEL = "google/gemini-3-flash-preview";
        public static final boolean DEFAULT_STT_EXTRACT_TONE = false;
        public static final String DEFAULT_VISION_SUMMARY_MODEL = "same";
        public static final int MIN_INITIAL_HISTORY_BUDGET_TOKENS = 500;
        public static final int DEFAULT_INITIAL_HISTORY_BUDGET_TOKENS = 20_000;
        public static final int MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS = 2_000;
        public static final int DEFAULT_DYNAMIC_CONTEXT_BUDGET_TOKENS = 35_000;
        // ADR 0014 §6: bounded-tail cold-start synthetic multi-turn owner turns (0 disables splitting).
        public static final int MIN_COLD_START_MULTITURN_OWNER_TURNS = 0;
        public static final int MAX_COLD_START_MULTITURN_OWNER_TURNS = 50;
        public static final int DEFAULT_COLD_START_MULTITURN_OWNER_TURNS = 12;
        public static final boolean DEFAULT_ALLOW_UNTAGGED_ACTIVE_MODE = false;
        public static final double DEFAULT_TYPING_PATIENCE = 0.65;

        public Defaults {
            Objects.requireNonNull(availabilityWindows, "defaults.availability_windows must not be null");
            if (availabilityWindows.isEmpty()) {
                throw new PolicyValidationException("defaults.availability_windows must not be empty");
            }
            availabilityWindows = AvailabilityWindow.union(availabilityWindows);
            Objects.requireNonNull(availabilityJitter, "defaults.availability_jitter must not be null");
            if (availabilityJitter.isNegative()) {
                throw new PolicyValidationException("defaults.availability_jitter must not be negative");
            }
            Objects.requireNonNull(burstSettle, "defaults.burst_settle must not be null");
            Objects.requireNonNull(focus, "defaults.focus must not be null");
            Objects.requireNonNull(urgentMinDelay, "defaults.urgent_min_delay must not be null");
            Objects.requireNonNull(urgentMaxDelay, "defaults.urgent_max_delay must not be null");
            if (urgentMinDelay.isNegative()) {
                throw new PolicyValidationException("defaults.urgent_min_delay must not be negative");
            }
            if (urgentMaxDelay.compareTo(urgentMinDelay) < 0) {
                throw new PolicyValidationException("defaults.urgent_max_delay must be >= urgent_min_delay");
            }
            Objects.requireNonNull(emergencyMinDelay, "defaults.emergency_min_delay must not be null");
            Objects.requireNonNull(emergencyMaxDelay, "defaults.emergency_max_delay must not be null");
            if (emergencyMinDelay.isNegative()) {
                throw new PolicyValidationException("defaults.emergency_min_delay must not be negative");
            }
            if (emergencyMaxDelay.compareTo(emergencyMinDelay) < 0) {
                throw new PolicyValidationException("defaults.emergency_max_delay must be >= emergency_min_delay");
            }
            Objects.requireNonNull(semanticClassifier, "defaults.semantic_classifier must not be null");
            Objects.requireNonNull(recentInChatWindow, "defaults.recent_in_chat_window must not be null");
            if (recentInChatWindow.isNegative()) {
                throw new PolicyValidationException("defaults.recent_in_chat_window must not be negative");
            }
            if (styleSampleTurns != null && styleSampleTurns <= 0) {
                throw new PolicyValidationException("defaults.style_sample_turns must be positive when specified");
            }
            if (sttModel == null || sttModel.isBlank()) {
                throw new PolicyValidationException("defaults.stt_model must not be blank");
            }
            sttModel = sttModel.trim();
            if (visionSummaryModel == null || visionSummaryModel.isBlank()) {
                throw new PolicyValidationException("defaults.vision_summary_model must not be blank");
            }
            visionSummaryModel = visionSummaryModel.trim();
            if (initialHistoryBudgetTokens < MIN_INITIAL_HISTORY_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "defaults.initial_history_budget_tokens must be >= " + MIN_INITIAL_HISTORY_BUDGET_TOKENS);
            }
            if (dynamicContextBudgetTokens < MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "defaults.dynamic_context_budget_tokens must be >= " + MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS);
            }
            if (!Double.isFinite(typingPatience) || typingPatience < 0.0 || typingPatience > 1.0) {
                throw new PolicyValidationException("defaults.typing_patience must be in [0.0, 1.0]");
            }
            Objects.requireNonNull(takeoverCooldown, "defaults.takeover_cooldown must not be null");
            Objects.requireNonNull(styleCurator, "defaults.style_curator must not be null");
            if (coldStartMultiturnOwnerTurns < MIN_COLD_START_MULTITURN_OWNER_TURNS
                    || coldStartMultiturnOwnerTurns > MAX_COLD_START_MULTITURN_OWNER_TURNS) {
                throw new PolicyValidationException(
                        "defaults.cold_start_multiturn_owner_turns must be in ["
                                + MIN_COLD_START_MULTITURN_OWNER_TURNS
                                + ", "
                                + MAX_COLD_START_MULTITURN_OWNER_TURNS
                                + "]");
            }
        }

        public Defaults(
                List<AvailabilityWindow> availabilityWindows,
                boolean allowEmergencyQuietHoursBypass,
                Duration availabilityJitter,
                BurstSettle burstSettle,
                Focus focus,
                Duration urgentMinDelay,
                Duration urgentMaxDelay,
                Duration emergencyMinDelay,
                Duration emergencyMaxDelay,
                SemanticClassifier semanticClassifier,
                Duration recentInChatWindow,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                boolean allowUntaggedActiveMode,
                double typingPatience,
                TakeoverCooldown takeoverCooldown,
                StyleCurator styleCurator) {
            this(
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
                    DEFAULT_COLD_START_MULTITURN_OWNER_TURNS);
        }

        public Defaults(
                List<AvailabilityWindow> availabilityWindows,
                boolean allowEmergencyQuietHoursBypass,
                Duration availabilityJitter,
                BurstSettle burstSettle,
                Focus focus,
                Duration urgentMinDelay,
                Duration urgentMaxDelay,
                Duration emergencyMinDelay,
                Duration emergencyMaxDelay,
                SemanticClassifier semanticClassifier,
                Duration recentInChatWindow,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                boolean allowUntaggedActiveMode,
                double typingPatience,
                TakeoverCooldown takeoverCooldown) {
            this(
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
                    StyleCurator.standard());
        }

        public Defaults(
                List<AvailabilityWindow> availabilityWindows,
                boolean allowEmergencyQuietHoursBypass,
                Duration availabilityJitter,
                BurstSettle burstSettle,
                Focus focus,
                Duration urgentMinDelay,
                Duration urgentMaxDelay,
                Duration emergencyMinDelay,
                Duration emergencyMaxDelay,
                SemanticClassifier semanticClassifier,
                Duration recentInChatWindow,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                boolean allowUntaggedActiveMode,
                double typingPatience) {
            this(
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
                    TakeoverCooldown.standard());
        }

        public Defaults(
                List<AvailabilityWindow> availabilityWindows,
                boolean allowEmergencyQuietHoursBypass,
                Duration availabilityJitter,
                BurstSettle burstSettle,
                Focus focus,
                Duration urgentMinDelay,
                Duration urgentMaxDelay,
                Duration emergencyMinDelay,
                Duration emergencyMaxDelay,
                SemanticClassifier semanticClassifier,
                Duration recentInChatWindow,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens) {
            this(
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
                    DEFAULT_ALLOW_UNTAGGED_ACTIVE_MODE,
                    DEFAULT_TYPING_PATIENCE);
        }

        public static Defaults standard() {
            return new Defaults(
                    FALLBACK_AVAILABILITY_WINDOWS,
                    false,
                    DEFAULT_AVAILABILITY_JITTER,
                    BurstSettle.standard(),
                    Focus.standard(),
                    DEFAULT_URGENT_MIN_DELAY,
                    DEFAULT_URGENT_MAX_DELAY,
                    DEFAULT_EMERGENCY_MIN_DELAY,
                    DEFAULT_EMERGENCY_MAX_DELAY,
                    SemanticClassifier.standard(),
                    DEFAULT_RECENT_IN_CHAT_WINDOW,
                    DEFAULT_STYLE_SAMPLE_TURNS,
                    DEFAULT_STT_MODEL,
                    DEFAULT_STT_EXTRACT_TONE,
                    DEFAULT_VISION_SUMMARY_MODEL,
                    DEFAULT_INITIAL_HISTORY_BUDGET_TOKENS,
                    DEFAULT_DYNAMIC_CONTEXT_BUDGET_TOKENS,
                    DEFAULT_ALLOW_UNTAGGED_ACTIVE_MODE,
                    DEFAULT_TYPING_PATIENCE,
                    TakeoverCooldown.standard(),
                    StyleCurator.standard(),
                    DEFAULT_COLD_START_MULTITURN_OWNER_TURNS);
        }

        public Defaults withAvailabilityDefaults(
                List<AvailabilityWindow> windows, boolean allowEmergencyBypass) {
            return new Defaults(
                    windows,
                    allowEmergencyBypass,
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

        public Defaults withAvailabilityJitter(Duration nextJitter) {
            return new Defaults(
                    availabilityWindows,
                    allowEmergencyQuietHoursBypass,
                    nextJitter,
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

        public Defaults withSemanticClassifier(SemanticClassifier nextClassifier) {
            return new Defaults(
                    availabilityWindows,
                    allowEmergencyQuietHoursBypass,
                    availabilityJitter,
                    burstSettle,
                    focus,
                    urgentMinDelay,
                    urgentMaxDelay,
                    emergencyMinDelay,
                    emergencyMaxDelay,
                    nextClassifier,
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

        public Defaults withFocus(Focus nextFocus) {
            return new Defaults(
                    availabilityWindows,
                    allowEmergencyQuietHoursBypass,
                    availabilityJitter,
                    burstSettle,
                    nextFocus,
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

        public Defaults withTakeoverCooldown(TakeoverCooldown nextTakeoverCooldown) {
            return new Defaults(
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
                    nextTakeoverCooldown,
                    styleCurator,
                    coldStartMultiturnOwnerTurns);
        }

        public Defaults withStyleCurator(StyleCurator nextStyleCurator) {
            return new Defaults(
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
                    nextStyleCurator,
                    coldStartMultiturnOwnerTurns);
        }

        public Defaults withColdStartMultiturnOwnerTurns(int nextTurns) {
            return new Defaults(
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
                    nextTurns);
        }

        /**
         * Hot-reloadable Envoy-owned typing-aware burst settler bounds (ADR 0005 §1).
         */
        public record BurstSettle(
                Duration baseMin,
                Duration baseMax,
                Duration typingExtend,
                Duration maxWait,
                Duration mediaGrace) {

            public static final Duration DEFAULT_BASE_MIN = Duration.ofSeconds(2);
            public static final Duration DEFAULT_BASE_MAX = Duration.ofSeconds(4);
            public static final Duration DEFAULT_TYPING_EXTEND = Duration.ofSeconds(4);
            public static final Duration DEFAULT_MAX_WAIT = Duration.ofSeconds(20);
            // ADR 0005 §1: Extra settle grace added for caption-prone media (photo/video/document) before turn dispatch.
            public static final Duration DEFAULT_MEDIA_GRACE = Duration.ofMillis(2500);

            public BurstSettle {
                Objects.requireNonNull(baseMin, "defaults.burst_settle.base_min must not be null");
                Objects.requireNonNull(baseMax, "defaults.burst_settle.base_max must not be null");
                Objects.requireNonNull(typingExtend, "defaults.burst_settle.typing_extend must not be null");
                Objects.requireNonNull(maxWait, "defaults.burst_settle.max_wait must not be null");
                Objects.requireNonNull(mediaGrace, "defaults.burst_settle.media_grace must not be null");
                if (baseMin.isNegative()) {
                    throw new PolicyValidationException("defaults.burst_settle.base_min must not be negative");
                }
                if (baseMax.compareTo(baseMin) < 0) {
                    throw new PolicyValidationException("defaults.burst_settle.base_max must be >= base_min");
                }
                if (typingExtend.isNegative()) {
                    throw new PolicyValidationException("defaults.burst_settle.typing_extend must not be negative");
                }
                if (maxWait.compareTo(baseMax) < 0) {
                    throw new PolicyValidationException("defaults.burst_settle.max_wait must be >= base_max");
                }
                if (mediaGrace.isNegative()) {
                    throw new PolicyValidationException("defaults.burst_settle.media_grace must not be negative");
                }
            }

            public BurstSettle(
                    Duration baseMin,
                    Duration baseMax,
                    Duration typingExtend,
                    Duration maxWait) {
                this(baseMin, baseMax, typingExtend, maxWait, DEFAULT_MEDIA_GRACE);
            }

            public static BurstSettle standard() {
                return new BurstSettle(
                        DEFAULT_BASE_MIN,
                        DEFAULT_BASE_MAX,
                        DEFAULT_TYPING_EXTEND,
                        DEFAULT_MAX_WAIT,
                        DEFAULT_MEDIA_GRACE);
            }
        }

        /**
         * Hot-reloadable unified probabilistic {@code focus} ([0.0, 1.0]) attention and survival-sampling
         * parameters (ADR 0005 §2, §3).
         */
        public record Focus(
                Duration halfLife,
                double peerMessageBoost,
                double ackBoost,
                double inChatReconcileFocus,
                double pickupExponent,
                Duration warmMinDelay,
                Duration warmMaxDelay,
                Duration highFocusMeanHold,
                Duration lowFocusMeanHold,
                Duration maxHold,
                Duration lowFocusMeanOffline,
                Duration highFocusMeanOffline,
                Duration minOffline,
                Duration maxOffline,
                Duration earlyReadHeadroom,
                double holdShape,
                Duration readBeatMin,
                Duration readBeatMax,
                double readBeatCps) {

            public static final Duration DEFAULT_HALF_LIFE = Duration.ofMinutes(4);
            public static final double DEFAULT_PEER_MESSAGE_BOOST = 0.25;
            public static final double DEFAULT_ACK_BOOST = 0.15;
            public static final double DEFAULT_IN_CHAT_RECONCILE_FOCUS = 0.75;
            public static final double DEFAULT_PICKUP_EXPONENT = 1.5;
            public static final Duration DEFAULT_WARM_MIN_DELAY = Duration.ofSeconds(1);
            public static final Duration DEFAULT_WARM_MAX_DELAY = Duration.ofSeconds(4);
            public static final Duration DEFAULT_HIGH_FOCUS_MEAN_HOLD = Duration.ofSeconds(75);
            public static final Duration DEFAULT_LOW_FOCUS_MEAN_HOLD = Duration.ofSeconds(8);
            public static final Duration DEFAULT_MAX_HOLD = Duration.ofSeconds(240);
            // ADR 0005 §2, §3: Weibull survival shape and char-scaled in-chat read/think beat bounds.
            public static final double DEFAULT_HOLD_SHAPE = 1.8;
            public static final Duration DEFAULT_LOW_FOCUS_MEAN_OFFLINE = Duration.ofSeconds(10);
            public static final Duration DEFAULT_HIGH_FOCUS_MEAN_OFFLINE = Duration.ofSeconds(30);
            public static final Duration DEFAULT_MIN_OFFLINE = Duration.ofSeconds(5);
            public static final Duration DEFAULT_MAX_OFFLINE = Duration.ofSeconds(60);
            public static final Duration DEFAULT_EARLY_READ_HEADROOM = Duration.ofSeconds(45);
            public static final Duration DEFAULT_READ_BEAT_MIN = Duration.ofMillis(1200);
            public static final Duration DEFAULT_READ_BEAT_MAX = Duration.ofMillis(4500);
            public static final double DEFAULT_READ_BEAT_CPS = 35.0;

            public Focus {
                requirePositive(halfLife, "defaults.focus.half_life");
                requireUnitInterval(peerMessageBoost, "defaults.focus.peer_message_boost");
                requireUnitInterval(ackBoost, "defaults.focus.ack_boost");
                requireUnitInterval(inChatReconcileFocus, "defaults.focus.in_chat_reconcile_focus");
                if (!Double.isFinite(pickupExponent) || pickupExponent <= 0.0) {
                    throw new PolicyValidationException("defaults.focus.pickup_exponent must be positive");
                }
                requireNonNegative(warmMinDelay, "defaults.focus.warm_min_delay");
                requireNonNegative(warmMaxDelay, "defaults.focus.warm_max_delay");
                if (warmMaxDelay.compareTo(warmMinDelay) < 0) {
                    throw new PolicyValidationException("defaults.focus.warm_max_delay must be >= warm_min_delay");
                }
                requirePositive(highFocusMeanHold, "defaults.focus.high_focus_mean_hold");
                requirePositive(lowFocusMeanHold, "defaults.focus.low_focus_mean_hold");
                if (highFocusMeanHold.compareTo(lowFocusMeanHold) < 0) {
                    throw new PolicyValidationException(
                            "defaults.focus.high_focus_mean_hold must be >= low_focus_mean_hold");
                }
                requireNonNegative(maxHold, "defaults.focus.max_hold");
                // ADR 0008 §1: High-focus mean hold cannot exceed the global max_hold ceiling.
                if (highFocusMeanHold.compareTo(maxHold) > 0) {
                    throw new PolicyValidationException(
                            "defaults.focus.high_focus_mean_hold must be <= max_hold");
                }
                requirePositive(lowFocusMeanOffline, "defaults.focus.low_focus_mean_offline");
                requirePositive(highFocusMeanOffline, "defaults.focus.high_focus_mean_offline");
                if (highFocusMeanOffline.compareTo(lowFocusMeanOffline) < 0) {
                    throw new PolicyValidationException(
                            "defaults.focus.high_focus_mean_offline must be >= low_focus_mean_offline");
                }
                requireNonNegative(minOffline, "defaults.focus.min_offline");
                requireNonNegative(maxOffline, "defaults.focus.max_offline");
                if (maxOffline.compareTo(minOffline) < 0) {
                    throw new PolicyValidationException("defaults.focus.max_offline must be >= min_offline");
                }
                requireNonNegative(earlyReadHeadroom, "defaults.focus.early_read_headroom");
                if (!Double.isFinite(holdShape) || holdShape < 1.0) {
                    throw new PolicyValidationException("defaults.focus.hold_shape must be >= 1.0");
                }
                requireNonNegative(readBeatMin, "defaults.focus.read_beat_min");
                requireNonNegative(readBeatMax, "defaults.focus.read_beat_max");
                if (readBeatMax.compareTo(readBeatMin) < 0) {
                    throw new PolicyValidationException("defaults.focus.read_beat_max must be >= read_beat_min");
                }
                if (!Double.isFinite(readBeatCps) || readBeatCps <= 0.0) {
                    throw new PolicyValidationException("defaults.focus.read_beat_cps must be positive");
                }
            }

            public Focus(
                    Duration halfLife,
                    double peerMessageBoost,
                    double ackBoost,
                    double inChatReconcileFocus,
                    double pickupExponent,
                    Duration warmMinDelay,
                    Duration warmMaxDelay,
                    Duration highFocusMeanHold,
                    Duration lowFocusMeanHold,
                    Duration maxHold,
                    Duration lowFocusMeanOffline,
                    Duration highFocusMeanOffline,
                    Duration minOffline,
                    Duration maxOffline,
                    Duration earlyReadHeadroom) {
                this(
                        halfLife,
                        peerMessageBoost,
                        ackBoost,
                        inChatReconcileFocus,
                        pickupExponent,
                        warmMinDelay,
                        warmMaxDelay,
                        highFocusMeanHold,
                        lowFocusMeanHold,
                        maxHold,
                        lowFocusMeanOffline,
                        highFocusMeanOffline,
                        minOffline,
                        maxOffline,
                        earlyReadHeadroom,
                        DEFAULT_HOLD_SHAPE,
                        DEFAULT_READ_BEAT_MIN,
                        DEFAULT_READ_BEAT_MAX,
                        DEFAULT_READ_BEAT_CPS);
            }

            public static Focus standard() {
                return new Focus(
                        DEFAULT_HALF_LIFE,
                        DEFAULT_PEER_MESSAGE_BOOST,
                        DEFAULT_ACK_BOOST,
                        DEFAULT_IN_CHAT_RECONCILE_FOCUS,
                        DEFAULT_PICKUP_EXPONENT,
                        DEFAULT_WARM_MIN_DELAY,
                        DEFAULT_WARM_MAX_DELAY,
                        DEFAULT_HIGH_FOCUS_MEAN_HOLD,
                        DEFAULT_LOW_FOCUS_MEAN_HOLD,
                        DEFAULT_MAX_HOLD,
                        DEFAULT_LOW_FOCUS_MEAN_OFFLINE,
                        DEFAULT_HIGH_FOCUS_MEAN_OFFLINE,
                        DEFAULT_MIN_OFFLINE,
                        DEFAULT_MAX_OFFLINE,
                        DEFAULT_EARLY_READ_HEADROOM,
                        DEFAULT_HOLD_SHAPE,
                        DEFAULT_READ_BEAT_MIN,
                        DEFAULT_READ_BEAT_MAX,
                        DEFAULT_READ_BEAT_CPS);
            }

            /**
             * Applies an optional sparse 3-tier {@link FocusPatch} atop this resolved {@link Focus} (ADR 0008 §1).
             */
            public Focus applyPatch(FocusPatch patch) {
                if (patch == null || patch.isEmpty()) {
                    return this;
                }
                return new Focus(
                        patch.halfLife() != null ? patch.halfLife() : halfLife,
                        patch.peerMessageBoost() != null ? patch.peerMessageBoost() : peerMessageBoost,
                        ackBoost,
                        inChatReconcileFocus,
                        patch.pickupExponent() != null ? patch.pickupExponent() : pickupExponent,
                        patch.warmMinDelay() != null ? patch.warmMinDelay() : warmMinDelay,
                        patch.warmMaxDelay() != null ? patch.warmMaxDelay() : warmMaxDelay,
                        patch.highFocusMeanHold() != null ? patch.highFocusMeanHold() : highFocusMeanHold,
                        patch.lowFocusMeanHold() != null ? patch.lowFocusMeanHold() : lowFocusMeanHold,
                        maxHold,
                        lowFocusMeanOffline,
                        highFocusMeanOffline,
                        minOffline,
                        maxOffline,
                        earlyReadHeadroom,
                        holdShape,
                        readBeatMin,
                        readBeatMax,
                        readBeatCps);
            }

            private static void requirePositive(Duration value, String path) {
                Objects.requireNonNull(value, path + " must not be null");
                if (value.isNegative() || value.isZero()) {
                    throw new PolicyValidationException(path + " must be positive");
                }
            }

            private static void requireNonNegative(Duration value, String path) {
                Objects.requireNonNull(value, path + " must not be null");
                if (value.isNegative()) {
                    throw new PolicyValidationException(path + " must not be negative");
                }
            }

            private static void requireUnitInterval(double value, String path) {
                if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
                    throw new PolicyValidationException(path + " must be in [0.0, 1.0]");
                }
            }
        }

        /**
         * Unified lightweight semantic classifier configuration shared between cold-start urgency
         * classification ({@code LlmUrgencyClassifier}) and post-{@code send_message} pacing
         * classification ({@code TurnPacingClassifier}) (ADR 0005 §4).
         */
        public record SemanticClassifier(
                String model,
                Duration timeout,
                int maxTokens,
                boolean urgencyEnabled,
                boolean pacingEnabled,
                Duration pacingTimeout,
                LabelWeights dwellBoosts,
                LabelWeights patienceValues) {

            public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
            public static final int DEFAULT_MAX_TOKENS = 48;
            public static final Duration DEFAULT_PACING_TIMEOUT = Duration.ofSeconds(2);
            public static final LabelWeights DEFAULT_DWELL_BOOSTS = new LabelWeights(0.05, 0.30, 0.60);
            public static final LabelWeights DEFAULT_PATIENCE_VALUES = new LabelWeights(0.25, 0.65, 0.90);

            public SemanticClassifier {
                model = model == null ? "" : model.trim();
                Objects.requireNonNull(timeout, "defaults.semantic_classifier.timeout must not be null");
                if (timeout.isNegative() || timeout.isZero()) {
                    throw new PolicyValidationException("defaults.semantic_classifier.timeout must be positive");
                }
                if (maxTokens <= 0) {
                    throw new PolicyValidationException("defaults.semantic_classifier.max_tokens must be positive");
                }
                Objects.requireNonNull(pacingTimeout, "defaults.semantic_classifier.pacing_timeout must not be null");
                if (pacingTimeout.isNegative() || pacingTimeout.isZero()) {
                    throw new PolicyValidationException("defaults.semantic_classifier.pacing_timeout must be positive");
                }
                Objects.requireNonNull(dwellBoosts, "defaults.semantic_classifier.dwell_boosts must not be null");
                Objects.requireNonNull(patienceValues, "defaults.semantic_classifier.patience_values must not be null");
            }

            public static SemanticClassifier standard() {
                return new SemanticClassifier(
                        "",
                        DEFAULT_TIMEOUT,
                        DEFAULT_MAX_TOKENS,
                        false,
                        false,
                        DEFAULT_PACING_TIMEOUT,
                        DEFAULT_DWELL_BOOSTS,
                        DEFAULT_PATIENCE_VALUES);
            }

            public record LabelWeights(double low, double normal, double high) {
                public LabelWeights {
                    validateUnit(low, "low");
                    validateUnit(normal, "normal");
                    validateUnit(high, "high");
                }

                private static void validateUnit(double v, String field) {
                    if (!Double.isFinite(v) || v < 0.0 || v > 1.0) {
                        throw new PolicyValidationException(
                                "defaults.semantic_classifier label weight '" + field + "' must be in [0.0, 1.0]");
                    }
                }
            }
        }

        /**
         * Global async LLM Style Curator & Sticker/Emoji/Reaction Pragmatics configuration under
         * {@code defaults.style_curator} (ADR 0012 §3.2, ADR 0013 §3, ADR 0015 §3.1).
         * Empty {@code model} disables curation fail-closed; {@code "same"} inherits the contact's resolved primary model.
         */
        public record StyleCurator(
                String model,
                ReasoningEffort reasoningEffort,
                int maxCandidateSnippets,
                Duration maxPromptGap,
                int targetExcerpts,
                int refreshMinNewTurns,
                Duration refreshInterval,
                String instructions,
                int maxExchangeTurns,
                boolean pragmaticsEnabled,
                int maxStickersPerChat,
                int maxEmojisPerChat,
                int maxReactionsPerChat) {

            public static final ReasoningEffort DEFAULT_REASONING_EFFORT = ReasoningEffort.LOW;
            public static final int DEFAULT_MAX_CANDIDATE_SNIPPETS = 40;
            public static final Duration MIN_PROMPT_GAP = Duration.ofSeconds(60);
            public static final Duration MAX_PROMPT_GAP = Duration.ofHours(24);
            public static final Duration DEFAULT_MAX_PROMPT_GAP = Duration.ofMinutes(30);
            public static final int DEFAULT_TARGET_EXCERPTS = 8;
            public static final int DEFAULT_REFRESH_MIN_NEW_TURNS = 25;
            public static final Duration DEFAULT_REFRESH_INTERVAL = Duration.ofDays(14);
            public static final int DEFAULT_MAX_EXCHANGE_TURNS = 6;
            public static final boolean DEFAULT_PRAGMATICS_ENABLED = true;
            public static final int DEFAULT_MAX_STICKERS_PER_CHAT = 12;
            public static final int DEFAULT_MAX_EMOJIS_PER_CHAT = 8;
            public static final int DEFAULT_MAX_REACTIONS_PER_CHAT = 8;

            public StyleCurator {
                model = model == null ? "" : model.trim();
                Objects.requireNonNull(
                        reasoningEffort, "defaults.style_curator.reasoning_effort must not be null");
                if (maxCandidateSnippets < 1 || maxCandidateSnippets > 100) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_candidate_snippets must be in [1, 100]");
                }
                Objects.requireNonNull(
                        maxPromptGap, "defaults.style_curator.max_prompt_gap must not be null");
                if (maxPromptGap.compareTo(MIN_PROMPT_GAP) < 0 || maxPromptGap.compareTo(MAX_PROMPT_GAP) > 0) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_prompt_gap must be in [60s, 24h]");
                }
                if (targetExcerpts <= 0) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.target_excerpts must be positive");
                }
                if (refreshMinNewTurns < 0) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.refresh_min_new_turns must not be negative");
                }
                Objects.requireNonNull(
                        refreshInterval, "defaults.style_curator.refresh_interval must not be null");
                if (refreshInterval.isNegative()) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.refresh_interval must not be negative");
                }
                instructions = instructions == null ? "" : instructions.trim();
                // ADR 0013 §3 / Cadence Protocol v1.8: enforce multi-turn exchange depth & inline pragmatics caps.
                if (maxExchangeTurns < 1 || maxExchangeTurns > 12) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_exchange_turns must be in [1, 12]");
                }
                if (maxStickersPerChat < 1 || maxStickersPerChat > 30) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_stickers_per_chat must be in [1, 30]");
                }
                if (maxEmojisPerChat < 1 || maxEmojisPerChat > 20) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_emojis_per_chat must be in [1, 20]");
                }
                // ADR 0015 §3.1: enforce reaction pragmatics cap.
                if (maxReactionsPerChat < 1 || maxReactionsPerChat > 20) {
                    throw new PolicyValidationException(
                            "defaults.style_curator.max_reactions_per_chat must be in [1, 20]");
                }
            }

            public StyleCurator(
                    String model,
                    ReasoningEffort reasoningEffort,
                    int maxCandidateSnippets,
                    Duration maxPromptGap,
                    int targetExcerpts,
                    int refreshMinNewTurns,
                    Duration refreshInterval,
                    String instructions) {
                this(
                        model,
                        reasoningEffort,
                        maxCandidateSnippets,
                        maxPromptGap,
                        targetExcerpts,
                        refreshMinNewTurns,
                        refreshInterval,
                        instructions,
                        DEFAULT_MAX_EXCHANGE_TURNS,
                        DEFAULT_PRAGMATICS_ENABLED,
                        DEFAULT_MAX_STICKERS_PER_CHAT,
                        DEFAULT_MAX_EMOJIS_PER_CHAT,
                        DEFAULT_MAX_REACTIONS_PER_CHAT);
            }

            public StyleCurator(
                    String model,
                    ReasoningEffort reasoningEffort,
                    int maxCandidateSnippets,
                    Duration maxPromptGap,
                    int targetExcerpts,
                    int refreshMinNewTurns,
                    Duration refreshInterval,
                    String instructions,
                    int maxExchangeTurns,
                    boolean pragmaticsEnabled,
                    int maxStickersPerChat,
                    int maxEmojisPerChat) {
                this(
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
                        DEFAULT_MAX_REACTIONS_PER_CHAT);
            }

            public int maxPromptGapSec() {
                return (int) maxPromptGap.toSeconds();
            }

            public static StyleCurator standard() {
                return new StyleCurator(
                        "",
                        DEFAULT_REASONING_EFFORT,
                        DEFAULT_MAX_CANDIDATE_SNIPPETS,
                        DEFAULT_MAX_PROMPT_GAP,
                        DEFAULT_TARGET_EXCERPTS,
                        DEFAULT_REFRESH_MIN_NEW_TURNS,
                        DEFAULT_REFRESH_INTERVAL,
                        "",
                        DEFAULT_MAX_EXCHANGE_TURNS,
                        DEFAULT_PRAGMATICS_ENABLED,
                        DEFAULT_MAX_STICKERS_PER_CHAT,
                        DEFAULT_MAX_EMOJIS_PER_CHAT,
                        DEFAULT_MAX_REACTIONS_PER_CHAT);
            }
        }
    }

    public record PrimaryProfile(
            String name,
            int priority,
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
            boolean explicitAvailabilityWindows,
            boolean explicitAllowEmergencyQuietHoursBypass,
            EarlyReadMode earlyReadBeforeLlm,
            Integer styleSampleTurns,
            String sttModel,
            boolean sttExtractTone,
            String visionSummaryModel,
            int initialHistoryBudgetTokens,
            int dynamicContextBudgetTokens,
            double typingPatience,
            String description,
            FocusPatch focus,
            TakeoverCooldown.Patch takeoverCooldown) {

        public PrimaryProfile {
            allowedHonchoScopes = List.copyOf(allowedHonchoScopes);
            coldStartVoiceNotes = List.copyOf(coldStartVoiceNotes);
            instructions = instructions == null ? List.of() : List.copyOf(instructions);
            Objects.requireNonNull(earlyReadBeforeLlm, "early_read_before_llm must not be null");
            if (styleSampleTurns != null && styleSampleTurns <= 0) {
                throw new PolicyValidationException("style_sample_turns must be positive when specified");
            }
            if (sttModel == null || sttModel.isBlank()) {
                throw new PolicyValidationException("stt_model must not be blank");
            }
            sttModel = sttModel.trim();
            if (visionSummaryModel == null || visionSummaryModel.isBlank()) {
                throw new PolicyValidationException("vision_summary_model must not be blank");
            }
            visionSummaryModel = visionSummaryModel.trim();
            if (initialHistoryBudgetTokens < Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "initial_history_budget_tokens must be >= " + Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS);
            }
            if (dynamicContextBudgetTokens < Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "dynamic_context_budget_tokens must be >= " + Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS);
            }
            if (!Double.isFinite(typingPatience) || typingPatience < 0.0 || typingPatience > 1.0) {
                throw new PolicyValidationException("typing_patience must be in [0.0, 1.0]");
            }
            description = (description == null || description.isBlank()) ? null : description.trim();
            focus = focus == null ? FocusPatch.EMPTY : focus;
            takeoverCooldown = takeoverCooldown == null ? TakeoverCooldown.Patch.EMPTY : takeoverCooldown;
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                double typingPatience,
                String description,
                FocusPatch focus) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    earlyReadBeforeLlm,
                    styleSampleTurns,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    typingPatience,
                    description,
                    focus,
                    TakeoverCooldown.Patch.EMPTY);
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                double typingPatience,
                String description) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    earlyReadBeforeLlm,
                    styleSampleTurns,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    typingPatience,
                    description,
                    FocusPatch.EMPTY);
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens,
                double typingPatience) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    earlyReadBeforeLlm,
                    styleSampleTurns,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    typingPatience,
                    null);
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    earlyReadBeforeLlm,
                    styleSampleTurns,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    Defaults.DEFAULT_TYPING_PATIENCE);
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass,
                String sttModel,
                boolean sttExtractTone,
                String visionSummaryModel,
                int initialHistoryBudgetTokens,
                int dynamicContextBudgetTokens) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    EarlyReadMode.NEVER,
                    Defaults.DEFAULT_STYLE_SAMPLE_TURNS,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    Defaults.DEFAULT_TYPING_PATIENCE);
        }

        public PrimaryProfile(
                String name,
                int priority,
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
                boolean explicitAvailabilityWindows,
                boolean explicitAllowEmergencyQuietHoursBypass) {
            this(
                    name,
                    priority,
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
                    explicitAvailabilityWindows,
                    explicitAllowEmergencyQuietHoursBypass,
                    EarlyReadMode.NEVER,
                    Defaults.DEFAULT_STYLE_SAMPLE_TURNS,
                    Defaults.DEFAULT_STT_MODEL,
                    Defaults.DEFAULT_STT_EXTRACT_TONE,
                    Defaults.DEFAULT_VISION_SUMMARY_MODEL,
                    Defaults.DEFAULT_INITIAL_HISTORY_BUDGET_TOKENS,
                    Defaults.DEFAULT_DYNAMIC_CONTEXT_BUDGET_TOKENS,
                    Defaults.DEFAULT_TYPING_PATIENCE);
        }
    }

    public record ModifierOverlay(
            String name,
            int priority,
            PolicyPatch patch,
            String description) {

        public ModifierOverlay {
            description = (description == null || description.isBlank()) ? null : description.trim();
        }

        public ModifierOverlay(String name, int priority, PolicyPatch patch) {
            this(name, priority, patch, null);
        }
    }

    /**
     * Sparse 3-tier behavioral {@code focus.*} override patch covering the 7 relationship-dependent
     * fields promoted above {@code defaults.focus} (ADR 0008 §1).
     */
    public record FocusPatch(
            Duration halfLife,
            Double peerMessageBoost,
            Double pickupExponent,
            Duration warmMinDelay,
            Duration warmMaxDelay,
            Duration highFocusMeanHold,
            Duration lowFocusMeanHold) {

        public static final FocusPatch EMPTY = new FocusPatch(null, null, null, null, null, null, null);

        public FocusPatch {
            if (halfLife != null && (halfLife.isNegative() || halfLife.isZero())) {
                throw new PolicyValidationException("focus.half_life must be positive");
            }
            if (peerMessageBoost != null
                    && (!Double.isFinite(peerMessageBoost) || peerMessageBoost < 0.0 || peerMessageBoost > 1.0)) {
                throw new PolicyValidationException("focus.peer_message_boost must be in [0.0, 1.0]");
            }
            if (pickupExponent != null && (!Double.isFinite(pickupExponent) || pickupExponent <= 0.0)) {
                throw new PolicyValidationException("focus.pickup_exponent must be positive");
            }
            if (warmMinDelay != null && warmMinDelay.isNegative()) {
                throw new PolicyValidationException("focus.warm_min_delay must not be negative");
            }
            if (warmMaxDelay != null && warmMaxDelay.isNegative()) {
                throw new PolicyValidationException("focus.warm_max_delay must not be negative");
            }
            if (warmMinDelay != null && warmMaxDelay != null && warmMaxDelay.compareTo(warmMinDelay) < 0) {
                throw new PolicyValidationException("focus.warm_max_delay must be >= warm_min_delay");
            }
            if (highFocusMeanHold != null && (highFocusMeanHold.isNegative() || highFocusMeanHold.isZero())) {
                throw new PolicyValidationException("focus.high_focus_mean_hold must be positive");
            }
            if (lowFocusMeanHold != null && (lowFocusMeanHold.isNegative() || lowFocusMeanHold.isZero())) {
                throw new PolicyValidationException("focus.low_focus_mean_hold must be positive");
            }
            if (highFocusMeanHold != null
                    && lowFocusMeanHold != null
                    && highFocusMeanHold.compareTo(lowFocusMeanHold) < 0) {
                throw new PolicyValidationException("focus.high_focus_mean_hold must be >= low_focus_mean_hold");
            }
        }

        public boolean isEmpty() {
            return halfLife == null
                    && peerMessageBoost == null
                    && pickupExponent == null
                    && warmMinDelay == null
                    && warmMaxDelay == null
                    && highFocusMeanHold == null
                    && lowFocusMeanHold == null;
        }
    }

    public record PolicyPatch(
            PolicyMode mode,
            Boolean honchoSync,
            List<String> allowedHonchoScopes,
            String toolpack,
            String model,
            ReasoningEffort reasoningEffort,
            CacheTtl cacheTtl,
            Duration sessionIdleTtl,
            List<String> coldStartVoiceNotes,
            List<String> instructions,
            PickupCurve.Patch pickupCurve,
            MediaRules.Patch mediaRules,
            EarlyReadMode earlyReadBeforeLlm,
            Integer styleSampleTurns,
            String sttModel,
            Boolean sttExtractTone,
            String visionSummaryModel,
            Integer initialHistoryBudgetTokens,
            Integer dynamicContextBudgetTokens,
            Double typingPatience,
            FocusPatch focus,
            TakeoverCooldown.Patch takeoverCooldown) {

        public PolicyPatch {
            allowedHonchoScopes = allowedHonchoScopes != null ? List.copyOf(allowedHonchoScopes) : null;
            coldStartVoiceNotes = coldStartVoiceNotes != null ? List.copyOf(coldStartVoiceNotes) : null;
            instructions = instructions != null ? List.copyOf(instructions) : null;
            if (styleSampleTurns != null && styleSampleTurns <= 0) {
                throw new PolicyValidationException("style_sample_turns must be positive when specified");
            }
            if (sttModel != null && sttModel.isBlank()) {
                throw new PolicyValidationException("stt_model must not be blank when specified");
            }
            sttModel = sttModel == null ? null : sttModel.trim();
            if (visionSummaryModel != null && visionSummaryModel.isBlank()) {
                throw new PolicyValidationException("vision_summary_model must not be blank when specified");
            }
            visionSummaryModel = visionSummaryModel == null ? null : visionSummaryModel.trim();
            if (initialHistoryBudgetTokens != null
                    && initialHistoryBudgetTokens < Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "initial_history_budget_tokens must be >= "
                                + Defaults.MIN_INITIAL_HISTORY_BUDGET_TOKENS
                                + " when specified");
            }
            if (dynamicContextBudgetTokens != null
                    && dynamicContextBudgetTokens < Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS) {
                throw new PolicyValidationException(
                        "dynamic_context_budget_tokens must be >= "
                                + Defaults.MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS
                                + " when specified");
            }
            if (typingPatience != null
                    && (!Double.isFinite(typingPatience) || typingPatience < 0.0 || typingPatience > 1.0)) {
                throw new PolicyValidationException("typing_patience must be in [0.0, 1.0] when specified");
            }
            if (focus != null && focus.isEmpty()) {
                focus = null;
            }
            if (takeoverCooldown != null && takeoverCooldown.isEmpty()) {
                takeoverCooldown = null;
            }
        }

        public PolicyPatch(
                PolicyMode mode,
                Boolean honchoSync,
                List<String> allowedHonchoScopes,
                String toolpack,
                String model,
                ReasoningEffort reasoningEffort,
                CacheTtl cacheTtl,
                Duration sessionIdleTtl,
                List<String> coldStartVoiceNotes,
                List<String> instructions,
                PickupCurve.Patch pickupCurve,
                MediaRules.Patch mediaRules,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                Boolean sttExtractTone,
                String visionSummaryModel,
                Integer initialHistoryBudgetTokens,
                Integer dynamicContextBudgetTokens,
                Double typingPatience,
                FocusPatch focus) {
            this(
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
                    null);
        }

        public PolicyPatch(
                PolicyMode mode,
                Boolean honchoSync,
                List<String> allowedHonchoScopes,
                String toolpack,
                String model,
                ReasoningEffort reasoningEffort,
                CacheTtl cacheTtl,
                Duration sessionIdleTtl,
                List<String> coldStartVoiceNotes,
                List<String> instructions,
                PickupCurve.Patch pickupCurve,
                MediaRules.Patch mediaRules,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                Boolean sttExtractTone,
                String visionSummaryModel,
                Integer initialHistoryBudgetTokens,
                Integer dynamicContextBudgetTokens,
                Double typingPatience) {
            this(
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
                    null);
        }

        public PolicyPatch(
                PolicyMode mode,
                Boolean honchoSync,
                List<String> allowedHonchoScopes,
                String toolpack,
                String model,
                ReasoningEffort reasoningEffort,
                CacheTtl cacheTtl,
                Duration sessionIdleTtl,
                List<String> coldStartVoiceNotes,
                List<String> instructions,
                PickupCurve.Patch pickupCurve,
                MediaRules.Patch mediaRules,
                EarlyReadMode earlyReadBeforeLlm,
                Integer styleSampleTurns,
                String sttModel,
                Boolean sttExtractTone,
                String visionSummaryModel,
                Integer initialHistoryBudgetTokens,
                Integer dynamicContextBudgetTokens) {
            this(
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
                    null);
        }

        public PolicyPatch(
                PolicyMode mode,
                Boolean honchoSync,
                List<String> allowedHonchoScopes,
                String toolpack,
                String model,
                ReasoningEffort reasoningEffort,
                CacheTtl cacheTtl,
                Duration sessionIdleTtl,
                List<String> coldStartVoiceNotes,
                List<String> instructions,
                PickupCurve.Patch pickupCurve,
                MediaRules.Patch mediaRules,
                String sttModel,
                Boolean sttExtractTone,
                String visionSummaryModel,
                Integer initialHistoryBudgetTokens,
                Integer dynamicContextBudgetTokens) {
            this(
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
                    null,
                    null,
                    sttModel,
                    sttExtractTone,
                    visionSummaryModel,
                    initialHistoryBudgetTokens,
                    dynamicContextBudgetTokens,
                    null);
        }

        public PolicyPatch(
                PolicyMode mode,
                Boolean honchoSync,
                List<String> allowedHonchoScopes,
                String toolpack,
                String model,
                ReasoningEffort reasoningEffort,
                CacheTtl cacheTtl,
                Duration sessionIdleTtl,
                List<String> coldStartVoiceNotes,
                List<String> instructions,
                PickupCurve.Patch pickupCurve,
                MediaRules.Patch mediaRules) {
            this(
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
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }
    }
}
