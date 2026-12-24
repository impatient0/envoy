---
description: Defines Envoy's M5 Epic 2 dialog representation audit, ReplayEvalCli v1.8+ parity and Gemini synthetic thoughtSignature handling, 5-arm isolated A/B prompt-format variant matrix, deterministic diff and interactive HTML report generation, and empirical promotion protocol.
---

# ADR 0014: Dialog Representation Audit, `ReplayEvalCli` Parity, and Controlled A/B Evaluation Framework

## Status

Accepted (extends [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), and [ADR 0015](0015-per-chat-reaction-pragmatics.md); amended with empirical `E2c` 3-model sweep results, locked `E2d` promotion bundle, rejected full-unbounded `v4`, and deferred `engagement` field-trial trigger; unified cold/warm `v4` reconciliation and `TOOL_RESULT` `origin` attribution refined in [ADR 0021](0021-llm-reasoning-cache-optout-and-runtime-guardrails.md), and complemented by closed-loop `AlignmentEvalCli` in [ADR 0023](0023-closed-loop-alignment-eval-suite.md)).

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
  Promote the deferred 3-tier `engagement` enum (`minimal` / `conversational` / `engaged`) into an active slice ONLY if the winning representation still exhibits systematic per-contact verbosity or reciprocity mismatch across distinct chats sharing the same primary profile that Block 2 curated excerpts cannot resolve.

### 6. Empirical `E2c` Sweep Results & Locked `E2d` Promotion Verdict

The controlled 5-arm × 3-model `E2c` sweep ran on fresh post-V10 Reaction Pragmatics read-only snapshots (`--seed 50`, `8` windows × `6` turns = `48` turns per arm across three active `friend` chats spanning sticker-heavy, reaction-heavy, and mixed sticker+reaction usage, all with curated Run 1 style profiles and Run 2 pragmatics; `--reasoning-effort low`; `720` live turns total with `0` errors, `0` invalid sticker IDs, `0` guillemets, and `0` markdown tells):

| Variant | 3-Model Avg Rate Error (`M / C / G`) | Short-BC `%` (`M / C / G`; owner `20.0%`) | Quotes (`M / C / G`; owner `15`) | Total Input Δ (`M / C / G`) | Warm `T1–T5` Cache Hit (`M / C / G`) |
| --- | --- | --- | --- | --- | --- |
| `baseline` | `4.19pp` (`4.97 / 3.56 / 4.03`) | `0.0 / 4.7 / 4.6%` | `2 / 0 / 1` | `0% / 0% / 0%` | `97.8 / 97.1 / 68.8%` |
| `v1_clean` | `4.33pp` (`4.29 / 4.11 / 4.58`) | `2.4 / 4.7 / 2.3%` | `2 / 0 / 0` | `+7.1 / +0.4 / +0.2%` | `97.9 / 97.2 / 68.8%` |
| `v2_b2_tool_excerpts` | `3.22pp` (`3.32 / 4.22 / 2.12`) | `4.6 / 4.8 / 11.4%` | `1 / 0 / 0` | `-0.5 / +0.4 / -1.2%` | `97.8 / 97.2 / 68.7%` |
| `v3_b3_compact_echo` | `3.61pp` (`4.21 / 3.71 / 2.91`) | `0.0 / 4.8 / 8.9%` | `1 / 0 / 1` | `-0.7 / -0.5 / -0.7%` | `98.3 / 97.5 / 68.9%` |
| `v4_b3_multiturn_tools` | `2.69pp` (`4.04 / 2.31 / 1.71`) | `2.3 / 15.6 / 15.6%` | `3 / 0 / 3` | `+33.9 / +77.9 / +6.8%` | `98.3 / 98.4 / 86.3%` |

Key empirical findings from deterministic metrics and side-by-side HTML transcript review:

- **Methodological cache-accounting findings:**
  In `v3_b3_compact_echo`, raw aggregate cache-hit jumps (`+10pp`) were confounded by 5-minute TTL bleed on Turn 0 from `v1_clean` (identical cold-start prefix);
  isolating warm turns (`T1–T5`) confirmed genuine `-0.5%` to `-0.7%` total input savings and `-14.0%` smaller warm cache writes on Claude (`19.5k -> 16.8k`).
  Conversely, on Gemini 4 Hydrogen, `baseline`–`v3` suffered a `0%` Turn-1 cache miss on all `8/8` windows because `GoogleGeminiLlmClient` merges consecutive `USER` messages (`[USER(block3_history), USER(block4_T0)]`) into a single `contents[0]` turn that mutates on Turn 1;
  `v4_b3_multiturn_tools` eliminated that Turn-1 cold-cache penalty completely (`0% -> 77%–87%` on Turn 1 across all `8/8` windows, lifting warm `T1–T5` cache hit `+17.5pp` at only `+6.8%` total input).
- **Voice fidelity vs. token cost trade-off:**
  Qualitative voice differences across arms were modest in human HTML review, while quantitatively `v4_b3_multiturn_tools` was the #1 performer overall (`2.69pp` avg error, unlocking owner-like short-backchannel cadence on Claude and Gemini and lifting quote-replies on MiniMax and Gemini) and `v2_b2_tool_excerpts` was the #1 zero-overhead performer (`3.22pp` avg error, `-0.5%` to `+0.4%` input tokens).
  However, splitting all 250 cold-start messages under unbounded `v4` breached §5's `<= +15%` input-token bar on Claude (`+77.9%` input / `+74%` cost) and MiniMax (`+33.9%` input / `+16.4%` cost).
- **Locked `E2d` production promotion bundle:**
  1. **`v1_clean` hygiene:**
     strip em-dashes from `src/main/resources/prompts/dm-runtime-rules.md` and Block 2 `Sticker library:`, surface `MessageReaction.chosen` attribution (`owner` / `peer` / `owner+peer`) in Block 2 and Block 3, enrich Block 2 grounded sticker lines with `sticker_id` + cached `visual_summary`, and render mid-turn `read_chat` tool responses in Block 3's compact enriched line format.
  2. **`v2_b2_tool_excerpts`:**
     render owner turns in Block 2 `Verbatim style excerpts:` in structured tool-call shape (`send_message`, `send_sticker`, `send_reaction`) so stratified sticker, quote-reply, and reaction examples consistently teach exact tool syntax inside cached Block 2 without polluting Block 3's chronological timeline (gating `send_sticker` excerpt formatting on active grounded catalog membership rather than `sticker_visual_cache` presence).
  3. **`v3_b3_compact_echo`:**
     collapse Turn `k`'s re-echoed `envoy (proxy):` body inside warm-turn `<new_messages>` into compact `[delivered #id]` ID-binding markers.
  4. **Bounded-tail `v4` cold-start Block 3 with pure reaction-only synthesis & single Global Defaults knob:**
     keep older cold-start history in the flat `USER` `<conversation_history>` blob and split only the most recent `N` authentic `owner (human)` turns (plus pure reaction-only peer bursts inside that tail, stripping `chosen` from the peer line and emitting standalone synthetic `ASSISTANT(send_reaction)` + `TOOL_RESULT` when `send_reaction` is active) into synthetic `ASSISTANT` / `TOOL_RESULT` turns (`synthetic = true`), leaving prior `origin = "daemon"` turns in `USER` chunks.
     Expose `N` as a single global knob `defaults.cold_start_multiturn_owner_turns` (default `12`, range `0..50`, `0` = disabled) in `config/policies.yaml`, `PolicyOverrideSchema` (`DEFAULTS_FIELDS`), and **Admin Dashboard → Global Defaults** (no 3-tier profile/chat overrides).
     Mixed reaction+reply and mixed text+sticker turns remain single-tool in `E2d` until the queued follow-up **Ordered Multi-Tool Write Batching** slice enables multi-write `ASSISTANT` batches in `DialogTurnRunner`.
- **Teacher-forcing eval limitation & deferred `engagement` verdict:**
  Cross-chat verbosity and over-questioning divergences appeared across the three `friend` chats, but teacher-forced `ReplayEvalCli` re-injects canonical owner replies on every turn and prevents real multi-turn drift;
  therefore, the deferred 3-tier `engagement` posture remains in `Waiting on an external trigger` gated on **real production field trials** rather than offline replay sweeps.
- **Root cause of sticker/reaction under-use & queued follow-up:**
  `E2c` showed that `88%` (`30/34`) of prior grounded stickers and `100%` (`4/4`) of evaluated sticker turns were mixed text+sticker bursts, whereas `send_message`, `send_sticker`, and `send_reaction` were mutually exclusive single-call terminal tools during `E2c`;
  **Ordered Multi-Tool Write Batching** (keeping narrow flat-schema tools while allowing ordered multi-write batches in a single `ASSISTANT` response under one turn commit and one trailing pacing hold) is specified in [ADR 0016](0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md).

## Rejected Alternatives

- **Full unbounded 250-message `v4` cold-start splitting in production:**
  Rejected after `E2c` measured `+77.9%` input tokens (`+74%` cost) on Claude 5.5 Sonnet and `+33.9%` input tokens (`+16.4%` cost) on MiniMax M4;
  replaced in `E2d` by bounded-tail `v4` (`defaults.cold_start_multiturn_owner_turns`, default `12`) to preserve Gemini's Turn-1 cache win and recency-driven tool/voice imitation within the token budget.
- **Injecting Block 2 curated excerpts as synthetic `ASSISTANT`/`TOOL_RESULT` turns inside Block 3 `messages[]`:**
  Rejected because provider APIs do not permit assistant tool-use roles inside `system`, and prepending out-of-date excerpts into chronological `messages[]` risks factual context bleed and violates [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md)'s 3-layer separation;
  `v2_b2_tool_excerpts` teaches exact tool-call syntax directly inside cached Block 2 instead.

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

- `ReplayEvalCli` achieves full `v1.8+` parity (curated style, emoji/sticker/reaction pragmatics, sticker visual cache, fail-closed `send_sticker`, per-bubble quote-replies, warm-session Block 3 echo fidelity, and Gemini 3/4 multi-turn compatibility) and now underpins reproducible multi-model representation benchmarks.
- `E2c`'s 5-arm × 3-model sweep settled `E2d`'s production rollout (`v1_clean` + `v2_b2_tool_excerpts` + `v3_b3_compact_echo` + bounded-tail `v4` controlled by `defaults.cold_start_multiturn_owner_turns`), rejected unbounded 250-message `v4`, kept 3-tier `engagement` deferred to real field trials, and surfaced **Ordered Multi-Tool Write Batching** as a grounded post-M5 follow-up.
