---
description: Defines Envoy's OpenRouter reasoning/reasoning_details round-tripping, extended ReasoningEffort tiers (xhigh/max), LlmRequest-level cache opt-out for one-shot utility calls, Block 1 owner-authority and force-majeure guardrails, unified cold/warm v4 history rendering direction, and explicit one-shot directive confirmation direction.
---

# ADR 0021: LLM Reasoning Continuity, Request-Level Cache Opt-Out, Runtime Guardrails, & Dialog/One-Shot Hygiene

## Status

Accepted (extends [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0004](0004-policy-engine-media-pacing-and-missions.md), [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md), and [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md); Part 1 landed in `fix/llm-reasoning-cache-and-rules`, Part 2 queued in [`docs/backlog.md`](../backlog.md)).

## Context

Live production diagnostics on two Telegram DM cases (`266432237` and `188150482`), offline replay review (`data/eval/m5-e2c/` Window 1), and live wire probes against Google Gemini 4 and OpenRouter Anthropic surfaced five operational and architectural issues:

1. **OpenRouter reasoning extraction & adaptive thinking thresholds:**
   - `OpenAiCompletionsLlmClient` only bound `choices[0].message.reasoning_content`, leaving `LlmResponse.reasoningContent()` permanently `null` on OpenRouter (which returns `choices[0].message.reasoning` and `choices[0].message.reasoning_details` carrying signed Anthropic thinking blocks) and dropping `reasoning_details` across multi-round tool calls.
   - Live probes on `anthropic/claude-sonnet-5.5` confirmed adaptive thinking skips CoT (`0` reasoning tokens) routinely at `low` and `medium` on short DM turns while activating cleanly at `high` (`~25–49` tokens) and `xhigh` (`~62` tokens), and confirmed all OpenRouter Anthropic upstreams return HTTP `400` if `tool_choice: "required"` is combined with thinking.
2. **Gemini 4 implicit caching & upcoming write surcharge:**
   - Live probes confirmed `models/gemini-4-hydrogen` rejects explicit `POST /v1beta/cachedContents` (`HTTP 400 INVALID_ARGUMENT: Explicit caching is not supported for models/gemini-4-hydrogen.`) and relies on implicit prefix caching (currently unguaranteed LRU eviction past `~50–90s`, transitioning on `2027-01-12` to a guaranteed `5m` minimum TTL with a `1.25x` write surcharge and `cacheControl: {"mode": "OFF"}` opt-out).
   - Envoy's 9 one-shot utility `LlmRequest` callers (classifiers, vision/sticker summarizers, STT, and style/pragmatics curators/extractors) previously passed a dummy `CacheTtl.FIVE_MINUTES`.
3. **Behavioral guardrails & Block 1 hygiene:**
   - Live turns fabricated unverifiable real-time physical state and meetup ETAs (`266432237`), replay turns contradicted `owner (human)` statements to soothe peer anxiety (`m5-e2c` Window 1), and a force-majeure illness reply stalled an active `notify_on_progress` mission (`188150482`).
   - Meanwhile, `src/main/resources/prompts/dm-runtime-rules.md` accumulated duplicated `dialog-tools.yaml` argument prose (notably the `reply_to_msg_id` paragraph) and friend-biased wording (`"banter, teasing"`, `"repetitive 1-word backchannels"`) in universal Block 1.
4. **Warm-session `v4` patchiness, origin attribution, & dangling sessions:**
   - Cold-start `v4` renders authentic `owner (human)` bursts as unlabeled synthetic `ASSISTANT` tool calls, while `reconcileWarmSession` dumps mid-session manual human exchanges into a flat `USER` `<new_messages>` block repeating a device-inaccurate `[owner phone reply]` prefix, and `DialogTurnRunner` persists `CacheSession` before turn completion (leaving dangling consecutive `user` turns when a cold wake aborts before Turn 0 commits).
5. **`[ONE-SHOT]` blind auto-confirm race:**
   - `DialogTurnRunner.resolveActiveOneShotDirectives` re-queries SQLite after `send_message` queues, creating both an in-flight race (confirming a brand-new `[ONE-SHOT]` directive the LLM never saw in Block 2) and mid-thread false confirmation when Envoy replies to an unrelated topic before addressing the directive.

## Decision

### 1. LLM Reasoning Continuity, Extended Effort Tiers, & Request-Level Cache Opt-Out (Landed)

1. **Extended `ReasoningEffort` tiers (`none | low | medium | high | xhigh | max`):**
   - `ReasoningEffort` adds `XHIGH("xhigh")` and `MAX("max")` (automatically exposed via `/admin/api/policies/schema` and the Dashboard).
   - OpenRouter forwards `reasoning.effort` verbatim;
     Moonshot maps `LOW` -> `"low"` and `MEDIUM|HIGH|XHIGH|MAX` -> `"high"`;
     AI Tunnel forwards `yamlValue()` on non-`NONE`;
     `GoogleGeminiLlmClient` maps Gemini 2.5 `thinkingBudget` `1024/4096/8192/16384/24576` and clamps Gemini 3/4 `thinkingLevel` at `"high"`.
2. **OpenRouter `reasoning` & `reasoning_details` round-tripping:**
   - `OpenAiCompletionsLlmClient` falls back to `choices[0].message.reasoning` when `reasoning_content` is absent, surfaces `choices[0].message.reasoning_details` on `LlmResponse` and `LlmMessage`, and round-trips `reasoning_details` on `ASSISTANT` messages for `LlmPreset.OPENROUTER` across multi-round tool calls (carried through `DialogTurnRunner` and `HistoricalReplayEvaluator`).
3. **`LlmRequest`-level cache opt-out (`cacheTtl == null`):**
   - `LlmRequest.cacheTtl` is nullable (`null` disables caching, exposed via `isCachingEnabled()`), keeping policy `CacheTtl` strictly `5m | 1h` with zero policy-schema churn.
   - When disabled, `GoogleGeminiLlmClient` emits `"cacheControl": {"mode": "OFF"}` (live-verified HTTP `200` on `gemini-4-hydrogen` and `gemini-3-flash-preview`), `OpenAiCompletionsLlmClient` omits `cache_control` breakpoints and `prompt_cache_key`, and `AnthropicMessagesLlmClient` omits `cache_control`.
   - All 9 one-shot utility callers (`StickerEmojiPragmaticsService` ×2, `StyleProfileCuratorService`, `StyleProfileExtractorService` ×2, `TurnPacingClassifier`, `LlmUrgencyClassifier`, `ImageSummaryService`, `LlmAudioSpeechToTextClient`) pass `null`, while dialog turns (`DialogTurnRunner`, `HistoricalReplayEvaluator`) remain cached.
4. **Block 1 ground-truth & force-majeure rules:**
   - `src/main/resources/prompts/dm-runtime-rules.md` enforces an unconditional **Owner-Authority Invariant** (never contradict, retract, or dismiss `owner (human)` statements), a **Consequential Real-World Truth Boundary** (never fabricate live physical state/location/ETAs, event status, commitments/money, or third-party claims; use Mode 1 silent `escalate_to_owner` for unread unverifiable live-state messages; keep ordinary humor/warmth free), and **Mission Force-Majeure Early Exit** (keep ordinary hesitation active, but on concrete external blockers respond warmly without parroting mission wording and call `record_directive_outcome(status="needs_owner_input")` citing peer evidence).

### 2. Follow-Up Prompt, Unified `v4`, & Explicit `[ONE-SHOT]` Hygiene (Queued)

1. **Block 1 rules & tool-schema hygiene:**
   - Strip duplicated tool-argument prose and the duplicated `reply_to_msg_id` paragraph from Rule 2 in `src/main/resources/prompts/dm-runtime-rules.md` (keeping concise parameter guidance in `src/main/resources/tools/dialog-tools.yaml`, plus fire-and-forget, ordered batching, and `aborted_draft_recovery` behavior in Rule 2).
   - Make Rule 3 and Rule 5's humor/warmth carve-out register-neutral (removing `"banter, teasing"` and `"repetitive 1-word backchannels"`, keeping banter/hook reciprocity scoped to `friend.instructions` in `config/policies.yaml`).
   - Add concise non-verbatim directive phrasing and anti-re-asking guidance to Rule 8 (do not repeat directive wording verbatim unless requested; do not mechanically re-ask unanswered questions turn after turn).
2. **Unified cold/warm `v4` history rendering, explicit `TOOL_RESULT` origin attribution, & dangling-session cleanup:**
   - Retire the device-inaccurate `[owner phone reply]` prefix in `PromptAssembler` (always emit `owner (human): `).
   - Unify cold-start and warm-session `v4` synthetic `USER`/`ASSISTANT`/`TOOL_RESULT` turn segmentation behind **one shared code path or dedicated utility** (strict anti-spaghetti constraint: zero duplicated history-rendering logic), staying strictly append-only on warm reconciliation so `1h` prefix caches stay intact while preserving `[delivered #id]` daemon compaction, `[edited]` deltas, and non-grounded media in `userLines`.
   - Tag synthetic `v4` `TOOL_RESULT`s with `{"status":"sent","origin":"owner (human)","msg_ids":[...]}` and live Envoy write `TOOL_RESULT`s with `"origin":"envoy (proxy)"`, aligning Rules 4 and 5 across both flat `<conversation_history>` lines and multi-turn `TOOL_RESULT`s.
   - Defer `CacheSession` persistence (and avoid leaking eager `reconcileWarmSession` mutations on cancelled wakes) until a turn actually commits so aborted wakes never leave dangling `turnCount == 0` sessions or consecutive `user` turns.
3. **Explicit `[ONE-SHOT]` directive confirmation:**
   - Remove blind `resolveActiveOneShotDirectives` auto-confirm on `send_message`.
   - Allow `record_directive_outcome(status="confirmed")` without `evidence_msg_id` strictly when `directive.oneShot() == true`, requiring a same-turn outbound write or `save_shadow_draft` and committing the `confirmed` outcome only after that action succeeds (so aborted, `noop`, `escalate_to_owner`, or takeover turns never falsely confirm it), syncing `src/main/resources/tools/dialog-tools.yaml`, `src/main/resources/prompts/dm-runtime-rules.md`, [`docs/owner-control-protocol.md`](../owner-control-protocol.md), and [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md).
   - In `shadow_draft` mode, `save_shadow_draft` commits the staged `[ONE-SHOT]` confirmation immediately at draft-submission time (appending `(shadow_draft=<draft_id>, pending owner approval)` to `outcome_summary`), retiring `DraftResolutionService.resolveActiveOneShotDirectives` with zero Flyway schema churn and avoiding awkward standing re-drafts after owner draft dismissal.

## Rejected Alternatives

- **Implementing explicit `POST /v1beta/cachedContents` Context Caching on Gemini 4:**
  Rejected after live probing confirmed `models/gemini-4-hydrogen` returns HTTP `400 INVALID_ARGUMENT` (`Explicit caching is not supported`);
  direct Gemini 4 relies on implicit caching plus `cacheControl: {"mode": "OFF"}` on one-shot utility calls.
- **Adding `CacheTtl.OFF` or a separate `cachingEnabled` boolean alongside non-null `CacheTtl` on `LlmRequest`:**
  Rejected because `CacheTtl` is exposed in `config/policies.yaml` and `/admin/api/policies/schema` (`5m | 1h`), and a separate boolean permits invalid `(caching=false, cacheTtl=5m)` states;
  nullable `LlmRequest.cacheTtl` keeps illegal states unrepresentable with zero policy-contract churn.
- **Setting `tool_choice: "required"` on OpenRouter Anthropic routes to force thinking/tool calls:**
  Rejected after live probing confirmed all four OpenRouter Anthropic upstreams reject `tool_choice` `any`/`tool` with HTTP `400` when thinking is enabled.
- **Adding a narrow anti-double-greeting rule to Block 1 `dm-runtime-rules.md`:**
  Rejected as one-off prompt bloat given the observed failure correlated with `0`-token adaptive thinking at `effort: medium`.
- **Reverting bounded-tail `v4_b3_multiturn_tools` to fix warm-session patchiness:**
  Rejected because [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md) `E2c` demonstrated `v4` is the #1 performer on behavioral cadence (`2.69pp` avg error, `15.6%` short-backchannel rate on Claude and Gemini) and eliminates Gemini's `0%` Turn-1 cache miss (`0% -> 77%–87%`);
  unifying warm reconciliation with cold-start `v4` through one shared path fixes the patchiness without losing those gains.
- **Scoping blind `resolveActiveOneShotDirectives` only to Block 2's snapshot without removing auto-confirm:**
  Rejected because mid-conversation replies to an unrelated thread would still prematurely swallow an unaddressed `[ONE-SHOT]` directive;
  explicit evidence-free `record_directive_outcome(confirmed)` gated on same-turn write success solves both the SQLite race and mid-thread false confirmation cleanly.

## Consequences

- Direct OpenRouter turns preserve thinking text and signed `reasoning_details` across multi-round tool calls, operators can select `xhigh`/`max` effort tiers where needed, and all one-shot utility calls opt out of cache writes cleanly in advance of Gemini 4's `2027-01-12` write surcharge.
- Block 1 enforces strict owner-authority, consequential real-world truth, and force-majeure early exit without turning casual chats timid, while the queued follow-up wave eliminates prompt duplication, warm-session `v4` patchiness, dangling aborted sessions, and `[ONE-SHOT]` confirmation races.
