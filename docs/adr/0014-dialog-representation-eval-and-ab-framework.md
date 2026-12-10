---
description: Defines Envoy's M5 Epic 2 dialog representation audit, ReplayEvalCli v1.8+ parity and Gemini synthetic thoughtSignature handling, 5-arm isolated A/B prompt-format variant matrix, deterministic diff and interactive HTML report generation, and empirical promotion protocol.
---

# ADR 0014: Dialog Representation Audit, `ReplayEvalCli` Parity, and Controlled A/B Evaluation Framework

## Status

Accepted (extends [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md), and [ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md); production rollout of any winning format change under Slice `E2d` is gated on empirical `E2c` sweep results and will amend this ADR with the promoted winner and rejected variants).

## Context

After landing prompt framing overhaul and LLM-curated style profiles ([ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)) plus multi-turn excerpts and per-chat sticker/emoji pragmatics ([ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)), a live-code audit of Envoy's prompt assembly (`PromptAssembler`, `DialogTurnRunner`, `dm-runtime-rules.md`), LLM wire adapters (`GoogleGeminiLlmClient`, `OpenAiCompletionsLlmClient`), and offline replay evaluator (`ReplayEvalCli`, `HistoricalReplayEvaluator`, `ReplayMessagesDbReader`) surfaced two classes of gaps:

1. **Offline evaluation parity gaps (`ReplayEvalCli` vs. production `DialogTurnRunner`):**
   - `ReplayMessagesDbReader` loads `chat_settings`, `policy_overrides`, `media_artifacts`, and `chat_style_profiles`, but ignores Flyway `V9` `chat_pragmatics_profiles` and `sticker_visual_cache` (and will also need `reactions_json` once Per-Chat Reaction Pragmatics lands).
   - `HistoricalReplayEvaluator` hardcodes `hasGroundedStickerCatalog = false`, omits `ResolvedPragmaticsProfile` / `pragmaticsCurationActive` / `stickerVisualSummariesByStickerId`, does not fail-closed validate `send_sticker.sticker_id` against the chat's grounded catalog, converts sticker-only historical owner turns into synthetic `noop` calls, extracts only `.findFirst()` for `reply_to_msg_id`, and omits sticker/pragmatics tracking from `ReplayReport` and `StyleTellAnalyzer`.
   - Warm-session Block 3 teacher forcing filters Turn `k`'s text owner messages out of `<new_messages>`, diverging from production (`DialogTurnRunner` calls `read_chat(after_msg_id=...)` after fire-and-forget `send_message` and echoes Turn `k`'s delivered daemon bubbles in `<new_messages>`) and hiding Turn `k`'s `msg_id` whenever a peer quote-replies `(reply to #<id>)` on Turn `k+1`.
   - Teacher-forced synthetic `ToolUsePart`s emit `thoughtSignature = null`, which causes native Gemini 3/4 endpoints to reject multi-turn replay windows with HTTP `400` (`missing thought_signature`), whereas unconditionally setting a sentinel string on `ToolUsePart` would leak `extra_content.google.thought_signature` onto non-Gemini OpenAI-compatible routes (Moonshot, MiniMax, Anthropic-via-OpenRouter).
2. **Production dialog representation inconsistencies across Blocks 1–4 and tool outputs:**
   - `MessageReaction` carries `chosen: boolean` (identifying owner vs. peer reactions in 1-on-1 DMs), yet `PromptAssembler.formatReactions` strips `chosen` completely, emitting ambiguous `[reactions: ❤️]` in both Block 2 excerpts and Block 3 history.
   - `src/main/resources/prompts/dm-runtime-rules.md` contains 6 em-dashes (`—`) and `PromptAssembler.formatStickerLibraryLine` emits `— use when:`, self-priming an AI typography tell that Block 1 forbids and `StyleTellAnalyzer` penalizes.
   - Block 2 `Verbatim style excerpts:` renders flat prose lines (`[#id] owner (human): ...`) without grouping owner bubbles into a `send_message` turn and without `sticker_id` / `visual_summary` on grounded sticker lines, while Block 3 switches abruptly from a monolithic `USER` `<conversation_history>` blob on cold wake to alternating `USER` / `ASSISTANT (tool_use)` / `TOOL_RESULT` / `USER (<new_messages>)` turns mid-session (echoing Turn `k`'s full `send_message` body right beneath the `ASSISTANT` call).
   - Mid-turn `read_chat` tool calls return raw snake_case `ReadChatResponse` JSON (including connector metadata noise and omitting cached `MediaArtifact` transcripts and sticker visual summaries).

Finally, bare ungrounded `Top reactions:` still sits in Block 2 alongside grounded `Emoji pragmatics:` and `Sticker library:`;
sequencing the cross-repo **Per-Chat Reaction Pragmatics** item ahead of M5 Epic 2 ensures the live A/B sweeps benchmark the complete, finalized Block 2 pragmatics surface rather than a half-migrated layout.

## Decision

### 1. Pre-Sequencing Boundary & Envoy-Only Epic 2 Scope

- **Prerequisite:**
  **Per-Chat Reaction Pragmatics** (cross-repo `tg-cadence` + Envoy) lands first in a separate session before Slice `E2a` starts, retiring bare `Top reactions:` in Block 2 and populating persisted reaction pragmatics in `data/envoy.db`.
- **Envoy-only execution:**
  M5 Epic 2 itself requires zero `tg-cadence` or Hermes wire-protocol changes and zero speculative runtime knobs in `config/policies.yaml` or `src/main/resources/application.yaml`;
  all experimental representation variants stay strictly behind `ReplayEvalCli` flags until empirically promoted in `E2d`.

### 2. `ReplayEvalCli` Parity & Gemini-Scoped Synthetic `thoughtSignature` (`E2a`)

1. **Full `v1.8+` Block 2 & Block 3 offline parity:**
   - `ReplayMessagesDbReader` loads `chat_pragmatics_profiles` (including emoji, sticker, and post-prerequisite reaction pragmatics) and `sticker_visual_cache` from `--envoy-db`.
   - `HistoricalReplayEvaluator` wires `ResolvedPragmaticsProfile`, `pragmaticsCurationActive`, `hasGroundedStickerCatalog`, `stickerVisualSummariesByStickerId`, fail-closed `send_sticker` catalog validation, teacher-forced `send_sticker` for grounded historical owner sticker turns, and production-faithful warm-session `<new_messages>` reconciliation into the `baseline` replay path.
   - `ReplayReport` and `StyleTellAnalyzer` record full per-bubble `reply_to_msg_id` usage, `send_sticker` / historical owner sticker counts and invalid-ID counts, `pragmatics_source`, `grounded_sticker_count`, bounded `prior_context` (for self-contained HTML window rendering without reopening `messages.db`), emoji rate, lowercase rate, and short-backchannel rate (`<= 12` chars or `1–2` words, directly tracking [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)'s terse-reply self-conditioning failure mode).
2. **Explicit `synthetic` flag on `LlmContentPart.ToolUsePart`:**
   - Extend `LlmContentPart.ToolUsePart` with `boolean synthetic` (defaulting to `false` on existing 3-arg and 4-arg constructors):
     `record ToolUsePart(String id, String name, Map<String, Object> input, String thoughtSignature, boolean synthetic)`.
   - `GoogleGeminiLlmClient` emits `"thoughtSignature": "skip_thought_signature_validator"` ONLY when `tu.synthetic() && tu.thoughtSignature() == null`.
   - `OpenAiCompletionsLlmClient` emits `extra_content.google.thought_signature = "skip_thought_signature_validator"` ONLY when `tu.synthetic() && tu.thoughtSignature() == null` AND `route.targetModel()` targets a Gemini model (`gemini-*` or `google/gemini-*`), ensuring non-Gemini routes (MiniMax, Claude, Moonshot) never receive stray Google-specific fields.
   - Non-synthetic production multi-round tool calls retain `synthetic = false` so dropped real Gemini thought signatures still fail loudly.
   - Because `E2a` modifies `src/main/java/com/impatient0/envoy/llm/`, the mandatory main-session `LlmLiveProviderContractTest` gate applies before `/wrap-up`.

### 3. Controlled 5-Arm Isolated Prompt-Format Variant Matrix (`E2b`)

`ReplayEvalCli` introduces an eval-only `PromptFormatVariant` strategy selectable via `--prompt-variant <id>` (default `baseline`) plus multi-variant comparison (`--compare <v1,v2,...>` or `--diff <report1.json> <report2.json> [...]`) so every representation hypothesis is tested in isolation against identical sampled windows without mutating production `PromptAssembler` defaults:

1. **`baseline`:**
   Exact production Block 1–4 assembly (with `E2a` parity fixes).
2. **`v1_clean` (hygiene & attribution baseline):**
   - Strips em-dashes (`—`) from Block 1 `dm-runtime-rules.md` and Block 2 `Sticker library:` (`- use when:` or `: ` separator).
   - Surfaces `MessageReaction.chosen` attribution in Block 2 excerpts and Block 3 history (`owner` / `peer` / `owner+peer` in 1-on-1 DMs).
   - Enriches Block 2 excerpt sticker lines with `sticker_id` and cached `visual_summary` whenever the sticker belongs to the chat's active grounded `Sticker library:`.
   - Renders mid-turn `read_chat` tool responses in Block 3's compact enriched line format instead of raw `ReadChatResponse` JSON.
3. **`v2_b2_tool_excerpts` (`v1_clean` + Block 2 tool-call excerpts):**
   Renders owner turns inside Block 2 `Verbatim style excerpts:` in structured tool-call shapes matching `src/main/resources/tools/dialog-tools.yaml` (`send_message(bubbles=[...])`, `send_sticker(...)`, `send_reaction(...)`) while keeping peer lines in Block 3's exact `[#id] peer:` format.
4. **`v3_b3_compact_echo` (`v1_clean` + Block 3 warm-session echo deduplication):**
   Replaces Turn `k`'s full re-echoed `envoy (proxy): <text>` body inside Turn `k+1`'s `<new_messages>` with a compact ID-binding marker (for example `[delivered #101]` / `[delivered #101, #102]`) so `msg_id` references remain resolvable for quote-replies and edits while cutting token duplication and `envoy (proxy):` self-conditioning with zero Breakpoint 3 prefix-cache invalidation (strictly append-only).
5. **`v4_b3_multiturn_tools` (`v1_clean` + Block 3 cold-start structured multi-turn history):**
   Splits cold-start `<conversation_history>` into alternating `USER` (peer turns and time gaps) and synthetic `ASSISTANT (send_message / send_sticker)` + `TOOL_RESULT` turns (`synthetic = true`) for authentic `owner (human)` turns, while keeping prior `origin = "daemon"` turns tagged distinctly outside the assistant-voice role to prevent [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md) self-conditioning.

### 4. Deterministic Diff Reports & Interactive HTML Artifacts (`E2b`)

- `ReplayEvalCli` supports `--format markdown|json|html` for both single runs and multi-report A/B comparisons (`--diff` / `--compare`), remaining strictly deterministic with zero `--judge-model` LLM-as-judge calls.
- **Deterministic A/B diff metrics:**
  Compare each variant against `baseline` and against the historical owner ground truth across style-tell counts (`—`, `«`/`»`, markdown), distance-to-owner-baseline (`avg_bubbles_per_turn`, `avg_chars_per_bubble`, `trailing_period_rate`, `trailing_question_rate`, `lowercase_rate`, `emoji_rate`, `short_backchannel_rate`, `noop_rate`, per-bubble `reply_to_msg_id`, `send_reaction`, `send_sticker` + invalid sticker ID rate), cache-hit ratio, input/output/reasoning tokens, USD cost, and latency (`p50`/`p90`/`max`).
- **Self-contained interactive HTML artifacts (`--format html --out <dir>`):**
  Writes an aggregate `index.html` A/B summary matrix linking to per-window `window-N.html` interactive viewers modeled on Envoy's established `data/eval/html-v2` viewer layout:
  - Topbar with chat/profile/time-span/Block 1–3 token badges, `1..N` keyboard-navigable variant/model switcher tabs, `c` side-by-side compare toggle, and AI-tell highlight toggle (`—`, `«`/`»`, `**`).
  - Summary telemetry strip with variant-vs-baseline delta badges and output-vs-reasoning token split bars.
  - Collapsible `<details>` prior-context pane populated from `WindowSummary.prior_context`.
  - Turn-by-turn canonical owner lane paired with variant/model lanes supporting per-bubble quote-reply previews (`reply_to_msg_id`), `send_sticker` badges/visual summaries, `send_reaction` badges, `escalate_to_owner`, and `noop`.

### 5. Controlled Sweep Protocol, Promotion Bar, & `engagement` Trigger (`E2c` → `E2d`)

- **Dataset & model roster (`E2c`, Gear 1 interactive):**
  Run fixed-seed sweeps (`5–8` windows × `6` turns = `30–48` turns across `2–3` active chats covering casual and work profiles) against fresh read-only `messages.db` and `envoy.db` snapshots captured after Per-Chat Reaction Pragmatics curation is live, across three models spanning Envoy's wire protocols:
  - **MiniMax M4** (via OpenRouter),
  - **Claude 5.5 Sonnet** (`anthropic/claude-sonnet-5.5`), and
  - **Gemini 4 Hydrogen** (`google:gemini-4-hydrogen`).
- **Empirical promotion bar (`E2d`):**
  Promote a variant into production ONLY if it (a) improves or matches qualitative voice fidelity (verified via HTML/Markdown side-by-side transcript review) and deterministic distance-to-owner-baseline across the tested models, (b) introduces zero AI-tell regressions and zero schema/tool-call errors, and (c) preserves warm-turn prefix-cache hit ratios without disproportionate input-token inflation (`<= +15%` unless voice fidelity gain is decisive).
- **Deferred 3-tier `engagement` posture trigger:**
  Promote the deferred `engagement` enum (`minimal` / `conversational` / `engaged`) out of `Waiting on an external trigger` in [`docs/backlog.md`](../backlog.md) ONLY if the winning representation still exhibits systematic per-contact verbosity or reciprocity mismatch across distinct chats sharing the same primary profile that Block 2 curated excerpts cannot resolve.

## Rejected Alternatives

- **Running M5 Epic 2 before shipping Per-Chat Reaction Pragmatics:**
  Rejected because Block 2 would still contain bare ungrounded `Top reactions:` beside grounded `Emoji pragmatics:` and `Sticker library:`, risking a second A/B sweep immediately after Reaction Pragmatics lands.
- **Dropping `v4_b3_multiturn_tools` from the eval matrix before measuring it:**
  Rejected because testing cold-start structured Block 3 tool-call history is purely eval-side and gives hard empirical evidence (on both voice fidelity and Gemini `skip_thought_signature_validator` / token overhead) so the question is settled by data rather than speculation.
- **Unconditionally substituting `"skip_thought_signature_validator"` on all `thoughtSignature == null` `ToolUsePart`s:**
  Rejected because silently patching missing signatures on real production multi-round turns masks genuine adapter bugs;
  an explicit `synthetic` flag keeps production fail-loud while letting synthetic replay/history turns run cleanly on Gemini without leaking `extra_content.google` onto non-Gemini providers.
- **Adding `--judge-model` LLM-as-judge scoring upfront in `E2b`:**
  Rejected per [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md) because deterministic lint/distance/cache metrics plus interactive HTML side-by-side transcript inspection are cheaper, reproducible, and higher-signal on subtle personal voice fidelity for a bounded 5-arm × 3-model matrix.
- **Exposing speculative prompt-format variants as `config/policies.yaml` or `application.yaml` toggles:**
  Rejected to keep production configuration lean and free of experimental dead knobs;
  variants stay isolated inside `ReplayEvalCli` until `E2d` promotes only proven winners.

## Consequences

- `ReplayEvalCli` achieves full `v1.8+` parity (curated style, emoji/sticker/reaction pragmatics, sticker visual cache, fail-closed `send_sticker`, per-bubble quote-replies, warm-session Block 3 echo fidelity, and Gemini 3/4 multi-turn compatibility) before any A/B data is collected.
- Controlled 5-arm sweeps across MiniMax M4, Claude 5.5 Sonnet, and Gemini 4 Hydrogen produce both deterministic A/B delta tables and self-contained interactive HTML comparison artifacts (`index.html` + `window-N.html`) for rapid human voice-fidelity review.
- Production `PromptAssembler`, `dm-runtime-rules.md`, and `DialogTurnRunner` remain completely untouched until `E2c` produces empirical evidence justifying `E2d` promotion.
