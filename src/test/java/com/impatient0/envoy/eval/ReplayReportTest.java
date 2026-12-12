package com.impatient0.envoy.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.impatient0.envoy.eval.ReplayReport.BubbleSummary;
import com.impatient0.envoy.eval.ReplayReport.LatencyQuantiles;
import com.impatient0.envoy.eval.ReplayReport.PeerMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.PriorMessageSummary;
import com.impatient0.envoy.eval.ReplayReport.TokenSummary;
import com.impatient0.envoy.eval.ReplayReport.TurnResult;
import com.impatient0.envoy.eval.ReplayReport.WindowSummary;
import com.impatient0.envoy.testsupport.EvalFixtures;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReplayReportTest {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @Test
    void formatMarkdownDistinguishesCuratedJsonAndColdStartStyleSources() {
        ReplayReport report = EvalFixtures.replayReport(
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
                .contains("**Prompt Variant:** `baseline`")
                .contains("### Window 0 — Alice (`chat_id=101`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `curated`")
                .contains("### Window 1 — Bob (`chat_id=102`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `json`")
                .contains("### Window 2 — Cara (`chat_id=103`)")
                .contains("- **Profile:** `friend` | **Model:** `openai/gpt-5` | **Reasoning:** `low` | **Style Profile:** `cold_start_voice_notes`");
    }

    @Test
    void preservesUsedFrozenStyleProfileJsonFieldAndLegacyConstructorCompatibility() throws Exception {
        WindowSummary legacyTrue = EvalFixtures.windowSummary(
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
        WindowSummary legacyFalse = EvalFixtures.windowSummary(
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

        ReplayReport report = EvalFixtures.replayReport(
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
        assertThat(json.path("prompt_variant").asString()).isEqualTo("baseline");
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
        assertThat(deserializedWithoutSource.pragmaticsSource()).isEqualTo(ReplayReport.PRAGMATICS_SOURCE_NONE);
        assertThat(deserializedWithoutSource.groundedStickerCount()).isZero();
        assertThat(deserializedWithoutSource.priorContext()).isEmpty();

        TurnResult legacyTurn = JSON_MAPPER.readValue(
                """
                {
                  "chat_id": 201,
                  "window_index": 0,
                  "turn_index": 0,
                  "peer_burst": [{"msg_id": 1, "timestamp": 1764310000, "text": "hi", "media_type": null}],
                  "historical_owner_bubbles": ["yo"],
                  "historical_reply_to_msg_id": 1,
                  "envoy_terminal_action": "send_message",
                  "envoy_bubbles": ["hey"],
                  "envoy_reply_to_msg_id": 1,
                  "tool_rounds": 1,
                  "input_tokens": 100,
                  "output_tokens": 10,
                  "reasoning_tokens": 0,
                  "cache_creation_input_tokens": 0,
                  "cache_read_input_tokens": 0,
                  "latency_ms": 50,
                  "estimated_prompt_tokens": 90
                }
                """,
                TurnResult.class);
        assertThat(legacyTurn.envoyBubblesStructured()).containsExactly(new BubbleSummary("hey", 1L));
        assertThat(legacyTurn.historicalOwnerBubblesStructured()).containsExactly(new BubbleSummary("yo", 1L));
        assertThat(legacyTurn.invalidStickerIdCount()).isZero();

        StyleTellAnalyzer.StyleMetrics legacyMetrics = JSON_MAPPER.readValue(
                """
                {
                  "total_turns": 1,
                  "reply_turns": 1,
                  "total_bubbles": 1,
                  "em_dash_count": 0,
                  "guillemet_count": 0,
                  "markdown_tell_count": 0,
                  "trailing_period_rate": 0.0,
                  "trailing_question_rate": 0.0,
                  "avg_bubbles_per_turn": 1.0,
                  "avg_chars_per_bubble": 3.0,
                  "noop_count": 0,
                  "noop_rate": 0.0,
                  "reply_to_msg_id_count": 1,
                  "send_reaction_count": 0
                }
                """,
                StyleTellAnalyzer.StyleMetrics.class);
        assertThat(legacyMetrics.sendStickerCount()).isZero();
        assertThat(legacyMetrics.invalidStickerIdCount()).isZero();
        assertThat(legacyMetrics.emojiRate()).isZero();
        assertThat(legacyMetrics.lowercaseRate()).isZero();
        assertThat(legacyMetrics.shortBackchannelRate()).isZero();
    }

    @Test
    void formatsExtendedV18PragmaticsStickersPriorContextAndStyleMetricsInJsonAndMarkdown() throws Exception {
        WindowSummary win = new WindowSummary(
                101L,
                "Alice",
                0,
                "friend",
                "google:gemini-4-hydrogen",
                "low",
                true,
                ReplayReport.STYLE_SOURCE_CURATED,
                ReplayReport.PRAGMATICS_SOURCE_CURATED,
                3,
                List.of("read_chat", "send_message", "send_sticker"),
                120,
                340,
                400,
                5,
                List.of(new PriorMessageSummary(1L, 1_764_309_900L, false, "peer", "earlier", null, null)),
                1_764_310_000L,
                1_764_310_200L);
        TurnResult turn = EvalFixtures.turnResult(
                101L,
                0,
                0,
                List.of(new PeerMessageSummary(2L, 1_764_310_000L, "prod broke", null)),
                List.of(),
                List.of(),
                2L,
                "stk_cat",
                "send_sticker",
                List.of(),
                List.of(),
                2L,
                null,
                "stk_cat",
                1,
                2,
                150,
                12,
                0,
                0,
                100,
                0.0005,
                null,
                180L,
                140);
        ReplayReport report = EvalFixtures.replayReport(
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                "+03:00",
                42L,
                false,
                null,
                null,
                60,
                1,
                1,
                1,
                1,
                1,
                1,
                TokenSummary.fromTurns(List.of(turn)),
                LatencyQuantiles.fromTurns(List.of(turn), false),
                StyleTellAnalyzer.analyze(List.of(turn)),
                List.of(win),
                List.of(turn));

        String md = report.formatMarkdown();
        assertThat(md)
                .contains("| Emoji rate |")
                .contains("| Lowercase rate |")
                .contains("| Short-backchannel rate |")
                .contains("| `send_sticker` count | 1 | 1 |")
                .contains("| Invalid sticker ID attempts | 1 | 0 |")
                .contains("**Pragmatics:** `curated` (3 grounded stickers)")
                .contains("`[sticker: stk_cat]` `(reply_to=#2)`")
                .contains("**Envoy (`send_sticker`):** `stk_cat` `(reply_to=#2)`")
                .contains("invalid_sticker_ids=1");

        JsonNode json = JSON_MAPPER.readTree(report.formatJson(JSON_MAPPER));
        assertThat(json.path("windows").get(0).path("pragmatics_source").asString()).isEqualTo("curated");
        assertThat(json.path("windows").get(0).path("grounded_sticker_count").asInt()).isEqualTo(3);
        assertThat(json.path("windows").get(0).path("prior_context")).hasSize(1);
        assertThat(json.path("turns").get(0).path("envoy_sticker_id").asString()).isEqualTo("stk_cat");
        assertThat(json.path("turns").get(0).path("historical_owner_sticker_id").asString()).isEqualTo("stk_cat");
        assertThat(json.path("turns").get(0).path("invalid_sticker_id_count").asInt()).isEqualTo(1);
    }

    @Test
    void defaultsMissingPromptVariantToBaselineWhenDeserializingLegacyReportJson() throws Exception {
        String legacyJson = """
                {
                  "db_path": "messages.db",
                  "policies_path": "config/policies.yaml",
                  "timezone": "+03:00",
                  "seed": 42,
                  "dry_run": true,
                  "session_gap_min": 60,
                  "windows_requested": 1,
                  "turns_per_window": 1,
                  "contacts_loaded": 1,
                  "contacts_evaluated": 1,
                  "windows_sampled": 0,
                  "total_turns": 0,
                  "tokens": {
                    "total_input_tokens": 0,
                    "total_output_tokens": 0,
                    "total_reasoning_tokens": 0,
                    "total_cache_creation_input_tokens": 0,
                    "total_cache_read_input_tokens": 0,
                    "cache_hit_ratio": 0.0
                  },
                  "latency_ms": {"count": 0},
                  "style_tells": {
                    "envoy": {
                      "total_turns": 0, "reply_turns": 0, "total_bubbles": 0,
                      "em_dash_count": 0, "guillemet_count": 0, "markdown_tell_count": 0,
                      "trailing_period_rate": 0.0, "trailing_question_rate": 0.0,
                      "avg_bubbles_per_turn": 0.0, "avg_chars_per_bubble": 0.0,
                      "noop_count": 0, "noop_rate": 0.0, "reply_to_msg_id_count": 0, "send_reaction_count": 0
                    },
                    "historical_baseline": {
                      "total_turns": 0, "reply_turns": 0, "total_bubbles": 0,
                      "em_dash_count": 0, "guillemet_count": 0, "markdown_tell_count": 0,
                      "trailing_period_rate": 0.0, "trailing_question_rate": 0.0,
                      "avg_bubbles_per_turn": 0.0, "avg_chars_per_bubble": 0.0,
                      "noop_count": 0, "noop_rate": 0.0, "reply_to_msg_id_count": 0, "send_reaction_count": 0
                    }
                  },
                  "windows": [],
                  "turns": []
                }
                """;
        ReplayReport deserialized = JSON_MAPPER.readValue(legacyJson, ReplayReport.class);
        assertThat(deserialized.promptVariant()).isEqualTo("baseline");
    }

    @Test
    void formatsWriteBatchTurnsInMarkdownAndPreservesLegacyTurnDeserialization() throws Exception {
        WindowSummary win = window(101L, "Alice", 0, true, ReplayReport.STYLE_SOURCE_CURATED);
        TurnResult batchTurn = new TurnResult(
                101L,
                0,
                0,
                List.of(new PeerMessageSummary(1L, 1_764_310_000L, "dinner?", null)),
                List.of("yes!"),
                List.of(new BubbleSummary("yes!", 1L)),
                1L,
                "stk_cat",
                "write_batch",
                List.of("be there at 7"),
                List.of(new BubbleSummary("be there at 7", 1L)),
                1L,
                "🔥",
                "stk_cat",
                List.of("send_reaction", "send_message", "send_sticker"),
                List.of("🔥"),
                List.of("stk_cat"),
                0,
                1,
                100,
                25,
                0,
                0,
                50,
                0.001,
                null,
                180L,
                95);

        ReplayReport report = EvalFixtures.replayReport(
                "messages.db",
                "envoy.db",
                null,
                "config/policies.yaml",
                "+03:00",
                42L,
                false,
                null,
                null,
                60,
                1,
                1,
                1,
                1,
                1,
                1,
                TokenSummary.fromTurns(List.of(batchTurn)),
                LatencyQuantiles.fromTurns(List.of(batchTurn), false),
                StyleTellAnalyzer.analyze(List.of(batchTurn)),
                List.of(win),
                List.of(batchTurn));

        String md = report.formatMarkdown();
        assertThat(md)
                .contains("**Envoy (`write_batch`: `send_reaction`, `send_message`, `send_sticker`):**")
                .contains("`[reaction: 🔥]`")
                .contains("\"be there at 7\" `(reply_to=#1)`")
                .contains("`[sticker: stk_cat]`")
                .contains("| Reply turns | 1 | 1 |")
                .contains("| `send_reaction` count | 1 | 0 |")
                .contains("| `send_sticker` count | 1 | 1 |");

        JsonNode json = JSON_MAPPER.readTree(report.formatJson(JSON_MAPPER));
        assertThat(json.path("turns").get(0).path("envoy_executed_actions"))
                .hasSize(3);
        assertThat(json.path("turns").get(0).path("envoy_reactions").get(0).asString()).isEqualTo("🔥");
        assertThat(json.path("turns").get(0).path("envoy_sticker_ids").get(0).asString()).isEqualTo("stk_cat");

        TurnResult legacyReactionTurn = JSON_MAPPER.readValue(
                """
                {
                  "chat_id": 201,
                  "window_index": 0,
                  "turn_index": 0,
                  "peer_burst": [{"msg_id": 1, "timestamp": 1764310000, "text": "ok", "media_type": null}],
                  "historical_owner_bubbles": ["sure"],
                  "envoy_terminal_action": "send_reaction",
                  "envoy_bubbles": [],
                  "envoy_reaction_emoji": "👍",
                  "tool_rounds": 1,
                  "input_tokens": 100,
                  "output_tokens": 10,
                  "reasoning_tokens": 0,
                  "cache_creation_input_tokens": 0,
                  "cache_read_input_tokens": 0,
                  "latency_ms": 50,
                  "estimated_prompt_tokens": 90
                }
                """,
                TurnResult.class);
        assertThat(legacyReactionTurn.envoyExecutedActions()).containsExactly("send_reaction");
        assertThat(legacyReactionTurn.envoyReactions()).containsExactly("👍");
        assertThat(legacyReactionTurn.envoyStickerIds()).isEmpty();
    }

    private static WindowSummary window(
            long chatId, String displayName, int index, boolean usedFrozen, String source) {
        return EvalFixtures.windowSummary(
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
