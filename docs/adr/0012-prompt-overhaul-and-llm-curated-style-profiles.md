---
description: Overhauls Block 1-3 prompt framing and speaker attribution, upgrades Cadence Protocol v1.7 get_style_profile to gap-bounded raw candidates and metrics, and adds an async SQLite-cached LLM Style Curator in Envoy.
---

# ADR 0012: Prompt Framing Overhaul, Cadence Protocol `v1.7` Style Candidates, and Async LLM Style Curator

## Status

Accepted (supersedes the mechanical `StyleProfile.descriptors` and `sample_turns` wire contract from [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md) and [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) under Cadence Protocol `v1.7`).

## Context

Live multi-thread trials on active friend chats exposed progressive voice degradation over consecutive autonomous turns:

1. **Block 3 in-context self-conditioning:**
   Once Envoy emits a few brief single-bubble replies, the recency tail of Block 3 (`<conversation_history>`) fills with `envoy (you):` one-liners, overpowering Block 2 style guidance and pulling subsequent turns into repetitive 1–2 word acknowledgments (`"База"`, `"Факт"`, `"Рационально"`).
   Labeling prior daemon turns with `(you)` amplifies this bias by anchoring model identity to earlier proxy outputs rather than authentic human turns.
2. **Ambiguous Block 2 framing and defective mechanical `sample_turns`:**
   `## Frozen Style Profile` sat between peer metadata (`## Chat Context`) and peer memory (`## Contact Memory Snapshot` / `### Peer Card`) using subject-less semicolon-joined fragments (`Frequently sends...; Occasionally sends stickers.`), including unactionable sticker habits when no sticker tool exists.
   Meanwhile, `tg-cadence`'s heuristic `_segment_owner_turns` attached the preceding peer message without bounding the timestamp gap (producing false cross-topic pairings hours apart), truncated peer context to a single bubble, dropped `msg_id` / `reply_to_msg_id` / reaction context, and forced ~50% unprompted samples rendered by Envoy as `- Peer: ""`.
   As a result, the few-shot examples contradicted multi-bubble descriptors and supplied zero examples of native quote-replying (`reply_to_msg_id`).
3. **Overly defensive Block 1 rules and premature directive closure:**
   `src/main/resources/prompts/dm-runtime-rules.md` leaned heavily on negative prohibitions, contained an overly dense `reply_to_msg_id` sentence, and did not guard against calling `record_directive_outcome` on a hedging lead-in bubble before the peer finished answering.

## Decision

### 1. Block 1, Block 2, and Block 3 Prompt Overhaul

1. **Unambiguous Block 2 subject framing (`PromptAssembler`):**
   - Rename `## Frozen Style Profile` to `## Owner's Writing Style in This Chat (Imitate This Voice)` and `## Contact Memory Snapshot (Tier 2)` to `## About <display_name> (Contact Memory Snapshot)` (falling back to `## About This Contact (Contact Memory Snapshot)` when no display name is present) so owner voice rules and peer biography never blur together.
   - Render style guidance as crisp bulleted lines explicitly naming `"the owner"` instead of one semicolon-joined string, and omit unactionable sticker descriptors whenever `send_sticker` is not in the active shaped toolpack.
   - Render unprompted owner turns cleanly (for example, `[Owner initiated]`) and never emit `- Peer: ""`.
2. **Anti-self-conditioning Block 3 speaker labels:**
   - Replace `owner (manual):` and `envoy (you):` in `PromptAssembler` with **`owner (human):`** (mid-session incremental phone replies: `[owner phone reply] owner (human):`) and **`envoy (proxy):`**, keeping **`peer:`** unchanged.
   - Add an explicit style-hierarchy instruction in Block 1 (`src/main/resources/prompts/dm-runtime-rules.md`):
     treat Block 2's Owner Writing Style section as the authoritative source for voice, register, and bubble cadence, and treat `<conversation_history>` purely as factual/conversational context because prior `envoy (proxy)` turns may have been overly terse or off-style.
3. **Balanced Block 1 rules & profile instructions:**
   - Rebalance `src/main/resources/prompts/dm-runtime-rules.md` to pair clear safety/anti-AI boundaries with natural conversational reciprocity (matching the owner's multi-bubble rhythm and reciprocating banter hooks instead of firing repetitive 1-word backchannels, while still using `noop` or `send_reaction` when a thread naturally closes).
   - Simplify the per-bubble `send_message.bubbles[].reply_to_msg_id` rule ([ADR 0011](0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md)) into concise, scannable rules.
   - Add an explicit directive-hygiene guard:
     do not call `record_directive_outcome` on a hedging or incomplete lead-in bubble (such as `"not sure yet..."`) when the peer has not yet provided the requested answer.
   - Enrich `primary_profiles.friend.instructions` in `config/policies.yaml` with natural friend-banter guidance rather than putting personal details into global Block 1 `config/owner-profile.md` (which remains strictly universal/optional to prevent cross-profile bleed into `colleague` and `client` chats).

### 2. Cadence Protocol `v1.7` Clean `get_style_profile` Cutover

Because Envoy and `tg-cadence` are upgraded together as a single-consumer pair, Cadence Protocol `v1.7` cleanly retires the legacy `descriptors` and `sample_turns` fields (removing English prompt prose from `tg-cadence` per [ADR 0002](0002-java25-stack-and-system-topology.md)) and replaces the `/mcp/ro` `get_style_profile` contract ([`docs/cadence-protocol.md`](../cadence-protocol.md)):

- **Arguments:**
  `get_style_profile(chat_id, lookback_days?, max_candidates?, max_prompt_gap_sec?)` where `lookback_days` defaults to `180` (`1..365`), `max_candidates` defaults to `40` (`1..100`), and `max_prompt_gap_sec` defaults to `1800` (`60..86400`).
- **Response (`StyleProfile | null`):**
  Returns `null` on cold start (fewer than minimum authentic owner turns);
  otherwise returns:
  - `sample_size_turns` (`int`) — count of authentic owner turns in the active lookback window (excluding `origin = "daemon"` and legacy `outbound_jobs.sent_msg_ids_json`).
  - `latest_owner_msg_id` (`int | null`) — highest authentic owner `msg_id` in the window for cheap staleness tracking.
  - `top_emojis` (`list[str]`) and `top_reactions` (`list[str]`).
  - `metrics` (`StyleMetrics`) — deterministic numeric summary (`mean_bubbles`, `median_bubble_chars`, `lowercase_frac`, `trailing_period_frac`, `emoji_rate`, `sticker_share`, `reaction_rate`).
  - `candidates` (`list[StyleCandidateSnippet]`) — up to `max_candidates` gap-bounded multi-turn conversation snippets (`snippet_id`, `kind` in `{"reply", "owner_initiated", "quote_reply", "reaction_or_short"}`, ordered `messages[]` carrying `msg_id`, `role` in `{"peer", "owner"}`, `timestamp`, `text`, `reply_to_msg_id`, `media_type`, `sticker_emoji`, `reactions`).
- **Mechanical extraction invariants:**
  strictly excludes `origin = "daemon"` turns (never leaks daemon turns into candidate snippets), attaches the full preceding peer burst ONLY when the gap between the last peer bubble and the owner's first bubble is `<= max_prompt_gap_sec` (eliminating multi-hour false pairings), and stratifies candidates across recency, multi-bubble replies, owner-initiated openers, and authentic quote-reply turns (`reply_to_msg_id != null`).

### 3. Async LLM Style Curator, Flyway `V8` Persistence, & Cache Eviction

1. **SQLite persistence (`V8__chat_style_profiles.sql`):**
   Add table `chat_style_profiles` in `data/envoy.db` with columns:
   `chat_id INTEGER PRIMARY KEY`, `curated_json TEXT`, `metrics_json TEXT`, `status TEXT NOT NULL` (`ready` | `refreshing` | `failed`), `source_sample_turns INTEGER NOT NULL DEFAULT 0`, `source_latest_msg_id INTEGER`, `curated_model TEXT`, `curated_at TEXT`, `pinned INTEGER NOT NULL DEFAULT 0`, `updated_at TEXT NOT NULL`.
2. **Configuration (`defaults.style_curator` in `config/policies.yaml` & `policy_overrides`):**
   Add a global behavioral defaults block `defaults.style_curator` (overridable via SQLite `policy_overrides`, mirroring `defaults.semantic_classifier`):
   - `model`:
     `""` (empty string means **disabled / unconfigured**, fail-closed default in stock `config/policies.yaml`);
     `"same"` inherits the contact's resolved primary `model`;
     any other non-blank value routes through `LlmRouter` (recommended frontier teacher such as `anthropic/claude-opus-5.5` or `anthropic/claude-sonnet-5.5`).
   - `reasoning_effort`:
     `low` (`none` | `low` | `medium` | `high`).
   - `max_candidate_snippets`:
     `40`.
   - `max_prompt_gap`:
     `30m` (`60s..24h`, converted to `max_prompt_gap_sec` on `get_style_profile`).
   - `target_excerpts`:
     `8`.
   - `refresh_min_new_turns`:
     `25`.
   - `refresh_interval`:
     `14d`.
   - `instructions`:
     editable free-text curation guidance appended alongside the locked classpath JSON contract (`prompts/style-curator-contract.md`; blank falls back to `prompts/style-curator-instructions.md`).
   - *(Transport HTTP timeout lives in `src/main/resources/application.yaml` as `envoy.style-curator.timeout: 30s`, keeping transport timeouts out of behavioral policy configuration.)*
3. **Curator contract & deterministic verbatim reconstruction:**
   - `StyleProfileCuratorService` runs off the dialog hot path on virtual threads (coalesced per `chat_id` so concurrent wakes never launch duplicate curation calls).
   - The curator LLM receives the raw `metrics` and numbered `candidates` pool and outputs structured JSON containing:
     - `pragmatic_notes`:
       `3–5` concise bullets capturing genuine pragmatic voice habits (code-switching, bubble-splitting rhythm, teasing/humor cadence, quote-reply triggers) without inventing biographical facts.
     - `excerpts`:
       up to `target_excerpts` selections covering functional slots (`multi_bubble_reply`, `owner_opener`, `quote_reply`, `concise_or_reaction`), each carrying `snippet_id`, `msg_ids`, `slot`, `why`, and `preview` (so the model autoregressively verifies its selection during generation).
   - **Two-level toolpack-driven capability filtering:**
     `StyleProfileCuratorService` injects a `## Outbound Capabilities for This Chat` prompt section listing available vs. unavailable outbound tools from the contact's resolved `toolpack` (instructing the curator not to teach or select examples relying on unavailable tools such as `send_sticker` or `send_reaction`), and post-validates every selected excerpt during reconstruction so excerpts containing zero actionable owner messages for that toolpack (for example, sticker-only owner turns when `send_sticker` is absent) are deterministically dropped.
   - **Strict anti-hallucination validation:**
     Envoy validates every returned `(snippet_id, msg_ids)` against the raw `tg-cadence` candidates, rejects any unknown or out-of-snippet `msg_id`, and **deterministically reconstructs** the persisted verbatim excerpt messages strictly from the raw connector rows (preserving exact casing, slang, typos, `(reply to #...)` references, and reactions).
     If zero valid excerpts survive validation or the LLM call fails, curation fails open (recording `status = "failed"` without overwriting a prior `ready` profile).
4. **Unified Block 2 renderer & mechanical fallback:**
   - When a `ready` curated profile exists in `chat_style_profiles`, Block 2 renders:
     (a) a 1-line factual baseline formatted from `metrics`, (b) the curated `pragmatic_notes` bullets, and (c) the reconstructed verbatim excerpts grouped by slot with `(reply to #...)` and reaction markers intact.
   - When `style_curator.model` is blank (disabled) or no curated row is `ready` yet, Envoy falls back to the exact same Block 2 renderer using the mechanical `metrics` baseline plus the top `style_sample_turns` gap-bounded `candidates` from `get_style_profile`.
5. **Refresh triggers & `CacheSession` eviction semantics:**
   - Cold wake **never blocks** on LLM curation.
   - On cold wake (when curation is enabled and `pinned == false`), Envoy triggers async background curation if:
     (a) no `ready` curated profile exists yet, or (b) `now - curated_at >= refresh_interval` (the background task fetches `get_style_profile` once and skips the LLM call if `sample_size_turns - source_sample_turns < refresh_min_new_turns` and `latest_owner_msg_id == source_latest_msg_id`).
   - **Targeted session eviction:**
     When curation completes for a chat currently on **mechanical fallback** (first-ever curated profile) or via **manual refresh**, Envoy immediately evicts the active `CacheSession` so the very next turn upgrades to the curated Block 2 (accepting one cache write per newly curated chat).
     Routine staleness refreshes (`curated_v1` -> `curated_v2`) do **not** evict an active session and instead take effect on the next natural cold wake.
6. **Admin REST surface, Dashboard Style Profile tab, & `ReplayEvalCli` integration:**
   - Envoy exposes authenticated `/admin/api/contacts/{chatId}/style-profile` endpoints behind `ENVOY_ADMIN_TOKEN`:
     `GET` (persisted curated profile, status, timestamps, pin state, and metrics without triggering MCP or LLM calls), `POST /refresh` (async manual refresh bypassing `refresh_min_new_turns` / `pinned` and immediately evicting `CacheSession` on completion), `PUT` (operator partial update of `pragmatic_notes`, excerpt selection/reordering/bubble-level `msg_id` trimming validated strictly against persisted verbatim rows, and `pinned` state — auto-pinning when content changes and `pinned` is omitted, and evicting `CacheSession` when content changes), and `DELETE` (deleting the persisted curated row, clearing `pinned`, and immediately evicting `CacheSession`).
   - `ContactDetailPage` exposes a dedicated **Style Profile** tab (`?tab=style`) for inspecting metrics, editing/reordering/bubble-trimming curated excerpts and pragmatic notes, toggling `pinned`, triggering manual refreshes, and resetting to mechanical fallback, alongside the rendered Block 2 view in **Prompt Inspector** and `defaults.style_curator` editing under **Global Defaults**.
   - `ReplayEvalCli` reads cached `chat_style_profiles` when `--envoy-db` is supplied (reporting curated vs. mechanical fallback per chat) and parses the `v1.7` `StyleProfile` JSON format via `--style-profile-json` for mechanical fallback benchmarking.

## Rejected Alternatives

- **Adding a separate `get_style_candidates` `/mcp/ro` tool alongside `get_style_profile`:**
  Rejected because `tg-cadence`'s `get_style_profile` already executes the exact `messages` + `outbound_jobs` scan;
  one unified `/mcp/ro` tool keeps the protocol surface minimal (4 tools) and delivers `metrics` + `latest_owner_msg_id` + `candidates` in a single RPC.
- **Carrying legacy `descriptors` and `sample_turns` fields behind an `include_candidates` flag:**
  Rejected because Envoy and `tg-cadence` upgrade together as a single-consumer pair;
  retiring them immediately removes hardcoded English prompt prose from `tg-cadence` and gives Envoy a cleaner unified mechanical fallback built directly from `metrics` and gap-bounded `candidates`.
- **Emitting bare fragment index bounds without autoregressive previews (or trusting freeform LLM-rewritten excerpts):**
  Rejected because bare index emission prevents autoregressive self-checking at inference time while trusting LLM-emitted text risks subtle spelling/casing smoothing;
  emitting `(snippet_id, msg_ids, slot, why, preview)` followed by deterministic raw-row reconstruction combines self-verification with 100% verbatim fidelity.
- **Blocking cold wake on LLM curation or evicting active sessions on routine 14-day refreshes:**
  Rejected to preserve zero added wake latency and avoid unnecessary mid-conversation prompt-cache busts during routine refreshes, while still upgrading immediately from first-time mechanical fallback.
- **Populating personal lifestyle details in global Block 1 `config/owner-profile.md` or folding a 3-tier `engagement` posture into this wave:**
  Rejected because personal Block 1 facts risk bleeding into `colleague`/`client` chats, and adding an `engagement` posture simultaneously would confound evaluation of the style and prompt overhaul (deferred as a separate follow-up after live validation).

## Consequences

- `tg-cadence` becomes strictly mechanical on style extraction (zero English prompt prose) while fixing cross-topic pairing bugs and surfacing multi-turn quote-reply context.
- Envoy's Block 2 cleanly separates owner writing habits from peer memory, anchors replies to frontier-curated verbatim exchanges (including `(reply to #...)` examples) with zero wake latency, and breaks the Block 3 `envoy (you)` self-conditioning loop.
- Operators can inspect, manually refresh, trim, pin, or reset per-chat curated style profiles in the Dashboard without sacrificing raw-row verbatim anti-hallucination guarantees.
