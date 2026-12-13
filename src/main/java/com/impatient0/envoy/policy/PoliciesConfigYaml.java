package com.impatient0.envoy.policy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * Raw Jackson 3 YAML deserialization DTOs for {@code config/policies.yaml} (ADR 0004, ADR 0005).
 */
final class PoliciesConfigYaml {

    private PoliciesConfigYaml() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Root(
            @JsonProperty("defaults") DefaultsYaml defaults,
            @JsonProperty("toolpacks") Map<String, ToolpackYaml> toolpacks,
            @JsonProperty("primary_profiles") Map<String, PrimaryProfileYaml> primaryProfiles,
            @JsonProperty("modifiers") Map<String, ModifierYaml> modifiers,
            @JsonProperty("chat_overrides") Map<Long, PolicyPatchYaml> chatOverrides) {}

    record DefaultsYaml(
            @JsonProperty("allow_untagged_active_mode") Boolean allowUntaggedActiveMode,
            @JsonProperty("typing_patience") Double typingPatience,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("allow_emergency_quiet_hours_bypass") Boolean allowEmergencyQuietHoursBypass,
            @JsonProperty("availability_jitter") String availabilityJitter,
            @JsonProperty("takeover_cooldown") TakeoverCooldownYaml takeoverCooldown,
            @JsonProperty("burst_settle") BurstSettleYaml burstSettle,
            @JsonProperty("focus") FocusYaml focus,
            @JsonProperty("urgent_min_delay") String urgentMinDelay,
            @JsonProperty("urgent_max_delay") String urgentMaxDelay,
            @JsonProperty("emergency_min_delay") String emergencyMinDelay,
            @JsonProperty("emergency_max_delay") String emergencyMaxDelay,
            @JsonProperty("semantic_classifier") SemanticClassifierYaml semanticClassifier,
            @JsonProperty("style_profile") String styleProfile,
            @JsonProperty("style_curator") StyleCuratorYaml styleCurator,
            @JsonProperty("recent_in_chat_window") String recentInChatWindow,
            @JsonProperty("style_sample_turns") Integer styleSampleTurns,
            @JsonProperty("stt_model") String sttModel,
            @JsonProperty("stt_extract_tone") Boolean sttExtractTone,
            @JsonProperty("vision_summary_model") String visionSummaryModel,
            @JsonProperty("initial_history_budget_tokens") Integer initialHistoryBudgetTokens,
            @JsonProperty("dynamic_context_budget_tokens") Integer dynamicContextBudgetTokens,
            @JsonProperty("cold_start_multiturn_owner_turns") Integer coldStartMultiturnOwnerTurns) {}

    record BurstSettleYaml(
            @JsonProperty("base_min") String baseMin,
            @JsonProperty("base_max") String baseMax,
            @JsonProperty("typing_extend") String typingExtend,
            @JsonProperty("max_wait") String maxWait,
            @JsonProperty("media_grace") String mediaGrace) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FocusYaml(
            @JsonProperty("half_life") String halfLife,
            @JsonProperty("peer_message_boost") Double peerMessageBoost,
            @JsonProperty("ack_boost") Double ackBoost,
            @JsonProperty("in_chat_reconcile_focus") Double inChatReconcileFocus,
            @JsonProperty("pickup_exponent") Double pickupExponent,
            @JsonProperty("warm_min_delay") String warmMinDelay,
            @JsonProperty("warm_max_delay") String warmMaxDelay,
            @JsonProperty("high_focus_mean_hold") String highFocusMeanHold,
            @JsonProperty("low_focus_mean_hold") String lowFocusMeanHold,
            @JsonProperty("max_hold") String maxHold,
            @JsonProperty("hold_shape") Double holdShape,
            @JsonProperty("low_focus_mean_offline") String lowFocusMeanOffline,
            @JsonProperty("high_focus_mean_offline") String highFocusMeanOffline,
            @JsonProperty("min_offline") String minOffline,
            @JsonProperty("max_offline") String maxOffline,
            @JsonProperty("early_read_headroom") String earlyReadHeadroom,
            @JsonProperty("read_beat_min") String readBeatMin,
            @JsonProperty("read_beat_max") String readBeatMax,
            @JsonProperty("read_beat_cps") Double readBeatCps) {}

    record SemanticClassifierYaml(
            @JsonProperty("model") String model,
            @JsonProperty("timeout") String timeout,
            @JsonProperty("max_tokens") Integer maxTokens,
            @JsonProperty("urgency_enabled") Boolean urgencyEnabled,
            @JsonProperty("pacing_enabled") Boolean pacingEnabled,
            @JsonProperty("pacing_timeout") String pacingTimeout,
            @JsonProperty("dwell_boosts") LabelWeightsYaml dwellBoosts,
            @JsonProperty("patience_values") LabelWeightsYaml patienceValues) {}

    record LabelWeightsYaml(
            @JsonProperty("low") Double low,
            @JsonProperty("normal") Double normal,
            @JsonProperty("high") Double high) {}

    record StyleCuratorYaml(
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") ReasoningEffort reasoningEffort,
            @JsonProperty("max_candidate_snippets") Integer maxCandidateSnippets,
            @JsonProperty("max_prompt_gap") String maxPromptGap,
            @JsonProperty("target_excerpts") Integer targetExcerpts,
            @JsonProperty("refresh_min_new_turns") Integer refreshMinNewTurns,
            @JsonProperty("refresh_interval") String refreshInterval,
            @JsonProperty("instructions") String instructions,
            @JsonProperty("max_exchange_turns") Integer maxExchangeTurns,
            @JsonProperty("pragmatics_enabled") Boolean pragmaticsEnabled,
            @JsonProperty("max_stickers_per_chat") Integer maxStickersPerChat,
            @JsonProperty("max_emojis_per_chat") Integer maxEmojisPerChat,
            @JsonProperty("max_reactions_per_chat") Integer maxReactionsPerChat) {}

    record ToolpackYaml(@JsonProperty("tools") List<String> tools) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TakeoverCooldownYaml(
            @JsonProperty("outgoing_message") String outgoingMessage,
            @JsonProperty("read_receipt") String readReceipt,
            @JsonProperty("draft") String draft) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FocusPatchYaml(
            @JsonProperty("half_life") String halfLife,
            @JsonProperty("peer_message_boost") Double peerMessageBoost,
            @JsonProperty("pickup_exponent") Double pickupExponent,
            @JsonProperty("warm_min_delay") String warmMinDelay,
            @JsonProperty("warm_max_delay") String warmMaxDelay,
            @JsonProperty("high_focus_mean_hold") String highFocusMeanHold,
            @JsonProperty("low_focus_mean_hold") String lowFocusMeanHold) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PrimaryProfileYaml(
            @JsonProperty("description") String description,
            @JsonProperty("priority") Integer priority,
            @JsonProperty("mode") PolicyMode mode,
            @JsonProperty("honcho_sync") Boolean honchoSync,
            @JsonProperty("allowed_honcho_scopes") List<String> allowedHonchoScopes,
            @JsonProperty("toolpack") String toolpack,
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") ReasoningEffort reasoningEffort,
            @JsonProperty("cache_ttl") CacheTtl cacheTtl,
            @JsonProperty("session_idle_ttl") String sessionIdleTtl,
            @JsonProperty("cold_start_voice_notes") List<String> coldStartVoiceNotes,
            @JsonProperty("instructions") List<String> instructions,
            @JsonProperty("pickup_curve") PickupCurveYaml pickupCurve,
            @JsonProperty("media_rules") MediaRulesYaml mediaRules,
            @JsonProperty("early_read_before_llm") EarlyReadMode earlyReadBeforeLlm,
            @JsonProperty("style_sample_turns") Integer styleSampleTurns,
            @JsonProperty("stt_model") String sttModel,
            @JsonProperty("stt_extract_tone") Boolean sttExtractTone,
            @JsonProperty("vision_summary_model") String visionSummaryModel,
            @JsonProperty("initial_history_budget_tokens") Integer initialHistoryBudgetTokens,
            @JsonProperty("dynamic_context_budget_tokens") Integer dynamicContextBudgetTokens,
            @JsonProperty("typing_patience") Double typingPatience,
            @JsonProperty("focus") FocusPatchYaml focus,
            @JsonProperty("takeover_cooldown") TakeoverCooldownYaml takeoverCooldown,
            @JsonProperty("style_profile") String styleProfile) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ModifierYaml(
            @JsonProperty("description") String description,
            @JsonProperty("priority") Integer priority,
            @JsonProperty("mode") PolicyMode mode,
            @JsonProperty("honcho_sync") Boolean honchoSync,
            @JsonProperty("allowed_honcho_scopes") List<String> allowedHonchoScopes,
            @JsonProperty("toolpack") String toolpack,
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") ReasoningEffort reasoningEffort,
            @JsonProperty("cache_ttl") CacheTtl cacheTtl,
            @JsonProperty("session_idle_ttl") String sessionIdleTtl,
            @JsonProperty("cold_start_voice_notes") List<String> coldStartVoiceNotes,
            @JsonProperty("instructions") List<String> instructions,
            @JsonProperty("pickup_curve") PickupCurveYaml pickupCurve,
            @JsonProperty("media_rules") MediaRulesYaml mediaRules,
            @JsonProperty("early_read_before_llm") EarlyReadMode earlyReadBeforeLlm,
            @JsonProperty("style_sample_turns") Integer styleSampleTurns,
            @JsonProperty("stt_model") String sttModel,
            @JsonProperty("stt_extract_tone") Boolean sttExtractTone,
            @JsonProperty("vision_summary_model") String visionSummaryModel,
            @JsonProperty("initial_history_budget_tokens") Integer initialHistoryBudgetTokens,
            @JsonProperty("dynamic_context_budget_tokens") Integer dynamicContextBudgetTokens,
            @JsonProperty("typing_patience") Double typingPatience,
            @JsonProperty("focus") FocusPatchYaml focus,
            @JsonProperty("takeover_cooldown") TakeoverCooldownYaml takeoverCooldown,
            @JsonProperty("style_profile") String styleProfile) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PolicyPatchYaml(
            @JsonProperty("mode") PolicyMode mode,
            @JsonProperty("honcho_sync") Boolean honchoSync,
            @JsonProperty("allowed_honcho_scopes") List<String> allowedHonchoScopes,
            @JsonProperty("toolpack") String toolpack,
            @JsonProperty("model") String model,
            @JsonProperty("reasoning_effort") ReasoningEffort reasoningEffort,
            @JsonProperty("cache_ttl") CacheTtl cacheTtl,
            @JsonProperty("session_idle_ttl") String sessionIdleTtl,
            @JsonProperty("cold_start_voice_notes") List<String> coldStartVoiceNotes,
            @JsonProperty("instructions") List<String> instructions,
            @JsonProperty("pickup_curve") PickupCurveYaml pickupCurve,
            @JsonProperty("media_rules") MediaRulesYaml mediaRules,
            @JsonProperty("early_read_before_llm") EarlyReadMode earlyReadBeforeLlm,
            @JsonProperty("style_sample_turns") Integer styleSampleTurns,
            @JsonProperty("stt_model") String sttModel,
            @JsonProperty("stt_extract_tone") Boolean sttExtractTone,
            @JsonProperty("vision_summary_model") String visionSummaryModel,
            @JsonProperty("initial_history_budget_tokens") Integer initialHistoryBudgetTokens,
            @JsonProperty("dynamic_context_budget_tokens") Integer dynamicContextBudgetTokens,
            @JsonProperty("typing_patience") Double typingPatience,
            @JsonProperty("focus") FocusPatchYaml focus,
            @JsonProperty("takeover_cooldown") TakeoverCooldownYaml takeoverCooldown,
            @JsonProperty("style_profile") String styleProfile) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PickupCurveYaml(
            @JsonProperty("min_delay") String minDelay,
            @JsonProperty("max_delay") String maxDelay,
            @JsonProperty("urgency_multiplier") Double urgencyMultiplier,
            @JsonProperty("availability_windows") List<String> availabilityWindows,
            @JsonProperty("allow_emergency_quiet_hours_bypass") Boolean allowEmergencyQuietHoursBypass) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MediaRulesYaml(
            @JsonProperty("unknown_media_action") MediaAction unknownMediaAction,
            @JsonProperty("photo") MediaRuleYaml photo,
            @JsonProperty("voice") MediaRuleYaml voice,
            @JsonProperty("audio") MediaRuleYaml audio,
            @JsonProperty("video_note") MediaRuleYaml videoNote,
            @JsonProperty("video") MediaRuleYaml video,
            @JsonProperty("gif") MediaRuleYaml gif,
            @JsonProperty("sticker") StickerRuleYaml sticker,
            @JsonProperty("document") DocumentRuleYaml document) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MediaRuleYaml(
            @JsonProperty("action") MediaAction action,
            @JsonProperty("max_duration_sec") Integer maxDurationSec,
            @JsonProperty("max_size_bytes") Long maxSizeBytes,
            @JsonProperty("exceed_action") MediaAction exceedAction) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record StickerRuleYaml(
            @JsonProperty("static_action") MediaAction staticAction,
            @JsonProperty("animated_action") MediaAction animatedAction,
            @JsonProperty("max_size_bytes") Long maxSizeBytes,
            @JsonProperty("exceed_action") MediaAction exceedAction) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record DocumentRuleYaml(
            @JsonProperty("action") MediaAction action,
            @JsonProperty("max_size_bytes") Long maxSizeBytes,
            @JsonProperty("allowed_extensions") List<String> allowedExtensions,
            @JsonProperty("allowed_mime_types") List<String> allowedMimeTypes,
            @JsonProperty("exceed_action") MediaAction exceedAction,
            @JsonProperty("disallowed_action") MediaAction disallowedAction) {}
}
