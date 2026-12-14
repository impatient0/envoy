package com.impatient0.envoy.policy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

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
    public static final String STYLE_PROFILE_CURATOR = "curator";
    public static final String STYLE_PROFILE_OFF = "off";
    public static final String STYLE_PROFILE_LIBRARY_PREFIX = "library:";
    public static final Pattern STYLE_LIBRARY_SLUG_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    /**
     * Validates and normalizes a 3-tier {@code style_profile} selector ({@code curator}, {@code off},
     * or {@code library:<slug>} matching {@code ^[a-z0-9][a-z0-9_-]{0,63}$}; ADR 0017 §2).
     */
    public static String validateAndNormalizeStyleProfile(String raw, String path) {
        if (raw == null || raw.isBlank()) {
            throw new PolicyValidationException(
                    path + " must be 'curator', 'off', or 'library:<slug>'");
        }
        String trimmed = raw.trim();
        if (STYLE_PROFILE_CURATOR.equalsIgnoreCase(trimmed)) {
            return STYLE_PROFILE_CURATOR;
        }
        if (STYLE_PROFILE_OFF.equalsIgnoreCase(trimmed)) {
            return STYLE_PROFILE_OFF;
        }
        if (trimmed.startsWith(STYLE_PROFILE_LIBRARY_PREFIX)) {
            String slug = trimmed.substring(STYLE_PROFILE_LIBRARY_PREFIX.length());
            if (STYLE_LIBRARY_SLUG_PATTERN.matcher(slug).matches()) {
                return STYLE_PROFILE_LIBRARY_PREFIX + slug;
            }
            throw new PolicyValidationException(
                    path + " library slug '" + slug
                            + "' must match ^[a-z0-9][a-z0-9_-]{0,63}$");
        }
        throw new PolicyValidationException(
                path + " must be 'curator', 'off', or 'library:<slug>', got: '" + trimmed + "'");
    }

    /**
     * Extracts the library slug when {@code normalizedStyleProfile} starts with {@code library:},
     * otherwise returns {@code null}.
     */
    public static String extractStyleLibrarySlug(String normalizedStyleProfile) {
        if (normalizedStyleProfile != null
                && normalizedStyleProfile.startsWith(STYLE_PROFILE_LIBRARY_PREFIX)) {
            return normalizedStyleProfile.substring(STYLE_PROFILE_LIBRARY_PREFIX.length());
        }
        return null;
    }

    public PolicyCatalog {
        Objects.requireNonNull(defaults, "defaults must not be null");
        toolpacks = Map.copyOf(Objects.requireNonNull(toolpacks, "toolpacks must not be null"));
        primaryProfiles = Map.copyOf(Objects.requireNonNull(primaryProfiles, "primaryProfiles must not be null"));
        modifiers = Map.copyOf(Objects.requireNonNull(modifiers, "modifiers must not be null"));
        chatOverrides = Map.copyOf(Objects.requireNonNull(chatOverrides, "chatOverrides must not be null"));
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
            String styleProfile,
            StyleCurator styleCurator,
            int coldStartMultiturnOwnerTurns) {

        public static final int DEFAULT_STYLE_SAMPLE_TURNS = 8;
        public static final int MIN_INITIAL_HISTORY_BUDGET_TOKENS = 500;
        public static final int MIN_DYNAMIC_CONTEXT_BUDGET_TOKENS = 2_000;
        // ADR 0014 §6: bounded-tail cold-start synthetic multi-turn owner turns (0 disables splitting).
        public static final int MIN_COLD_START_MULTITURN_OWNER_TURNS = 0;
        public static final int MAX_COLD_START_MULTITURN_OWNER_TURNS = 50;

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
            styleProfile = validateAndNormalizeStyleProfile(styleProfile, "defaults.style_profile");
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
                    styleProfile,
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
                    styleProfile,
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
                    styleProfile,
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
                    styleProfile,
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
                    styleProfile,
                    styleCurator,
                    coldStartMultiturnOwnerTurns);
        }

        public Defaults withStyleProfile(String nextStyleProfile) {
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
                    nextStyleProfile,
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
                    styleProfile,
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
                    styleProfile,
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
                Duration minIngestionDelay,
                Duration maxIngestionDelay,
                double readingCharsPerSec,
                double mediaIngestionSpeed) {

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
                requireNonNegative(minIngestionDelay, "defaults.focus.min_ingestion_delay");
                requireNonNegative(maxIngestionDelay, "defaults.focus.max_ingestion_delay");
                if (maxIngestionDelay.compareTo(minIngestionDelay) < 0) {
                    throw new PolicyValidationException(
                            "defaults.focus.max_ingestion_delay must be >= min_ingestion_delay");
                }
                if (!Double.isFinite(readingCharsPerSec) || readingCharsPerSec <= 0.0) {
                    throw new PolicyValidationException("defaults.focus.reading_chars_per_sec must be positive");
                }
                if (!Double.isFinite(mediaIngestionSpeed) || mediaIngestionSpeed <= 0.0) {
                    throw new PolicyValidationException("defaults.focus.media_ingestion_speed must be positive");
                }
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
                        minIngestionDelay,
                        maxIngestionDelay,
                        readingCharsPerSec,
                        mediaIngestionSpeed);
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

            public static final Duration MIN_PROMPT_GAP = Duration.ofSeconds(60);
            public static final Duration MAX_PROMPT_GAP = Duration.ofHours(24);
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

            public int maxPromptGapSec() {
                return (int) maxPromptGap.toSeconds();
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
            Integer styleSampleTurns,
            String sttModel,
            boolean sttExtractTone,
            String visionSummaryModel,
            int initialHistoryBudgetTokens,
            int dynamicContextBudgetTokens,
            double typingPatience,
            String description,
            FocusPatch focus,
            TakeoverCooldown.Patch takeoverCooldown,
            String styleProfile,
            boolean explicitStyleProfile) {

        public PrimaryProfile {
            allowedHonchoScopes = List.copyOf(allowedHonchoScopes);
            coldStartVoiceNotes = List.copyOf(coldStartVoiceNotes);
            instructions = instructions == null ? List.of() : List.copyOf(instructions);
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
            styleProfile = validateAndNormalizeStyleProfile(
                    styleProfile, "primary_profiles." + name + ".style_profile");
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
            Integer styleSampleTurns,
            String sttModel,
            Boolean sttExtractTone,
            String visionSummaryModel,
            Integer initialHistoryBudgetTokens,
            Integer dynamicContextBudgetTokens,
            Double typingPatience,
            FocusPatch focus,
            TakeoverCooldown.Patch takeoverCooldown,
            String styleProfile) {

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
            styleProfile = styleProfile == null
                    ? null
                    : validateAndNormalizeStyleProfile(styleProfile, "style_profile");
        }
    }
}
