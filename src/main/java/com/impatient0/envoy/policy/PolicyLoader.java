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
        PoliciesConfigYaml.DefaultsYaml raw = root.defaults();
        List<AvailabilityWindow> availabilityWindows;
        if (raw != null && raw.availabilityWindows() != null) {
            availabilityWindows = AvailabilityWindow.parseList(
                    raw.availabilityWindows(), "defaults.availability_windows");
        } else if (root.defaultAvailabilityWindows() != null) {
            // Backward-compatible fallback for pre-defaults policy files.
            availabilityWindows = AvailabilityWindow.parseList(
                    root.defaultAvailabilityWindows(), "default_availability_windows");
        } else {
            availabilityWindows = PolicyCatalog.FALLBACK_AVAILABILITY_WINDOWS;
        }

        boolean allowEmergencyBypass;
        if (raw != null && raw.allowEmergencyQuietHoursBypass() != null) {
            allowEmergencyBypass = raw.allowEmergencyQuietHoursBypass();
        } else {
            allowEmergencyBypass = Boolean.TRUE.equals(root.defaultAllowEmergencyQuietHoursBypass());
        }

        Duration availabilityJitter = (raw != null && raw.availabilityJitter() != null)
                ? DurationParser.parseNonNegative(raw.availabilityJitter(), "defaults.availability_jitter")
                : PolicyCatalog.Defaults.DEFAULT_AVAILABILITY_JITTER;

        PolicyCatalog.Defaults.BurstSettle burstSettle = buildBurstSettle(raw == null ? null : raw.burstSettle());
        PolicyCatalog.Defaults.Focus focus = buildFocus(raw == null ? null : raw.focus());
        TakeoverCooldown takeoverCooldown = buildTakeoverCooldown(raw == null ? null : raw.takeoverCooldown());

        Duration urgentMinDelay = (raw != null && raw.urgentMinDelay() != null)
                ? DurationParser.parseNonNegative(raw.urgentMinDelay(), "defaults.urgent_min_delay")
                : PolicyCatalog.Defaults.DEFAULT_URGENT_MIN_DELAY;
        Duration urgentMaxDelay = (raw != null && raw.urgentMaxDelay() != null)
                ? DurationParser.parseNonNegative(raw.urgentMaxDelay(), "defaults.urgent_max_delay")
                : PolicyCatalog.Defaults.DEFAULT_URGENT_MAX_DELAY;
        Duration emergencyMinDelay = (raw != null && raw.emergencyMinDelay() != null)
                ? DurationParser.parseNonNegative(raw.emergencyMinDelay(), "defaults.emergency_min_delay")
                : PolicyCatalog.Defaults.DEFAULT_EMERGENCY_MIN_DELAY;
        Duration emergencyMaxDelay = (raw != null && raw.emergencyMaxDelay() != null)
                ? DurationParser.parseNonNegative(raw.emergencyMaxDelay(), "defaults.emergency_max_delay")
                : PolicyCatalog.Defaults.DEFAULT_EMERGENCY_MAX_DELAY;

        PolicyCatalog.Defaults.SemanticClassifier semanticClassifier =
                buildSemanticClassifier(raw == null ? null : raw.semanticClassifier());
        PolicyCatalog.Defaults.StyleCurator styleCurator =
                buildStyleCurator(raw == null ? null : raw.styleCurator());

        Duration recentInChatWindow = (raw != null && raw.recentInChatWindow() != null)
                ? DurationParser.parseNonNegative(raw.recentInChatWindow(), "defaults.recent_in_chat_window")
                : PolicyCatalog.Defaults.DEFAULT_RECENT_IN_CHAT_WINDOW;
        Integer styleSampleTurns = (raw != null && raw.styleSampleTurns() != null)
                ? raw.styleSampleTurns()
                : PolicyCatalog.Defaults.DEFAULT_STYLE_SAMPLE_TURNS;

        String sttModel = (raw != null && raw.sttModel() != null)
                ? requireNonBlankText(raw.sttModel(), "defaults.stt_model")
                : PolicyCatalog.Defaults.DEFAULT_STT_MODEL;
        boolean sttExtractTone = (raw != null && raw.sttExtractTone() != null)
                ? raw.sttExtractTone()
                : PolicyCatalog.Defaults.DEFAULT_STT_EXTRACT_TONE;
        String visionSummaryModel = (raw != null && raw.visionSummaryModel() != null)
                ? requireNonBlankText(raw.visionSummaryModel(), "defaults.vision_summary_model")
                : PolicyCatalog.Defaults.DEFAULT_VISION_SUMMARY_MODEL;
        int initialHistoryBudgetTokens = (raw != null && raw.initialHistoryBudgetTokens() != null)
                ? raw.initialHistoryBudgetTokens()
                : PolicyCatalog.Defaults.DEFAULT_INITIAL_HISTORY_BUDGET_TOKENS;
        int dynamicContextBudgetTokens = (raw != null && raw.dynamicContextBudgetTokens() != null)
                ? raw.dynamicContextBudgetTokens()
                : PolicyCatalog.Defaults.DEFAULT_DYNAMIC_CONTEXT_BUDGET_TOKENS;
        int coldStartMultiturnOwnerTurns = (raw != null && raw.coldStartMultiturnOwnerTurns() != null)
                ? raw.coldStartMultiturnOwnerTurns()
                : PolicyCatalog.Defaults.DEFAULT_COLD_START_MULTITURN_OWNER_TURNS;
        boolean allowUntaggedActiveMode = (raw != null && raw.allowUntaggedActiveMode() != null)
                ? raw.allowUntaggedActiveMode()
                : PolicyCatalog.Defaults.DEFAULT_ALLOW_UNTAGGED_ACTIVE_MODE;
        double typingPatience = (raw != null && raw.typingPatience() != null)
                ? validateTypingPatience(raw.typingPatience(), "defaults.typing_patience")
                : PolicyCatalog.Defaults.DEFAULT_TYPING_PATIENCE;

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
                styleCurator,
                coldStartMultiturnOwnerTurns);
    }

    private static TakeoverCooldown buildTakeoverCooldown(PoliciesConfigYaml.TakeoverCooldownYaml raw) {
        if (raw == null) {
            return TakeoverCooldown.standard();
        }
        Duration outgoingMessage = raw.outgoingMessage() != null
                ? DurationParser.parseNonNegative(
                        raw.outgoingMessage(), "defaults.takeover_cooldown.outgoing_message")
                : TakeoverCooldown.DEFAULT_OUTGOING_MESSAGE;
        Duration readReceipt = raw.readReceipt() != null
                ? DurationParser.parseNonNegative(
                        raw.readReceipt(), "defaults.takeover_cooldown.read_receipt")
                : TakeoverCooldown.DEFAULT_READ_RECEIPT;
        Duration draft = raw.draft() != null
                ? DurationParser.parseNonNegative(raw.draft(), "defaults.takeover_cooldown.draft")
                : TakeoverCooldown.DEFAULT_DRAFT;
        return new TakeoverCooldown(outgoingMessage, readReceipt, draft);
    }

    private static PolicyCatalog.Defaults.BurstSettle buildBurstSettle(PoliciesConfigYaml.BurstSettleYaml bs) {
        if (bs == null) {
            return PolicyCatalog.Defaults.BurstSettle.standard();
        }
        Duration baseMin = bs.baseMin() != null
                ? DurationParser.parseNonNegative(bs.baseMin(), "defaults.burst_settle.base_min")
                : PolicyCatalog.Defaults.BurstSettle.DEFAULT_BASE_MIN;
        Duration baseMax = bs.baseMax() != null
                ? DurationParser.parseNonNegative(bs.baseMax(), "defaults.burst_settle.base_max")
                : PolicyCatalog.Defaults.BurstSettle.DEFAULT_BASE_MAX;
        Duration typingExtend = bs.typingExtend() != null
                ? DurationParser.parseNonNegative(bs.typingExtend(), "defaults.burst_settle.typing_extend")
                : PolicyCatalog.Defaults.BurstSettle.DEFAULT_TYPING_EXTEND;
        Duration maxWait = bs.maxWait() != null
                ? DurationParser.parseNonNegative(bs.maxWait(), "defaults.burst_settle.max_wait")
                : PolicyCatalog.Defaults.BurstSettle.DEFAULT_MAX_WAIT;
        Duration mediaGrace = bs.mediaGrace() != null
                ? DurationParser.parseNonNegative(bs.mediaGrace(), "defaults.burst_settle.media_grace")
                : PolicyCatalog.Defaults.BurstSettle.DEFAULT_MEDIA_GRACE;
        return new PolicyCatalog.Defaults.BurstSettle(baseMin, baseMax, typingExtend, maxWait, mediaGrace);
    }

    private static PolicyCatalog.Defaults.Focus buildFocus(PoliciesConfigYaml.FocusYaml f) {
        if (f == null) {
            return PolicyCatalog.Defaults.Focus.standard();
        }
        return new PolicyCatalog.Defaults.Focus(
                f.halfLife() != null
                        ? DurationParser.parsePositive(f.halfLife(), "defaults.focus.half_life")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_HALF_LIFE,
                f.peerMessageBoost() != null
                        ? f.peerMessageBoost()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_PEER_MESSAGE_BOOST,
                f.ackBoost() != null
                        ? f.ackBoost()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_ACK_BOOST,
                f.inChatReconcileFocus() != null
                        ? f.inChatReconcileFocus()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_IN_CHAT_RECONCILE_FOCUS,
                f.pickupExponent() != null
                        ? f.pickupExponent()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_PICKUP_EXPONENT,
                f.warmMinDelay() != null
                        ? DurationParser.parseNonNegative(f.warmMinDelay(), "defaults.focus.warm_min_delay")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_WARM_MIN_DELAY,
                f.warmMaxDelay() != null
                        ? DurationParser.parseNonNegative(f.warmMaxDelay(), "defaults.focus.warm_max_delay")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_WARM_MAX_DELAY,
                f.highFocusMeanHold() != null
                        ? DurationParser.parsePositive(f.highFocusMeanHold(), "defaults.focus.high_focus_mean_hold")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_HIGH_FOCUS_MEAN_HOLD,
                f.lowFocusMeanHold() != null
                        ? DurationParser.parsePositive(f.lowFocusMeanHold(), "defaults.focus.low_focus_mean_hold")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_LOW_FOCUS_MEAN_HOLD,
                f.maxHold() != null
                        ? DurationParser.parseNonNegative(f.maxHold(), "defaults.focus.max_hold")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_MAX_HOLD,
                f.lowFocusMeanOffline() != null
                        ? DurationParser.parsePositive(f.lowFocusMeanOffline(), "defaults.focus.low_focus_mean_offline")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_LOW_FOCUS_MEAN_OFFLINE,
                f.highFocusMeanOffline() != null
                        ? DurationParser.parsePositive(f.highFocusMeanOffline(), "defaults.focus.high_focus_mean_offline")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_HIGH_FOCUS_MEAN_OFFLINE,
                f.minOffline() != null
                        ? DurationParser.parseNonNegative(f.minOffline(), "defaults.focus.min_offline")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_MIN_OFFLINE,
                f.maxOffline() != null
                        ? DurationParser.parseNonNegative(f.maxOffline(), "defaults.focus.max_offline")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_MAX_OFFLINE,
                f.earlyReadHeadroom() != null
                        ? DurationParser.parseNonNegative(f.earlyReadHeadroom(), "defaults.focus.early_read_headroom")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_EARLY_READ_HEADROOM,
                f.holdShape() != null
                        ? f.holdShape()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_HOLD_SHAPE,
                f.readBeatMin() != null
                        ? DurationParser.parseNonNegative(f.readBeatMin(), "defaults.focus.read_beat_min")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_READ_BEAT_MIN,
                f.readBeatMax() != null
                        ? DurationParser.parseNonNegative(f.readBeatMax(), "defaults.focus.read_beat_max")
                        : PolicyCatalog.Defaults.Focus.DEFAULT_READ_BEAT_MAX,
                f.readBeatCps() != null
                        ? f.readBeatCps()
                        : PolicyCatalog.Defaults.Focus.DEFAULT_READ_BEAT_CPS);
    }

    private static PolicyCatalog.Defaults.SemanticClassifier buildSemanticClassifier(
            PoliciesConfigYaml.SemanticClassifierYaml sc) {
        if (sc == null) {
            return PolicyCatalog.Defaults.SemanticClassifier.standard();
        }
        String model = sc.model() != null ? sc.model().trim() : "";
        Duration timeout = sc.timeout() != null
                ? DurationParser.parsePositive(sc.timeout(), "defaults.semantic_classifier.timeout")
                : PolicyCatalog.Defaults.SemanticClassifier.DEFAULT_TIMEOUT;
        int maxTokens = sc.maxTokens() != null
                ? sc.maxTokens()
                : PolicyCatalog.Defaults.SemanticClassifier.DEFAULT_MAX_TOKENS;
        boolean urgencyEnabled = Boolean.TRUE.equals(sc.urgencyEnabled());
        boolean pacingEnabled = Boolean.TRUE.equals(sc.pacingEnabled());
        Duration pacingTimeout = sc.pacingTimeout() != null
                ? DurationParser.parsePositive(sc.pacingTimeout(), "defaults.semantic_classifier.pacing_timeout")
                : PolicyCatalog.Defaults.SemanticClassifier.DEFAULT_PACING_TIMEOUT;
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights dwellBoosts = buildLabelWeights(
                sc.dwellBoosts(), PolicyCatalog.Defaults.SemanticClassifier.DEFAULT_DWELL_BOOSTS);
        PolicyCatalog.Defaults.SemanticClassifier.LabelWeights patienceValues = buildLabelWeights(
                sc.patienceValues(), PolicyCatalog.Defaults.SemanticClassifier.DEFAULT_PATIENCE_VALUES);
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
            PoliciesConfigYaml.LabelWeightsYaml raw,
            PolicyCatalog.Defaults.SemanticClassifier.LabelWeights fallback) {
        if (raw == null) {
            return fallback;
        }
        return new PolicyCatalog.Defaults.SemanticClassifier.LabelWeights(
                raw.low() != null ? raw.low() : fallback.low(),
                raw.normal() != null ? raw.normal() : fallback.normal(),
                raw.high() != null ? raw.high() : fallback.high());
    }

    private static PolicyCatalog.Defaults.StyleCurator buildStyleCurator(
            PoliciesConfigYaml.StyleCuratorYaml sc) {
        if (sc == null) {
            return PolicyCatalog.Defaults.StyleCurator.standard();
        }
        String model = sc.model() != null ? sc.model().trim() : "";
        ReasoningEffort reasoningEffort = sc.reasoningEffort() != null
                ? sc.reasoningEffort()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_REASONING_EFFORT;
        int maxCandidateSnippets = sc.maxCandidateSnippets() != null
                ? sc.maxCandidateSnippets()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_CANDIDATE_SNIPPETS;
        Duration maxPromptGap = sc.maxPromptGap() != null
                ? DurationParser.parsePositive(sc.maxPromptGap(), "defaults.style_curator.max_prompt_gap")
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_PROMPT_GAP;
        int targetExcerpts = sc.targetExcerpts() != null
                ? sc.targetExcerpts()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_TARGET_EXCERPTS;
        int refreshMinNewTurns = sc.refreshMinNewTurns() != null
                ? sc.refreshMinNewTurns()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_REFRESH_MIN_NEW_TURNS;
        Duration refreshInterval = sc.refreshInterval() != null
                ? DurationParser.parseNonNegative(sc.refreshInterval(), "defaults.style_curator.refresh_interval")
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_REFRESH_INTERVAL;
        String instructions = sc.instructions() == null ? "" : sc.instructions().trim();
        int maxExchangeTurns = sc.maxExchangeTurns() != null
                ? sc.maxExchangeTurns()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_EXCHANGE_TURNS;
        boolean pragmaticsEnabled = sc.pragmaticsEnabled() != null
                ? sc.pragmaticsEnabled()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_PRAGMATICS_ENABLED;
        int maxStickersPerChat = sc.maxStickersPerChat() != null
                ? sc.maxStickersPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_STICKERS_PER_CHAT;
        int maxEmojisPerChat = sc.maxEmojisPerChat() != null
                ? sc.maxEmojisPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_EMOJIS_PER_CHAT;
        int maxReactionsPerChat = sc.maxReactionsPerChat() != null
                ? sc.maxReactionsPerChat()
                : PolicyCatalog.Defaults.StyleCurator.DEFAULT_MAX_REACTIONS_PER_CHAT;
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
                takeoverCooldownPatch);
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
                        raw.takeoverCooldown()),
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
                takeoverCooldownPatch);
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
