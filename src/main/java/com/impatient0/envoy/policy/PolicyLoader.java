package com.impatient0.envoy.policy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.core.io.Resource;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Loads and fail-fast validates {@code policies.yaml} using Jackson 3 {@link YAMLMapper} (ADR 0004 §1).
 */
public final class PolicyLoader {

    private final YAMLMapper yamlMapper;

    public PolicyLoader() {
        this.yamlMapper = YAMLMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    public PolicyCatalog load(Path path) {
        Objects.requireNonNull(path, "path must not be null");
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            throw new PolicyValidationException("Policy configuration file not found: " + path.toAbsolutePath());
        }
        try {
            return loadYaml(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new PolicyValidationException("Failed to read policy configuration file: " + path, e);
        }
    }

    public PolicyCatalog load(Resource resource) {
        Objects.requireNonNull(resource, "resource must not be null");
        if (!resource.exists()) {
            throw new PolicyValidationException("Policy configuration resource not found: " + resource);
        }
        try (InputStream in = resource.getInputStream()) {
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return loadYaml(yaml);
        } catch (IOException e) {
            throw new PolicyValidationException("Failed to read policy configuration resource: " + resource, e);
        }
    }

    public PolicyCatalog loadYaml(String yamlContent) {
        if (yamlContent == null || yamlContent.isBlank()) {
            throw new PolicyValidationException("Policy YAML content must not be blank");
        }
        PoliciesConfigYaml.Root root;
        try {
            root = yamlMapper.readValue(yamlContent, PoliciesConfigYaml.Root.class);
        } catch (JacksonException e) {
            throw new PolicyValidationException("Invalid policy YAML: " + e.getOriginalMessage(), e);
        }
        if (root == null) {
            throw new PolicyValidationException("Policy YAML parsed to null");
        }
        return validateAndBuild(root);
    }

    public ObjectNode parseYamlTree(String yamlContent) {
        if (yamlContent == null || yamlContent.isBlank()) {
            throw new PolicyValidationException("Policy YAML content must not be blank");
        }
        JsonNode node;
        try {
            node = yamlMapper.readTree(yamlContent);
        } catch (JacksonException e) {
            throw new PolicyValidationException("Invalid policy YAML: " + e.getOriginalMessage(), e);
        }
        if (node == null || node.isNull()) {
            throw new PolicyValidationException("Policy YAML parsed to null");
        }
        if (!(node instanceof ObjectNode objectNode)) {
            throw new PolicyValidationException("Policy YAML root must be an object");
        }
        return objectNode;
    }

    public PolicyCatalog loadTree(JsonNode rootNode) {
        if (rootNode == null || rootNode.isNull()) {
            throw new PolicyValidationException("Policy YAML parsed to null");
        }
        PoliciesConfigYaml.Root root;
        try {
            root = yamlMapper.treeToValue(rootNode, PoliciesConfigYaml.Root.class);
        } catch (JacksonException e) {
            throw new PolicyValidationException("Invalid policy YAML: " + e.getOriginalMessage(), e);
        }
        if (root == null) {
            throw new PolicyValidationException("Policy YAML parsed to null");
        }
        return validateAndBuild(root);
    }

    YAMLMapper yamlMapper() {
        return yamlMapper;
    }

    private PolicyCatalog validateAndBuild(PoliciesConfigYaml.Root root) {
        PolicyCatalog.Defaults defaults = buildDefaults(root);

        Map<String, List<String>> toolpacks = buildToolpacks(root.toolpacks());

        if (root.primaryProfiles() == null || root.primaryProfiles().isEmpty()) {
            throw new PolicyValidationException("primary_profiles must be defined and non-empty");
        }

        Map<String, PolicyCatalog.PrimaryProfile> primaryProfiles = new LinkedHashMap<>();
        for (Map.Entry<String, PoliciesConfigYaml.PrimaryProfileYaml> entry : root.primaryProfiles().entrySet()) {
            String name = requireNonBlankKey(entry.getKey(), "primary_profiles");
            PoliciesConfigYaml.PrimaryProfileYaml raw = requireNonNullValue(
                    entry.getValue(), "primary_profiles." + name);
            primaryProfiles.put(name, buildPrimaryProfile(name, raw, toolpacks, defaults));
        }

        validateUntaggedFailClosed(primaryProfiles.get(PolicyCatalog.UNTAGGED_PROFILE), defaults);

        Map<String, PolicyCatalog.ModifierOverlay> modifiers = new LinkedHashMap<>();
        if (root.modifiers() != null) {
            for (Map.Entry<String, PoliciesConfigYaml.ModifierYaml> entry : root.modifiers().entrySet()) {
                String name = requireNonBlankKey(entry.getKey(), "modifiers");
                if (primaryProfiles.containsKey(name)) {
                    throw new PolicyValidationException(
                            "Tag '" + name + "' cannot be defined in both primary_profiles and modifiers");
                }
                PoliciesConfigYaml.ModifierYaml raw = requireNonNullValue(entry.getValue(), "modifiers." + name);
                modifiers.put(name, buildModifier(name, raw, toolpacks, defaults));
            }
        }

        Map<Long, PolicyCatalog.PolicyPatch> chatOverrides = new LinkedHashMap<>();
        if (root.chatOverrides() != null) {
            for (Map.Entry<Long, PoliciesConfigYaml.PolicyPatchYaml> entry : root.chatOverrides().entrySet()) {
                Long chatId = entry.getKey();
                if (chatId == null) {
                    throw new PolicyValidationException("chat_overrides key must not be null");
                }
                PoliciesConfigYaml.PolicyPatchYaml raw = requireNonNullValue(
                        entry.getValue(), "chat_overrides." + chatId);
                PolicyCatalog.PolicyPatch patch = buildPatch(
                        "chat_overrides." + chatId, raw, toolpacks, defaults);
                if (patch.focus() != null) {
                    validateChatFocusBounds(chatId, patch.focus(), defaults, primaryProfiles, modifiers);
                }
                chatOverrides.put(chatId, patch);
            }
        }

        return new PolicyCatalog(defaults, toolpacks, primaryProfiles, modifiers, chatOverrides);
    }

    private PolicyCatalog.Defaults buildDefaults(PoliciesConfigYaml.Root root) {
        // ADR 0004 §1, AGENTS.md: Policy defaults live strictly in YAML; fail closed when omitted.
        PoliciesConfigYaml.DefaultsYaml raw = requireNonNullField(root.defaults(), "defaults");
        List<AvailabilityWindow> availabilityWindows = AvailabilityWindow.parseList(
                requireNonNullField(raw.availabilityWindows(), "defaults.availability_windows"),
                "defaults.availability_windows");
        boolean allowEmergencyBypass = requireNonNullField(
                raw.allowEmergencyQuietHoursBypass(), "defaults.allow_emergency_quiet_hours_bypass");
        Duration availabilityJitter = DurationParser.parseNonNegative(
                raw.availabilityJitter(), "defaults.availability_jitter");

        PolicyCatalog.Defaults.BurstSettle burstSettle = buildBurstSettle(
                requireNonNullField(raw.burstSettle(), "defaults.burst_settle"));
        PolicyCatalog.Defaults.Focus focus = buildFocus(
                requireNonNullField(raw.focus(), "defaults.focus"));
        TakeoverCooldown takeoverCooldown = buildTakeoverCooldown(
                requireNonNullField(raw.takeoverCooldown(), "defaults.takeover_cooldown"));

        Duration urgentMinDelay = DurationParser.parseNonNegative(
                raw.urgentMinDelay(), "defaults.urgent_min_delay");
        Duration urgentMaxDelay = DurationParser.parseNonNegative(
                raw.urgentMaxDelay(), "defaults.urgent_max_delay");
        Duration emergencyMinDelay = DurationParser.parseNonNegative(
                raw.emergencyMinDelay(), "defaults.emergency_min_delay");
        Duration emergencyMaxDelay = DurationParser.parseNonNegative(
                raw.emergencyMaxDelay(), "defaults.emergency_max_delay");

        PolicyCatalog.Defaults.SemanticClassifier semanticClassifier = buildSemanticClassifier(
                requireNonNullField(raw.semanticClassifier(), "defaults.semantic_classifier"));
        String styleProfile = raw.styleProfile() == null
                ? PolicyCatalog.STYLE_PROFILE_CURATOR
                : PolicyCatalog.validateAndNormalizeStyleProfile(raw.styleProfile(), "defaults.style_profile");
        PolicyCatalog.Defaults.StyleCurator styleCurator = buildStyleCurator(
                requireNonNullField(raw.styleCurator(), "defaults.style_curator"));

        Duration recentInChatWindow = DurationParser.parseNonNegative(
                raw.recentInChatWindow(), "defaults.recent_in_chat_window");
        int styleSampleTurns = requireNonNullField(raw.styleSampleTurns(), "defaults.style_sample_turns");

        String sttModel = requireNonBlankText(raw.sttModel(), "defaults.stt_model");
        boolean sttExtractTone = requireNonNullField(raw.sttExtractTone(), "defaults.stt_extract_tone");
        String visionSummaryModel = requireNonBlankText(
                raw.visionSummaryModel(), "defaults.vision_summary_model");
        int initialHistoryBudgetTokens = requireNonNullField(
                raw.initialHistoryBudgetTokens(), "defaults.initial_history_budget_tokens");
        int dynamicContextBudgetTokens = requireNonNullField(
                raw.dynamicContextBudgetTokens(), "defaults.dynamic_context_budget_tokens");
        int coldStartMultiturnOwnerTurns = requireNonNullField(
                raw.coldStartMultiturnOwnerTurns(), "defaults.cold_start_multiturn_owner_turns");
        boolean allowUntaggedActiveMode = requireNonNullField(
                raw.allowUntaggedActiveMode(), "defaults.allow_untagged_active_mode");
        double typingPatience = validateTypingPatience(
                requireNonNullField(raw.typingPatience(), "defaults.typing_patience"),
                "defaults.typing_patience");

        return new PolicyCatalog.Defaults(
                availabilityWindows,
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

    private static TakeoverCooldown buildTakeoverCooldown(PoliciesConfigYaml.TakeoverCooldownYaml raw) {
        Duration outgoingMessage = DurationParser.parseNonNegative(
                raw.outgoingMessage(), "defaults.takeover_cooldown.outgoing_message");
        Duration readReceipt = DurationParser.parseNonNegative(
                raw.readReceipt(), "defaults.takeover_cooldown.read_receipt");
        Duration draft = DurationParser.parseNonNegative(raw.draft(), "defaults.takeover_cooldown.draft");
        return new TakeoverCooldown(outgoingMessage, readReceipt, draft);
    }

    private static PolicyCatalog.Defaults.BurstSettle buildBurstSettle(PoliciesConfigYaml.BurstSettleYaml bs) {
        Duration baseMin = DurationParser.parseNonNegative(bs.baseMin(), "defaults.burst_settle.base_min");
        Duration baseMax = DurationParser.parseNonNegative(bs.baseMax(), "defaults.burst_settle.base_max");
        Duration typingExtend = DurationParser.parseNonNegative(
                bs.typingExtend(), "defaults.burst_settle.typing_extend");
        Duration maxWait = DurationParser.parseNonNegative(bs.maxWait(), "defaults.burst_settle.max_wait");
        Duration mediaGrace = DurationParser.parseNonNegative(bs.mediaGrace(), "defaults.burst_settle.media_grace");
        return new PolicyCatalog.Defaults.BurstSettle(baseMin, baseMax, typingExtend, maxWait, mediaGrace);
    }

    private static PolicyCatalog.Defaults.Focus buildFocus(PoliciesConfigYaml.FocusYaml f) {
        return new PolicyCatalog.Defaults.Focus(
                DurationParser.parsePositive(f.halfLife(), "defaults.focus.half_life"),
                requireNonNullField(f.peerMessageBoost(), "defaults.focus.peer_message_boost"),
                requireNonNullField(f.ackBoost(), "defaults.focus.ack_boost"),
                requireNonNullField(f.inChatReconcileFocus(), "defaults.focus.in_chat_reconcile_focus"),
                requireNonNullField(f.pickupExponent(), "defaults.focus.pickup_exponent"),
                DurationParser.parseNonNegative(f.warmMinDelay(), "defaults.focus.warm_min_delay"),
                DurationParser.parseNonNegative(f.warmMaxDelay(), "defaults.focus.warm_max_delay"),
                DurationParser.parsePositive(f.highFocusMeanHold(), "defaults.focus.high_focus_mean_hold"),
                DurationParser.parsePositive(f.lowFocusMeanHold(), "defaults.focus.low_focus_mean_hold"),
                DurationParser.parseNonNegative(f.maxHold(), "defaults.focus.max_hold"),
                DurationParser.parsePositive(f.lowFocusMeanOffline(), "defaults.focus.low_focus_mean_offline"),
                DurationParser.parsePositive(f.highFocusMeanOffline(), "defaults.focus.high_focus_mean_offline"),
                DurationParser.parseNonNegative(f.minOffline(), "defaults.focus.min_offline"),
                DurationParser.parseNonNegative(f.maxOffline(), "defaults.focus.max_offline"),
                DurationParser.parseNonNegative(f.earlyReadHeadroom(), "defaults.focus.early_read_headroom"),
                requireNonNullField(f.holdShape(), "defaults.focus.hold_shape"),
                DurationParser.parseNonNegative(f.readBeatMin(), "defaults.focus.read_beat_min"),
                DurationParser.parseNonNegative(f.readBeatMax(), "defaults.focus.read_beat_max"),
                requireNonNullField(f.readBeatCps(), "defaults.focus.read_beat_cps"));
    }

    private static PolicyCatalog.Defaults.SemanticClassifier buildSemanticClassifier(
            PoliciesConfigYaml.SemanticClassifierYaml sc) {
        String model = sc.model() != null ? sc.model().trim() : "";
        Duration timeout = DurationParser.parsePositive(sc.timeout(), "defaults.semantic_classifier.timeout");
        int maxTokens = requireNonNullField(sc.maxTokens(), "defaults.semantic_classifier.max_tokens");
        boolean urgencyEnabled = requireNonNullField(
                sc.urgencyEnabled(), "defaults.semantic_classifier.urgency_enabled");
        boolean pacingEnabled = requireNonNullField(
                sc.pacingEnabled(), "defaults.semantic_classifier.pacing_enabled");
        Duration pacingTimeout = DurationParser.parsePositive(
                sc.pacingTimeout(), "defaults.semantic_classifier.pacing_timeout");
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights dwellBoosts = buildLabelWeights(
                requireNonNullField(sc.dwellBoosts(), "defaults.semantic_classifier.dwell_boosts"),
                "defaults.semantic_classifier.dwell_boosts");
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights patienceValues = buildLabelWeights(
                requireNonNullField(sc.patienceValues(), "defaults.semantic_classifier.patience_values"),
                "defaults.semantic_classifier.patience_values");
        return new PolicyCatalog.Defaults.SemanticClassifier(
                model,
                timeout,
                maxTokens,
                urgencyEnabled,
                pacingEnabled,
                pacingTimeout,
                dwellBoosts,
                patienceValues);
    }

    private static PolicyCatalog.Defaults.SemanticClassifier.LabelWeights buildLabelWeights(
            PoliciesConfigYaml.LabelWeightsYaml raw, String prefix) {
        return new PolicyCatalog.Defaults.SemanticClassifier.LabelWeights(
                requireNonNullField(raw.low(), prefix + ".low"),
                requireNonNullField(raw.normal(), prefix + ".normal"),
                requireNonNullField(raw.high(), prefix + ".high"));
    }

    private static PolicyCatalog.Defaults.StyleCurator buildStyleCurator(
            PoliciesConfigYaml.StyleCuratorYaml sc) {
        String model = sc.model() != null ? sc.model().trim() : "";
        ReasoningEffort reasoningEffort = requireNonNullField(
                sc.reasoningEffort(), "defaults.style_curator.reasoning_effort");
        int maxCandidateSnippets = requireNonNullField(
                sc.maxCandidateSnippets(), "defaults.style_curator.max_candidate_snippets");
        Duration maxPromptGap = DurationParser.parsePositive(
                sc.maxPromptGap(), "defaults.style_curator.max_prompt_gap");
        int targetExcerpts = requireNonNullField(
                sc.targetExcerpts(), "defaults.style_curator.target_excerpts");
        int refreshMinNewTurns = requireNonNullField(
                sc.refreshMinNewTurns(), "defaults.style_curator.refresh_min_new_turns");
        Duration refreshInterval = DurationParser.parseNonNegative(
                sc.refreshInterval(), "defaults.style_curator.refresh_interval");
        String instructions = sc.instructions() == null ? "" : sc.instructions().trim();
        int maxExchangeTurns = requireNonNullField(
                sc.maxExchangeTurns(), "defaults.style_curator.max_exchange_turns");
        boolean pragmaticsEnabled = requireNonNullField(
                sc.pragmaticsEnabled(), "defaults.style_curator.pragmatics_enabled");
        int maxStickersPerChat = requireNonNullField(
                sc.maxStickersPerChat(), "defaults.style_curator.max_stickers_per_chat");
        int maxEmojisPerChat = requireNonNullField(
                sc.maxEmojisPerChat(), "defaults.style_curator.max_emojis_per_chat");
        int maxReactionsPerChat = requireNonNullField(
                sc.maxReactionsPerChat(), "defaults.style_curator.max_reactions_per_chat");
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

    private Map<String, List<String>> buildToolpacks(Map<String, PoliciesConfigYaml.ToolpackYaml> rawToolpacks) {
        if (rawToolpacks == null || rawToolpacks.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, PoliciesConfigYaml.ToolpackYaml> entry : rawToolpacks.entrySet()) {
            String name = requireNonBlankKey(entry.getKey(), "toolpacks");
            PoliciesConfigYaml.ToolpackYaml yaml = requireNonNullValue(entry.getValue(), "toolpacks." + name);
            List<String> tools = yaml.tools() == null
                    ? List.of()
                    : normalizeStringList(yaml.tools(), "toolpacks." + name + ".tools");
            result.put(name, tools);
        }
        return result;
    }

    private PolicyCatalog.PrimaryProfile buildPrimaryProfile(
            String name,
            PoliciesConfigYaml.PrimaryProfileYaml raw,
            Map<String, List<String>> toolpacks,
            PolicyCatalog.Defaults defaults) {
        String prefix = "primary_profiles." + name;
        int priority = requireNonNegativePriority(raw.priority(), prefix + ".priority");
        PolicyMode mode = requireNonNullField(raw.mode(), prefix + ".mode");
        // ADR 0004 §1, ADR 0006 §3: Fail closed on untagged mode before validating model when opt-in is disabled.
        if (PolicyCatalog.UNTAGGED_PROFILE.equals(name)
                && !defaults.allowUntaggedActiveMode()
                && mode != PolicyMode.IGNORE) {
            throw new PolicyValidationException(
                    "Mandatory primary profile 'untagged' must keep mode: ignore, got: " + mode);
        }
        boolean honchoSync = requireNonNullField(raw.honchoSync(), prefix + ".honcho_sync");
        List<String> scopes = raw.allowedHonchoScopes() == null
                ? List.of()
                : normalizeStringList(raw.allowedHonchoScopes(), prefix + ".allowed_honcho_scopes");
        String toolpack = validateOptionalToolpack(raw.toolpack(), prefix + ".toolpack", toolpacks);
        String model = validateModel(raw.model(), mode, prefix + ".model");
        ReasoningEffort effort = requireNonNullField(raw.reasoningEffort(), prefix + ".reasoning_effort");
        CacheTtl cacheTtl = requireNonNullField(raw.cacheTtl(), prefix + ".cache_ttl");
        Duration sessionIdleTtl = mode == PolicyMode.IGNORE
                ? DurationParser.parseNonNegative(raw.sessionIdleTtl(), prefix + ".session_idle_ttl")
                : DurationParser.parsePositive(raw.sessionIdleTtl(), prefix + ".session_idle_ttl");
        List<String> voiceNotes = raw.coldStartVoiceNotes() == null
                ? List.of()
                : normalizeStringList(raw.coldStartVoiceNotes(), prefix + ".cold_start_voice_notes");
        List<String> instructions = raw.instructions() == null
                ? List.of()
                : normalizeStringList(raw.instructions(), prefix + ".instructions");
        PoliciesConfigYaml.PickupCurveYaml rawPickup = requireNonNullField(
                raw.pickupCurve(), prefix + ".pickup_curve");
        PickupCurve pickupCurve = buildPickupCurve(
                rawPickup,
                prefix + ".pickup_curve",
                defaults.availabilityWindows(),
                defaults.allowEmergencyQuietHoursBypass());
        MediaRules mediaRules = buildMediaRules(
                requireNonNullField(raw.mediaRules(), prefix + ".media_rules"),
                prefix + ".media_rules");
        EarlyReadMode earlyReadBeforeLlm = raw.earlyReadBeforeLlm() == null
                ? EarlyReadMode.NEVER
                : raw.earlyReadBeforeLlm();
        Integer styleSampleTurns = raw.styleSampleTurns() == null
                ? defaults.styleSampleTurns()
                : raw.styleSampleTurns();
        String sttModel = raw.sttModel() == null
                ? defaults.sttModel()
                : requireNonBlankText(raw.sttModel(), prefix + ".stt_model");
        boolean sttExtractTone = raw.sttExtractTone() == null
                ? defaults.sttExtractTone()
                : raw.sttExtractTone();
        String visionSummaryModel = raw.visionSummaryModel() == null
                ? defaults.visionSummaryModel()
                : requireNonBlankText(raw.visionSummaryModel(), prefix + ".vision_summary_model");
        int initialHistoryBudgetTokens = raw.initialHistoryBudgetTokens() == null
                ? defaults.initialHistoryBudgetTokens()
                : raw.initialHistoryBudgetTokens();
        int dynamicContextBudgetTokens = raw.dynamicContextBudgetTokens() == null
                ? defaults.dynamicContextBudgetTokens()
                : raw.dynamicContextBudgetTokens();
        double typingPatience = raw.typingPatience() == null
                ? defaults.typingPatience()
                : validateTypingPatience(raw.typingPatience(), prefix + ".typing_patience");
        PolicyCatalog.FocusPatch focusPatch = buildFocusPatch(raw.focus(), prefix + ".focus", defaults.focus());
        if (focusPatch != null) {
            defaults.focus().applyPatch(focusPatch);
        }
        TakeoverCooldown.Patch takeoverCooldownPatch =
                buildTakeoverCooldownPatch(raw.takeoverCooldown(), prefix + ".takeover_cooldown");
        boolean explicitStyleProfile = raw.styleProfile() != null;
        String styleProfile = explicitStyleProfile
                ? PolicyCatalog.validateAndNormalizeStyleProfile(raw.styleProfile(), prefix + ".style_profile")
                : defaults.styleProfile();

        return new PolicyCatalog.PrimaryProfile(
                name,
                priority,
                mode,
                honchoSync,
                scopes,
                toolpack,
                model,
                effort,
                cacheTtl,
                sessionIdleTtl,
                voiceNotes,
                instructions,
                pickupCurve,
                mediaRules,
                rawPickup.availabilityWindows() != null,
                rawPickup.allowEmergencyQuietHoursBypass() != null,
                earlyReadBeforeLlm,
                styleSampleTurns,
                sttModel,
                sttExtractTone,
                visionSummaryModel,
                initialHistoryBudgetTokens,
                dynamicContextBudgetTokens,
                typingPatience,
                raw.description(),
                focusPatch,
                takeoverCooldownPatch,
                styleProfile,
                explicitStyleProfile);
    }

    private void validateUntaggedFailClosed(
            PolicyCatalog.PrimaryProfile untagged, PolicyCatalog.Defaults defaults) {
        // ADR 0004 §1, ADR 0006 §3: untagged fallback stays fail-closed unless defaults.allow_untagged_active_mode=true.
        if (untagged == null) {
            throw new PolicyValidationException("Mandatory primary profile 'untagged' is missing");
        }
        if (!defaults.allowUntaggedActiveMode()) {
            if (untagged.mode() != PolicyMode.IGNORE) {
                throw new PolicyValidationException(
                        "Mandatory primary profile 'untagged' must keep mode: ignore, got: " + untagged.mode());
            }
            if (untagged.honchoSync()) {
                throw new PolicyValidationException(
                        "Mandatory primary profile 'untagged' must keep honcho_sync: false");
            }
            if (!untagged.allowedHonchoScopes().isEmpty()) {
                throw new PolicyValidationException(
                        "Mandatory primary profile 'untagged' must keep allowed_honcho_scopes empty");
            }
            return;
        }
        if (untagged.mode() != PolicyMode.IGNORE) {
            if (untagged.model() == null
                    || untagged.model().isBlank()
                    || "none".equalsIgnoreCase(untagged.model().trim())) {
                throw new PolicyValidationException(
                        "Mandatory primary profile 'untagged' requires a non-'none' model when mode is "
                                + untagged.mode().yamlValue());
            }
            if ((untagged.mode() == PolicyMode.SHADOW_DRAFT || untagged.mode() == PolicyMode.AUTONOMOUS)
                    && (untagged.toolpack() == null
                            || untagged.toolpack().isBlank()
                            || "none".equalsIgnoreCase(untagged.toolpack().trim()))) {
                throw new PolicyValidationException(
                        "Mandatory primary profile 'untagged' requires a non-'none' toolpack when mode is "
                                + untagged.mode().yamlValue());
            }
        }
    }

    private PolicyCatalog.ModifierOverlay buildModifier(
            String name,
            PoliciesConfigYaml.ModifierYaml raw,
            Map<String, List<String>> toolpacks,
            PolicyCatalog.Defaults defaults) {
        String prefix = "modifiers." + name;
        int priority = requireNonNegativePriority(raw.priority(), prefix + ".priority");
        PolicyCatalog.PolicyPatch patch = buildPatch(
                prefix,
                new PoliciesConfigYaml.PolicyPatchYaml(
                        raw.mode(),
                        raw.honchoSync(),
                        raw.allowedHonchoScopes(),
                        raw.toolpack(),
                        raw.model(),
                        raw.reasoningEffort(),
                        raw.cacheTtl(),
                        raw.sessionIdleTtl(),
                        raw.coldStartVoiceNotes(),
                        raw.instructions(),
                        raw.pickupCurve(),
                        raw.mediaRules(),
                        raw.earlyReadBeforeLlm(),
                        raw.styleSampleTurns(),
                        raw.sttModel(),
                        raw.sttExtractTone(),
                        raw.visionSummaryModel(),
                        raw.initialHistoryBudgetTokens(),
                        raw.dynamicContextBudgetTokens(),
                        raw.typingPatience(),
                        raw.focus(),
                        raw.takeoverCooldown(),
                        raw.styleProfile()),
                toolpacks,
                defaults);
        if (patch.focus() != null) {
            defaults.focus().applyPatch(patch.focus());
        }
        return new PolicyCatalog.ModifierOverlay(name, priority, patch, raw.description());
    }

    private PolicyCatalog.PolicyPatch buildPatch(
            String prefix,
            PoliciesConfigYaml.PolicyPatchYaml raw,
            Map<String, List<String>> toolpacks,
            PolicyCatalog.Defaults defaults) {
        List<String> scopes = raw.allowedHonchoScopes() == null
                ? null
                : normalizeStringList(raw.allowedHonchoScopes(), prefix + ".allowed_honcho_scopes");
        String toolpack = validateOptionalToolpack(raw.toolpack(), prefix + ".toolpack", toolpacks);
        String model = null;
        if (raw.model() != null) {
            if (raw.model().isBlank()) {
                throw new PolicyValidationException(prefix + ".model must not be blank when specified");
            }
            model = raw.model().trim();
        }
        Duration sessionIdleTtl = raw.sessionIdleTtl() == null
                ? null
                : (raw.mode() == PolicyMode.IGNORE
                        ? DurationParser.parseNonNegative(raw.sessionIdleTtl(), prefix + ".session_idle_ttl")
                        : DurationParser.parsePositive(raw.sessionIdleTtl(), prefix + ".session_idle_ttl"));
        List<String> voiceNotes = raw.coldStartVoiceNotes() == null
                ? null
                : normalizeStringList(raw.coldStartVoiceNotes(), prefix + ".cold_start_voice_notes");
        List<String> instructions = raw.instructions() == null
                ? null
                : normalizeStringList(raw.instructions(), prefix + ".instructions");
        PickupCurve.Patch pickupPatch = raw.pickupCurve() == null
                ? null
                : buildPickupCurvePatch(raw.pickupCurve(), prefix + ".pickup_curve");
        MediaRules.Patch mediaPatch = raw.mediaRules() == null
                ? null
                : buildMediaRulesPatch(raw.mediaRules(), prefix + ".media_rules");
        String sttModel = raw.sttModel() == null
                ? null
                : requireNonBlankText(raw.sttModel(), prefix + ".stt_model");
        String visionSummaryModel = raw.visionSummaryModel() == null
                ? null
                : requireNonBlankText(raw.visionSummaryModel(), prefix + ".vision_summary_model");
        Double typingPatience = raw.typingPatience() == null
                ? null
                : validateTypingPatience(raw.typingPatience(), prefix + ".typing_patience");
        PolicyCatalog.FocusPatch focusPatch = buildFocusPatch(raw.focus(), prefix + ".focus", defaults.focus());
        TakeoverCooldown.Patch takeoverCooldownPatch =
                buildTakeoverCooldownPatch(raw.takeoverCooldown(), prefix + ".takeover_cooldown");
        String styleProfile = raw.styleProfile() == null
                ? null
                : PolicyCatalog.validateAndNormalizeStyleProfile(raw.styleProfile(), prefix + ".style_profile");

        return new PolicyCatalog.PolicyPatch(
                raw.mode(),
                raw.honchoSync(),
                scopes,
                toolpack,
                model,
                raw.reasoningEffort(),
                raw.cacheTtl(),
                sessionIdleTtl,
                voiceNotes,
                instructions,
                pickupPatch,
                mediaPatch,
                raw.earlyReadBeforeLlm(),
                raw.styleSampleTurns(),
                sttModel,
                raw.sttExtractTone(),
                visionSummaryModel,
                raw.initialHistoryBudgetTokens(),
                raw.dynamicContextBudgetTokens(),
                typingPatience,
                focusPatch,
                takeoverCooldownPatch,
                styleProfile);
    }

    private static TakeoverCooldown.Patch buildTakeoverCooldownPatch(
            PoliciesConfigYaml.TakeoverCooldownYaml raw, String prefix) {
        if (raw == null) {
            return null;
        }
        Duration outgoingMessage = raw.outgoingMessage() != null
                ? DurationParser.parseNonNegative(raw.outgoingMessage(), prefix + ".outgoing_message")
                : null;
        Duration readReceipt = raw.readReceipt() != null
                ? DurationParser.parseNonNegative(raw.readReceipt(), prefix + ".read_receipt")
                : null;
        Duration draft = raw.draft() != null
                ? DurationParser.parseNonNegative(raw.draft(), prefix + ".draft")
                : null;
        return new TakeoverCooldown.Patch(outgoingMessage, readReceipt, draft);
    }

    private static PolicyCatalog.FocusPatch buildFocusPatch(
            PoliciesConfigYaml.FocusPatchYaml raw, String prefix, PolicyCatalog.Defaults.Focus defaultsFocus) {
        if (raw == null) {
            return null;
        }
        Duration halfLife = raw.halfLife() != null
                ? DurationParser.parsePositive(raw.halfLife(), prefix + ".half_life")
                : null;
        Double peerMessageBoost = raw.peerMessageBoost();
        if (peerMessageBoost != null
                && (!Double.isFinite(peerMessageBoost) || peerMessageBoost < 0.0 || peerMessageBoost > 1.0)) {
            throw new PolicyValidationException(prefix + ".peer_message_boost must be in [0.0, 1.0]");
        }
        Double pickupExponent = raw.pickupExponent();
        if (pickupExponent != null && (!Double.isFinite(pickupExponent) || pickupExponent <= 0.0)) {
            throw new PolicyValidationException(prefix + ".pickup_exponent must be positive");
        }
        Duration warmMinDelay = raw.warmMinDelay() != null
                ? DurationParser.parseNonNegative(raw.warmMinDelay(), prefix + ".warm_min_delay")
                : null;
        Duration warmMaxDelay = raw.warmMaxDelay() != null
                ? DurationParser.parseNonNegative(raw.warmMaxDelay(), prefix + ".warm_max_delay")
                : null;
        Duration highFocusMeanHold = raw.highFocusMeanHold() != null
                ? DurationParser.parsePositive(raw.highFocusMeanHold(), prefix + ".high_focus_mean_hold")
                : null;
        Duration lowFocusMeanHold = raw.lowFocusMeanHold() != null
                ? DurationParser.parsePositive(raw.lowFocusMeanHold(), prefix + ".low_focus_mean_hold")
                : null;
        // ADR 0008 §1: Enforce global max_hold ceiling across all tiers.
        if (highFocusMeanHold != null && highFocusMeanHold.compareTo(defaultsFocus.maxHold()) > 0) {
            throw new PolicyValidationException(
                    prefix + ".high_focus_mean_hold must be <= defaults.focus.max_hold");
        }
        return new PolicyCatalog.FocusPatch(
                halfLife,
                peerMessageBoost,
                pickupExponent,
                warmMinDelay,
                warmMaxDelay,
                highFocusMeanHold,
                lowFocusMeanHold);
    }

    private static void validateChatFocusBounds(
            long chatId,
            PolicyCatalog.FocusPatch chatFocus,
            PolicyCatalog.Defaults defaults,
            Map<String, PolicyCatalog.PrimaryProfile> primaryProfiles,
            Map<String, PolicyCatalog.ModifierOverlay> modifiers) {
        if (chatFocus == null || chatFocus.isEmpty()) {
            return;
        }
        PolicyCatalog.Defaults.Focus df = defaults.focus();
        Duration minWarmMin = df.warmMinDelay();
        Duration maxWarmMax = df.warmMaxDelay();
        Duration minLowHold = df.lowFocusMeanHold();
        Duration maxHighHold = df.highFocusMeanHold();
        for (PolicyCatalog.PrimaryProfile profile : primaryProfiles.values()) {
            PolicyCatalog.FocusPatch p = profile.focus();
            if (p != null) {
                if (p.warmMinDelay() != null && p.warmMinDelay().compareTo(minWarmMin) < 0) {
                    minWarmMin = p.warmMinDelay();
                }
                if (p.warmMaxDelay() != null && p.warmMaxDelay().compareTo(maxWarmMax) > 0) {
                    maxWarmMax = p.warmMaxDelay();
                }
                if (p.lowFocusMeanHold() != null && p.lowFocusMeanHold().compareTo(minLowHold) < 0) {
                    minLowHold = p.lowFocusMeanHold();
                }
                if (p.highFocusMeanHold() != null && p.highFocusMeanHold().compareTo(maxHighHold) > 0) {
                    maxHighHold = p.highFocusMeanHold();
                }
            }
        }
        for (PolicyCatalog.ModifierOverlay modifier : modifiers.values()) {
            PolicyCatalog.FocusPatch p = modifier.patch().focus();
            if (p != null) {
                if (p.warmMinDelay() != null && p.warmMinDelay().compareTo(minWarmMin) < 0) {
                    minWarmMin = p.warmMinDelay();
                }
                if (p.warmMaxDelay() != null && p.warmMaxDelay().compareTo(maxWarmMax) > 0) {
                    maxWarmMax = p.warmMaxDelay();
                }
                if (p.lowFocusMeanHold() != null && p.lowFocusMeanHold().compareTo(minLowHold) < 0) {
                    minLowHold = p.lowFocusMeanHold();
                }
                if (p.highFocusMeanHold() != null && p.highFocusMeanHold().compareTo(maxHighHold) > 0) {
                    maxHighHold = p.highFocusMeanHold();
                }
            }
        }
        String prefix = "chat_overrides." + chatId + ".focus";
        if (chatFocus.warmMinDelay() != null
                && chatFocus.warmMaxDelay() == null
                && chatFocus.warmMinDelay().compareTo(maxWarmMax) > 0) {
            throw new PolicyValidationException(prefix + ".warm_max_delay must be >= warm_min_delay");
        }
        if (chatFocus.warmMaxDelay() != null
                && chatFocus.warmMinDelay() == null
                && chatFocus.warmMaxDelay().compareTo(minWarmMin) < 0) {
            throw new PolicyValidationException(prefix + ".warm_max_delay must be >= warm_min_delay");
        }
        if (chatFocus.lowFocusMeanHold() != null
                && chatFocus.highFocusMeanHold() == null
                && chatFocus.lowFocusMeanHold().compareTo(maxHighHold) > 0) {
            throw new PolicyValidationException(
                    prefix + ".high_focus_mean_hold must be >= low_focus_mean_hold");
        }
        if (chatFocus.highFocusMeanHold() != null
                && chatFocus.lowFocusMeanHold() == null
                && chatFocus.highFocusMeanHold().compareTo(minLowHold) < 0) {
            throw new PolicyValidationException(
                    prefix + ".high_focus_mean_hold must be >= low_focus_mean_hold");
        }
    }

    private PickupCurve buildPickupCurve(
            PoliciesConfigYaml.PickupCurveYaml raw,
            String prefix,
            List<AvailabilityWindow> defaultAvailabilityWindows,
            boolean defaultEmergencyBypass) {
        Duration minDelay = DurationParser.parseNonNegative(raw.minDelay(), prefix + ".min_delay");
        Duration maxDelay = DurationParser.parseNonNegative(raw.maxDelay(), prefix + ".max_delay");
        double urgencyMultiplier = requireNonNullField(raw.urgencyMultiplier(), prefix + ".urgency_multiplier");
        List<AvailabilityWindow> availabilityWindows = raw.availabilityWindows() == null
                ? defaultAvailabilityWindows
                : AvailabilityWindow.parseList(raw.availabilityWindows(), prefix + ".availability_windows");
        boolean allowEmergencyBypass = raw.allowEmergencyQuietHoursBypass() != null
                ? raw.allowEmergencyQuietHoursBypass()
                : defaultEmergencyBypass;
        return new PickupCurve(
                minDelay, maxDelay, urgencyMultiplier, availabilityWindows, allowEmergencyBypass);
    }

    private PickupCurve.Patch buildPickupCurvePatch(PoliciesConfigYaml.PickupCurveYaml raw, String prefix) {
        Duration minDelay = raw.minDelay() == null
                ? null
                : DurationParser.parseNonNegative(raw.minDelay(), prefix + ".min_delay");
        Duration maxDelay = raw.maxDelay() == null
                ? null
                : DurationParser.parseNonNegative(raw.maxDelay(), prefix + ".max_delay");
        if (minDelay != null && maxDelay != null && maxDelay.compareTo(minDelay) < 0) {
            throw new PolicyValidationException(prefix + ".max_delay must be >= min_delay");
        }
        Double urgency = raw.urgencyMultiplier();
        if (urgency != null && (Double.isNaN(urgency) || urgency <= 0.0 || urgency > 1.0)) {
            throw new PolicyValidationException(prefix + ".urgency_multiplier must be in (0.0, 1.0]");
        }
        List<AvailabilityWindow> availabilityWindows = raw.availabilityWindows() == null
                ? null
                : AvailabilityWindow.parseList(raw.availabilityWindows(), prefix + ".availability_windows");
        return new PickupCurve.Patch(
                minDelay,
                maxDelay,
                urgency,
                availabilityWindows,
                raw.allowEmergencyQuietHoursBypass());
    }

    private MediaRules buildMediaRules(PoliciesConfigYaml.MediaRulesYaml raw, String prefix) {
        return new MediaRules(
                requireNonNullField(raw.unknownMediaAction(), prefix + ".unknown_media_action"),
                buildMediaRule(requireNonNullField(raw.photo(), prefix + ".photo"), prefix + ".photo"),
                buildMediaRule(requireNonNullField(raw.voice(), prefix + ".voice"), prefix + ".voice"),
                buildMediaRule(requireNonNullField(raw.audio(), prefix + ".audio"), prefix + ".audio"),
                buildMediaRule(requireNonNullField(raw.videoNote(), prefix + ".video_note"), prefix + ".video_note"),
                buildMediaRule(requireNonNullField(raw.video(), prefix + ".video"), prefix + ".video"),
                buildMediaRule(requireNonNullField(raw.gif(), prefix + ".gif"), prefix + ".gif"),
                buildStickerRule(requireNonNullField(raw.sticker(), prefix + ".sticker"), prefix + ".sticker"),
                buildDocumentRule(requireNonNullField(raw.document(), prefix + ".document"), prefix + ".document"));
    }

    private MediaRules.MediaRule buildMediaRule(PoliciesConfigYaml.MediaRuleYaml raw, String prefix) {
        return new MediaRules.MediaRule(
                requireNonNullField(raw.action(), prefix + ".action"),
                raw.maxDurationSec(),
                raw.maxSizeBytes(),
                requireNonNullField(raw.exceedAction(), prefix + ".exceed_action"));
    }

    private MediaRules.StickerRule buildStickerRule(PoliciesConfigYaml.StickerRuleYaml raw, String prefix) {
        return new MediaRules.StickerRule(
                requireNonNullField(raw.staticAction(), prefix + ".static_action"),
                requireNonNullField(raw.animatedAction(), prefix + ".animated_action"),
                raw.maxSizeBytes(),
                requireNonNullField(raw.exceedAction(), prefix + ".exceed_action"));
    }

    private MediaRules.DocumentRule buildDocumentRule(PoliciesConfigYaml.DocumentRuleYaml raw, String prefix) {
        List<String> extensions = raw.allowedExtensions() == null
                ? List.of()
                : raw.allowedExtensions();
        List<String> mimes = raw.allowedMimeTypes() == null
                ? List.of()
                : raw.allowedMimeTypes();
        return new MediaRules.DocumentRule(
                requireNonNullField(raw.action(), prefix + ".action"),
                raw.maxSizeBytes(),
                extensions,
                mimes,
                requireNonNullField(raw.exceedAction(), prefix + ".exceed_action"),
                requireNonNullField(raw.disallowedAction(), prefix + ".disallowed_action"));
    }

    private MediaRules.Patch buildMediaRulesPatch(PoliciesConfigYaml.MediaRulesYaml raw, String prefix) {
        return new MediaRules.Patch(
                raw.unknownMediaAction(),
                buildMediaRulePatch(raw.photo(), prefix + ".photo"),
                buildMediaRulePatch(raw.voice(), prefix + ".voice"),
                buildMediaRulePatch(raw.audio(), prefix + ".audio"),
                buildMediaRulePatch(raw.videoNote(), prefix + ".video_note"),
                buildMediaRulePatch(raw.video(), prefix + ".video"),
                buildMediaRulePatch(raw.gif(), prefix + ".gif"),
                buildStickerRulePatch(raw.sticker(), prefix + ".sticker"),
                buildDocumentRulePatch(raw.document(), prefix + ".document"));
    }

    private MediaRules.MediaRulePatch buildMediaRulePatch(PoliciesConfigYaml.MediaRuleYaml raw, String prefix) {
        if (raw == null) {
            return null;
        }
        if (raw.maxDurationSec() != null && raw.maxDurationSec() < 0) {
            throw new PolicyValidationException(prefix + ".max_duration_sec must not be negative");
        }
        if (raw.maxSizeBytes() != null && raw.maxSizeBytes() < 0) {
            throw new PolicyValidationException(prefix + ".max_size_bytes must not be negative");
        }
        return new MediaRules.MediaRulePatch(
                raw.action(), raw.maxDurationSec(), raw.maxSizeBytes(), raw.exceedAction());
    }

    private MediaRules.StickerRulePatch buildStickerRulePatch(PoliciesConfigYaml.StickerRuleYaml raw, String prefix) {
        if (raw == null) {
            return null;
        }
        if (raw.maxSizeBytes() != null && raw.maxSizeBytes() < 0) {
            throw new PolicyValidationException(prefix + ".max_size_bytes must not be negative");
        }
        return new MediaRules.StickerRulePatch(
                raw.staticAction(), raw.animatedAction(), raw.maxSizeBytes(), raw.exceedAction());
    }

    private MediaRules.DocumentRulePatch buildDocumentRulePatch(PoliciesConfigYaml.DocumentRuleYaml raw, String prefix) {
        if (raw == null) {
            return null;
        }
        if (raw.maxSizeBytes() != null && raw.maxSizeBytes() < 0) {
            throw new PolicyValidationException(prefix + ".max_size_bytes must not be negative");
        }
        // Validate dangerous extensions/MIME types eagerly even on patch entries.
        if (raw.allowedExtensions() != null || raw.allowedMimeTypes() != null) {
            new MediaRules.DocumentRule(
                    MediaAction.IGNORE,
                    raw.maxSizeBytes(),
                    raw.allowedExtensions() == null ? List.of() : raw.allowedExtensions(),
                    raw.allowedMimeTypes() == null ? List.of() : raw.allowedMimeTypes(),
                    MediaAction.IGNORE,
                    MediaAction.IGNORE);
        }
        return new MediaRules.DocumentRulePatch(
                raw.action(),
                raw.maxSizeBytes(),
                raw.allowedExtensions(),
                raw.allowedMimeTypes(),
                raw.exceedAction(),
                raw.disallowedAction());
    }

    private static String requireNonBlankKey(String key, String section) {
        if (key == null || key.isBlank()) {
            throw new PolicyValidationException(section + " must not contain blank keys");
        }
        return key.trim();
    }

    private static String requireNonBlankText(String value, String path) {
        if (value == null || value.isBlank()) {
            throw new PolicyValidationException(path + " must not be blank");
        }
        return value.trim();
    }

    private static <T> T requireNonNullValue(T value, String path) {
        if (value == null) {
            throw new PolicyValidationException(path + " must not be null");
        }
        return value;
    }

    private static <T> T requireNonNullField(T value, String path) {
        if (value == null) {
            throw new PolicyValidationException("Missing required policy field: " + path);
        }
        return value;
    }

    private static int requireNonNegativePriority(Integer priority, String path) {
        if (priority == null || priority < 0) {
            throw new PolicyValidationException(path + " must be a non-negative integer, got: " + priority);
        }
        return priority;
    }

    private static String validateOptionalToolpack(
            String toolpack, String path, Map<String, List<String>> toolpacks) {
        if (toolpack == null) {
            return null;
        }
        if (toolpack.isBlank()) {
            throw new PolicyValidationException("toolpack must not be blank at " + path);
        }
        String trimmed = toolpack.trim();
        if (!toolpacks.containsKey(trimmed)) {
            throw new PolicyValidationException("Unknown toolpack '" + trimmed + "' at " + path);
        }
        return trimmed;
    }

    private static String validateModel(String model, PolicyMode mode, String path) {
        if (mode == PolicyMode.IGNORE) {
            return (model == null || model.isBlank()) ? "none" : model.trim();
        }
        if (model == null || model.isBlank()) {
            throw new PolicyValidationException("Missing required model at " + path);
        }
        String trimmed = model.trim();
        // ADR 0006 §3: literal "none" is never runnable for active reply/draft modes.
        if ((mode == PolicyMode.SHADOW_DRAFT || mode == PolicyMode.AUTONOMOUS)
                && "none".equalsIgnoreCase(trimmed)) {
            throw new PolicyValidationException(
                    path + " must not be 'none' when mode is " + mode.yamlValue());
        }
        return trimmed;
    }

    private static double validateTypingPatience(double value, String path) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
            throw new PolicyValidationException(path + " must be in [0.0, 1.0]");
        }
        return value;
    }

    private static List<String> normalizeStringList(List<String> items, String path) {
        return items.stream()
                .map(item -> {
                    if (item == null || item.isBlank()) {
                        throw new PolicyValidationException(path + " must not contain blank entries");
                    }
                    return item.trim();
                })
                .distinct()
                .toList();
    }
}
