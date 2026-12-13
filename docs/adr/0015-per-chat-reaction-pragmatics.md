---
description: Adopts Cadence Protocol v1.9 (owner-chosen reactions context on get_sticker_emoji_context, kind="reaction" pure reaction-only candidates on get_style_profile, and outbound_jobs daemon-reaction exclusion) and adds Flyway V10 reactions_json, Run 2 reaction pragmatics curation, Block 2 Reaction pragmatics grounding retiring bare Top reactions, Run 1 reaction slot support, and Dashboard StyleProfileTab reaction pragmatics editing.
---

# ADR 0015: Cadence Protocol `v1.9` and Per-Chat Reaction Pragmatics

## Status

Accepted (extends [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), and [`docs/cadence-protocol.md`](../cadence-protocol.md) under Cadence Protocol `v1.9`; immediate prerequisite before M5 Epic 2 in [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md); amended in [§4](#4-unified-per-item-disable-toggles--atomic-batch-save-amendment) and extended by [ADR 0017](0017-style-profile-library-and-three-tier-style-control.md)).

## Context

After shipping Cadence Protocol `v1.8` sticker and inline-emoji pragmatics ([ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)), three closely related gaps remained in how Envoy grounds `send_reaction` behavior in Block 2:

1. **Ungrounded bare `Top reactions:` symbol list:**
   `PromptAssembler` still renders a bare `Top reactions: ...` list from `StyleProfile` directly in Block 2 with zero per-chat pragmatic register (for example, `👍` as a brisk logistics acknowledgment versus `🔥` for sincere hype or `💀` for deadpan disbelief), leaving bare `Top reactions:` inconsistent with grounded `Emoji pragmatics:` and `Sticker library:`.
2. **Daemon-placed reaction provenance in `tg-cadence`:**
   Live inspection of `tg-cadence`'s `messages.db` confirmed that `messages.reactions_json` stores only `{"emoji", "count", "chosen"}` (Telegram MTProto only reports whether the logged-in account holds `chosen: true`, not whether a human or daemon tapped it), while `outbound_jobs` already durably records every daemon reaction job (`job_type = 'send_reaction'`, `status IN ('sent', 'completed')`, `payload_json = {"msg_id": <int>, "emoji": "<str>"}`).
3. **Missing pure reaction-only excerpts in Run 1 Style Curation:**
   Empirical inspection of a live `messages.db` snapshot showed that over half (`8` of `14`, `57%`) of authentic owner-chosen reactions are pure reaction-only responses with no subsequent owner text message.
   Currently, `tg-cadence`'s `get_style_profile` builds `candidates[]` strictly around authentic owner message rows, and Envoy's `StyleProfileCuratorService` (`reconstructExcerpts`, `validateAndReconstructManualExcerpts`) plus `StyleProfileTab` (`trimBubble`) reject any excerpt lacking at least one `"role": "owner"` message, preventing Run 1 from ever demonstrating authentic pure reaction-only habits.

Closing all three gaps together under **Cadence Protocol `v1.9`** completes Envoy's Block 2 expressive pragmatics surface ahead of [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md)'s M5 Epic 2 sweeps.

## Decision

### 1. Cadence Protocol `v1.9` Wire Contract (`tg-cadence` + Envoy)

Envoy updates the canonical specification in [`docs/cadence-protocol.md`](../cadence-protocol.md) to `v1.9`:

1. **Mechanical daemon-reaction exclusion via `outbound_jobs`:**
   - When counting or sampling authentic owner-chosen reactions (`chosen == true`) in `get_sticker_emoji_context` and `get_style_profile` (`top_reactions`, `reaction_rate`, and `kind: "reaction"` candidates), `tg-cadence` MUST exclude daemon-placed `(msg_id, emoji)` pairs recorded in `outbound_jobs WHERE chat_id = ? AND job_type = 'send_reaction' AND status IN ('sent', 'completed')` with a non-null `payload.emoji`.
   - This mirrors `tg-cadence`'s existing `outbound_jobs.sent_msg_ids_json` cross-check for daemon-sent messages and requires zero `tg-cadence` SQLite schema migration while retroactively covering historical daemon reactions.
2. **Owner-chosen `reactions` context windows on `/mcp/ro` `get_sticker_emoji_context`:**
   - Add optional request parameter `max_reactions` (`int`, range `1..30`, default `10`).
   - For rolling-deploy compatibility against `v1.8` connectors, Envoy's `StickerEmojiPragmaticsService` transmits `max_reactions` only when `defaults.style_curator.max_reactions_per_chat > 10` (matching `max_stickers` / `max_emojis`), and `StickerEmojiContextResponse` defaults missing `reactions` to `[]` and missing `sample_size_reaction_msgs` to `0`.
   - Add additive response fields `sample_size_reaction_msgs` (`int`, count of non-deleted messages in `lookback_days` carrying at least one authentic owner-chosen reaction) and `reactions` (`list[ReactionContextEntry]`), where each entry carries `emoji` (`str`), `owner_reaction_count` (`int`), and up to `samples_per_item` `ContextWindow` items (`messages[]` containing up to `context_messages_before` preceding messages ending with the reacted-to non-deleted message itself, preserving `reactions[]` with `chosen: true`).
3. **Pure reaction-only candidates (`kind: "reaction"`) on `/mcp/ro` `get_style_profile`:**
   - Add `"reaction"` as a 5th `kind` on `get_style_profile` `candidates[]` alongside `"reply"`, `"owner_initiated"`, `"quote_reply"`, and `"reaction_or_short"`.
   - `tg-cadence` extracts authentic owner reaction-only turns (non-deleted peer messages carrying an authentic non-daemon `chosen: true` reaction with no subsequent authentic owner message within `max_prompt_gap_sec`, paired with preceding context messages in `messages[]`) and reserves a stratified share of `max_candidates` when the chat has authentic owner reactions.

### 2. Flyway `V10` Persistence, Run 2 Reaction Curation, & Passive `V9` Upgrade Semantics

1. **SQLite schema (`V10__reaction_pragmatics.sql`):**
   - Extend `chat_pragmatics_profiles` atomically via `ALTER TABLE chat_pragmatics_profiles ADD COLUMN reactions_json TEXT;` (nullable, preserving all existing `V9` rows losslessly).
   - Ungrounded backlog items that previously referenced `V10` (such as the provider-backed model picker) shift to `V11`.
2. **Lean `CuratedReactionEntry` record:**
   - Persist validated entries in `reactions_json` as `CuratedReactionEntry(emoji, owner_reaction_count, when_to_use)`, mirroring `CuratedEmojiEntry` without a per-reaction `disabled` toggle in `v1` (subsequently extended with `disabled: boolean` in [§4](#4-unified-per-item-disable-toggles--atomic-batch-save-amendment)).
3. **Run 2 (`StickerEmojiPragmaticsService`) curation & staleness tracking:**
   - Extend `src/main/resources/prompts/pragmatics-curator-contract.md` and `StickerEmojiPragmaticsService` to include `max_reactions` and `reactions[]` in the Run 2 LLM payload, validate LLM-emitted `reactions[]` strictly against exact `emoji` strings present in `get_sticker_emoji_context.reactions[]` (capped to `max_reactions_per_chat`), and persist `reactions_json`.
   - Do not skip Run 2 when a chat has zero stickers and zero inline emojis if `reactions` is non-empty (`stickers().isEmpty() && emojis().isEmpty() && reactions().isEmpty()`).
   - Store `sampleSizeStickerMsgs + sampleSizeReactionMsgs` in `chat_pragmatics_profiles.source_sample_msgs` so reaction-only chats record non-zero sample counts and accumulate staleness deltas accurately.
4. **Passive `V9` upgrade & backfill semantics:**
   - Do **not** auto-trigger an immediate wave of background LLM refreshes on container upgrade for existing `V9` rows where `reactions_json IS NULL`;
     existing chats keep bare `Top reactions:` until either the operator triggers manual **Refresh** or `refresh_interval` (`14d`) elapses.
   - During routine background refresh, bypass the `refresh_min_new_turns` skip guard whenever `existingBefore.reactionsJson() == null` so upgraded `V9` rows always backfill reactions on their first eligible refresh.
   - `ResolvedPragmaticsProfile` carries `List<CuratedReactionEntry> reactions` alongside a `boolean reactionsCurated` flag (`true` once `reactions_json IS NOT NULL`, including `"[]"`), allowing `PromptAssembler` to keep legacy bare `Top reactions:` active for un-migrated `V9` rows.

### 3. Config Layering, Run 1 `reaction` Slot, Soft-Grounded Block 2 Rendering, & `StyleProfileTab` UI

1. **Behavioral policy knob (`config/policies.yaml` & `PolicyOverrideSchema`):**
   - Add `defaults.style_curator.max_reactions_per_chat: 8` (`int`, range `1..20`, mirroring `max_emojis_per_chat: 8`) across `config/policies.yaml`, `PolicyCatalog.Defaults.StyleCurator`, `PoliciesConfigYaml`, `PolicyLoader`, `PolicyYamlSerializer`, and `PolicyOverrideSchema` (`DEFAULTS_FIELDS`), surfaced automatically under **Global Defaults → Style Curator** via `frontend/src/api/policySections.ts`.
   - Zero new `src/main/resources/application.yaml` infrastructure keys are required.
2. **Run 1 (`StyleProfileCuratorService`) `reaction` slot & pure reaction-only excerpt validation:**
   - Add `"reaction"` as a 5th canonical slot alongside `multi_bubble_reply`, `owner_opener`, `quote_reply`, and `concise_or_reaction` in `StyleProfileCuratorService`, `PromptAssembler.CANONICAL_SLOT_ORDER`, and `src/main/resources/prompts/style-curator-contract.md` (retaining `concise_or_reaction` for backwards compatibility with existing `V8` rows and terse text replies).
   - Update `StyleProfileCuratorService.reconstructExcerpts` and `validateAndReconstructManualExcerpts` (plus `StyleProfileTab`'s `trimBubble` guard) to accept an excerpt when it contains **either** `>= 1` actionable `"role": "owner"` message **or** (when `send_reaction` is available in `availableTools`, or during manual editing of a persisted `reaction` excerpt) `>= 1` message carrying an owner-chosen reaction (`chosen == true`), deduplicating pure reaction-only excerpts by reacted target `msg_id`.
   - Update `src/main/resources/prompts/style-curator-instructions.md` and `config/policies.yaml` (`defaults.style_curator.instructions`) so Run 1 explicitly aims to include 1–2 `reaction` slot examples (pure reaction-only responses or exchanges with owner reactions) whenever `send_reaction` is available and reaction candidates exist, while deferring per-reaction usage triggers to the dedicated Run 2 pragmatics pass.
3. **Soft-grounded Block 2 `Reaction pragmatics:` & bare `Top reactions:` retirement:**
   - `PromptAssembler` retires bare `Top reactions:` when `hasCuratedReactions || (resolvedStyleProfile.curated() && pragmaticsCurationActive && reactionsCurated)` (preventing a 14-day blind spot on un-backfilled `V9` rows while eliminating bare lists once curated).
   - When `activeTools.contains("send_reaction")` and `>= 1` curated reaction entry exists, `PromptAssembler` renders `Reaction pragmatics:` bullets inside the `runtime:pragmatics_profile_curated` origin span (`- <emoji>: <when_to_use>`).
   - `send_reaction` remains **soft-grounded**:
     `DialogTurnRunner` does NOT fail-closed reject novel Unicode emojis on `send_reaction` (unlike opaque `sticker_id`s on `send_sticker`).
   - `PromptAssembler.formatReactions` remains unchanged in this milestone so [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md)'s `E2b`–`E2c` A/B sweep benchmarks `chosen` attribution (`baseline` vs. `v1_clean`) cleanly across Block 2 and Block 3.
4. **Admin REST API & Dashboard `StyleProfileTab` UI delta (human-authorized):**
   - Extend `AdminContactsController.ContactPragmaticsResponse` with `reactions` (`List<CuratedReactionEntry>`) and `PragmaticsUpdateRequest` (`PUT /admin/api/contacts/{chatId}/pragmatics`) with optional `reactions` (`List<ReactionHintUpdate>`), rejecting unknown reaction emojis or blank `when_to_use` fail-closed, auto-pinning on text edit (refined for non-pinning `disabled` toggles in [§4](#4-unified-per-item-disable-toggles--atomic-batch-save-amendment)), and evicting active `CacheSession`s.
   - Update `frontend/src/features/contacts/StyleProfileTab.tsx`:
     - Rename the pragmatics card title to `Sticker, Emoji & Reaction Pragmatics` and the metadata counter label to `Sampled msgs:`.
     - Add an editable **Reaction Pragmatics** subsection right below **Emoji Pragmatics** (and above **Sticker Library**) using the same bordered list row layout (`[emoji glyph] [×count badge] [TextInput for when_to_use]`), wired into the existing animated `Save Hints` / `Discard` bar.
     - Add a badge tone for the new `reaction` slot in `slotBadgeTone`, relax `trimBubble` so pure reaction-only excerpts remain valid when retaining at least one message with a `chosen: true` reaction, and keep the read-only `Top reactions:` badge strip inside the Deterministic Style Metrics card (matching `Top emojis:`).
     - Update `scripts/preview-dashboard.sh` to seed sample `reactions_json` data for local UI preview.

### 4. Unified Per-Item Disable Toggles & Atomic Batch Save (Amendment)

1. **Per-emoji & per-reaction `disabled` persistence (`CuratedEmojiEntry`, `CuratedReactionEntry`):**
   - Extend `CuratedEmojiEntry` and `CuratedReactionEntry` with `@JsonProperty("disabled") boolean disabled` (and `withDisabled(boolean)` helper matching `CuratedStickerEntry`), requiring zero Flyway migration because Jackson deserializes missing `"disabled"` fields in existing `emojis_json` / `reactions_json` rows as `false`.
   - `StickerEmojiPragmaticsService.resolvePersistedPragmatics` filters `!entry.disabled()` on emojis and reactions **before** applying `maxEmojisPerChat` / `maxReactionsPerChat` caps (matching stickers), while `validateAndBuild` / `extractPriorDisabledFlags` preserves prior `disabled` flags for stickers, emojis, and reactions across refreshes.
2. **Single atomic `PUT /admin/api/contacts/{chatId}/pragmatics` mutation contract & `PATCH` retirement:**
   - Extend `StickerHintUpdate`, `EmojiHintUpdate`, and `ReactionHintUpdate` with optional `@JsonProperty("disabled") Boolean disabled` (making `meaning_and_register` / `when_to_use` optional when `disabled` is provided, while still rejecting blank text when present and rejecting entries that provide neither text nor `disabled`).
   - Distinguish **text edits** (which auto-pin unless `pinned` is explicitly provided) from **toggle-only edits** (which do **not** auto-pin, since `disabled` flags are preserved across refreshes);
     persist once and evict active `CacheSession` **once** whenever any text or `disabled` flag changed.
   - Retire `PATCH /admin/api/contacts/{chatId}/pragmatics/stickers/{stickerId}` (`StickerDisabledRequest`, `StickerEmojiPragmaticsService.setStickerDisabled`, and `adminApi.setContactPragmaticsStickerDisabled`) so `PUT /admin/api/contacts/{chatId}/pragmatics` is the sole mutation contract with zero dead `/admin/api/**` surface.
3. **Unified explicit-Save `StyleProfileTab` UX (human-authorized):**
   - Add per-row `Switch` toggles to **Emoji Pragmatics** and **Reaction Pragmatics** (with dimmed disabled rows `opacity-60`, `disabled` badge, and `{enabled} / {total} enabled` header badges matching **Sticker Library**).
   - Move **Sticker Library** `Switch` toggles from immediate per-click requests to buffered local draft state alongside emoji and reaction switches and text inputs, saved atomically via the existing animated Save / Discard bar (relabeled `Save Changes` / `unsaved pragmatics change(s)`) so editing multiple items triggers a single `PUT /pragmatics` write and a single `CacheSession` eviction.
   - Update card description and pinned-refresh confirmation copy in `StyleProfileTab.tsx` to reflect preserved sticker, emoji, and reaction `disabled` flags and explicit save semantics.

## Rejected Alternatives

- **Keeping Cadence Protocol at `v1.8` (no minor version bump) and/or adding a dedicated `daemon_reactions` table in `tg-cadence`:**
  Keeping `v1.8` breaks Envoy's `v1.1`–`v1.8` lockstep version tracking across repos;
  a dedicated `daemon_reactions` table is unnecessary in `v1.9` because `outbound_jobs` already records every completed `send_reaction` job and can be swapped internally behind the `v1.9` wire contract later if `outbound_jobs` pruning is ever introduced.
- **Creating a separate `chat_reaction_pragmatics` SQLite table in Flyway `V10`:**
  Rejected because splitting reactions out of `chat_pragmatics_profiles` would fragment Run 2's `status`, `pinned`, `curated_at`, Admin API, and Dashboard refresh lifecycle across two tables for no operational gain.
- **Keeping per-item `PATCH /admin/api/contacts/{chatId}/pragmatics/{stickers,emojis,reactions}/...` endpoints and immediate per-click sticker toggles:**
  Rejected because multi-codepoint Unicode emojis and ZWJ sequences are fragile in URL path segments, and immediate per-click toggles cause redundant `CacheSession` evictions when editing multiple pragmatics items in one pass;
  a single batch `PUT /admin/api/contacts/{chatId}/pragmatics` with explicit **Save Changes** handles all sticker, emoji, and reaction text and `disabled` edits atomically.
- **Auto-triggering one-time cold-wake Run 2 refreshes for all existing `V9` rows (`reactions_json IS NULL`) on upgrade:**
  Rejected to avoid a surprise burst of curator LLM calls across active chats upon upgrade and to stay rolling-deploy safe if Envoy upgrades before `tg-cadence` `v1.9` (which would otherwise persist `"[]"` and silently drop bare `Top reactions:`).
- **Prompt-only Run 1 instructions without `tg-cadence` `kind: "reaction"` candidates:**
  Rejected because live snapshot data showed 57% of authentic owner reactions are pure reaction-only turns with no accompanying owner text bubble, which `get_style_profile` and Run 1 validation would otherwise exclude completely.

## Consequences

- `tg-cadence` `v1.9` remains strictly mechanical while excluding daemon-placed reactions via `outbound_jobs`, returning owner-chosen reaction context windows on `get_sticker_emoji_context`, and stratifying pure reaction-only turns (`kind: "reaction"`) into `get_style_profile`.
- Envoy completes its Block 2 expressive pragmatics surface (`Emoji pragmatics:`, `Reaction pragmatics:`, and `Sticker library:`), retiring bare `Top reactions:` safely without breaking existing `V9` rows or rolling deploys.
- M5 Epic 2 ([ADR 0014](0014-dialog-representation-eval-and-ab-framework.md)) is unblocked once `tg-cadence` `v1.9` and Envoy Slices `R1`–`R2` land, allowing `E2a` to wire `ReplayEvalCli` against the finalized Block 2 schema once.
