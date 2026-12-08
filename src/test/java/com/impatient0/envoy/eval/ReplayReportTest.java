package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReplayReportTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void formatMarkdownDistinguishesCuratedJsonAndColdStartStyleSources() {
        ReplayReport report = new ReplayReport(
                "messages.db",
                "envoy.db",
                "style.json",
                "config/policies.yaml",
                "+03:00",
                42L,
                true,
                null,
                null,
                60,
                3,
                2,
                3,
                3,
                3,
                0,
                TokenSummary.fromTurns(List.of()),
                LatencyQuantiles.fromTurns(List.of(), true),
                StyleTellAnalyzer.analyze(List.of()),
                List.of(
                        window(101L, "Alice", 0, true, ReplayReport.STYLE_SOURCE_CURATED),
                        window(102L, "Bob", 1, true, ReplayReport.STYLE_SOURCE_JSON),
                        window(103L, "Cara", 2, false, ReplayReport.STYLE_SOURCE_COLD_START)),
                List.of());

        String markdown = report.formatMarkdown();

        assertThat(markdown)
                .contains("### Window 0 — Alice (`chat_id=101`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `curated`")
                .contains("### Window 1 — Bob (`chat_id=102`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `json`")
                .contains("### Window 2 — Cara (`chat_id=103`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `cold_start_voice_notes`");
    }

    @Test
    void preservesUsedFrozenStyleProfileJsonFieldAndLegacyConstructorCompatibility() throws Exception {
        WindowSummary legacyTrue = new WindowSummary(
                101L,
                "Alice",
                0,
                "friend",
                "openai/gpt-5",
                "low",
                true,
                List.of("send_message"),
                100,
                200,
                300,
                5,
                1_764_310_000L,
                1_764_310_100L);
        WindowSummary legacyFalse = new WindowSummary(
                102L,
                "Bob",
                1,
                "friend",
                "openai/gpt-5",
                "low",
                false,
                List.of("send_message"),
                100,
                200,
                300,
                5,
                1_764_310_000L,
                1_764_310_100L);
        WindowSummary curated = window(103L, "Cara", 2, true, ReplayReport.STYLE_SOURCE_CURATED);

        assertThat(legacyTrue.usedFrozenStyleProfile()).isTrue();
        assertThat(legacyTrue.styleProfileSource()).isEqualTo(ReplayReport.STYLE_SOURCE_JSON);
        assertThat(legacyFalse.usedFrozenStyleProfile()).isFalse();
        assertThat(legacyFalse.styleProfileSource()).isEqualTo(ReplayReport.STYLE_SOURCE_COLD_START);

        ReplayReport report = new ReplayReport(
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                "+03:00",
                42L,
                true,
                null,
                null,
                60,
                3,
                2,
                3,
                3,
                3,
                0,
                TokenSummary.fromTurns(List.of()),
                LatencyQuantiles.fromTurns(List.of(), true),
                StyleTellAnalyzer.analyze(List.of()),
                List.of(legacyTrue, legacyFalse, curated),
                List.of());

        JsonNode json = JSON_MAPPER.readTree(report.formatJson(JSON_MAPPER));
        assertThat(json.path("windows").get(0).path("used_frozen_style_profile").asBoolean()).isTrue();
        assertThat(json.path("windows").get(0).path("style_profile_source").asString()).isEqualTo("json");
        assertThat(json.path("windows").get(1).path("used_frozen_style_profile").asBoolean()).isFalse();
        assertThat(json.path("windows").get(1).path("style_profile_source").asString()).isEqualTo("cold_start_voice_notes");
        assertThat(json.path("windows").get(2).path("used_frozen_style_profile").asBoolean()).isTrue();
        assertThat(json.path("windows").get(2).path("style_profile_source").asString()).isEqualTo("curated");

        WindowSummary deserializedWithoutSource = JSON_MAPPER.readValue(
                """
                {
                  "chat_id": 201,
                  "display_name": "Legacy",
                  "window_index": 0,
                  "policy_profile": "friend",
                  "model": "openai/gpt-5",
                  "reasoning_effort": "low",
                  "used_frozen_style_profile": true,
                  "tool_names": ["send_message"],
                  "block1_tokens": 100,
                  "block2_tokens": 200,
                  "initial_block3_tokens": 300,
                  "initial_history_messages": 5,
                  "session_start_timestamp": 1764310000,
                  "session_end_timestamp": 1764310100
                }
                """,
                WindowSummary.class);
        assertThat(deserializedWithoutSource.usedFrozenStyleProfile()).isTrue();
        assertThat(deserializedWithoutSource.styleProfileSource()).isEqualTo(ReplayReport.STYLE_SOURCE_JSON);
    }

    private static WindowSummary window(
            long chatId, String displayName, int index, boolean usedFrozen, String source) {
        return new WindowSummary(
                chatId,
                displayName,
                index,
                "friend",
                "openai/gpt-5",
                "low",
                usedFrozen,
                source,
                List.of("send_message"),
                100,
                200,
                300,
                5,
                1_764_310_000L,
                1_764_310_100L);
    }
}
