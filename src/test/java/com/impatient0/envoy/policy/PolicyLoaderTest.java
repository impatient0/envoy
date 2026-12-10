package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PolicyLoaderTest {

    private final PolicyLoader loader = new PolicyLoader();

    @Test
    void loadsSeededPoliciesYamlWithAllProfilesModifiersAndToolpacks() {
        PolicyCatalog catalog = loader.load(Path.of("config/policies.yaml"));

        assertThat(catalog.primaryProfiles())
                .containsKeys("untagged", "friend", "colleague", "client")
                .doesNotContainKey("shadow");
        assertThat(catalog.modifiers())
                .containsKeys("vip", "1h_cache", "instant_pickup", "shadow", "no_honcho");
        assertThat(catalog.modifiers().get("shadow").priority()).isEqualTo(90);
        assertThat(catalog.modifiers().get("shadow").patch().mode()).isEqualTo(PolicyMode.SHADOW_DRAFT);
        assertThat(catalog.toolpacks())
                .containsKeys("none", "personal", "colleague", "client");

        PolicyCatalog.PrimaryProfile untagged = catalog.untaggedProfile();
        assertThat(untagged.mode()).isEqualTo(PolicyMode.IGNORE);
        assertThat(untagged.honchoSync()).isFalse();
        assertThat(untagged.allowedHonchoScopes()).isEmpty();
        assertThat(untagged.pickupCurve().availabilityWindows())
                .containsExactly(AvailabilityWindow.parse("08:00-23:30"));
        assertThat(untagged.pickupCurve().allowEmergencyQuietHoursBypass()).isFalse();

        PolicyCatalog.PrimaryProfile friend = catalog.primaryProfiles().get("friend");
        assertThat(friend.priority()).isEqualTo(20);
        assertThat(friend.mode()).isEqualTo(PolicyMode.AUTONOMOUS);
        assertThat(friend.honchoSync()).isTrue();
        assertThat(friend.allowedHonchoScopes()).containsExactly("personal_shareable");
        assertThat(friend.cacheTtl()).isEqualTo(CacheTtl.FIVE_MINUTES);
        assertThat(friend.sessionIdleTtl()).isEqualTo(Duration.ofMinutes(5));
        assertThat(friend.reasoningEffort()).isEqualTo(ReasoningEffort.LOW);
        assertThat(friend.pickupCurve().availabilityWindows())
                .containsExactly(AvailabilityWindow.parse("10:00-23:30"));
        assertThat(friend.pickupCurve().allowEmergencyQuietHoursBypass()).isTrue();
        assertThat(friend.sttModel()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(friend.sttExtractTone()).isTrue();
        assertThat(friend.visionSummaryModel()).isEqualTo("same");

        PolicyCatalog.Defaults defaults = catalog.defaults();
        assertThat(defaults.availabilityWindows())
                .containsExactly(AvailabilityWindow.parse("08:00-23:30"));
        assertThat(defaults.allowEmergencyQuietHoursBypass()).isFalse();
        assertThat(defaults.availabilityJitter()).isEqualTo(Duration.ofMinutes(20));
        assertThat(defaults.burstSettle().baseMin()).isEqualTo(Duration.ofSeconds(1));
        assertThat(defaults.burstSettle().baseMax()).isEqualTo(Duration.ofMillis(2500));
        assertThat(defaults.burstSettle().typingExtend()).isEqualTo(Duration.ofSeconds(4));
        assertThat(defaults.burstSettle().maxWait()).isEqualTo(Duration.ofSeconds(20));
        assertThat(defaults.burstSettle().mediaGrace()).isEqualTo(Duration.ofMillis(2500));
        assertThat(defaults.focus().halfLife()).isEqualTo(Duration.ofSeconds(150));
        assertThat(defaults.focus().peerMessageBoost()).isEqualTo(0.10);
        assertThat(defaults.focus().ackBoost()).isEqualTo(0.15);
        assertThat(defaults.focus().inChatReconcileFocus()).isEqualTo(0.75);
        assertThat(defaults.focus().pickupExponent()).isEqualTo(1.0);
        assertThat(defaults.focus().highFocusMeanHold()).isEqualTo(Duration.ofSeconds(75));
        assertThat(defaults.focus().lowFocusMeanHold()).isEqualTo(Duration.ofSeconds(8));
        assertThat(defaults.focus().maxHold()).isEqualTo(Duration.ofSeconds(240));
        assertThat(defaults.focus().holdShape()).isEqualTo(1.8);
        assertThat(defaults.focus().earlyReadHeadroom()).isEqualTo(Duration.ofSeconds(45));
        assertThat(defaults.focus().readBeatMin()).isEqualTo(Duration.ofMillis(1200));
        assertThat(defaults.focus().readBeatMax()).isEqualTo(Duration.ofMillis(4500));
        assertThat(defaults.focus().readBeatCps()).isEqualTo(35.0);
        assertThat(defaults.urgentMinDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(defaults.urgentMaxDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(defaults.emergencyMinDelay()).isEqualTo(Duration.ZERO);
        assertThat(defaults.emergencyMaxDelay()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.semanticClassifier().urgencyEnabled()).isFalse();
        assertThat(defaults.semanticClassifier().pacingEnabled()).isFalse();
        assertThat(defaults.semanticClassifier().model()).isEmpty();
        assertThat(defaults.semanticClassifier().timeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.semanticClassifier().maxTokens()).isEqualTo(48);
        assertThat(defaults.semanticClassifier().pacingTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(defaults.recentInChatWindow()).isEqualTo(Duration.ofSeconds(10));
        assertThat(defaults.styleSampleTurns()).isEqualTo(8);
        assertThat(defaults.sttModel()).isEqualTo("google/gemini-3-flash-preview");
        assertThat(defaults.sttExtractTone()).isFalse();
        assertThat(defaults.visionSummaryModel()).isEqualTo("same");
        assertThat(defaults.initialHistoryBudgetTokens()).isEqualTo(20_000);
        assertThat(defaults.dynamicContextBudgetTokens()).isEqualTo(35_000);
        assertThat(defaults.allowUntaggedActiveMode()).isFalse();
        assertThat(defaults.typingPatience()).isEqualTo(0.65);
        assertThat(friend.earlyReadBeforeLlm()).isEqualTo(EarlyReadMode.ALWAYS_AFTER_MEDIA_GATE);
        assertThat(catalog.primaryProfiles().get("client").earlyReadBeforeLlm()).isEqualTo(EarlyReadMode.IN_CHAT_ONLY);
        assertThat(catalog.primaryProfiles().get("colleague").earlyReadBeforeLlm()).isEqualTo(EarlyReadMode.IN_CHAT_ONLY);
        assertThat(untagged.earlyReadBeforeLlm()).isEqualTo(EarlyReadMode.NEVER);
        assertThat(friend.styleSampleTurns()).isEqualTo(8);
        assertThat(friend.initialHistoryBudgetTokens()).isEqualTo(20_000);
        assertThat(friend.dynamicContextBudgetTokens()).isEqualTo(35_000);
        assertThat(friend.typingPatience()).isEqualTo(0.65);
    }

    @Test
    void loadsCanonicalDefaultsBlockAndRejectsInvalidDefaultsValues() {
        String customDefaults = """
                defaults:
                  availability_windows: ["09:00-21:00"]
                  allow_emergency_quiet_hours_bypass: true
                  availability_jitter: 15m
                  burst_settle:
                    base_min: 1s
                    base_max: 3s
                    typing_extend: 5s
                    max_wait: 15s
                    media_grace: 4s
                  focus:
                    half_life: 3m
                    peer_message_boost: 0.3
                    ack_boost: 0.1
                    in_chat_reconcile_focus: 0.8
                    pickup_exponent: 2.0
                    warm_min_delay: 2s
                    warm_max_delay: 5s
                    high_focus_mean_hold: 90s
                    low_focus_mean_hold: 10s
                    max_hold: 180s
                    hold_shape: 2.2
                    low_focus_mean_offline: 8s
                    high_focus_mean_offline: 25s
                    min_offline: 4s
                    max_offline: 50s
                    early_read_headroom: 30s
                    read_beat_min: 900ms
                    read_beat_max: 3500ms
                    read_beat_cps: 40.0
                  urgent_min_delay: 2s
                  urgent_max_delay: 30s
                  emergency_min_delay: 1s
                  emergency_max_delay: 4s
                  semantic_classifier:
                    model: google/gemini-3-flash
                    timeout: 4s
                    max_tokens: 64
                    urgency_enabled: true
                    pacing_enabled: true
                    pacing_timeout: 2s
                    dwell_boosts: { low: 0.1, normal: 0.35, high: 0.7 }
                    patience_values: { low: 0.2, normal: 0.6, high: 0.95 }
                  recent_in_chat_window: 12s
                  style_sample_turns: 12
                  stt_model: openai/whisper-large-v3
                  stt_extract_tone: true
                  vision_summary_model: anthropic/claude-haiku-5.5
                """ + baselineYaml();

        PolicyCatalog catalog = loader.loadYaml(customDefaults);
        PolicyCatalog.Defaults d = catalog.defaults();
        assertThat(d.availabilityWindows()).containsExactly(AvailabilityWindow.parse("09:00-21:00"));
        assertThat(d.allowEmergencyQuietHoursBypass()).isTrue();
        assertThat(d.availabilityJitter()).isEqualTo(Duration.ofMinutes(15));
        assertThat(d.burstSettle().baseMin()).isEqualTo(Duration.ofSeconds(1));
        assertThat(d.burstSettle().baseMax()).isEqualTo(Duration.ofSeconds(3));
        assertThat(d.burstSettle().typingExtend()).isEqualTo(Duration.ofSeconds(5));
        assertThat(d.burstSettle().maxWait()).isEqualTo(Duration.ofSeconds(15));
        assertThat(d.burstSettle().mediaGrace()).isEqualTo(Duration.ofSeconds(4));

        // Round-trip serialized YAML preserves burst_settle.media_grace, and omitted media_grace defaults to 2500ms.
        PolicyCatalog roundTrippedDefaults = loader.loadYaml(new PolicyYamlSerializer().toYaml(catalog));
        assertThat(roundTrippedDefaults.defaults().burstSettle().mediaGrace()).isEqualTo(Duration.ofSeconds(4));
        assertThat(loader.loadYaml(baselineYaml()).defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ofMillis(2500));
        assertThat(loader.loadYaml("defaults:\n  burst_settle:\n    base_min: 1s\n" + baselineYaml())
                .defaults().burstSettle().mediaGrace())
                .isEqualTo(Duration.ofMillis(2500));
        assertThat(d.focus().halfLife()).isEqualTo(Duration.ofMinutes(3));
        assertThat(d.focus().peerMessageBoost()).isEqualTo(0.3);
        assertThat(d.focus().holdShape()).isEqualTo(2.2);
        assertThat(d.focus().earlyReadHeadroom()).isEqualTo(Duration.ofSeconds(30));
        assertThat(d.focus().readBeatMin()).isEqualTo(Duration.ofMillis(900));
        assertThat(d.focus().readBeatMax()).isEqualTo(Duration.ofMillis(3500));
        assertThat(d.focus().readBeatCps()).isEqualTo(40.0);
        assertThat(d.urgentMinDelay()).isEqualTo(Duration.ofSeconds(2));
        assertThat(d.urgentMaxDelay()).isEqualTo(Duration.ofSeconds(30));
        assertThat(d.emergencyMinDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(d.emergencyMaxDelay()).isEqualTo(Duration.ofSeconds(4));
        assertThat(d.semanticClassifier().urgencyEnabled()).isTrue();
        assertThat(d.semanticClassifier().pacingEnabled()).isTrue();
        assertThat(d.semanticClassifier().model()).isEqualTo("google/gemini-3-flash");
        assertThat(d.semanticClassifier().timeout()).isEqualTo(Duration.ofSeconds(4));
        assertThat(d.semanticClassifier().maxTokens()).isEqualTo(64);
        assertThat(d.semanticClassifier().dwellBoosts().high()).isEqualTo(0.7);
        assertThat(d.semanticClassifier().patienceValues().low()).isEqualTo(0.2);
        assertThat(d.recentInChatWindow()).isEqualTo(Duration.ofSeconds(12));
        assertThat(d.styleSampleTurns()).isEqualTo(12);
        assertThat(d.sttModel()).isEqualTo("openai/whisper-large-v3");
        assertThat(d.sttExtractTone()).isTrue();
        assertThat(d.visionSummaryModel()).isEqualTo("anthropic/claude-haiku-5.5");

        // Strict clean break: legacy keys burst_pressure, urgency_classifier, and active_window are rejected.
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  burst_pressure:\n    base_wake_chance: 0.02\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Invalid policy YAML");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  urgency_classifier:\n    enabled: false\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Invalid policy YAML");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("min_delay: 0s", "active_window: 3m\n      min_delay: 0s")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Invalid policy YAML");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    peer_message_boost: 1.5\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("peer_message_boost");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    half_life: 0s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("half_life");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    hold_shape: 0.9\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("hold_shape");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    read_beat_min: -PT1S\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("read_beat_min");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    read_beat_min: 5s\n    read_beat_max: 2s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("read_beat_max");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    read_beat_cps: 0.0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("read_beat_cps");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  urgent_min_delay: 30s\n  urgent_max_delay: 5s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("urgent_max_delay");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  emergency_min_delay: -PT1S\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("emergency_min_delay");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  emergency_min_delay: 10s\n  emergency_max_delay: 5s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("emergency_max_delay");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  emergency_min_delay: 10s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("emergency_max_delay");

        PolicyCatalog sparse = loader.loadYaml(baselineYaml());
        assertThat(sparse.defaults().emergencyMinDelay()).isEqualTo(Duration.ZERO);
        assertThat(sparse.defaults().emergencyMaxDelay()).isEqualTo(Duration.ofSeconds(5));

        PolicyCatalog.Defaults baseDefaults = sparse.defaults();
        assertThatThrownBy(() -> new PolicyCatalog.Defaults(
                        baseDefaults.availabilityWindows(),
                        baseDefaults.allowEmergencyQuietHoursBypass(),
                        baseDefaults.availabilityJitter(),
                        baseDefaults.burstSettle(),
                        baseDefaults.focus(),
                        baseDefaults.urgentMinDelay(),
                        baseDefaults.urgentMaxDelay(),
                        Duration.ofSeconds(-1),
                        Duration.ofSeconds(5),
                        baseDefaults.semanticClassifier(),
                        baseDefaults.recentInChatWindow(),
                        baseDefaults.styleSampleTurns(),
                        baseDefaults.sttModel(),
                        baseDefaults.sttExtractTone(),
                        baseDefaults.visionSummaryModel(),
                        baseDefaults.initialHistoryBudgetTokens(),
                        baseDefaults.dynamicContextBudgetTokens()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("emergency_min_delay");

        assertThatThrownBy(() -> new PolicyCatalog.Defaults(
                        baseDefaults.availabilityWindows(),
                        baseDefaults.allowEmergencyQuietHoursBypass(),
                        baseDefaults.availabilityJitter(),
                        baseDefaults.burstSettle(),
                        baseDefaults.focus(),
                        baseDefaults.urgentMinDelay(),
                        baseDefaults.urgentMaxDelay(),
                        Duration.ofSeconds(6),
                        Duration.ofSeconds(5),
                        baseDefaults.semanticClassifier(),
                        baseDefaults.recentInChatWindow(),
                        baseDefaults.styleSampleTurns(),
                        baseDefaults.sttModel(),
                        baseDefaults.sttExtractTone(),
                        baseDefaults.visionSummaryModel(),
                        baseDefaults.initialHistoryBudgetTokens(),
                        baseDefaults.dynamicContextBudgetTokens()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("emergency_max_delay");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  semantic_classifier:\n    max_tokens: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_tokens");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  stt_model: \"  \"\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("stt_model");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  vision_summary_model: \"\"\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("vision_summary_model");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  initial_history_budget_tokens: 499\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("initial_history_budget_tokens");

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  dynamic_context_budget_tokens: 1999\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("dynamic_context_budget_tokens");

        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    initial_history_budget_tokens: 100")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("initial_history_budget_tokens");

        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nmodifiers:\n  tight:\n    priority: 10\n    dynamic_context_budget_tokens: 500\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("dynamic_context_budget_tokens");

        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  12345:\n    initial_history_budget_tokens: 0\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("initial_history_budget_tokens");
    }

    @Test
    void supportsLegacyTopLevelAvailabilityDefaultsWhenDefaultsBlockOmitsThem() {
        String legacy = """
                default_availability_windows: ["07:00-20:00"]
                default_allow_emergency_quiet_hours_bypass: true
                """ + baselineYaml();
        PolicyCatalog legacyCatalog = loader.loadYaml(legacy);
        assertThat(legacyCatalog.defaultAvailabilityWindows())
                .containsExactly(AvailabilityWindow.parse("07:00-20:00"));
        assertThat(legacyCatalog.defaultAllowEmergencyQuietHoursBypass()).isTrue();

        String both = """
                defaults:
                  availability_windows: ["10:00-18:00"]
                  allow_emergency_quiet_hours_bypass: false
                default_availability_windows: ["07:00-20:00"]
                default_allow_emergency_quiet_hours_bypass: true
                """ + baselineYaml();
        PolicyCatalog canonicalWins = loader.loadYaml(both);
        assertThat(canonicalWins.defaultAvailabilityWindows())
                .containsExactly(AvailabilityWindow.parse("10:00-18:00"));
        assertThat(canonicalWins.defaultAllowEmergencyQuietHoursBypass()).isFalse();
    }

    @Test
    void failsFastWhenFileDoesNotExist(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("missing.yaml");
        assertThatThrownBy(() -> loader.load(missing))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("not found");
    }

    @Test
    void failsFastOnMalformedYamlSyntax() {
        assertThatThrownBy(() -> loader.loadYaml("primary_profiles:\n  untagged: [broken"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Invalid policy YAML");
    }

    @Test
    void failsFastOnUnknownYamlProperty() {
        String yaml = baselineYaml().replace("model: none", "model: none\n    unexpected_key: true");
        assertThatThrownBy(() -> loader.loadYaml(yaml))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Invalid policy YAML");
    }

    @Test
    void failsFastWhenUntaggedProfileIsMissing() {
        String yaml = """
                primary_profiles:
                  friend:
                    priority: 10
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    model: kimi-k3.1-pro
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve:
                      min_delay: 30s
                      max_delay: 5m
                      urgency_multiplier: 0.5
                      availability_windows: ["09:00-22:00"]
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
        assertThatThrownBy(() -> loader.loadYaml(yaml))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("untagged");
    }

    @Test
    void failsFastWhenUntaggedIsNotFailClosed() {
        String nonIgnore = baselineYaml().replaceFirst("mode: ignore", "mode: autonomous");
        assertThatThrownBy(() -> loader.loadYaml(nonIgnore))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("mode: ignore");

        String honchoEnabled = baselineYaml().replaceFirst("honcho_sync: false", "honcho_sync: true");
        assertThatThrownBy(() -> loader.loadYaml(honchoEnabled))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("honcho_sync: false");

        String nonEmptyScopes = baselineYaml().replaceFirst("allowed_honcho_scopes: \\[\\]", "allowed_honcho_scopes: [work]");
        assertThatThrownBy(() -> loader.loadYaml(nonEmptyScopes))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("allowed_honcho_scopes");
    }

    @Test
    void failsFastOnUnknownToolpackModeMediaActionAndMalformedPriorityOrTtl() {
        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("toolpack: none", "toolpack: unknown_pack")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unknown toolpack");

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replaceFirst("mode: ignore", "mode: autopilot")))
                .isInstanceOf(PolicyValidationException.class);

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("unknown_media_action: ignore", "unknown_media_action: download_all")))
                .isInstanceOf(PolicyValidationException.class);

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("cache_ttl: 5m", "cache_ttl: 15m")))
                .isInstanceOf(PolicyValidationException.class);

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("session_idle_ttl: 5m", "session_idle_ttl: not-a-ttl")))
                .isInstanceOf(PolicyValidationException.class);

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("priority: 0", "priority: -1")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("non-negative");
    }

    @Test
    void failsFastOnNegativeMediaLimitsInvalidPickupCurveOverlappingTagOrDangerousDocExtension() {
        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("max_size_bytes: 0", "max_size_bytes: -10")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("negative");

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("min_delay: 0s", "min_delay: 10m")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_delay");

        assertThatThrownBy(() -> loader.loadYaml(baselineYaml().replace("urgency_multiplier: 1.0", "urgency_multiplier: 1.5")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("urgency_multiplier");

        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("allowed_extensions: []", "allowed_extensions: [.exe]")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("dangerous extension");

        String overlapping = baselineYaml() + "\nmodifiers:\n  untagged:\n    priority: 10\n";
        assertThatThrownBy(() -> loader.loadYaml(overlapping))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("both primary_profiles and modifiers");

        assertThatThrownBy(() -> loader.loadYaml(
                        "default_availability_windows: [\"25:00-23:00\"]\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("availability_window");

        assertThatThrownBy(() -> loader.loadYaml(
                        "default_availability_windows: []\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void succeedsWhenToolpacksAndProfileToolpackAreOmittedOrEmpty() {
        String omitted = baselineYaml()
                .replace("toolpacks:\n  none:\n    tools: []\n", "")
                .replace("    toolpack: none\n", "");
        PolicyCatalog omittedCatalog = loader.loadYaml(omitted);
        assertThat(omittedCatalog.toolpacks()).isEmpty();
        assertThat(omittedCatalog.untaggedProfile().toolpack()).isNull();

        String emptyToolpacks = "toolpacks: {}\n" + omitted;
        PolicyCatalog emptyCatalog = loader.loadYaml(emptyToolpacks);
        assertThat(emptyCatalog.toolpacks()).isEmpty();
        assertThat(emptyCatalog.untaggedProfile().toolpack()).isNull();
    }

    @Test
    void failsFastWhenToolpacksOmittedAndProfileModifierOrOverrideReferencesToolpack() {
        String omittedToolpacks = baselineYaml()
                .replace("toolpacks:\n  none:\n    tools: []\n", "")
                .replace("    toolpack: none\n", "");

        String profileRef = omittedToolpacks.replace("    model: none", "    toolpack: personal\n    model: none");
        assertThatThrownBy(() -> loader.loadYaml(profileRef))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unknown toolpack 'personal'");

        String modifierRef = omittedToolpacks + "\nmodifiers:\n  vip:\n    priority: 10\n    toolpack: personal\n";
        assertThatThrownBy(() -> loader.loadYaml(modifierRef))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unknown toolpack 'personal'");

        String overrideRef = omittedToolpacks + "\nchat_overrides:\n  12345:\n    toolpack: personal\n";
        assertThatThrownBy(() -> loader.loadYaml(overrideRef))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unknown toolpack 'personal'");
    }

    @Test
    void supportsOptInActiveUntaggedModeAndRejectsNoneModelsOrToolpacks() {
        String activeAutonomous = """
                defaults:
                  allow_untagged_active_mode: true
                  typing_patience: 0.72
                toolpacks:
                  none:
                    tools: []
                  personal:
                    tools: [read_chat, send_message]
                primary_profiles:
                  untagged:
                    priority: 0
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: [leads]
                    toolpack: personal
                    model: anthropic/claude-sonnet-5.5
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    cold_start_voice_notes: []
                    pickup_curve:
                      min_delay: 0s
                      max_delay: 0s
                      urgency_multiplier: 1.0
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
                """;
        PolicyCatalog autonomousCatalog = loader.loadYaml(activeAutonomous);
        assertThat(autonomousCatalog.defaults().allowUntaggedActiveMode()).isTrue();
        assertThat(autonomousCatalog.defaults().typingPatience()).isEqualTo(0.72);
        assertThat(autonomousCatalog.untaggedProfile().mode()).isEqualTo(PolicyMode.AUTONOMOUS);
        assertThat(autonomousCatalog.untaggedProfile().typingPatience()).isEqualTo(0.72);

        String observeOnly = activeAutonomous
                .replace("mode: autonomous", "mode: observe_only")
                .replace("toolpack: personal", "toolpack: none");
        PolicyCatalog observeCatalog = loader.loadYaml(observeOnly);
        assertThat(observeCatalog.untaggedProfile().mode()).isEqualTo(PolicyMode.OBSERVE_ONLY);

        // OBSERVE_ONLY with model: none must still be rejected when allow_untagged_active_mode: true
        assertThatThrownBy(() -> loader.loadYaml(
                        observeOnly.replace("model: anthropic/claude-sonnet-5.5", "model: NONE")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("untagged");

        // SHADOW_DRAFT / AUTONOMOUS with toolpack: none or omitted toolpack must be rejected
        assertThatThrownBy(() -> loader.loadYaml(
                        activeAutonomous.replace("toolpack: personal", "toolpack: none")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("toolpack");
        assertThatThrownBy(() -> loader.loadYaml(
                        activeAutonomous.replace("    toolpack: personal\n", "")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("toolpack");

        // Literal "none" (case-insensitive) model rejected on any SHADOW_DRAFT or AUTONOMOUS primary profile
        assertThatThrownBy(() -> loader.loadYaml(
                        activeAutonomous.replace("model: anthropic/claude-sonnet-5.5", "model: none")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("none");
        assertThatThrownBy(() -> loader.loadYaml(
                        activeAutonomous
                                .replace("mode: autonomous", "mode: shadow_draft")
                                .replace("model: anthropic/claude-sonnet-5.5", "model: None")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("none");
    }

    @Test
    void validatesTypingPatienceBoundsAcrossDefaultsProfilesModifiersAndOverrides() {
        assertThatThrownBy(() -> loader.loadYaml("defaults:\n  typing_patience: -0.01\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("typing_patience");
        assertThatThrownBy(() -> loader.loadYaml("defaults:\n  typing_patience: 1.01\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("typing_patience");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    typing_patience: 1.5")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("typing_patience");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nmodifiers:\n  slow:\n    priority: 10\n    typing_patience: -0.1\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("typing_patience");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  42:\n    typing_patience: 2.0\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("typing_patience");
    }

    @Test
    void loadsAndRoundTripsSparseThreeTierFocusAndRejectsGlobalOnlyAndInvalidCrossFieldBounds() {
        String baseWithFriend = baselineYaml()
                + """
                  friend:
                    priority: 20
                    mode: autonomous
                    honcho_sync: true
                    allowed_honcho_scopes: []
                    toolpack: none
                    model: m1
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    focus:
                      half_life: 5m
                      high_focus_mean_hold: 120s
                    pickup_curve:
                      min_delay: 30s
                      max_delay: 10m
                      urgency_multiplier: 0.5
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
                  warm:
                    priority: 10
                    focus:
                      peer_message_boost: 0.4
                      pickup_exponent: 2.0
                chat_overrides:
                  1001:
                    focus:
                      warm_min_delay: 2s
                      warm_max_delay: 6s
                      low_focus_mean_hold: 12s
                """;

        PolicyCatalog catalog = loader.loadYaml(baseWithFriend);
        assertThat(catalog.primaryProfiles().get("untagged").focus()).isEqualTo(PolicyCatalog.FocusPatch.EMPTY);
        PolicyCatalog.FocusPatch friendFocus = catalog.primaryProfiles().get("friend").focus();
        assertThat(friendFocus.halfLife()).isEqualTo(java.time.Duration.ofMinutes(5));
        assertThat(friendFocus.highFocusMeanHold()).isEqualTo(java.time.Duration.ofSeconds(120));
        assertThat(friendFocus.warmMinDelay()).isNull();

        String serialized = new PolicyYamlSerializer().toYaml(catalog);
        // Sparse focus blocks are emitted ONLY on tiers with at least one promoted focus field set.
        PolicyCatalog roundTripped = loader.loadYaml(serialized);
        assertThat(roundTripped).isEqualTo(catalog);

        // Verify untagged serialized YAML section omits focus: completely.
        var tree = loader.parseYamlTree(serialized);
        assertThat(tree.path("primary_profiles").path("untagged").has("focus")).isFalse();
        assertThat(tree.path("primary_profiles").path("friend").path("focus").has("half_life")).isTrue();
        assertThat(tree.path("primary_profiles").path("friend").path("focus").has("warm_min_delay")).isFalse();

        // Global-only focus.* fields rejected on primary_profiles, modifiers, and chat_overrides.
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    focus:\n      max_hold: 120s")))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nmodifiers:\n  bad:\n    priority: 10\n    focus:\n      ack_boost: 0.2\n"))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  42:\n    focus:\n      hold_shape: 2.0\n"))
                .isInstanceOf(PolicyValidationException.class);

        // Cross-field bounds enforced on defaults and across merged tiers.
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  focus:\n    max_hold: 60s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_hold");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    focus:\n      warm_min_delay: 10s")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("warm_max_delay");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    focus:\n      low_focus_mean_hold: 90s")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("high_focus_mean_hold");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    focus:\n      high_focus_mean_hold: 300s")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_hold");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nmodifiers:\n  bad:\n    priority: 10\n    focus:\n      peer_message_boost: 1.2\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("peer_message_boost");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  42:\n    focus:\n      pickup_exponent: 0.0\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("pickup_exponent");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  42:\n    focus:\n      high_focus_mean_hold: 300s\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_hold");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  burst_settle:\n    media_grace: -PT1S\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("media_grace");
        assertThatThrownBy(() -> new PolicyCatalog.Defaults.BurstSettle(
                        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                        Duration.ofSeconds(20), Duration.ofMillis(-1)))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("media_grace");
    }

    @Test
    void loadsAndValidatesThreeTierTakeoverCooldownAndRoundTripsSparseYaml() {
        PolicyLoader loader = new PolicyLoader();
        PolicyCatalog repoCatalog = loader.load(Path.of("config/policies.yaml"));

        assertThat(repoCatalog.defaults().takeoverCooldown())
                .isEqualTo(new TakeoverCooldown(
                        Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofMinutes(3)));
        assertThat(repoCatalog.modifiers().get("instant_pickup").patch().takeoverCooldown())
                .isEqualTo(new TakeoverCooldown.Patch(Duration.ZERO, null, null));
        assertThat(repoCatalog.primaryProfiles().get("friend").takeoverCooldown())
                .isEqualTo(TakeoverCooldown.Patch.EMPTY);

        String serialized = new PolicyYamlSerializer().toYaml(repoCatalog);
        PolicyCatalog roundTripped = loader.loadYaml(serialized);
        assertThat(roundTripped).isEqualTo(repoCatalog);

        var tree = loader.parseYamlTree(serialized);
        assertThat(tree.path("defaults").path("takeover_cooldown").path("outgoing_message").asString())
                .isEqualTo("15m");
        assertThat(tree.path("primary_profiles").path("friend").has("takeover_cooldown")).isFalse();
        assertThat(tree.path("modifiers").path("instant_pickup").path("takeover_cooldown")
                        .path("outgoing_message").asString())
                .isEqualTo("0s");
        assertThat(tree.path("modifiers").path("instant_pickup").path("takeover_cooldown")
                        .has("read_receipt"))
                .isFalse();

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  takeover_cooldown:\n    outgoing_message: -1s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("outgoing_message");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml().replace("    model: none", "    model: none\n    takeover_cooldown:\n      read_receipt: -5s")))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("read_receipt");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nmodifiers:\n  bad:\n    priority: 10\n    takeover_cooldown:\n      draft: -1s\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("draft");
        assertThatThrownBy(() -> loader.loadYaml(
                        baselineYaml() + "\nchat_overrides:\n  42:\n    takeover_cooldown:\n      outgoing_message: -1s\n"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("outgoing_message");
    }

    @Test
    void loadsStyleCuratorDefaultsRoundTripsYamlAndValidatesBounds() throws Exception {
        PolicyCatalog repoCatalog = loader.load(Path.of("config/policies.yaml"));
        PolicyCatalog.Defaults.StyleCurator sc = repoCatalog.defaults().styleCurator();
        assertThat(sc.model()).isEmpty();
        assertThat(sc.reasoningEffort()).isEqualTo(ReasoningEffort.LOW);
        assertThat(sc.maxCandidateSnippets()).isEqualTo(40);
        assertThat(sc.maxPromptGap()).isEqualTo(Duration.ofMinutes(30));
        assertThat(sc.maxPromptGapSec()).isEqualTo(1800);
        assertThat(sc.targetExcerpts()).isEqualTo(8);
        assertThat(sc.refreshMinNewTurns()).isEqualTo(25);
        assertThat(sc.refreshInterval()).isEqualTo(Duration.ofDays(14));
        assertThat(sc.maxExchangeTurns()).isEqualTo(6);
        assertThat(sc.pragmaticsEnabled()).isTrue();
        assertThat(sc.maxStickersPerChat()).isEqualTo(12);
        assertThat(sc.maxEmojisPerChat()).isEqualTo(8);
        assertThat(sc.maxReactionsPerChat()).isEqualTo(8);
        assertThat(sc.instructions()).isNotBlank();
        assertThat(repoCatalog.toolpacks().get("personal")).contains("send_sticker");
        assertThat(repoCatalog.toolpacks().get("colleague")).doesNotContain("send_sticker");
        assertThat(repoCatalog.toolpacks().get("client")).doesNotContain("send_sticker");

        String customYaml = """
                defaults:
                  style_curator:
                    model: anthropic/claude-sonnet-5.5
                    reasoning_effort: medium
                    max_candidate_snippets: 50
                    max_prompt_gap: 1h
                    target_excerpts: 6
                    refresh_min_new_turns: 15
                    refresh_interval: 2w
                    max_exchange_turns: 10
                    pragmatics_enabled: false
                    max_stickers_per_chat: 20
                    max_emojis_per_chat: 15
                    max_reactions_per_chat: 12
                    instructions: |
                      Capture natural bubble splitting.
                      Do not repeat raw numeric percentages.
                """ + baselineYaml();
        PolicyCatalog loaded = loader.loadYaml(customYaml);
        assertThat(loaded.defaults().styleCurator().maxPromptGap()).isEqualTo(Duration.ofHours(1));
        assertThat(loaded.defaults().styleCurator().refreshInterval()).isEqualTo(Duration.ofDays(14));
        assertThat(loaded.defaults().styleCurator().maxExchangeTurns()).isEqualTo(10);
        assertThat(loaded.defaults().styleCurator().pragmaticsEnabled()).isFalse();
        assertThat(loaded.defaults().styleCurator().maxStickersPerChat()).isEqualTo(20);
        assertThat(loaded.defaults().styleCurator().maxEmojisPerChat()).isEqualTo(15);
        assertThat(loaded.defaults().styleCurator().maxReactionsPerChat()).isEqualTo(12);
        assertThat(loaded.defaults().styleCurator().instructions())
                .isEqualTo("Capture natural bubble splitting.\nDo not repeat raw numeric percentages.");
        String serialized = new PolicyYamlSerializer().toYaml(loaded);
        PolicyCatalog roundTripped = loader.loadYaml(serialized);
        assertThat(roundTripped.defaults().styleCurator()).isEqualTo(loaded.defaults().styleCurator());

        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_candidate_snippets: 101\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_candidate_snippets");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_prompt_gap: 30s\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_prompt_gap");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    target_excerpts: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("target_excerpts");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_exchange_turns: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_exchange_turns");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_exchange_turns: 13\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_exchange_turns");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_stickers_per_chat: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_stickers_per_chat");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_stickers_per_chat: 31\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_stickers_per_chat");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_emojis_per_chat: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_emojis_per_chat");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_emojis_per_chat: 21\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_emojis_per_chat");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_reactions_per_chat: 0\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_reactions_per_chat");
        assertThatThrownBy(() -> loader.loadYaml(
                        "defaults:\n  style_curator:\n    max_reactions_per_chat: 21\n" + baselineYaml()))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("max_reactions_per_chat");
    }

    private static String baselineYaml() {
        return """
                toolpacks:
                  none:
                    tools: []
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
                    pickup_curve:
                      min_delay: 0s
                      max_delay: 0s
                      urgency_multiplier: 1.0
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
                """;
    }
}
