package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Canonical leaf-path schema, scope validation, and JSON tree projection helpers for sparse SQLite
 * {@code policy_overrides} (ADR 0007 §1).
 */
public final class PolicyOverrideSchema {

    public static final String DEFAULTS_SCOPE_KEY = "global";

    /**
     * Bounded, low-blast-radius per-chat fields writable via Owner Control Protocol {@code /mcp} (ADR 0007 §4).
     */
    public static final Set<String> MCP_WRITABLE_CHAT_FIELDS = Set.of(
            "mode",
            "pickup_curve.availability_windows",
            "pickup_curve.allow_emergency_quiet_hours_bypass",
            "instructions");

    private static final Map<String, FieldSpec> DEFAULTS_FIELDS;
    private static final Map<String, FieldSpec> CHAT_FIELDS;
    private static final Map<String, FieldSpec> PROFILE_AND_MODIFIER_FIELDS;

    static {
        Map<String, FieldSpec> defaults = new LinkedHashMap<>();
        register(defaults, "allow_untagged_active_mode", FieldType.BOOLEAN,
                "Allow untagged chats to run in an active mode instead of failing closed to ignore.");
        register(defaults, "typing_patience", FieldType.DOUBLE,
                "Default probability (0..1) of waiting when the peer is actively typing before replying.");
        register(defaults, "availability_windows", FieldType.AVAILABILITY_WINDOWS,
                "Daily HH:MM-HH:MM local time windows when non-emergency replies may wake and send.");
        register(defaults, "allow_emergency_quiet_hours_bypass", FieldType.BOOLEAN,
                "Permit emergency-classified messages to bypass quiet-hours clamping by default.");
        register(defaults, "availability_jitter", FieldType.DURATION,
                "Random jitter added when wakes reopen at the start of an availability window.");
        // ADR 0011 §2: 3-tier behavioral takeover blackout cooldowns (0s disables Envoy blackout for that trigger).
        register(defaults, "takeover_cooldown.outgoing_message", FieldType.DURATION,
                "Behavioral blackout cooldown applied after a manual owner outgoing message (0s disables Envoy blackout).");
        register(defaults, "takeover_cooldown.read_receipt", FieldType.DURATION,
                "Behavioral blackout cooldown applied after the owner reads the chat in Telegram (0s disables Envoy blackout).");
        register(defaults, "takeover_cooldown.draft", FieldType.DURATION,
                "Behavioral blackout cooldown applied after the owner starts typing an unsent Telegram draft (0s disables Envoy blackout).");
        register(defaults, "burst_settle.base_min", FieldType.DURATION,
                "Minimum quiet settle delay after a peer message before starting a turn.");
        register(defaults, "burst_settle.base_max", FieldType.DURATION,
                "Maximum base settle delay for coalescing rapid multi-bubble peer bursts.");
        register(defaults, "burst_settle.typing_extend", FieldType.DURATION,
                "Extra wait added when a peer typing indicator arrives during burst settling.");
        register(defaults, "burst_settle.max_wait", FieldType.DURATION,
                "Hard ceiling on total burst-settling wait before processing the burst.");
        register(defaults, "burst_settle.media_grace", FieldType.DURATION,
                "Extra settle grace added after caption-prone media (photo, video, or document) arrives to coalesce follow-up text (clamped by max_wait).");
        register(defaults, "focus.half_life", FieldType.DURATION,
                "Half-life for exponential decay of per-chat conversational focus.");
        register(defaults, "focus.peer_message_boost", FieldType.DOUBLE,
                "Focus boost applied when a new inbound peer message arrives.");
        register(defaults, "focus.ack_boost", FieldType.DOUBLE,
                "Focus boost applied on short acknowledgement turns.");
        register(defaults, "focus.in_chat_reconcile_focus", FieldType.DOUBLE,
                "Floor focus level assumed when reconciling an active in-chat viewport.");
        register(defaults, "focus.pickup_exponent", FieldType.DOUBLE,
                "Exponent shaping how strongly focus compresses pickup delay toward warm delays.");
        register(defaults, "focus.warm_min_delay", FieldType.DURATION,
                "Minimum pickup delay when focus is high (active conversation).");
        register(defaults, "focus.warm_max_delay", FieldType.DURATION,
                "Maximum pickup delay when focus is high (active conversation).");
        register(defaults, "focus.high_focus_mean_hold", FieldType.DURATION,
                "Mean viewport hold duration after sending when focus is high.");
        register(defaults, "focus.low_focus_mean_hold", FieldType.DURATION,
                "Mean viewport hold duration after sending when focus is low.");
        register(defaults, "focus.max_hold", FieldType.DURATION,
                "Upper cap on sampled post-send viewport hold duration.");
        register(defaults, "focus.hold_shape", FieldType.DOUBLE,
                "Weibull shape parameter (>1 increases hazard over time) for viewport hold sampling.");
        register(defaults, "focus.low_focus_mean_offline", FieldType.DURATION,
                "Mean delay before appearing offline after leaving a low-focus chat.");
        register(defaults, "focus.high_focus_mean_offline", FieldType.DURATION,
                "Mean delay before appearing offline after leaving a high-focus chat.");
        register(defaults, "focus.min_offline", FieldType.DURATION,
                "Lower bound on sampled offline transition delay.");
        register(defaults, "focus.max_offline", FieldType.DURATION,
                "Upper bound on sampled offline transition delay.");
        register(defaults, "focus.early_read_headroom", FieldType.DURATION,
                "Minimum remaining hold time required to mark messages read before LLM inference.");
        register(defaults, "focus.read_beat_min", FieldType.DURATION,
                "Minimum human reading pause before starting to type a reply.");
        register(defaults, "focus.read_beat_max", FieldType.DURATION,
                "Maximum human reading pause before starting to type a reply.");
        register(defaults, "focus.read_beat_cps", FieldType.DOUBLE,
                "Reading speed in characters per second used to scale the read-beat delay.");
        register(defaults, "urgent_min_delay", FieldType.DURATION,
                "Minimum pickup delay for messages classified as urgent.");
        register(defaults, "urgent_max_delay", FieldType.DURATION,
                "Maximum pickup delay for messages classified as urgent.");
        register(defaults, "emergency_min_delay", FieldType.DURATION,
                "Minimum pickup delay for messages classified as emergency.");
        register(defaults, "emergency_max_delay", FieldType.DURATION,
                "Maximum pickup delay for messages classified as emergency.");
        register(defaults, "semantic_classifier.model", FieldType.STRING_ALLOW_BLANK,
                "Lightweight LLM model used by the shared urgency and turn-pacing classifier (blank disables).");
        register(defaults, "semantic_classifier.timeout", FieldType.DURATION,
                "HTTP request timeout for urgency classification calls.");
        register(defaults, "semantic_classifier.max_tokens", FieldType.INTEGER,
                "Maximum output tokens allowed for semantic classifier responses.");
        register(defaults, "semantic_classifier.urgency_enabled", FieldType.BOOLEAN,
                "Enable LLM-based urgency classification on incoming messages.");
        register(defaults, "semantic_classifier.pacing_enabled", FieldType.BOOLEAN,
                "Enable LLM-based dwell and typing-patience classification after replies.");
        register(defaults, "semantic_classifier.pacing_timeout", FieldType.DURATION,
                "HTTP request timeout for post-turn pacing classification calls.");
        register(defaults, "semantic_classifier.dwell_boosts.low", FieldType.DOUBLE,
                "Focus boost applied when the pacing classifier predicts low conversational dwell.");
        register(defaults, "semantic_classifier.dwell_boosts.normal", FieldType.DOUBLE,
                "Focus boost applied when the pacing classifier predicts normal conversational dwell.");
        register(defaults, "semantic_classifier.dwell_boosts.high", FieldType.DOUBLE,
                "Focus boost applied when the pacing classifier predicts high conversational dwell.");
        register(defaults, "semantic_classifier.patience_values.low", FieldType.DOUBLE,
                "Typing patience (0..1) used when the classifier predicts low patience.");
        register(defaults, "semantic_classifier.patience_values.normal", FieldType.DOUBLE,
                "Typing patience (0..1) used when the classifier predicts normal patience.");
        register(defaults, "semantic_classifier.patience_values.high", FieldType.DOUBLE,
                "Typing patience (0..1) used when the classifier predicts high patience.");
        // ADR 0012 §3.2: global async LLM Style Curator configuration (blank model disables curation).
        register(defaults, "style_profile", FieldType.STYLE_PROFILE,
                "Active style profile source: 'curator' (per-chat Style Curator), 'off' (disabled), or 'library:<slug>'.");
        register(defaults, "style_curator.model", FieldType.STRING_ALLOW_BLANK,
                "LLM model slug for async per-chat style curation (blank disables, 'same' inherits contact model).");
        register(defaults, "style_curator.reasoning_effort", FieldType.REASONING_EFFORT,
                "Reasoning effort forwarded to the style curator LLM.");
        register(defaults, "style_curator.max_candidate_snippets", FieldType.INTEGER,
                "Maximum number of gap-bounded candidate snippets requested from get_style_profile (1..100).");
        register(defaults, "style_curator.max_prompt_gap", FieldType.DURATION,
                "Maximum peer-to-owner silence gap when pairing candidate prompts (60s..24h).");
        register(defaults, "style_curator.target_excerpts", FieldType.INTEGER,
                "Maximum number of verbatim curated excerpts retained per chat.");
        register(defaults, "style_curator.refresh_min_new_turns", FieldType.INTEGER,
                "Minimum new authentic owner turns required before re-running style curation after refresh_interval.");
        register(defaults, "style_curator.refresh_interval", FieldType.DURATION,
                "Minimum interval between automatic background style curation refreshes.");
        register(defaults, "style_curator.instructions", FieldType.STRING_ALLOW_BLANK,
                "Editable curation guidance prompt appended to the locked style curator contract (blank falls back to prompts/style-curator-instructions.md).");
        // ADR 0013 §3 / Cadence Protocol v1.8: multi-turn excerpt depth and per-chat sticker/emoji pragmatics bounds.
        register(defaults, "style_curator.max_exchange_turns", FieldType.INTEGER,
                "Maximum alternating peer/owner turns requested per multi-turn style candidate (1..12).");
        register(defaults, "style_curator.pragmatics_enabled", FieldType.BOOLEAN,
                "Enable async per-chat sticker and emoji pragmatics curation and grounded Block 2 lexicon rendering.");
        register(defaults, "style_curator.max_stickers_per_chat", FieldType.INTEGER,
                "Maximum enabled curated stickers rendered inline in Block 2 per chat (1..30).");
        register(defaults, "style_curator.max_emojis_per_chat", FieldType.INTEGER,
                "Maximum curated emoji pragmatics notes rendered inline in Block 2 per chat (1..20).");
        register(defaults, "style_curator.max_reactions_per_chat", FieldType.INTEGER,
                "Maximum curated reaction pragmatics notes rendered inline in Block 2 per chat (1..20).");
        register(defaults, "recent_in_chat_window", FieldType.DURATION,
                "Window after last activity during which the peer is still considered recently in-chat.");
        register(defaults, "style_sample_turns", FieldType.INTEGER,
                "Number of recent owner messages sampled into Block 2 StyleProfile on cold start.");
        register(defaults, "stt_model", FieldType.STRING,
                "Default speech-to-text model for transcribing voice notes, audio, and videos.");
        register(defaults, "stt_extract_tone", FieldType.BOOLEAN,
                "Include vocal tone/emotion cues alongside voice note transcriptions.");
        register(defaults, "vision_summary_model", FieldType.STRING,
                "Model used to summarize images/keyframes ('same' reuses the chat persona model).");
        register(defaults, "initial_history_budget_tokens", FieldType.INTEGER,
                "Token budget for initial mirrored chat history loaded into Block 3 on session wake.");
        register(defaults, "dynamic_context_budget_tokens", FieldType.INTEGER,
                "Max dynamic token growth before rotating a hot prompt-cache session.");
        // ADR 0014 §6: bounded-tail cold-start synthetic multi-turn owner turns (0 disables splitting).
        register(defaults, "cold_start_multiturn_owner_turns", FieldType.INTEGER,
                "Most recent authentic owner turns (0..50, 0 disables) split into synthetic tool-call turns on cold wake.");
        DEFAULTS_FIELDS = Collections.unmodifiableMap(defaults);

        Map<String, FieldSpec> chat = new LinkedHashMap<>();
        register(chat, "mode", FieldType.POLICY_MODE,
                "Turn execution mode: autonomous replies, shadow_draft queues approval, observe_only syncs memory, ignore skips.");
        register(chat, "honcho_sync", FieldType.BOOLEAN,
                "Passively mirror this dialog into Honcho memory for cross-session recall.");
        register(chat, "allowed_honcho_scopes", FieldType.STRING_LIST,
                "Honcho memory scopes this chat is permitted to query via recall_memory.");
        register(chat, "toolpack", FieldType.STRING,
                "Named toolpack from policies.yaml controlling which dialog tools the LLM may invoke.");
        register(chat, "model", FieldType.STRING,
                "Primary LLM model identifier for persona completions ('none' when inactive).");
        register(chat, "reasoning_effort", FieldType.REASONING_EFFORT,
                "Reasoning/thinking effort level forwarded to compatible model providers.");
        register(chat, "cache_ttl", FieldType.CACHE_TTL,
                "Prompt-cache TTL tier requested from providers supporting extended cache retention.");
        register(chat, "session_idle_ttl", FieldType.DURATION,
                "Idle duration before a warm prompt-cache session expires and re-samples Block 2.");
        register(chat, "cold_start_voice_notes", FieldType.STRING_LIST,
                "Fallback tone/style hints used when a chat lacks enough history for StyleProfile sampling.");
        register(chat, "instructions", FieldType.STRING_LIST,
                "System behavioral instructions for this tier (composed additively: profile -> modifiers -> chat).");
        register(chat, "early_read_before_llm", FieldType.EARLY_READ_MODE,
                "When to mark incoming messages read before LLM inference finishes.");
        register(chat, "style_sample_turns", FieldType.INTEGER,
                "Override number of recent owner turns sampled into StyleProfile on session wake.");
        register(chat, "stt_model", FieldType.STRING,
                "Override speech-to-text model for voice/audio/video transcription.");
        register(chat, "stt_extract_tone", FieldType.BOOLEAN,
                "Override whether STT extracts vocal tone cues alongside transcripts.");
        register(chat, "vision_summary_model", FieldType.STRING,
                "Override vision summary model ('same' reuses this chat's primary model).");
        register(chat, "initial_history_budget_tokens", FieldType.INTEGER,
                "Override initial history token budget loaded into Block 3 on session wake.");
        register(chat, "dynamic_context_budget_tokens", FieldType.INTEGER,
                "Override dynamic context token growth budget before cache rotation.");
        register(chat, "typing_patience", FieldType.DOUBLE,
                "Override probability (0..1) of pausing while the peer is actively typing.");
        register(chat, "style_profile", FieldType.STYLE_PROFILE,
                "Override style profile source: 'curator' (per-chat Style Curator), 'off' (disabled), or 'library:<slug>'.");
        register(chat, "pickup_curve.min_delay", FieldType.DURATION,
                "Minimum cold-pickup delay before waking to reply to a new message.");
        register(chat, "pickup_curve.max_delay", FieldType.DURATION,
                "Maximum cold-pickup delay before waking to reply to a new message.");
        register(chat, "pickup_curve.urgency_multiplier", FieldType.DOUBLE,
                "Multiplier compressing pickup delay when a message is classified as urgent.");
        register(chat, "pickup_curve.availability_windows", FieldType.AVAILABILITY_WINDOWS,
                "Active HH:MM-HH:MM local time windows during which non-emergency replies may send.");
        register(chat, "pickup_curve.allow_emergency_quiet_hours_bypass", FieldType.BOOLEAN,
                "Allow emergency messages in this scope to wake and reply during quiet hours.");
        // ADR 0008 §1: 7 relationship-dependent behavioral focus.* fields promoted to 3-tier inheritance (never MCP-writable).
        register(chat, "focus.half_life", FieldType.DURATION,
                "Half-life for exponential decay of per-chat conversational focus.");
        register(chat, "focus.peer_message_boost", FieldType.DOUBLE,
                "Focus boost applied when a new inbound peer message arrives.");
        register(chat, "focus.pickup_exponent", FieldType.DOUBLE,
                "Exponent shaping how strongly focus compresses pickup delay toward warm delays.");
        register(chat, "focus.warm_min_delay", FieldType.DURATION,
                "Minimum pickup delay when focus is high (active conversation).");
        register(chat, "focus.warm_max_delay", FieldType.DURATION,
                "Maximum pickup delay when focus is high (active conversation).");
        register(chat, "focus.high_focus_mean_hold", FieldType.DURATION,
                "Mean viewport hold duration after sending when focus is high.");
        register(chat, "focus.low_focus_mean_hold", FieldType.DURATION,
                "Mean viewport hold duration after sending when focus is low.");
        // ADR 0011 §2: 3-tier behavioral takeover blackout cooldowns (never MCP-writable).
        register(chat, "takeover_cooldown.outgoing_message", FieldType.DURATION,
                "Behavioral blackout cooldown applied after a manual owner outgoing message (0s disables Envoy blackout).");
        register(chat, "takeover_cooldown.read_receipt", FieldType.DURATION,
                "Behavioral blackout cooldown applied after the owner reads the chat in Telegram (0s disables Envoy blackout).");
        register(chat, "takeover_cooldown.draft", FieldType.DURATION,
                "Behavioral blackout cooldown applied after the owner starts typing an unsent Telegram draft (0s disables Envoy blackout).");
        register(chat, "media_rules.unknown_media_action", FieldType.MEDIA_ACTION,
                "Fallback action when an unrecognized Telegram media type arrives.");
        registerMediaRuleFields(chat, "media_rules.photo", "photos");
        registerMediaRuleFields(chat, "media_rules.voice", "voice messages");
        registerMediaRuleFields(chat, "media_rules.audio", "audio files");
        registerMediaRuleFields(chat, "media_rules.video_note", "round video notes");
        registerMediaRuleFields(chat, "media_rules.video", "videos");
        registerMediaRuleFields(chat, "media_rules.gif", "GIF animations");
        register(chat, "media_rules.sticker.static_action", FieldType.MEDIA_ACTION,
                "Action taken when a static sticker is received.");
        register(chat, "media_rules.sticker.animated_action", FieldType.MEDIA_ACTION,
                "Action taken when an animated/video sticker is received.");
        register(chat, "media_rules.sticker.max_size_bytes", FieldType.LONG,
                "Maximum sticker file size in bytes before applying exceed_action.");
        register(chat, "media_rules.sticker.exceed_action", FieldType.MEDIA_ACTION,
                "Action taken when a sticker exceeds max_size_bytes.");
        register(chat, "media_rules.document.action", FieldType.MEDIA_ACTION,
                "Action taken when an allowed document attachment is received.");
        register(chat, "media_rules.document.max_size_bytes", FieldType.LONG,
                "Maximum document size in bytes before applying exceed_action.");
        register(chat, "media_rules.document.allowed_extensions", FieldType.STRING_LIST,
                "Allowlisted file extensions (e.g. .pdf, .txt) permitted for document extraction.");
        register(chat, "media_rules.document.allowed_mime_types", FieldType.STRING_LIST,
                "Allowlisted MIME types permitted for document extraction.");
        register(chat, "media_rules.document.exceed_action", FieldType.MEDIA_ACTION,
                "Action taken when a document exceeds max_size_bytes.");
        register(chat, "media_rules.document.disallowed_action", FieldType.MEDIA_ACTION,
                "Action taken when a document extension or MIME type is not allowlisted.");
        CHAT_FIELDS = Collections.unmodifiableMap(chat);

        Map<String, FieldSpec> profileAndModifier = new LinkedHashMap<>();
        register(profileAndModifier, "priority", FieldType.INTEGER,
                "Resolution priority; higher-priority profiles win conflicts and modifiers apply in priority order.");
        profileAndModifier.putAll(chat);
        PROFILE_AND_MODIFIER_FIELDS = Collections.unmodifiableMap(profileAndModifier);
    }

    private PolicyOverrideSchema() {}

    private static void register(Map<String, FieldSpec> map, String path, FieldType type, String description) {
        map.put(path, new FieldSpec(path, type, description));
    }

    private static void registerMediaRuleFields(Map<String, FieldSpec> map, String prefix, String mediaLabel) {
        register(map, prefix + ".action", FieldType.MEDIA_ACTION,
                "Action taken when incoming " + mediaLabel + " are within size and duration caps.");
        register(map, prefix + ".max_duration_sec", FieldType.INTEGER,
                "Maximum allowed duration in seconds for " + mediaLabel + " (0 for non-temporal media).");
        register(map, prefix + ".max_size_bytes", FieldType.LONG,
                "Maximum allowed file size in bytes for " + mediaLabel + ".");
        register(map, prefix + ".exceed_action", FieldType.MEDIA_ACTION,
                "Action taken when incoming " + mediaLabel + " exceed size or duration limits.");
    }

    public enum ScopeType {
        DEFAULTS("defaults", "defaults"),
        PRIMARY_PROFILE("primary_profile", "primary_profiles"),
        MODIFIER("modifier", "modifiers"),
        CHAT("chat", "chat_overrides");

        private final String dbValue;
        private final String yamlRootSection;

        ScopeType(String dbValue, String yamlRootSection) {
            this.dbValue = dbValue;
            this.yamlRootSection = yamlRootSection;
        }

        @JsonValue
        public String dbValue() {
            return dbValue;
        }

        public String yamlRootSection() {
            return yamlRootSection;
        }

        @JsonCreator
        public static ScopeType fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new PolicyValidationException("scope_type must not be blank");
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (ScopeType value : values()) {
                if (value.dbValue.equals(normalized)) {
                    return value;
                }
            }
            throw new PolicyValidationException("Unknown policy override scope_type: '" + raw + "'");
        }
    }

    public enum FieldType {
        BOOLEAN,
        INTEGER,
        LONG,
        DOUBLE,
        STRING,
        STRING_ALLOW_BLANK,
        DURATION,
        STRING_LIST,
        AVAILABILITY_WINDOWS,
        POLICY_MODE,
        REASONING_EFFORT,
        CACHE_TTL,
        EARLY_READ_MODE,
        MEDIA_ACTION,
        STYLE_PROFILE
    }

    public record FieldSpec(String fieldPath, FieldType type, String description) {}

    public static Map<String, FieldSpec> fieldsFor(ScopeType scopeType) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        return switch (scopeType) {
            case DEFAULTS -> DEFAULTS_FIELDS;
            case PRIMARY_PROFILE, MODIFIER -> PROFILE_AND_MODIFIER_FIELDS;
            case CHAT -> CHAT_FIELDS;
        };
    }

    public static List<String> allowedFieldPaths(ScopeType scopeType) {
        return List.copyOf(fieldsFor(scopeType).keySet());
    }

    public static String validateScopeKey(
            ScopeType scopeType, String rawScopeKey, PolicyCatalog baselineCatalog) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        Objects.requireNonNull(baselineCatalog, "baselineCatalog must not be null");
        if (rawScopeKey == null || rawScopeKey.isBlank()) {
            throw new PolicyValidationException("scope_key must not be blank for scope_type '" + scopeType.dbValue() + "'");
        }
        String key = rawScopeKey.trim();
        return switch (scopeType) {
            case DEFAULTS -> {
                if (!DEFAULTS_SCOPE_KEY.equals(key)) {
                    throw new PolicyValidationException(
                            "defaults scope_key must be '" + DEFAULTS_SCOPE_KEY + "', got: '" + rawScopeKey + "'");
                }
                yield DEFAULTS_SCOPE_KEY;
            }
            case PRIMARY_PROFILE -> {
                if (!baselineCatalog.primaryProfiles().containsKey(key)) {
                    throw new PolicyValidationException(
                            "Unknown primary_profile scope_key '" + key + "' (must be defined in policies.yaml)");
                }
                yield key;
            }
            case MODIFIER -> {
                if (!baselineCatalog.modifiers().containsKey(key)) {
                    throw new PolicyValidationException(
                            "Unknown modifier scope_key '" + key + "' (must be defined in policies.yaml)");
                }
                yield key;
            }
            case CHAT -> {
                long parsed;
                try {
                    parsed = Long.parseLong(key);
                } catch (NumberFormatException ex) {
                    throw new PolicyValidationException("chat scope_key must be a positive integer, got: '" + rawScopeKey + "'", ex);
                }
                if (parsed <= 0 || !Long.toString(parsed).equals(key)) {
                    throw new PolicyValidationException(
                            "chat scope_key must be a canonical positive integer string, got: '" + rawScopeKey + "'");
                }
                yield key;
            }
        };
    }

    public static FieldSpec validateFieldPath(ScopeType scopeType, String rawFieldPath) {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        if (rawFieldPath == null || rawFieldPath.isBlank()) {
            throw new PolicyValidationException("field_path must not be blank");
        }
        String path = rawFieldPath.trim();
        Map<String, FieldSpec> allowed = fieldsFor(scopeType);
        FieldSpec spec = allowed.get(path);
        if (spec != null) {
            return spec;
        }
        String prefix = path + ".";
        boolean isContainer = allowed.keySet().stream().anyMatch(candidate -> candidate.startsWith(prefix));
        if (isContainer) {
            throw new PolicyValidationException(
                    "field_path '" + path + "' is a container object; only canonical leaf paths are allowed");
        }
        throw new PolicyValidationException(
                "Unsupported field_path '" + path + "' for scope_type '" + scopeType.dbValue() + "'");
    }

    public static JsonNode validateAndNormalizeValue(
            FieldSpec spec, JsonNode rawValue, JsonMapper jsonMapper) {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        if (rawValue == null || rawValue.isNull() || rawValue.isMissingNode()) {
            throw new PolicyValidationException(
                    "Override value for '" + spec.fieldPath() + "' must not be null (use field reset to clear)");
        }
        String fieldPath = spec.fieldPath();
        return switch (spec.type()) {
            case BOOLEAN -> {
                if (!rawValue.isBoolean()) {
                    throw new PolicyValidationException(fieldPath + " must be a JSON boolean");
                }
                yield jsonMapper.getNodeFactory().booleanNode(rawValue.asBoolean());
            }
            case INTEGER -> {
                if (!rawValue.isIntegralNumber() || !rawValue.canConvertToInt()) {
                    throw new PolicyValidationException(fieldPath + " must be a 32-bit JSON integer");
                }
                yield jsonMapper.getNodeFactory().numberNode(rawValue.asInt());
            }
            case LONG -> {
                if (!rawValue.isIntegralNumber() || !rawValue.canConvertToLong()) {
                    throw new PolicyValidationException(fieldPath + " must be a 64-bit JSON integer");
                }
                yield jsonMapper.getNodeFactory().numberNode(rawValue.asLong());
            }
            case DOUBLE -> {
                if (!rawValue.isNumber() || !Double.isFinite(rawValue.asDouble())) {
                    throw new PolicyValidationException(fieldPath + " must be a finite JSON number");
                }
                yield jsonMapper.getNodeFactory().numberNode(rawValue.asDouble());
            }
            case STRING -> {
                if (!rawValue.isString() || rawValue.asString().isBlank()) {
                    throw new PolicyValidationException(fieldPath + " must be a non-blank JSON string");
                }
                yield StringNode.valueOf(rawValue.asString().trim());
            }
            case STRING_ALLOW_BLANK -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a JSON string");
                }
                yield StringNode.valueOf(rawValue.asString().trim());
            }
            case DURATION -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a duration string");
                }
                String trimmed = rawValue.asString().trim();
                DurationParser.parseNonNegative(trimmed, fieldPath);
                yield StringNode.valueOf(trimmed);
            }
            case POLICY_MODE -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a policy mode string");
                }
                yield StringNode.valueOf(parseEnum(() -> PolicyMode.fromYaml(rawValue.asString()).yamlValue()));
            }
            case REASONING_EFFORT -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a reasoning_effort string");
                }
                yield StringNode.valueOf(parseEnum(() -> ReasoningEffort.fromYaml(rawValue.asString()).yamlValue()));
            }
            case CACHE_TTL -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a cache_ttl string");
                }
                yield StringNode.valueOf(parseEnum(() -> CacheTtl.fromYaml(rawValue.asString()).yamlValue()));
            }
            case EARLY_READ_MODE -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be an early_read_before_llm string");
                }
                yield StringNode.valueOf(parseEnum(() -> EarlyReadMode.fromYaml(rawValue.asString()).yamlValue()));
            }
            case MEDIA_ACTION -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a media action string");
                }
                yield StringNode.valueOf(parseEnum(() -> MediaAction.fromYaml(rawValue.asString()).yamlValue()));
            }
            case STYLE_PROFILE -> {
                if (!rawValue.isString()) {
                    throw new PolicyValidationException(fieldPath + " must be a style_profile string");
                }
                yield StringNode.valueOf(PolicyCatalog.validateAndNormalizeStyleProfile(
                        rawValue.asString(), fieldPath));
            }
            case STRING_LIST -> {
                if (!rawValue.isArray()) {
                    throw new PolicyValidationException(fieldPath + " must be a JSON array of strings");
                }
                ArrayNode out = jsonMapper.createArrayNode();
                for (JsonNode element : rawValue) {
                    if (element == null || !element.isString() || element.asString().isBlank()) {
                        throw new PolicyValidationException(
                                fieldPath + " must contain only non-blank strings");
                    }
                    out.add(element.asString().trim());
                }
                yield out;
            }
            case AVAILABILITY_WINDOWS -> {
                if (!rawValue.isArray() || rawValue.isEmpty()) {
                    throw new PolicyValidationException(
                            fieldPath + " must be a non-empty JSON array of HH:MM-HH:MM windows");
                }
                List<String> specs = new java.util.ArrayList<>(rawValue.size());
                for (JsonNode element : rawValue) {
                    if (element == null || !element.isString() || element.asString().isBlank()) {
                        throw new PolicyValidationException(
                                fieldPath + " entries must be non-blank HH:MM-HH:MM strings");
                    }
                    specs.add(element.asString().trim());
                }
                List<AvailabilityWindow> parsed = AvailabilityWindow.parseList(specs, fieldPath);
                ArrayNode out = jsonMapper.createArrayNode();
                for (AvailabilityWindow window : parsed) {
                    out.add(window.toString());
                }
                yield out;
            }
        };
    }

    private static String parseEnum(java.util.function.Supplier<String> parser) {
        try {
            return parser.get();
        } catch (IllegalArgumentException ex) {
            throw new PolicyValidationException(ex.getMessage(), ex);
        }
    }

    public static void setNestedLeaf(
            ObjectNode root,
            ScopeType scopeType,
            String scopeKey,
            String fieldPath,
            JsonNode value) {
        Objects.requireNonNull(root, "root must not be null");
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        Objects.requireNonNull(fieldPath, "fieldPath must not be null");
        Objects.requireNonNull(value, "value must not be null");

        ObjectNode target = ensureScopeObject(root, scopeType, scopeKey);
        String[] segments = fieldPath.split("\\.");
        for (int i = 0; i < segments.length - 1; i++) {
            target = ensureObjectChild(target, segments[i]);
        }
        target.set(segments[segments.length - 1], value.deepCopy());
    }

    public static JsonNode readNestedLeaf(
            JsonNode root, ScopeType scopeType, String scopeKey, String fieldPath) {
        if (root == null || root.isNull() || root.isMissingNode()) {
            return null;
        }
        JsonNode scopeNode = switch (scopeType) {
            case DEFAULTS -> root.get(ScopeType.DEFAULTS.yamlRootSection());
            case PRIMARY_PROFILE, MODIFIER, CHAT -> {
                JsonNode section = root.get(scopeType.yamlRootSection());
                yield (section == null || !section.isObject()) ? null : section.get(scopeKey);
            }
        };
        if (scopeNode == null || scopeNode.isNull() || scopeNode.isMissingNode()) {
            return null;
        }
        JsonNode cursor = scopeNode;
        String[] segments = fieldPath.split("\\.");
        for (String segment : segments) {
            if (cursor == null || !cursor.isObject()) {
                return null;
            }
            cursor = cursor.get(segment);
        }
        return (cursor == null || cursor.isMissingNode() || cursor.isNull()) ? null : cursor;
    }

    private static ObjectNode ensureScopeObject(ObjectNode root, ScopeType scopeType, String scopeKey) {
        if (scopeType == ScopeType.DEFAULTS) {
            return ensureObjectChild(root, ScopeType.DEFAULTS.yamlRootSection());
        }
        ObjectNode section = ensureObjectChild(root, scopeType.yamlRootSection());
        return ensureObjectChild(section, scopeKey);
    }

    private static ObjectNode ensureObjectChild(ObjectNode parent, String childName) {
        JsonNode existing = parent.get(childName);
        if (existing instanceof ObjectNode objectChild) {
            return objectChild;
        }
        ObjectNode created = parent.objectNode();
        parent.set(childName, created);
        return created;
    }
}
