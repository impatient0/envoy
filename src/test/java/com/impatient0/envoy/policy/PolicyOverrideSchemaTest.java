package com.impatient0.envoy.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.impatient0.envoy.policy.PolicyOverrideSchema.FieldSpec;
import com.impatient0.envoy.policy.PolicyOverrideSchema.ScopeType;
import com.impatient0.envoy.testsupport.PolicyFixtures;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

class PolicyOverrideSchemaTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private final PolicyCatalog baseline = new PolicyLoader().load(Path.of("config/policies.yaml"));

    @Test
    void validatesScopeKeysPerScopeType() {
        assertThat(PolicyOverrideSchema.validateScopeKey(ScopeType.DEFAULTS, "global", baseline))
                .isEqualTo("global");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.DEFAULTS, "other", baseline))
                .isInstanceOf(PolicyValidationException.class);

        assertThat(PolicyOverrideSchema.validateScopeKey(ScopeType.PRIMARY_PROFILE, "friend", baseline))
                .isEqualTo("friend");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.PRIMARY_PROFILE, "nonexistent", baseline))
                .isInstanceOf(PolicyValidationException.class);

        assertThat(PolicyOverrideSchema.validateScopeKey(ScopeType.MODIFIER, "vip", baseline))
                .isEqualTo("vip");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.MODIFIER, "nonexistent_mod", baseline))
                .isInstanceOf(PolicyValidationException.class);

        assertThat(PolicyOverrideSchema.validateScopeKey(ScopeType.CHAT, "12345", baseline))
                .isEqualTo("12345");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.CHAT, "0", baseline))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.CHAT, "-5", baseline))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.CHAT, "007", baseline))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateScopeKey(ScopeType.CHAT, "abc", baseline))
                .isInstanceOf(PolicyValidationException.class);
    }

    @Test
    void rejectsContainerObjectsAndUnknownFieldsWhileAllowingCanonicalLeaves() {
        assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "focus.half_life").fieldPath())
                .isEqualTo("focus.half_life");
        assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "availability_windows").fieldPath())
                .isEqualTo("availability_windows");
        assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.PRIMARY_PROFILE, "priority").fieldPath())
                .isEqualTo("priority");
        assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.MODIFIER, "priority").fieldPath())
                .isEqualTo("priority");
        assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, "media_rules.document.allowed_extensions")
                        .fieldPath())
                .isEqualTo("media_rules.document.allowed_extensions");

        for (String container : java.util.List.of(
                "focus",
                "burst_settle",
                "semantic_classifier",
                "semantic_classifier.dwell_boosts",
                "semantic_classifier.patience_values")) {
            assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, container))
                    .isInstanceOf(PolicyValidationException.class)
                    .hasMessageContaining("container object");
        }

        for (String container : java.util.List.of(
                "pickup_curve",
                "media_rules",
                "media_rules.video",
                "media_rules.sticker",
                "media_rules.document")) {
            assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, container))
                    .isInstanceOf(PolicyValidationException.class)
                    .hasMessageContaining("container object");
        }

        assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, "priority"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("Unsupported field_path");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "unknown_key"))
                .isInstanceOf(PolicyValidationException.class);
    }

    @Test
    void enforcesStrictJsonTypesAndNormalizesLeafValues() {
        FieldSpec boolSpec = PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, "honcho_sync");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(boolSpec, JSON_MAPPER.booleanNode(true), JSON_MAPPER)
                        .asBoolean())
                .isTrue();
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        boolSpec, StringNode.valueOf("true"), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);

        FieldSpec intSpec = PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, "style_sample_turns");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(intSpec, IntNode.valueOf(10), JSON_MAPPER).asInt())
                .isEqualTo(10);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        intSpec, DoubleNode.valueOf(10.5), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        intSpec, LongNode.valueOf(Long.MAX_VALUE), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);

        FieldSpec windowsSpec = PolicyOverrideSchema.validateFieldPath(
                ScopeType.CHAT, "pickup_curve.availability_windows");
        ArrayNode windowsIn = JSON_MAPPER.createArrayNode().add("14:00-18:00").add("09:00-12:00");
        JsonNode windowsOut = PolicyOverrideSchema.validateAndNormalizeValue(windowsSpec, windowsIn, JSON_MAPPER);
        assertThat(windowsOut.isArray()).isTrue();
        assertThat(windowsOut.get(0).asString()).isEqualTo("09:00-12:00");
        assertThat(windowsOut.get(1).asString()).isEqualTo("14:00-18:00");

        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        windowsSpec, JSON_MAPPER.createArrayNode(), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        windowsSpec, NullNode.getInstance(), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);

        FieldSpec blankableModel = PolicyOverrideSchema.validateFieldPath(
                ScopeType.DEFAULTS, "semantic_classifier.model");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                        blankableModel, StringNode.valueOf(""), JSON_MAPPER).asString())
                .isEmpty();

        assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS).containsExactlyInAnyOrder(
                "mode",
                "pickup_curve.availability_windows",
                "pickup_curve.allow_emergency_quiet_hours_bypass",
                "instructions");
    }

    @Test
    void promotesExactlySevenBehavioralFocusFieldsAndKeepsTwelveGlobalOnly() {
        java.util.List<String> promotedFocusFields = java.util.List.of(
                "focus.half_life",
                "focus.peer_message_boost",
                "focus.pickup_exponent",
                "focus.warm_min_delay",
                "focus.warm_max_delay",
                "focus.high_focus_mean_hold",
                "focus.low_focus_mean_hold");
        java.util.List<String> globalOnlyFocusFields = java.util.List.of(
                "focus.ack_boost",
                "focus.in_chat_reconcile_focus",
                "focus.max_hold",
                "focus.hold_shape",
                "focus.low_focus_mean_offline",
                "focus.high_focus_mean_offline",
                "focus.min_offline",
                "focus.max_offline",
                "focus.early_read_headroom",
                "focus.min_ingestion_delay",
                "focus.max_ingestion_delay",
                "focus.reading_chars_per_sec",
                "focus.media_ingestion_speed");

        for (String field : promotedFocusFields) {
            for (ScopeType scope : ScopeType.values()) {
                assertThat(PolicyOverrideSchema.validateFieldPath(scope, field).fieldPath()).isEqualTo(field);
            }
            assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS).doesNotContain(field);
        }

        for (String field : globalOnlyFocusFields) {
            assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, field).fieldPath())
                    .isEqualTo(field);
            for (ScopeType tier : java.util.List.of(
                    ScopeType.PRIMARY_PROFILE, ScopeType.MODIFIER, ScopeType.CHAT)) {
                assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(tier, field))
                        .isInstanceOf(PolicyValidationException.class)
                        .hasMessageContaining("Unsupported field_path");
            }
        }

        assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.CHAT, "focus"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("container object");
    }

    @Test
    void registersThreeTierTakeoverCooldownLeavesAndExcludesFromMcpWrites() {
        java.util.List<String> takeoverFields = java.util.List.of(
                "takeover_cooldown.outgoing_message",
                "takeover_cooldown.read_receipt",
                "takeover_cooldown.draft");

        for (String field : takeoverFields) {
            for (ScopeType scope : ScopeType.values()) {
                FieldSpec spec = PolicyOverrideSchema.validateFieldPath(scope, field);
                assertThat(spec.fieldPath()).isEqualTo(field);
                assertThat(spec.type()).isEqualTo(PolicyOverrideSchema.FieldType.DURATION);
                assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                                spec, StringNode.valueOf("0s"), JSON_MAPPER).asString())
                        .isEqualTo("0s");
                assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                                spec, StringNode.valueOf("-1s"), JSON_MAPPER))
                        .isInstanceOf(PolicyValidationException.class);
            }
            assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS).doesNotContain(field);
        }

        for (ScopeType scope : ScopeType.values()) {
            assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(scope, "takeover_cooldown"))
                    .isInstanceOf(PolicyValidationException.class)
                    .hasMessageContaining("container object");
        }
    }

    @Test
    void registersStyleCuratorDefaultsLeafPathsAndRejectsContainerPath() {
        List<String> styleCuratorFields = List.of(
                "style_curator.model",
                "style_curator.reasoning_effort",
                "style_curator.max_candidate_snippets",
                "style_curator.max_prompt_gap",
                "style_curator.target_excerpts",
                "style_curator.refresh_min_new_turns",
                "style_curator.refresh_interval",
                "style_curator.instructions",
                "style_curator.max_exchange_turns",
                "style_curator.pragmatics_enabled",
                "style_curator.max_stickers_per_chat",
                "style_curator.max_emojis_per_chat",
                "style_curator.max_reactions_per_chat");

        for (String field : styleCuratorFields) {
            assertThat(PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, field).fieldPath())
                    .isEqualTo(field);
            for (ScopeType tier : List.of(ScopeType.PRIMARY_PROFILE, ScopeType.MODIFIER, ScopeType.CHAT)) {
                assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(tier, field))
                        .isInstanceOf(PolicyValidationException.class);
            }
        }
        assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "style_curator.timeout"))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "style_curator"))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("container object");

        FieldSpec blankModel = PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "style_curator.model");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(blankModel, StringNode.valueOf(""), JSON_MAPPER).asString())
                .isEmpty();

        FieldSpec instructionsSpec = PolicyOverrideSchema.validateFieldPath(ScopeType.DEFAULTS, "style_curator.instructions");
        JsonNode normalizedInstructions = PolicyOverrideSchema.validateAndNormalizeValue(
                instructionsSpec,
                StringNode.valueOf("  Note tone shifts\nKeep concise  "),
                JSON_MAPPER);
        assertThat(normalizedInstructions.asString()).isEqualTo("Note tone shifts\nKeep concise");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                        instructionsSpec, StringNode.valueOf("   "), JSON_MAPPER).asString())
                .isEmpty();
    }

    @Test
    void registersColdStartMultiturnOwnerTurnsAsDefaultsOnlyAndValidatesRangeAndYamlRoundTrip() {
        FieldSpec spec = PolicyOverrideSchema.validateFieldPath(
                ScopeType.DEFAULTS, "cold_start_multiturn_owner_turns");
        assertThat(spec.type()).isEqualTo(PolicyOverrideSchema.FieldType.INTEGER);
        for (ScopeType tier : List.of(ScopeType.PRIMARY_PROFILE, ScopeType.MODIFIER, ScopeType.CHAT)) {
            assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(tier, "cold_start_multiturn_owner_turns"))
                    .isInstanceOf(PolicyValidationException.class);
        }
        assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS)
                .doesNotContain("cold_start_multiturn_owner_turns");

        PolicyLoader loader = new PolicyLoader();
        PolicyCatalog baseline = loader.load(java.nio.file.Path.of("config/policies.yaml"));
        assertThat(baseline.defaults().coldStartMultiturnOwnerTurns()).isEqualTo(12);

        // Round-trip at boundaries 0 and 50 via PolicyYamlSerializer
        PolicyYamlSerializer serializer = new PolicyYamlSerializer();
        PolicyCatalog zeroCatalog = new PolicyCatalog(
                baseline.defaults().withColdStartMultiturnOwnerTurns(0),
                baseline.toolpacks(), baseline.primaryProfiles(), baseline.modifiers(), baseline.chatOverrides());
        assertThat(loader.loadYaml(serializer.toYaml(zeroCatalog)).defaults().coldStartMultiturnOwnerTurns())
                .isEqualTo(0);

        PolicyCatalog maxCatalog = new PolicyCatalog(
                baseline.defaults().withColdStartMultiturnOwnerTurns(50),
                baseline.toolpacks(), baseline.primaryProfiles(), baseline.modifiers(), baseline.chatOverrides());
        assertThat(loader.loadYaml(serializer.toYaml(maxCatalog)).defaults().coldStartMultiturnOwnerTurns())
                .isEqualTo(50);

        // Reject out-of-range values
        assertThatThrownBy(() -> baseline.defaults().withColdStartMultiturnOwnerTurns(-1))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("cold_start_multiturn_owner_turns");
        assertThatThrownBy(() -> baseline.defaults().withColdStartMultiturnOwnerTurns(51))
                .isInstanceOf(PolicyValidationException.class)
                .hasMessageContaining("cold_start_multiturn_owner_turns");
    }

    @Test
    void registersBurstSettleMediaGraceAsDefaultsOnlyDuration() {
        FieldSpec spec = PolicyOverrideSchema.validateFieldPath(
                ScopeType.DEFAULTS, "burst_settle.media_grace");
        assertThat(spec.fieldPath()).isEqualTo("burst_settle.media_grace");
        assertThat(spec.type()).isEqualTo(PolicyOverrideSchema.FieldType.DURATION);
        assertThat(spec.description()).isNotBlank();

        for (ScopeType tier : List.of(ScopeType.PRIMARY_PROFILE, ScopeType.MODIFIER, ScopeType.CHAT)) {
            assertThatThrownBy(() -> PolicyOverrideSchema.validateFieldPath(tier, "burst_settle.media_grace"))
                    .isInstanceOf(PolicyValidationException.class)
                    .hasMessageContaining("Unsupported field_path");
        }
        assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS).doesNotContain("burst_settle.media_grace");

        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                        spec, StringNode.valueOf(" 2500ms "), JSON_MAPPER).asString())
                .isEqualTo("2500ms");
        assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                        spec, StringNode.valueOf("0s"), JSON_MAPPER).asString())
                .isEqualTo("0s");
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        spec, StringNode.valueOf("-1s"), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);
        assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                        spec, IntNode.valueOf(2500), JSON_MAPPER))
                .isInstanceOf(PolicyValidationException.class);
    }

    @Test
    void registersStyleProfileAcrossAllFourScopesValidatesSyntaxAndRoundTrips() {
        for (ScopeType tier : ScopeType.values()) {
            FieldSpec spec = PolicyOverrideSchema.validateFieldPath(tier, "style_profile");
            assertThat(spec.type()).isEqualTo(PolicyOverrideSchema.FieldType.STYLE_PROFILE);
            assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("  CURATOR "), JSON_MAPPER).asString())
                    .isEqualTo("curator");
            assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("off"), JSON_MAPPER).asString())
                    .isEqualTo("off");
            assertThat(PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("library:client_formal-1"), JSON_MAPPER).asString())
                    .isEqualTo("library:client_formal-1");
            assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("library:INVALID"), JSON_MAPPER))
                    .isInstanceOf(PolicyValidationException.class);
            assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("library:"), JSON_MAPPER))
                    .isInstanceOf(PolicyValidationException.class);
            assertThatThrownBy(() -> PolicyOverrideSchema.validateAndNormalizeValue(
                            spec, StringNode.valueOf("custom"), JSON_MAPPER))
                    .isInstanceOf(PolicyValidationException.class);
        }
        assertThat(PolicyOverrideSchema.MCP_WRITABLE_CHAT_FIELDS).doesNotContain("style_profile");

        PolicyLoader loader = new PolicyLoader();
        PolicyYamlSerializer serializer = new PolicyYamlSerializer();
        assertThat(baseline.defaults().styleProfile()).isEqualTo("curator");
        assertThat(baseline.primaryProfiles().get("friend").explicitStyleProfile()).isFalse();
        assertThat(baseline.primaryProfiles().get("friend").styleProfile()).isEqualTo("curator");

        String layeredYaml = PolicyFixtures.baselineDefaultsYaml()
                        .replace("  style_profile: curator", "  style_profile: library:global-base")
                + """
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
                    model: openai/gpt-test
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    pickup_curve: { min_delay: 10s, max_delay: 30s, urgency_multiplier: 0.5 }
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
                    allowed_honcho_scopes: []
                    toolpack: personal
                    model: openai/gpt-test
                    reasoning_effort: low
                    cache_ttl: 5m
                    session_idle_ttl: 5m
                    style_profile: library:client-voice
                    pickup_curve: { min_delay: 10s, max_delay: 30s, urgency_multiplier: 0.5 }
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
                  quiet_style:
                    priority: 10
                    style_profile: off
                chat_overrides:
                  501:
                    style_profile: curator
                """;
        PolicyCatalog loaded = loader.loadYaml(layeredYaml);
        PolicyCatalog roundTripped = loader.loadYaml(serializer.toYaml(loaded));
        PolicyResolver resolver = PolicyResolver.forStaticCatalog(roundTripped);
        assertThat(roundTripped.primaryProfiles().get("friend").explicitStyleProfile()).isFalse();
        assertThat(roundTripped.primaryProfiles().get("client").explicitStyleProfile()).isTrue();
        assertThat(resolver.resolve(101L, List.of("friend")).styleProfile()).isEqualTo("library:global-base");
        assertThat(resolver.resolve(101L, List.of("client")).styleProfile()).isEqualTo("library:client-voice");
        assertThat(resolver.resolve(101L, List.of("client", "quiet_style")).styleProfile()).isEqualTo("off");
        assertThat(resolver.resolve(501L, List.of("client", "quiet_style")).styleProfile()).isEqualTo("curator");
    }
}
