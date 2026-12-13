---
description: Adopts Cadence Protocol v1.8 (multi-turn get_style_profile exchange windows, stable sticker metadata, /mcp/ro get_sticker_emoji_context, and /mcp/dialog send_sticker) and adds Envoy's global sticker visual cache, decoupled per-chat sticker/emoji pragmatics curator, bounded Block 2 grounding, and Dashboard Style Profile visibility.
---

# ADR 0013: Cadence Protocol `v1.8`, Multi-Turn Style Excerpts, and Per-Chat Sticker & Emoji Pragmatics

## Status

Accepted (extends [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md) and [`docs/cadence-protocol.md`](../cadence-protocol.md) under Cadence Protocol `v1.8`; reaction pragmatics and unified batch `PUT /admin/api/contacts/{chatId}/pragmatics` extended in [ADR 0015](0015-per-chat-reaction-pragmatics.md), and reusable Style Profile Library / 3-tier `style_profile` control added in [ADR 0017](0017-style-profile-library-and-three-tier-style-control.md)).

## Context

After shipping the prompt framing overhaul and async LLM Style Curator ([ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)), two closely related voice-grounding limitations remained in Block 2 and the Cadence Protocol `v1.7` wire contract:

1. **Single-turn style candidate ceiling:**
   `tg-cadence`'s `v1.7` `get_style_profile` bounded each candidate snippet to at most one preceding peer burst plus one owner turn (`~2–5` bubbles), preventing Envoy's Style Curator from selecting multi-turn back-and-forth banter exchanges that demonstrate conversational follow-through and pacing.
2. **Unactionable sticker habits and context-free emoji lists:**
   `PromptAssembler` currently renders a bare `Top emojis: ...` symbol list directly in Block 2 without per-chat pragmatic register (for example, ironic `✨` versus sincere warmth), while `MediaMetadata` and `StyleCandidateMessage` carry only `sticker_emoji` with no stable sticker identifier, pack metadata, visual description, or `/mcp/dialog` `send_sticker` write capability.
3. **Thinking-token truncation risk on curator calls:**
   `StyleProfileCuratorService` hardcoded `CURATOR_MAX_OUTPUT_TOKENS = 2048` even though thinking/reasoning tokens count inside `max_tokens` / `maxOutputTokens` on Gemini, OpenRouter, and Anthropic, risking mid-JSON truncation when `reasoning_effort` or `target_excerpts` is raised.

Because both multi-turn style excerpt sizing and sticker/emoji pragmatics require a coordinated `tg-cadence` + Envoy wire update, both are shipped together as **Cadence Protocol `v1.8`**.

## Decision

### 1. Cadence Protocol `v1.8` Wire Contract (`tg-cadence` + Envoy)

Envoy updates the canonical specification in [`docs/cadence-protocol.md`](../cadence-protocol.md) to `v1.8`:

1. **Multi-turn candidate windows on `/mcp/ro` `get_style_profile`:**
   - Add optional `max_exchange_turns` (`int`, range `1..12`, default `6`) alongside `lookback_days`, `max_candidates`, and `max_prompt_gap_sec`.
   - `tg-cadence` widens reply candidates uniformly up to `max_exchange_turns` contiguous alternating peer↔owner turns within `max_prompt_gap_sec` (bounded by a per-candidate safety cap of `30` messages) without adding a 5th `kind` or slot, and avoids emitting overlapping owner turns across distinct candidates so the curator can select crisp single-turn pairs or trim rich multi-turn arcs using its existing verbatim `msg_ids` subset validator.
2. **Opaque stable sticker metadata on `MediaMetadata` and `StyleCandidateMessage`:**
   - Add optional fields `sticker_id` (connector-opaque stable string, e.g., Telegram `file_unique_id`), `sticker_set_name` (nullable string), and `sticker_animated` (nullable boolean) to `MediaMetadata` and `StyleCandidateMessage`.
   - `tg-cadence` mirrors native Telegram delivery descriptors (`document_id`, `access_hash`, `file_reference`) privately inside its own SQLite store keyed by `sticker_id` so Envoy never sees or persists MTProto internals.
3. **Dedicated `/mcp/ro` `get_sticker_emoji_context` tool:**
   - Add `get_sticker_emoji_context(chat_id, lookback_days?, max_stickers?, max_emojis?, samples_per_item?, context_messages_before?)` (defaults: `lookback_days: 180`, `max_stickers: 15`, `max_emojis: 10`, `samples_per_item: 3`, `context_messages_before: 4`) returning entity-grouped authentic owner sticker and recurring inline-emoji usage occurrences with surrounding context messages, strictly excluding `origin = "daemon"` and `deleted_at IS NOT NULL`.
   - Separating entity-grouped expressive lexicon sampling from turn-stratified `get_style_profile` keeps synchronous cold-start `get_style_profile` fallback wakes lightweight and allows sticker/emoji pragmatics to refresh independently.
4. **Scoped `/mcp/dialog` `send_sticker` write tool & animated thumbnail delivery:**
   - Add standalone terminal tool `send_sticker(sticker_id, reply_to_msg_id?, mark_read?, patience?, hold_in_chat_sec?, offline_delay_sec?)` on `/mcp/dialog` (with `patience`, `hold_in_chat_sec`, and `offline_delay_sec` strictly runner-injected and omitted from LLM schemas), enqueuing an async `OutboundJobRecord` (`job_type: "send_sticker"`), enforcing `mode == "rw"`, `!READ_ONLY_MODE`, visibility fuses, and `!human_active_in_chat_recently`, returning `[sticker_not_found]` when `sticker_id` is unknown, and executing with zero typing delay.
   - `GET /media/dialog/{msg_id}?thumb_only=true` serves JPEG-transcoded Telegram preview thumbnails for animated `.tgs` and `.webm` stickers when available.
   - `GET /media/sticker/{sticker_id}?thumb_only=true` (authenticated with multi-chat `mode: "ro"` or `mode: "control"` Bearer token, strictly read-only with zero read receipts or viewport opens) serves static `.webp` sticker bytes or static JPEG/WebP preview thumbnails for animated `.tgs` / `.webm` stickers keyed directly by opaque `sticker_id` (`404 sticker_not_found` / `media_unavailable` when absent).

### 2. Flyway `V9` Persistence, Hybrid 3-Format Sticker Vision Cache, & Decoupled Curator Runs

1. **SQLite schema (`V9__sticker_pragmatics.sql`):**
   - `sticker_visual_cache`:
     global cross-chat cache keyed by `sticker_id TEXT PRIMARY KEY` (`sticker_set_name`, `sticker_emoji`, `animated`, `visual_summary`, `vision_model`, `created_at`, `updated_at`) so stickers reused across multiple contacts are visually summarized at most once.
   - `chat_pragmatics_profiles`:
     per-chat curated sticker and emoji pragmatics table keyed by `chat_id INTEGER PRIMARY KEY` (`stickers_json`, `emojis_json`, `status` in `('ready', 'refreshing', 'failed')`, `source_sample_msgs`, `source_latest_msg_id`, `curated_model`, `curated_at`, `pinned`, `updated_at`), decoupled from `chat_style_profiles` so manual text-excerpt pinning and sticker/emoji updates stay independent and fault-isolated.
2. **Hybrid 3-format sticker visual summarization (provider-agnostic):**
   - **Static `.webp` stickers:**
     download via single-chat `"ro"` token (`GET /media/dialog/{msg_id}`) and summarize directly through `ImageSummaryService` (`vision_summary_model`).
   - **Video `.webm` stickers (`<= 3s`, `<= 256 KB`):**
     download full `.webm`, extract `2–3` JPEG keyframes via existing `FfmpegMediaProcessor.extractKeyframes` to capture motion/expression across any vision provider (falling back to `?thumb_only=true` if `ffmpeg` fails), and summarize via `ImageSummaryService`.
   - **Animated `.tgs` (Lottie JSON) stickers:**
     fetch Telegram's pre-rendered static preview via `GET /media/dialog/{msg_id}?thumb_only=true` and summarize via `ImageSummaryService`, degrading gracefully to `sticker_emoji + sticker_set_name + chat context` when no thumbnail is available.
3. **Decoupled async curator passes & output-token ceiling:**
   - **Run 1 (`StyleProfileCuratorService`):**
     calls `get_style_profile` with `max_exchange_turns` (retaining the 4 canonical slots), deduplicates selected `owner` `msg_id`s across excerpts during `validateAndReconstruct`, and instructs the curator to keep most excerpts to 1 crisp exchange while reserving full multi-turn arcs for 1–2 high-signal exchanges (leaving per-emoji irony/register to Run 2 when pragmatics curation is enabled).
   - **Run 2 (`StickerEmojiPragmaticsService`):**
     runs off the hot path on virtual threads (coalesced per `chat_id`, skipped completely when `pragmatics_enabled == false` or when a chat has zero owner stickers and recurring emojis), populates missing `sticker_visual_cache` rows up to `envoy.style-curator.max-vision-summaries-per-run`, and runs a focused pragmatics LLM pass producing compact per-chat sticker triggers (`sticker_id`, `when_to_use`, `tone`, `disabled`) and emoji register notes (`emoji`, `meaning_and_register`).
   - Both curator runs honor a configurable `envoy.style-curator.max-output-tokens` ceiling (default `8192` in `src/main/resources/application.yaml`, replacing the hardcoded `2048` constant) so thinking/reasoning tokens never truncate JSON output.
   - Targeted `CacheSession` eviction mirrors [ADR 0012 §3.5](0012-prompt-overhaul-and-llm-curated-style-profiles.md):
     evict immediately on first-ever pragmatics population, manual refresh, or operator toggle/edit, and take effect on next cold wake for routine staleness refreshes.

### 3. Configuration Layering, Bounded Block 2 Grounding, & Fail-Closed Runtime Execution

1. **Config separation:**
   - Behavioral knobs in `config/policies.yaml` under `defaults.style_curator` (and overridable via SQLite `policy_overrides`):
     `max_exchange_turns: 6` (`1..12`), `pragmatics_enabled: true`, `max_stickers_per_chat: 12` (`1..30`), and `max_emojis_per_chat: 8` (`1..20`);
     add `send_sticker` to `toolpacks.personal` (keeping `colleague` and `client` opt-in).
   - Infrastructure caps in `src/main/resources/application.yaml` under `envoy.style-curator`:
     `max-output-tokens: 8192` and `max-vision-summaries-per-run: 15`.
2. **Bounded inline Block 2 catalog & retiring bare `Top emojis:`:**
   - `PromptAssembler` retires the bare `Top emojis: ...` symbol list whenever context-grounded emoji pragmatics exist (and omits bare `Top emojis:` in curated mode when pragmatics curation is enabled so models never receive ungrounded emoji lists), rendering instead compact `Emoji pragmatics:` bullets (`<= max_emojis_per_chat`) and, when `send_sticker` is active and the chat has `>= 1` enabled curated sticker, a bounded `Sticker library:` list (`<= max_stickers_per_chat`) of crisp 1-liners (`- <sticker_id> (<emoji>, pack: <set>): <visual_summary> — use when: <when_to_use>`).
   - Inbound and historical sticker lines in Block 3 enrich `[media: sticker ...]` with the cached `visual_summary` from `sticker_visual_cache` when `sticker_id` matches.
3. **Bounded tool exposure & fail-closed validation:**
   - Add `send_sticker` to `ToolpackShaper.DIALOG_WRITE_TOOLS` and gate it dynamically on `hasGroundedStickerCatalog` (matching `hasActiveDirectives` and `memoryAvailable`), so Block 1 never advertises `send_sticker` for chats without an enabled grounded sticker library.
   - `DialogTurnRunner` validates that any LLM-emitted `send_sticker.sticker_id` exists in the chat's active grounded catalog before calling `/mcp/dialog` `send_sticker`, rejecting hallucinated IDs fail-closed with a tool error;
     on valid calls, it injects `patience`, `hold_in_chat_sec`, and `offline_delay_sec` via `FocusPacingEngine` / `TurnPacingClassifier` and records `terminal_action = "send_sticker"`.
   - `HistoricalReplayEvaluator` supports `send_sticker` in-memory for offline replay parity.
4. **Lean Admin API & Dashboard visibility:**
   - Extend `/admin/api/contacts/{chatId}/style-profile` (or companion `/pragmatics` endpoints behind `ENVOY_ADMIN_TOKEN`) to return persisted sticker & emoji pragmatics, support per-sticker enable/disable toggles, inline usage-hint editing, and manual refresh, and surface a compact pragmatics inspection/editing section inside `ContactDetailPage`'s existing **Style Profile** tab (`?tab=style`) plus the new `defaults.style_curator` fields in **Global Defaults**.
   - Expose authenticated `GET /admin/api/stickers/{stickerId}/thumbnail` as a fail-closed pass-through proxy to `tg-cadence` `GET /media/sticker/{sticker_id}?thumb_only=true` (allowlisting static raster MIME types `image/webp`, `image/jpeg`, `image/png`, `image/gif`, setting `Cache-Control: private, max-age=86400`, and keeping zero image-byte cache in Envoy's `-Xmx384m` heap), and render pre-sized `48×48` rounded sticker thumbnail tiles in `StyleProfileTab` with seamless `sticker_emoji` fallback on error.

## Rejected Alternatives

- **Adding a 5th stratified `multi_turn_exchange` candidate kind and curator slot:**
  Rejected because `tg-cadence` extraction is purely mechanical and cannot judge which multi-turn exchanges are stylistically high-signal;
  widening reply candidates uniformly with `max_exchange_turns` (`1..12`, default `6`) lets the LLM curator choose exact `msg_ids` spans without bloating the wire schema or adding a 5th Block 2 slot.
- **Folding entity-grouped sticker and emoji context windows into `get_style_profile`:**
  Rejected because entity-grouped sampling (`~15` stickers + `~10` emojis × multiple occurrence windows) is structurally distinct from turn-stratified voice sampling and would bloat synchronous cold-start `get_style_profile` fallback wakes;
  a dedicated `/mcp/ro` `get_sticker_emoji_context` tool keeps cold starts fast and allows independent pragmatics refreshes.
- **Exposing a read-only `lookup_stickers` tool instead of a bounded inline Block 2 catalog:**
  Rejected because an extra tool round-trip adds latency and reasoning cost and models frequently skip optional lookup tools on casual turns;
  keeping the full curated catalog in SQLite while rendering top `K` (`12`) inline in cached Block 2 preserves zero extra round-trips and keeps a future lookup tool a two-way door.
- **Adding a Gemini-only `VideoPart` or bundling a native Lottie rasterizer (`rlottie` / Chromium) for animated stickers:**
  Rejected because `.tgs` files are gzipped Lottie JSON (unsupported by native-video LLMs and `ffmpeg`) and native rasterizers bloat Envoy's `-Xmx384m` container, while `.webm` stickers are already handled across all vision providers by Envoy's existing `FfmpegMediaProcessor.extractKeyframes` (`2–3` keyframes) and `.tgs` preview thumbnails are served via `?thumb_only=true`.
- **Combining text-style curation and sticker/emoji pragmatics into a single LLM call and `chat_style_profiles` row:**
  Rejected because the two payloads are disjoint (so two runs carry nearly identical token cost while skipping Run 2 completely on sticker/emoji-free chats), and separating them prevents attention dilution over 6-turn candidates, isolates failures, and keeps manual text-excerpt pinning independent of sticker toggles.
- **Consolidating `send_message`, `send_reaction`, and `send_sticker` into one polymorphic `send_content` tool:**
  Rejected because tagged-union schemas degrade constrained JSON-schema decoders (`xgrammar` / `llguidance`, [ADR 0003 §1](0003-memory-prompt-caching-and-honcho-isolation.md)), break `ToolpackShaper`'s clean per-tool Block 1 gating, blur distinct motor cadence rules, and complicate future Cadence `v2` per-connector capability flags.

## Consequences

- `tg-cadence` remains strictly mechanical on style and sticker/emoji extraction while exposing multi-turn context windows, opaque stable `sticker_id` metadata, `?thumb_only=true` animated sticker previews, and paced `send_sticker` delivery under Cadence Protocol `v1.8`.
- Envoy replaces ungrounded `Top emojis:` symbol lists with context-grounded emoji pragmatics, caches sticker visual descriptions once globally across chats (covering `.webp`, `.webm` keyframes, and `.tgs` thumbnails), and exposes `send_sticker` strictly for chats with a grounded, operator-inspectable sticker library.
- Raising `envoy.style-curator.max-output-tokens` to `8192` prevents thinking-token JSON truncation across both curator passes.
