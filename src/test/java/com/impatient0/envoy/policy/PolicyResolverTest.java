package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class PolicyResolverTest {

    private final PolicyLoader loader = new PolicyLoader();

    @Test
    void fallsBackToFailClosedUntaggedWhenNoPrimaryTagMatches() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = new PolicyResolver(catalog);

        ResolvedPolicy empty = resolver.resolve(1001L, List.of());
        ResolvedPolicy nullTags = resolver.resolve(1002L, null);
        ResolvedPolicy unknownOnly = resolver.resolve(1003L, List.of("gym", "berlin"));

        for (ResolvedPolicy resolved : List.of(empty, nullTags, unknownOnly)) {
            assertThat(resolved.primaryTag()).isEqualTo("untagged");
            assertThat(resolved.mode()).isEqualTo(PolicyMode.IGNORE);
            assertThat(resolved.honchoSync()).isFalse();
            assertThat(resolved.allowedHonchoScopes()).isEmpty();
            assertThat(resolved.appliedModifiers()).isEmpty();
        }
    }

    @Test
    void selectsHighestPriorityPrimaryProfileRegardlessOfInputTagOrder() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver resolver = new PolicyResolver(catalog);

        ResolvedPolicy orderA = resolver.resolve(2001L, List.of("friend", "colleague", "client", "friend"));
        ResolvedPolicy orderB = resolver.resolve(2001L, List.of("client", "friend", "colleague"));

        assertThat(orderA).isEqualTo(orderB);
        assertThat(orderA.primaryTag()).isEqualTo("client");
        assertThat(orderA.mode()).isEqualTo(PolicyMode.AUTONOMOUS);
        assertThat(orderA.allowedHonchoScopes()).containsExactly("work");
    }

    @Test
    void breaksEqualPrimaryPriorityTiesLexicographically() {
        String yaml = """
                toolpacks:
                  none:
                    tools: []
                  personal:
                    tools: [read_chat]
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  beta:
                    priority: 25
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: [work]
                    toolpack: personal
                    model: model-beta
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: process, max_size_bytes: 1000, exceed_action: ignore }
                      voice: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      audio: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video_note: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 10, max_size_bytes: 1000, exceed_action: ignore }
                      sticker: { static_action: process, animated_action: process, max_size_bytes: 1000, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  alpha:
                    priority: 25
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: [personal]
                    toolpack: personal
                    model: model-alpha
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: process, max_size_bytes: 1000, exceed_action: ignore }
                      voice: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      audio: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video_note: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      video: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 10, max_size_bytes: 1000, exceed_action: ignore }
                      sticker: { static_action: process, animated_action: process, max_size_bytes: 1000, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                """;
        PolicyResolver resolver = new PolicyResolver(loader.loadYaml(yaml));

        ResolvedPolicy a = resolver.resolve(1L, List.of("beta", "alpha"));
        ResolvedPolicy b = resolver.resolve(1L, List.of("alpha", "beta"));

        assertThat(a).isEqualTo(b);
        assertThat(a.primaryTag()).isEqualTo("alpha");
        assertThat(a.model()).isEqualTo("model-alpha");
    }

    @Test
    void appliesModifiersInAscendingPriorityOrderAndChatOverrideLast() {
        PolicyCatalog base = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog withOverride = new PolicyCatalog(
                base.toolpacks(),
                base.primaryProfiles(),
                base.modifiers(),
                java.util.Map.of(
                        555L,
                        new PolicyCatalog.PolicyPatch(
                                PolicyMode.SHADOW_DRAFT,
                                null,
                                null,
                                null,
                                "claude-opus-5-5",
                                ReasoningEffort.HIGH,
                                null,
                                null,
                                null,
                                List.of("Client NDA: never discuss project Falcon timeline."),
                                null,
                                null)));
        PolicyResolver resolver = new PolicyResolver(withOverride);

        ResolvedPolicy order1 = resolver.resolve(
                555L, List.of("no_honcho", "instant_pickup", "1h_cache", "vip", "friend", "unknown_tag"));
        ResolvedPolicy order2 = resolver.resolve(
                555L, List.of("friend", "vip", "1h_cache", "instant_pickup", "no_honcho"));

        assertThat(order1).isEqualTo(order2);
        assertThat(order1.primaryTag()).isEqualTo("friend");
        assertThat(order1.appliedModifiers()).containsExactly("vip", "1h_cache", "instant_pickup", "no_honcho");
        assertThat(order1.chatOverrideApplied()).isTrue();

        // instant_pickup (30) beats vip (10) on pickup delays while vip + friend union to 24h availability and emergency bypass=true.
        assertThat(order1.pickupCurve().minDelay()).isEqualTo(Duration.ZERO);
        assertThat(order1.pickupCurve().maxDelay()).isEqualTo(Duration.ofSeconds(5));
        assertThat(order1.availabilityWindows()).containsExactly(AvailabilityWindow.ALWAYS_AVAILABLE);
        assertThat(order1.allowEmergencyQuietHoursBypass()).isTrue();
        assertThat(order1.cacheTtl()).isEqualTo(CacheTtl.ONE_HOUR);
        assertThat(order1.sessionIdleTtl()).isEqualTo(Duration.ofHours(1));
        assertThat(order1.honchoSync()).isFalse();
        assertThat(order1.allowedHonchoScopes()).isEmpty();
        // chat_override applies last
        assertThat(order1.mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(order1.model()).isEqualTo("claude-opus-5-5");
        assertThat(order1.reasoningEffort()).isEqualTo(ReasoningEffort.HIGH);
        assertThat(order1.instructions()).containsExactly(
                "Do not invent false concrete claims about the owner's work, accounts, or recent events not present in chat history, memory, or owner profile; keep casual banter light and deflect naturally at a high level rather than escalating minor unknowns.",
                "Match the friend's energy and banter naturally: pick up jokes, teasing, and conversational hooks in the owner's voice instead of giving dry one-word confirmations, while still letting settled threads close cleanly.",
                "Client NDA: never discuss project Falcon timeline.");
    }

    @Test
    void composesPrimaryModifierAndPerChatInstructionsAdditively() {
        String yaml = """
                toolpacks:
                  none:
                    tools: []
                  client:
                    tools: [read_chat, send_message]
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  client:
                    priority: 40
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: [work]
                    toolpack: client
                    model: anthropic/claude-sonnet-5.5
                    reasoning_effort: medium
                    cache_ttl: 1h
                    session_idle_ttl: 1h
                    cold_start_voice_notes: []
                    instructions:
                      - "Primary client rule"
                    pickup_curve: { min_delay: 1m, max_delay: 10m, urgency_multiplier: 0.25 }
                    media_rules:
                      unknown_media_action: escalate
                      photo: { action: process, max_size_bytes: 1000, exceed_action: escalate }
                      voice: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: escalate }
                      audio: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: escalate }
                      video_note: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: escalate }
                      video: { action: process, max_duration_sec: 60, max_size_bytes: 1000, exceed_action: escalate }
                      gif: { action: ignore, max_duration_sec: 10, max_size_bytes: 1000, exceed_action: ignore }
                      sticker: { static_action: process, animated_action: process, max_size_bytes: 1000, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  vip:
                    priority: 10
                    instructions:
                      - "VIP priority handling"
                chat_overrides:
                  777:
                    instructions:
                      - "Chat-only secret context for Acme Corp"
                """;
        PolicyResolver resolver = new PolicyResolver(loader.loadYaml(yaml));

        ResolvedPolicy chat777 = resolver.resolve(777L, List.of("client", "vip"));
        assertThat(chat777.instructions()).containsExactly(
                "Primary client rule",
                "VIP priority handling",
                "Chat-only secret context for Acme Corp");

        ResolvedPolicy otherClient = resolver.resolve(888L, List.of("client", "vip"));
        assertThat(otherClient.instructions()).containsExactly(
                "Primary client rule",
                "VIP priority handling");
    }

    @Test
    void resolvesThreeTierAvailabilityWindowsUnionAndEmergencyBypassDisjunctiveOr() {
        String yaml = """
                default_availability_windows:
                  - "08:00-22:00"
                default_allow_emergency_quiet_hours_bypass: false
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  shadow:
                    priority: 10
                    mode: shadow_draft
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 1m, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve:
                      min_delay: 30s
                      max_delay: 5m
                      urgency_multiplier: 0.25
                      availability_windows: ["11:00-23:00"]
                      allow_emergency_quiet_hours_bypass: true
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  colleague:
                    priority: 30
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m2
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve:
                      min_delay: 2m
                      max_delay: 10m
                      urgency_multiplier: 0.3
                      availability_windows: ["08:00-19:00"]
                      allow_emergency_quiet_hours_bypass: false
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  split_shift:
                    priority: 25
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m2
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve:
                      min_delay: 1m
                      max_delay: 5m
                      urgency_multiplier: 0.5
                      availability_windows: ["07:00-09:00", "21:00-01:00"]
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  vip:
                    priority: 10
                    pickup_curve:
                      availability_windows: ["00:00-23:59"]
                  night_block:
                    priority: 5
                    pickup_curve:
                      availability_windows: ["14:00-16:00"]
                      allow_emergency_quiet_hours_bypass: true
                chat_overrides:
                  999:
                    pickup_curve:
                      availability_windows: ["10:00-12:00", "15:00-17:00"]
                      allow_emergency_quiet_hours_bypass: false
                """;
        PolicyResolver resolver = new PolicyResolver(loader.loadYaml(yaml));

        // Tier 1: Global default fallback when matching tag does not specify windows or bypass.
        ResolvedPolicy shadowOnly = resolver.resolve(1L, List.of("shadow"));
        assertThat(shadowOnly.availabilityWindows()).containsExactly(AvailabilityWindow.parse("08:00-22:00"));
        assertThat(shadowOnly.allowEmergencyQuietHoursBypass()).isFalse();

        // Tier 2: Union across ALL matching primaries (colleague 08:00-19:00 ∪ friend 11:00-23:00 -> 08:00-23:00)
        // and disjunctive OR for emergency bypass (false || true -> true), even though colleague is winning primary.
        ResolvedPolicy colleagueFriend = resolver.resolve(2L, List.of("colleague", "friend"));
        assertThat(colleagueFriend.primaryTag()).isEqualTo("colleague");
        assertThat(colleagueFriend.availabilityWindows()).containsExactly(AvailabilityWindow.parse("08:00-23:00"));
        assertThat(colleagueFriend.allowEmergencyQuietHoursBypass()).isTrue();

        // Adding vip -> full 24h 00:00-23:59
        ResolvedPolicy colleagueFriendVip = resolver.resolve(3L, List.of("colleague", "friend", "vip"));
        assertThat(colleagueFriendVip.availabilityWindows()).containsExactly(AvailabilityWindow.ALWAYS_AVAILABLE);

        // Disconnected windows + overnight wrap preserved cleanly.
        ResolvedPolicy split = resolver.resolve(4L, List.of("split_shift", "night_block"));
        assertThat(split.availabilityWindows()).containsExactly(
                AvailabilityWindow.parse("07:00-09:00"),
                AvailabilityWindow.parse("14:00-16:00"),
                AvailabilityWindow.parse("21:00-01:00"));
        assertThat(split.allowEmergencyQuietHoursBypass()).isTrue();

        // Tier 3: Per-chat override replaces tag-resolved windows and emergency bypass.
        ResolvedPolicy overridden = resolver.resolve(999L, List.of("colleague", "friend", "vip"));
        assertThat(overridden.availabilityWindows()).containsExactly(
                AvailabilityWindow.parse("10:00-12:00"),
                AvailabilityWindow.parse("15:00-17:00"));
        assertThat(overridden.allowEmergencyQuietHoursBypass()).isFalse();
    }

    @Test
    void resolvesThreeTierSttAndVisionSummaryFieldsAcrossDefaultsProfilesModifiersAndOverrides() {
        PolicyCatalog seeded = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver seededResolver = new PolicyResolver(seeded);

        ResolvedPolicy friend = seededResolver.resolve(1L, List.of("friend"));
        assertThat(friend.sttModel()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(friend.sttExtractTone()).isTrue();
        assertThat(friend.visionSummaryModel()).isEqualTo("same");

        ResolvedPolicy colleague = seededResolver.resolve(2L, List.of("colleague"));
        assertThat(colleague.sttModel()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(colleague.sttExtractTone()).isFalse();
        assertThat(colleague.visionSummaryModel()).isEqualTo("same");

        String yaml = """
                defaults:
                  stt_model: default/stt
                  stt_extract_tone: false
                  vision_summary_model: default/vision
                  initial_history_budget_tokens: 15000
                  dynamic_context_budget_tokens: 28000
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    stt_extract_tone: true
                    initial_history_budget_tokens: 18000
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  hi_stt:
                    priority: 10
                    stt_model: modifier/stt
                    vision_summary_model: modifier/vision
                    dynamic_context_budget_tokens: 42000
                chat_overrides:
                  42:
                    stt_extract_tone: false
                    vision_summary_model: override/vision
                    initial_history_budget_tokens: 12000
                """;
        PolicyResolver resolver = new PolicyResolver(loader.loadYaml(yaml));

        ResolvedPolicy baseFriend = resolver.resolve(10L, List.of("friend"));
        assertThat(baseFriend.sttModel()).isEqualTo("default/stt");
        assertThat(baseFriend.sttExtractTone()).isTrue();
        assertThat(baseFriend.visionSummaryModel()).isEqualTo("default/vision");
        assertThat(baseFriend.initialHistoryBudgetTokens()).isEqualTo(18_000);
        assertThat(baseFriend.dynamicContextBudgetTokens()).isEqualTo(28_000);

        ResolvedPolicy modifiedFriend = resolver.resolve(10L, List.of("friend", "hi_stt"));
        assertThat(modifiedFriend.sttModel()).isEqualTo("modifier/stt");
        assertThat(modifiedFriend.sttExtractTone()).isTrue();
        assertThat(modifiedFriend.visionSummaryModel()).isEqualTo("modifier/vision");
        assertThat(modifiedFriend.initialHistoryBudgetTokens()).isEqualTo(18_000);
        assertThat(modifiedFriend.dynamicContextBudgetTokens()).isEqualTo(42_000);

        ResolvedPolicy overriddenFriend = resolver.resolve(42L, List.of("friend", "hi_stt"));
        assertThat(overriddenFriend.sttModel()).isEqualTo("modifier/stt");
        assertThat(overriddenFriend.sttExtractTone()).isFalse();
        assertThat(overriddenFriend.visionSummaryModel()).isEqualTo("override/vision");
        assertThat(overriddenFriend.initialHistoryBudgetTokens()).isEqualTo(12_000);
        assertThat(overriddenFriend.dynamicContextBudgetTokens()).isEqualTo(42_000);
    }

    @Test
    void composesShadowModifierAndResolvesThreeTierTypingPatienceAndModeOverride() {
        PolicyCatalog seeded = loader.load(Path.of("config/policies.yaml"));
        PolicyResolver seededResolver = new PolicyResolver(seeded);

        ResolvedPolicy friendShadow = seededResolver.resolve(101L, List.of("friend", "shadow"));
        assertThat(friendShadow.primaryTag()).isEqualTo("friend");
        assertThat(friendShadow.appliedModifiers()).containsExactly("shadow");
        assertThat(friendShadow.mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(friendShadow.model()).isEqualTo("moonshotai/kimi-k3.1-pro");
        assertThat(friendShadow.toolpack()).isEqualTo("personal");
        assertThat(friendShadow.allowedHonchoScopes()).containsExactly("personal_shareable");
        assertThat(friendShadow.typingPatience()).isEqualTo(0.65);

        ResolvedPolicy clientShadow = seededResolver.resolve(102L, List.of("client", "shadow"));
        assertThat(clientShadow.primaryTag()).isEqualTo("client");
        assertThat(clientShadow.appliedModifiers()).containsExactly("shadow");
        assertThat(clientShadow.mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(clientShadow.model()).isEqualTo("anthropic/claude-sonnet-5.5");
        assertThat(clientShadow.toolpack()).isEqualTo("client");
        assertThat(clientShadow.allowedHonchoScopes()).containsExactly("work");

        String yaml = """
                defaults:
                  typing_patience: 0.55
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    typing_patience: 0.70
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  patient:
                    priority: 10
                    typing_patience: 0.85
                chat_overrides:
                  42:
                    mode: shadow_draft
                    typing_patience: 0.95
                """;
        PolicyResolver customResolver = new PolicyResolver(loader.loadYaml(yaml));

        assertThat(customResolver.resolve(1L, List.of()).typingPatience()).isEqualTo(0.55);
        assertThat(customResolver.resolve(1L, List.of("friend")).typingPatience()).isEqualTo(0.70);
        assertThat(customResolver.resolve(1L, List.of("friend", "patient")).typingPatience()).isEqualTo(0.85);

        ResolvedPolicy chat42 = customResolver.resolve(42L, List.of("friend", "patient"));
        assertThat(chat42.typingPatience()).isEqualTo(0.95);
        assertThat(chat42.mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(chat42.chatOverrideApplied()).isTrue();
    }

    @Test
    void mergesThreeTierBehavioralFocusAcrossDefaultsPrimaryModifiersAndChat() {
        String yaml = """
                defaults:
                  focus:
                    half_life: 150s
                    peer_message_boost: 0.10
                    pickup_exponent: 1.0
                    warm_min_delay: 1s
                    warm_max_delay: 4s
                    high_focus_mean_hold: 75s
                    low_focus_mean_hold: 8s
                    max_hold: 240s
                toolpacks:
                  none: { tools: [] }
                  personal: { tools: [read_chat, send_message] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    focus:
                      half_life: 5m
                      warm_min_delay: 10s
                      warm_max_delay: 20s
                      high_focus_mean_hold: 150s
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  mod_low:
                    priority: 10
                    focus:
                      peer_message_boost: 0.22
                      pickup_exponent: 1.4
                  mod_high:
                    priority: 20
                    focus:
                      pickup_exponent: 2.1
                      low_focus_mean_hold: 15s
                chat_overrides:
                  777:
                    focus:
                      warm_min_delay: 12s
                """;
        PolicyResolver customResolver = new PolicyResolver(loader.loadYaml(yaml));

        // Untagged inherits defaults.focus cleanly
        ResolvedPolicy untagged = customResolver.resolve(1L, List.of());
        assertThat(untagged.focus().halfLife()).isEqualTo(Duration.ofSeconds(150));
        assertThat(untagged.focus().warmMinDelay()).isEqualTo(Duration.ofSeconds(1));

        // Friend overrides half_life, warm delays, high_focus_mean_hold while inheriting remaining defaults
        ResolvedPolicy friendOnly = customResolver.resolve(2L, List.of("friend"));
        assertThat(friendOnly.focus().halfLife()).isEqualTo(Duration.ofMinutes(5));
        assertThat(friendOnly.focus().warmMinDelay()).isEqualTo(Duration.ofSeconds(10));
        assertThat(friendOnly.focus().warmMaxDelay()).isEqualTo(Duration.ofSeconds(20));
        assertThat(friendOnly.focus().highFocusMeanHold()).isEqualTo(Duration.ofSeconds(150));
        assertThat(friendOnly.focus().lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(8));
        assertThat(friendOnly.focus().peerMessageBoost()).isEqualTo(0.10);

        // Modifiers apply in ascending priority order (mod_high beats mod_low on pickup_exponent)
        ResolvedPolicy withMods = customResolver.resolve(3L, List.of("friend", "mod_high", "mod_low"));
        assertThat(withMods.focus().peerMessageBoost()).isEqualTo(0.22);
        assertThat(withMods.focus().pickupExponent()).isEqualTo(2.1);
        assertThat(withMods.focus().lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(15));

        // Chat override applies last and inherits friend's warm_max_delay=20s cleanly
        ResolvedPolicy chat777 = customResolver.resolve(777L, List.of("friend", "mod_high", "mod_low"));
        assertThat(chat777.focus().warmMinDelay()).isEqualTo(Duration.ofSeconds(12));
        assertThat(chat777.focus().warmMaxDelay()).isEqualTo(Duration.ofSeconds(20));
        assertThat(chat777.focus().pickupExponent()).isEqualTo(2.1);
        assertThat(chat777.focus().maxHold()).isEqualTo(Duration.ofSeconds(240));
    }

    @Test
    void resolvesThreeTierTakeoverCooldownAndSafeUnknownTriggerFallback() {
        PolicyCatalog repoCatalog = new PolicyLoader().load(Path.of("config/policies.yaml"));
        PolicyResolver repoResolver = new PolicyResolver(repoCatalog);

        ResolvedPolicy friend = repoResolver.resolve(101L, List.of("friend"));
        assertThat(friend.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ofMinutes(15));
        assertThat(friend.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofMinutes(2));
        assertThat(friend.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(3));
        assertThat(friend.takeoverCooldownFor("unknown_trigger")).isEqualTo(Duration.ZERO);
        assertThat(friend.takeoverCooldownFor(null)).isEqualTo(Duration.ZERO);

        // instant_pickup disables outgoing_message blackout (0s) while keeping read_receipt and draft defaults.
        ResolvedPolicy instantFriend = repoResolver.resolve(102L, List.of("friend", "instant_pickup"));
        assertThat(instantFriend.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ZERO);
        assertThat(instantFriend.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofMinutes(2));
        assertThat(instantFriend.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(3));

        // Explicit 3-tier inheritance: defaults -> primary -> modifiers -> chat_overrides.
        PolicyLoader loader = new PolicyLoader();
        String yaml = """
                defaults:
                  takeover_cooldown:
                    outgoing_message: 15m
                    read_receipt: 2m
                    draft: 3m
                toolpacks:
                  none: { tools: [] }
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: ignore
                    honcho_sync: false
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: none
                    reasoning_effort: none
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve: { min_delay: 0s, max_delay: 0s, urgency_multiplier: 1.0 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: openai/gpt-5.4-mini
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    takeover_cooldown:
                      read_receipt: 4m
                    pickup_curve: { min_delay: 30s, max_delay: 5m, urgency_multiplier: 0.5 }
                    media_rules:
                      unknown_media_action: ignore
                      photo: { action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      voice: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      audio: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video_note: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      video: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      gif: { action: ignore, max_duration_sec: 0, max_size_bytes: 0, exceed_action: ignore }
                      sticker: { static_action: ignore, animated_action: ignore, max_size_bytes: 0, exceed_action: ignore }
                      document: { action: ignore, max_size_bytes: 0, allowed_extensions: [], allowed_mime_types: [], exceed_action: ignore, disallowed_action: ignore }
                modifiers:
                  fast:
                    priority: 10
                    takeover_cooldown:
                      outgoing_message: 0s
                      draft: 1m
                chat_overrides:
                  777:
                    takeover_cooldown:
                      outgoing_message: 5m
                """;
        PolicyResolver customResolver = new PolicyResolver(loader.loadYaml(yaml));

        ResolvedPolicy friendOnly = customResolver.resolve(1L, List.of("friend"));
        assertThat(friendOnly.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ofMinutes(15));
        assertThat(friendOnly.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofMinutes(4));
        assertThat(friendOnly.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(3));

        ResolvedPolicy withMod = customResolver.resolve(2L, List.of("friend", "fast"));
        assertThat(withMod.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ZERO);
        assertThat(withMod.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofMinutes(4));
        assertThat(withMod.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(1));

        ResolvedPolicy chat777 = customResolver.resolve(777L, List.of("friend", "fast"));
        assertThat(chat777.takeoverCooldownFor("outgoing_message")).isEqualTo(Duration.ofMinutes(5));
        assertThat(chat777.takeoverCooldownFor("read_receipt")).isEqualTo(Duration.ofMinutes(4));
        assertThat(chat777.takeoverCooldownFor("draft")).isEqualTo(Duration.ofMinutes(1));
    }
}
