---
description: Defines the 4-block session-pinned prompt layout for multi-provider prefix caching, rejects per-turn auto-RAG in favor of wake-up Tier 2 plus on-demand tools, and enforces Honcho 3-peer and Scope isolation.
---

# ADR 0003: Three-Tier Memory, Session-Pinned Prompt Caching, and Honcho Scope Isolation

## Status

Accepted (cold-start `StyleProfile` lookup via `/mcp/ro` `get_style_profile` and Envoy-owned `chat_settings.external_peer_id` / mode filtering refined in [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) and [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md); Block 1–3 speaker framing, Cadence Protocol `v1.7` `StyleProfile` candidates/metrics, and async SQLite-cached LLM style curation refined in [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)).

## Context

Two failure modes make automated personal DMs expensive and unnatural:
1. **Prompt-cache invalidation & AI voice drift:**
   Sliding a 100-message rolling window by dropping message `#1` on every incoming burst mutates the start of the conversation prefix and forces a full cache write on every turn.
   Conversely, once an agent replies 15 times in a row, the recent window fills with `origin == 'daemon'` messages and the LLM converges toward generic assistant phrasing unless anchored by authentic `origin == 'human'` examples.
2. **Uncanny RAG & cross-chat memory poisoning/leakage:**
   Running automatic semantic RAG on every low-entropy DM burst (`"wait seriously?"`, `"ok tomorrow"`) injects noisy past trivia into casual banter and adds per-turn latency.
   Worse, sharing one Honcho workspace with Hermes introduces two severe hazards if modeled naively:
   - Logging `origin == 'daemon'` messages under the Owner peer with `observe_me = true` causes Honcho's background Deriver/Dreaming engine to infer biographical "facts" about the owner from AI-generated messages.
   - Allowing per-dialog recall to query unscoped workspace conclusions lets a prompt-injected contact exfiltrate private thoughts the owner shared with Hermes.

## Decision

### 1. Four-Block Session-Pinned Prompt Layout & Prefix Caching

Envoy groups consecutive bursts in a dialog into an in-memory **Cache Session** held open until `session_idle_ttl` expires (configured per policy profile to match provider cache TTLs) or the session exceeds a max-turn/token ceiling:

1. **Block 1 — Global Static Prefix (`Cache Breakpoint 1`):**
   - Alphabetically sorted (by tool name), byte-stable tool schemas for the resolved policy's shaped `toolpack` ([ADR 0004](0004-policy-engine-media-pacing-and-missions.md)).
   - `DialogToolCatalog` parses `src/main/resources/tools/dialog-tools.yaml` into provider-agnostic `LlmParameterSchema.ObjectSchema` ASTs on `LlmToolDefinition(name, description, parameters)`, rejecting provider-dialect keys (`additionalProperties`, `propertyOrdering`) at catalog load time while enforcing `LinkedHashMap` insertion order and required-before-optional property ordering across all tools.
     `LlmConfiguration.deterministicJsonMapper()` MUST NOT enable `SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS` or wrap schemas in unordered `Map.copyOf`.
     Constrained JSON-schema decoders on inference hosts (such as `xgrammar` / `llguidance` on OpenRouter/Wafer) enforce property emission in declaration order;
     sorting `properties` alphabetically pushes required fields like `send_message.text` and `escalate_to_owner.summary` after optional fields (`reply_to_msg_id`, `soft_stall_bubbles`), causing models that emit required fields first to be locked out of subsequent optional fields.
     `LlmSchemaWireFormats` projects each `ObjectSchema` symmetrically per wire protocol:
     OpenAI-compatible and Anthropic adapters emit JSON Schema (`additionalProperties: false` at all nesting depths, `"properties": {}` on zero-arg tools, omitting empty `"required"`), whereas `GoogleGeminiLlmClient` emits Google OpenAPI `Schema` (omitting `"parameters"` completely on zero-arg tools like `list_jailed_docs`, emitting zero `additionalProperties`, and emitting `"propertyOrdering"` on every non-empty `ObjectSchema`).
   - Core DM behavioral constitution (`src/main/resources/prompts/dm-runtime-rules.md`: tool-only delivery, bubble-splitting via `list[str]`, restraint via `noop` and `send_reaction`, generic `StyleProfile`-deferring anti-AI typography and bubble-rhythm guardrails, untrusted-peer prompt-injection rules, escalation boundaries).
   - Optional static **Owner Identity Card** (`config/owner-profile.md`, gitignored and seeded from `config/owner-profile.example.md`) containing strictly public-safe owner bio, global communication/escalation boundaries, and an optional commented voice-notes template (overridden by per-chat `StyleProfile`).
   - *Cache scope:*
     Shared across every chat using the same shaped toolset.
2. **Block 2 — Session-Pinned Per-Chat Prefix (`Cache Breakpoint 2`):**
   - **Frozen `StyleProfile`:**
     Latched from the first `incoming_burst` webhook (or cold-start fallback voice notes from the resolved tag policy when `style_profile == null`).
     Subsequent bursts during the active session **never** overwrite `StyleProfile`, preventing resampled micro-pairs from invalidating downstream blocks while keeping authentic `origin == 'human'` turns anchored against AI style collapse.
   - **Tier 2 Contact Dossier:**
     Contact's Honcho `peer_card` + compact working `representation` snapshot fetched once on session wake-up.
   - Additive resolved policy `instructions` (`primary -> modifiers -> chat_overrides`) and any active Hermes `Directive` for this `chat_id`.
3. **Block 3 — Append-Only Tier 1 Conversation History (`Cache Breakpoint 3`, moving tail):**
   - On session wake-up, Envoy resolves the chat's policy **before** calling `read_chat`, fetches up to the infrastructure single-RPC safety cap (`envoy.runner.max-initial-history-messages`, default `250`), trims older messages in memory using a zero-dependency script-aware token estimator (ASCII ~`0.25` tok/char, Cyrillic ~`0.50` tok/char, CJK/emoji ~`1.0` tok/codepoint, punctuation/newlines ~`0.50` tok/char) to fit the 3-tier `initial_history_budget_tokens` (`defaults` / tag / chat in `config/policies.yaml`, default `20_000`, always preserving active-turn/unread messages), records `window_start_msg_id` (oldest kept message) and `last_reconciled_msg_id` (latest observed message), and renders turns preserving multi-bubble structure, inter-turn time gaps, `reply_to_msg_id` quotes, reactions, and speaker provenance.
   - On every subsequent turn inside the active session, Envoy reconciles `read_chat(after_msg_id=last_reconciled_msg_id)` and **strictly appends** new peer bursts, prior `assistant` `tool_use` / `tool_result` blocks, and compact `[manual owner phone reply]` or `[message delta]` entries—never mutating or dropping earlier blocks until the session expires.
   - In-session growth is governed by the additive 3-tier `dynamic_context_budget_tokens` (`defaults` / tag / chat in `config/policies.yaml`, default `35_000`):
     after Turn 1 completes, `CacheSession` latches the provider-reported `LlmUsage.totalInputTokens()` (`inputTokens + cacheCreationInputTokens + cacheReadInputTokens`) as `wakeBaselineTokens` so eviction (`currentTokens >= wakeBaselineTokens + dynamic_context_budget_tokens`) tracks real provider token counts rather than heuristic drift and guarantees multi-turn cache headroom regardless of Block 1/2 size or `initial_history_budget_tokens`.
4. **Block 4 — Volatile Per-Turn Suffix (always uncached):**
   - Current local date, day-of-week, and time (never placed in the system prompt).
   - Deduplicated `aborted_draft` recovery notice (`sent_bubbles` vs. `unsent_bubbles`, surfaced at most once per `aborted_draft.job_id` tracked in `data/envoy.db`).
   - Explicit `edited: true` / `previous_text` diff annotations from the current burst.

### 2. Multi-Provider Routing & Prefix-Cache Mechanics

- **Multi-provider routing & explicit breakpoints:**
  `LlmRouter` routes policy model slugs across five presets configured in `src/main/resources/application.yaml` (`openrouter` [default], `anthropic` native `/v1/messages`, `google` native `/v1beta/models/{model}:generateContent`, `moonshot` direct, and `aitunnel`), supporting `<provider>:<model>` overrides and OpenRouter request-level host pinning (`envoy.llm.model-routes.*.openrouter-provider`) while emitting explicit `cache_control` breakpoints (`ephemeral` with `5m` or `1h` TTL) on `openrouter`, `anthropic`, and `aitunnel`.
- **Sticky upstream affinity:**
  Every LLM request carries a deterministic sticky session key (`"tg-chat-" + chatId`) mapped to `session_id` + `prompt_cache_key` on OpenRouter and AI Tunnel (plus the `x-session-id` header on AI Tunnel) and `prompt_cache_key` on Moonshot so upstream pools route consecutive turns to warm KV caches.
- **Per-tag TTL, preset-aware reasoning control, & wire-stable Block 3 serialization:**
  Policy profiles configure `model`, `cache_ttl` (`"5m"` for rapid back-and-forth `friend` chats where hits refresh the sliding window; `"1h"` for slower asynchronous `colleague` / `client` threads), and `reasoning_effort` (`none`, `low`, `medium`, `high`).
  Because thinking-by-default models burn excessive output tokens and latency when reasoning parameters are omitted, `OpenAiCompletionsLlmClient` maps `reasoning_effort` per preset:
  - `openrouter`:
    sends OpenRouter's unified `"reasoning": {"enabled": false}` on `NONE` and `"reasoning": {"effort": "<low|medium|high>"}` on non-`NONE` (never combining top-level `reasoning_effort`), retrying once with `"effort": "low"` and a `1024`-token `max_tokens` floor when a mandatory-reasoning upstream model rejects disabled reasoning with HTTP `400`.
  - `moonshot`:
    sends `"thinking": {"type": "disabled"}` (omitting `reasoning_effort`) on `NONE` and `"reasoning_effort": "low"|"high"` (omitting `thinking`) on non-`NONE`, since Moonshot rejects requests combining both fields.
  - `google`:
    `GoogleGeminiLlmClient` calls native `/v1beta/models/{model}:generateContent` (`x-goog-api-key`, stripping a trailing `/openai` from legacy `GOOGLE_GEMINI_BASE_URL` overrides), coalesces adjacent same-role `contents[]` entries so `user` and `model` turns strictly alternate with `functionResponse` parts preserved first, applies model-aware `generationConfig.thinkingConfig` (omitting `thinkingConfig` on `gemini-1.*` / `gemini-2.0*`; emitting `thinkingBudget` + `includeThoughts` on `gemini-2.5-*` with `0`/`128` on `NONE`; emitting `thinkingLevel` + `includeThoughts` on Gemini 3/4+ with `"minimal"`/`"low"` on `NONE` and clamping `MEDIUM` to `"low"` on legacy `gemini-3-pro*`) plus a `1024` `maxOutputTokens` floor on mandatory-thinking Gemini models (`gemini-2.5-pro*` and non-flash Gemini 3/4+) whenever a positive `maxOutputTokens` is requested, reports `promptFeedback.blockReason` on zero-candidate responses, captures `usageMetadata.thoughtsTokenCount` and `cachedContentTokenCount`, separates `part.thought == true` into `reasoningContent`, and round-trips `part.thoughtSignature` on `functionCall` parts across multi-round tool calls.
    When `tools` is non-empty, `GoogleGeminiLlmClient` also sets `toolConfig.functionCallingConfig.mode = "ANY"` alongside `tools` (omitting `toolConfig` completely when `tools` is empty) so tool-enabled dialog turns cannot terminate with empty prose instead of a required tool call.
  - `aitunnel`:
    omits `reasoning_effort` on `NONE` and passes `"reasoning_effort": "<low|medium|high>"` on non-`NONE`, while `OpenAiCompletionsLlmClient` also round-trips `extra_content.google.thought_signature` on `tool_calls[]` for Gemini models routed through OpenAI-compatible gateways.
    When `useCacheControl` is enabled (`openrouter`, `aitunnel`), `OpenAiCompletionsLlmClient` always serializes Block 3 `USER` messages as typed `[{"type": "text", ...}]` content arrays regardless of `cacheBreakpoint` so prior turns never flip between array and plain-string wire shapes as Breakpoint 3 advances.
- **Observability, Micrometer metrics, & Flyway `V5` `turn_telemetry` enrichment:**
  `LlmUsage` canonically stores uncached `inputTokens` across all providers (`promptTokenCount - cachedContentTokenCount` on Gemini, `promptTokens - cacheCreation - cacheRead` on OpenAI-compatible presets when `prompt_tokens` is reported — deduplicating overlapping `prompt_tokens_details` `cache_write_tokens` and `cached_tokens` when `cacheCreation + cacheRead > promptTokens` on OpenRouter Gemini explicit-cache turns while leaving top-level Anthropic-shaped `cache_creation_input_tokens` / `cache_read_input_tokens` counters untouched — and native uncached `input_tokens` on Anthropic), exposes `totalInputTokens()` for total prompt size and cache-hit-ratio denominators, and captures `cost_usd` (OpenRouter `usage.cost`), `reasoning_tokens` (`completion_tokens_details.reasoning_tokens` or Gemini `usageMetadata.thoughtsTokenCount`), and optional `cost_rub`, aggregated across multi-round turns.
  Envoy persists per-turn telemetry in `data/envoy.db` (`turn_telemetry`, enriched via Flyway `V5` with `cost_usd REAL`, `reasoning_tokens INTEGER NOT NULL DEFAULT 0`, `tool_rounds INTEGER NOT NULL DEFAULT 0`, `focus_after REAL`, `hold_in_chat_sec REAL`, `pacing_dwell TEXT`, `pacing_patience REAL`, `pacing_llm_classified BOOLEAN`), emits structured `INFO` lifecycle logs for wakes, focus transitions, classifier decisions, and turn completion, exposes `cost_usd` and `reasoning_tokens` in `get_envoy_status.telemetry_24h` ([`docs/owner-control-protocol.md`](../owner-control-protocol.md)), and records low-cardinality Micrometer meters (`policy_profile`, `model`, `terminal_action`, `dwell`, `patience`, `llm_classified`, `urgency` — strictly banning `chat_id` or `display_name` tags) over `/actuator/metrics` guarded by the fail-closed `ENVOY_MCP_TOKEN` Bearer filter (leaving `/actuator/health` and `/actuator/info` unauthenticated for container probes).
- **Offline historical replay evaluation (`M5.1`):**
  A standalone CLI (`com.impatient0.envoy.eval.ReplayEvalCli`, excluded from Spring Boot boot) evaluates candidate models and prompt changes against contiguous multi-turn sessions from a read-only `messages.db` (plus optional `--envoy-db` for `chat_settings` tags, `policy_overrides`, cached `media_artifacts`, and curated `chat_style_profiles`, and optional `--style-profile-json` exported from live `tg-cadence`, falling back to `cold_start_voice_notes` when omitted).
  Multi-turn replay uses **teacher-forced append-only historical prefixes** (executing Envoy dry-run on turn $k$ with read-only tools clamped to `<= current_turn_msg_id`, then appending the actual historical owner turn + next peer burst so Block 3 stays append-only and tests real prefix-cache growth alongside single-step fidelity) and emits deterministic style-tell lint counters, token/cache/cost/latency metrics, and side-by-side Markdown/JSON transcripts.

### 3. Hybrid Tier 2 + On-Demand Tier 3 Recall (No Per-Turn Auto-RAG)

Envoy does **not** run automatic vector or dialectic RAG on every incoming message burst:
- **Wake-up grounding (zero per-turn latency):**
  Block 2's pinned Honcho `peer_card` + `representation` plus Block 3's token-budgeted recent window (`initial_history_budget_tokens`) cover everyday continuity.
- **On-demand Tier 3 tools (invoked only when the model identifies missing context):**
  - `recall_memory(question)` — queries Honcho's dialectic `peer.chat` strictly bounded to the contact's own peer/session and the Honcho Scopes permitted by the contact's resolved tag policy.
  - `search_chat_history(query)` + `read_chat(around_msg_id=...)` — queries `tg-cadence`'s `/mcp/dialog` SQLite `trigram` FTS5 index for exact verbatim history inside that single `chat_id`.

### 4. Honcho 3-Peer Session Topology & Scope Firewall

Envoy shares a Honcho workspace with Hermes under three strict invariants:
1. **Zero-admin peer identity resolution:**
   A Telegram contact's Honcho peer ID resolves as `sanitize(contact.external_peer_id) ?? ("tg_" + chat_id)`.
   Envoy never requires `/mcp` `admin` permissions to write `external_peer_id`;
   cross-channel identity linking (e.g., binding a Telegram `chat_id` to an existing Honcho peer) is performed by the owner or Hermes via `tg-cadence`.
2. **Three-peer provenance inside `tg_dm_<chat_id>`:**
   Every opted-in Telegram DM session registers three distinct peers via Honcho's directional observation controls:
   - **`contact_peer` (`observe_me = true`, `observe_others = false`):**
     Authors `origin == 'peer'` messages so Honcho builds and updates the contact's `peer_card` and `representation`.
   - **`owner_peer` (`observe_me = true`, `observe_others = true`, shared with Hermes):**
     Authors `origin == 'human'` manual replies so authentic things the owner writes from a phone update both the owner's canonical Honcho profile and directional peer knowledge.
   - **`envoy_peer` (`observe_me = false`, `observe_others = true`, e.g., `envoy_proxy`):**
     Authors `origin == 'daemon'` messages with JSONB `metadata` (`{"acting_for": owner_peer_id, "origin": "daemon", "chat_id": chat_id, "msg_id": msg_id}`).
     Because `observe_me` is `false`, Honcho **never** mutates the owner's biographical `peer_card` from daemon output, while session conclusions and `observe_others` representations still capture every commitment, question, and plan Envoy discussed on the owner's behalf.
3. **Tag-gated Honcho Scopes & per-chat session enrollment (`HonchoScopeFirewall`):**
   - Every Telegram DM session is enrolled **strictly** in its own per-chat scope `tg_dm_<chat_id>` and **never** enrolled into shared scopes (`work` or `personal_shareable`), preventing peer DMs from bleeding into other contacts' recall.
   - In Honcho `v3.6.2`, `representation` and dialectic `chat` accept mutually exclusive `session_id` vs. `scope` filters:
     when `allowed_honcho_scopes` is empty (e.g., `shadow` or restricted overrides), recall passes `session_id = "tg_dm_" + chat_id`;
     when `allowed_honcho_scopes` is non-empty (e.g., `friend` -> `["personal_shareable"]`, `colleague`/`client` -> `["work"]`), recall passes the fail-closed union `scope = ["tg_dm_" + chat_id, ...allowed_honcho_scopes]`.
   - `untagged` contacts set `honcho_sync: false`, omitting `recall_memory` and skipping Honcho ingestion altogether.
   - Private owner-to-Hermes sessions are **never** enrolled in any Envoy-readable Scope.

### 5. Idempotent Passive Honcho Sync

Because `tg-cadence` suppresses webhooks during manual owner takeovers and on `allow_write == false` contacts when `WEBHOOK_ONLY_ALLOW_WRITE` is true, Envoy runs a background **Passive Honcho Sync** loop over `/mcp/ro`:
- Polls `get_inbox_status(since=last_inbox_poll_ts)` and advances per-chat `last_synced_msg_id` watermarks in `data/envoy.db` via `read_chat(chat_id, after_msg_id=last_synced_msg_id)`.
- Syncs only contacts whose resolved tag profile sets `honcho_sync: true` (enabled by default on named profiles; disabled on `untagged` and `ignored` contacts).
- Skips soft-deleted rows (`deleted_at != null`), attaches cached voice transcripts and image summaries from `data/envoy.db` alongside `(chat_id, msg_id)` metadata, and guarantees idempotent ingestion across restarts.

## Rejected Alternatives

- **Sliding N-message window updated on every burst:**
  Rejected because dropping the oldest message invalidates the entire conversation prefix cache on every turn.
- **Unconditional per-turn semantic RAG on the latest ~5 messages:**
  Rejected due to poor retrieval signal on short conversational bursts, added dialectic latency, and uncanny trivia injection.
- **Two-peer Honcho modeling (logging `origin == 'daemon'` as `owner_peer`):**
  Rejected because AI-generated turns would poison the owner's Honcho `peer_card` and contaminate Hermes's model of the owner.
- **Ignoring `origin == 'daemon'` messages in Honcho altogether:**
  Rejected because omitting Envoy's own replies leaves Honcho blind to commitments, scheduling proposals, and questions made during autonomous turns.
- **Backend-neutral long-term memory abstraction replacing Honcho-specific semantics:**
  Rejected while no second memory backend is planned, because the anti-poisoning and isolation guarantees above depend on Honcho-specific primitives (per-peer `observe_me` / `observe_others` controls, Scopes, and mutually exclusive `session_id` vs. `scope` recall filters) that a lowest-common-denominator interface would drop or force every backend to re-implement;
  Honcho instead stays optional behind the narrow `ContactMemoryProvider` runner SPI and `envoy.honcho.enabled`, and running with Honcho disabled must leave no dead memory tools advertised.
- **Percentage-based `max_session_estimated_tokens` + `initial_history_budget_ratio`:**
  Rejected because operators must do mental percentage math and bumping Block 1/2 or history lookback can accidentally starve multi-turn cache headroom;
  two additive linear 3-tier knobs (`initial_history_budget_tokens` + `dynamic_context_budget_tokens`) keep lookback and in-session growth budgets independent and self-explanatory.
- **Bundling `jtokkit` (`o200k_base`) BPE tokenizer in `pom.xml`:**
  Rejected because Anthropic (Claude), Moonshot (Kimi), and Google (Gemini) do not publish official Java tokenizers, `o200k_base` still under-counts Claude Cyrillic by ~30–40%, and a zero-dependency script-aware estimator paired with Turn-1 real-API `wakeBaselineTokens` latching avoids dependency/heap overhead inside `-Xmx384m`.
- **Adding `max_chars` to Cadence Protocol `read_chat`:**
  Rejected as low ROI for a cross-repo wire contract change because `tg-cadence` cannot see Envoy's `media_artifacts` (voice transcripts, PDF/DOCX extracts, visual summaries), so Envoy must still run post-assembly token trimming over the fast local single-RPC fetch (`max-initial-history-messages: 250`).
- **Exposing `/actuator/metrics` unauthenticated on `:8770`:**
  Rejected under [ADR 0002](0002-java25-stack-and-system-topology.md) lateral-SSRF defense-in-depth;
  `/actuator/metrics` reuses the fail-closed `ENVOY_MCP_TOKEN` Bearer filter while `/actuator/health` and `/actuator/info` stay unauthenticated for liveness probes, and Micrometer tags strictly exclude `chat_id` and contact identifiers.
- **Keeping `LlmPreset.GOOGLE` on Google's `/v1beta/openai` compatibility shim with token-subtraction heuristics:**
  Rejected because Google's OpenAI-compat endpoint omits `completion_tokens_details.reasoning_tokens` on Gemini 3/4 thinking turns and lacks clean native `thinkingConfig` and `thought: true` part separation;
  a thin native `GoogleGeminiLlmClient` (`Protocol.GOOGLE_GEMINI`) gives first-class `thoughtsTokenCount`, `cachedContentTokenCount`, and `part.thoughtSignature` round-tripping while `OpenAiCompletionsLlmClient` still preserves `extra_content.google.thought_signature` for OpenRouter/AI Tunnel gateways.
- **Re-implementing `tg-cadence`'s `StyleProfile` builder in Java, LLM-simulated peer continuation, or LLM-as-judge scoring in `M5.1` v1:**
  Rejected for v1 because duplicating `StyleProfile` heuristics drifts from `tg-cadence` (live exports via `--style-profile-json` keep exact parity), LLM-simulated peers lose ground-truth comparison and cache-prefix determinism, and LLM-as-judge is weak on subtle personal voice fidelity unless backed by a significantly stronger model (deferred as an external-trigger follow-up if large config sweeps require automated scoring).

## Consequences

Active conversations achieve high prefix-cache hit rates and stable authentic voice grounding, Honcho stays current across manual phone replies without AI self-poisoning, and cross-chat memory recall is deterministically bounded by Honcho Scopes.
