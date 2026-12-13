---
description: Adds a reusable SQLite Style Profile Library (Flyway V12), 3-tier style_profile policy control (curator | off | library:<slug>) with nearest-parent quarantine fallback, multi-chat de-identifying style extraction, portable .envoy-style.json v1 export/import, and 3-tier Dashboard Style Profile tabs plus a dedicated Style Library UI.
---

# ADR 0017: Reusable Style Profile Library, 3-Tier `style_profile` Control, and Multi-Chat De-Identifying Extraction

## Status

Accepted (extends [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), and [ADR 0015](0015-per-chat-reaction-pragmatics.md); requires zero Cadence Protocol changes in [`docs/cadence-protocol.md`](../cadence-protocol.md)).

## Context

Envoy's existing LLM Style Curator ([ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)) and Sticker, Emoji & Reaction Pragmatics Curator ([ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0015](0015-per-chat-reaction-pragmatics.md)) are strictly per-`chat_id`, autonomous, and intentionally overfitted to one contact's live conversation history.
While per-chat overfitting is ideal for established personal dialogs (where shared slang, inside jokes, and banter cadence are relationship-specific), three practical gaps remained:

1. **Cold-start and tag-level voice control:**
   Brand-new or low-volume contacts under register-oriented tags (such as `client` or `colleague`) lack enough authentic history for per-chat curation and fall back to a brief `cold_start_voice_notes` string, with no way to assign a curated voice template at `defaults`, `primary_profile`, `modifier`, or `chat` level, nor to disable per-chat style sampling cleanly on specific scopes.
2. **Person coupling in per-chat profiles:**
   Per-chat `chat_style_profiles` and `chat_pragmatics_profiles` contain peer names, pet names, company/project references, and verbatim connector `msg_id`s that cannot be copied safely into other dialogs without privacy leaks or cross-chat prompt bleed.
3. **Cross-installation portability and manual authorship:**
   Operators had no way to synthesize a reusable baseline voice from manually selected reference chats (including `ignore` or `observe_only` historical chats), polish it freely, clone variants, or export/import portable style profiles across Envoy installations.

Because `/mcp/ro` already exposes `get_style_profile`, `get_sticker_emoji_context`, and account-wide `GET /media/sticker/{sticker_id}?thumb_only=true` for any mirrored chat regardless of Envoy mode, this entire capability is implemented purely inside Envoy with zero `tg-cadence` or Cadence Protocol changes.

## Decision

### 1. Flyway `V12` SQLite Schema (`style_library_profiles`)

Envoy adds a single new operational table via Flyway migration `V12__style_library.sql` in `data/envoy.db`, leaving existing per-chat `chat_style_profiles` and `chat_pragmatics_profiles` untouched:

```sql
CREATE TABLE style_library_profiles (
    slug TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    curated_json TEXT NOT NULL,
    metrics_json TEXT,
    pragmatics_json TEXT,
    source_meta_json TEXT,
    curated_model TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
```

- **Opaque string primary key (`slug`):**
  Matches `^[a-z0-9][a-z0-9_-]{0,63}$` so slugs are human-readable in `config/policies.yaml` and remain decoupled from integer `chat_id`s ahead of Cadence Protocol `v2`.
- **Payload shapes:**
  - `curated_json` stores `CuratedStyleProfile` (`pragmatic_notes`, sanitized `excerpts` with synthetic `msg_id`s `1..N`, `top_emojis`, `top_reactions`);
    unlike per-chat `chat_style_profiles`, library profiles permit empty `excerpts` (`[]`) and freely editable notes and excerpt text.
  - `metrics_json` optionally stores `StyleMetrics` (nullable for hand-authored profiles).
  - `pragmatics_json` optionally stores `CuratedPragmaticsProfile` (`stickers`, `emojis`, `reactions`, all carrying symmetric `disabled: boolean`).
  - `source_meta_json` stores advisory extraction provenance only (source chat count/labels, lookback window, extraction timestamp) with zero foreign-key coupling to integer `chat_id`s.
- **Reference-safe deletion:**
  `DELETE /admin/api/style-library/{slug}` returns `409 Conflict` listing every referencing scope across `policy_overrides` and baseline `config/policies.yaml` unless `?force=true` is passed;
  with `?force=true`, Envoy deletes the library row, clears referencing `policy_overrides` rows (preserving baseline YAML references as quarantined warnings), and recomposes `CompositePolicyCatalogProvider`.

### 2. Single 3-Tier Policy Selector (`style_profile`) & Nearest-Parent Quarantine

Envoy registers one canonical leaf path **`style_profile`** across all four policy scopes (`defaults`, `primary_profile`, `modifier`, and `chat`) in `config/policies.yaml`, `PolicyCatalog`, `PoliciesConfigYaml`, `PolicyLoader`, `PolicyYamlSerializer`, `PolicyResolver`, and `PolicyOverrideSchema` (never exposed in `MCP_WRITABLE_CHAT_FIELDS`):

- **Allowed values:**
  - `"curator"` — run the existing autonomous per-chat Style Curator and Pragmatics Curator (plus existing mechanical `get_style_profile` fallback when `defaults.style_curator.model` is blank, and `cold_start_voice_notes` on empty chat history).
    This is the stock baseline on `defaults.style_profile` so existing installations remain 100% backward-compatible on upgrade.
  - `"off"` — disable all style and pragmatics injection, background Run 1/Run 2 curation, and cold-wake `get_style_profile` RPCs, falling back strictly to `cold_start_voice_notes` and `instructions`.
  - `"library:<slug>"` — bind the scope to the named `style_library_profiles` row, skipping per-chat background Run 1/Run 2 curation and cold-wake `get_style_profile` RPCs completely.
- **Nearest-parent quarantine on invalid `library:<slug>`:**
  - `PATCH /admin/api/policies/{scopeType}/{scopeKey}` rejects unknown `library:<slug>` values fail-closed with `400 Bad Request`.
  - `CompositePolicyCatalogProvider` validates `library:<slug>` references against `StyleLibraryRepository` during catalog composition (and recomposes whenever a library profile is created, imported, or deleted):
    - On non-`defaults` scopes (`primary_profile`, `modifier`, `chat`), an override referencing a missing slug is quarantined as a single-row `QuarantineWarning` and skipped during composition so policy resolution falls back naturally to the nearest valid parent scope (for example, a chat referencing `library:deleted` under `friend: curator` falls back to `curator`, never skipping past `friend` to `defaults`).
    - On top-level `defaults` (whether via SQLite override or baseline YAML), an invalid `library:<slug>` emits a `QuarantineWarning` and forces effective `defaults.style_profile` to **`"off"`** rather than silently activating `"curator"`.
    - If baseline YAML on a non-`defaults` scope contains a missing `library:<slug>`, Envoy still boots safely, emits a `QuarantineWarning`, and resolves that scope as unset/inherited (or `"off"` if no parent applies).
- **Prompt-cache invalidation (`CacheSession`):**
  - `CacheSession.SessionFingerprint` includes the resolved `policy.styleProfile()` string so changing a scope's `style_profile` automatically rotates affected warm sessions.
  - Updating or deleting a `style_library_profiles` row immediately evicts every active `CacheSession` whose contact's resolved `policy.styleProfile()` equals `"library:<slug>"` (matching [ADR 0012 §3.5](0012-prompt-overhaul-and-llm-curated-style-profiles.md) manual-edit eviction semantics).

### 3. Runtime Resolution, Reference-Template Block 2 Framing, & `ReplayEvalCli` Parity

- **`DialogTurnRunner` cold-wake routing:**
  - `"curator"` keeps the exact existing `StyleProfileCuratorService` + `StickerEmojiPragmaticsService` path.
  - `"off"` sets both `ResolvedStyleProfile` and `ResolvedPragmaticsProfile` to `null` and triggers zero background curation or `/mcp/ro` style RPCs.
  - `"library:<slug>"` loads the `style_library_profiles` row from SQLite, converts `curated_json` + `metrics_json` into a `ResolvedStyleProfile` tagged as a reference library template (carrying `librarySlug` and `libraryName`), converts `pragmatics_json` into a `ResolvedPragmaticsProfile` filtering out `disabled == true` entries across stickers, emojis, and reactions, and skips all per-chat Run 1/Run 2 background curation and `get_style_profile` RPCs.
  - Toolpack gating stays strictly enforced at render time (`PromptAssembler` omits library stickers unless `send_sticker` is in the chat's active shaped toolpack and `>= 1` enabled sticker exists, and omits library reactions unless `send_reaction` is active).
- **Reference-template Block 2 framing (`PromptAssembler`):**
  - When rendering a library profile, `PromptAssembler` renders `## Owner's Writing Style (Reference Template: <name>)` followed by an explicit anti-bleed guard line instructing the reply model to imitate tone, casing, punctuation, emoji/reaction habits, and bubble rhythm while **never** copying names, placeholders, or topics from reference examples into the current chat, emitting dedicated origin spans (`runtime:style_library_profile` / `runtime:pragmatics_library_profile`).
- **`ReplayEvalCli` parity:**
  - `HistoricalReplayEvaluator` honors resolved `policy.styleProfile()` (`curator`, `off`, and `library:<slug>` read from `--envoy-db` when supplied) so offline replay benchmarks match production Block 2 resolution.

### 4. Multi-Chat De-Identifying Extraction & Cloning

- **`StyleProfileExtractorService` (preview-only until explicitly saved):**
  - Accepts `1..5` manually selected `source_chat_ids` (any mirrored chat in `tg-cadence`, including `ignore` or `observe_only`), optional `lookback_days` (`1..365`, default `180`), `include_excerpts` (default `true`), `include_pragmatics` (default `true`), `include_stickers` (default `false`), and optional operator guidance.
  - Fetches `/mcp/ro` `get_style_profile` per selected chat, computes a `sample_size_turns`-weighted average `StyleMetrics` across chats with authentic owner turns, and pools candidate snippets proportionally up to `defaults.style_curator.max_candidate_snippets` using synthetic snippet IDs (`c1_s1`, etc.) so raw `chat_id`s never enter LLM prompts or persisted templates.
  - **Run 1 (`style-library-extractor-contract.md`):**
    Instructs the configured curator LLM (`defaults.style_curator.model`) to select register-representative, topic-generalizable exchanges, write person-neutral `pragmatic_notes`, and emit structured **exact-substring redaction edits** (`redactions: [{msg_id, target, replacement}]`, such as `"Alex" -> "[Name]"` or `"Acme" -> "[Company]"`) rather than freeform rewriting.
    Envoy reconstructs verbatim raw rows, applies exact-substring replacements deterministically (rejecting non-matching targets fail-closed), renumbers `msg_id`s sequentially (`1..N`, remapping internal `reply_to_msg_id`), and returns a **preview draft** containing both the sanitized profile and per-message redaction highlight spans for operator review.
  - **Run 2 (`pragmatics-library-extractor-contract.md`, when `include_pragmatics == true`):**
    Pools `/mcp/ro` `get_sticker_emoji_context` across the selected chats (skipping stickers when `include_stickers == false`), aggregates counts per emoji/reaction/(optional sticker), populates missing `sticker_visual_cache` rows when stickers are included, and synthesizes person-neutral `meaning_and_register` and `when_to_use` notes.
- **Cloning:**
  `POST /admin/api/style-library/{slug}/clone` duplicates an existing library profile under a new unique `slug` and `name` (copying `curated_json`, `metrics_json`, `pragmatics_json`, and advisory provenance) so operators can fork scoped variants without mutating the source template.

### 5. Portable `.envoy-style.json` (`schema_version: 1`) Export/Import & Admin REST Surface

All endpoints sit behind `EnvoyAdminAuthFilter` (`ENVOY_ADMIN_TOKEN`) under **`/admin/api/style-library`** (never exposed on `/mcp`):

- `GET /admin/api/style-library` — list all saved profiles (metadata, summary counts, and list of referencing policy scopes).
- `GET /admin/api/style-library/{slug}` — fetch full profile (`curated`, `metrics`, `pragmatics`, `source_meta`, referencing scopes).
- `POST /admin/api/style-library` — create a new profile (blank, hand-authored, or saving a reviewed extraction draft).
- `PUT /admin/api/style-library/{slug}` — update metadata, `pragmatic_notes`, freely editable synthetic excerpts, optional `metrics`, and `pragmatics` (including `disabled` toggles);
  evicts active `CacheSession`s bound to `library:<slug>`.
- `POST /admin/api/style-library/{slug}/clone` — clone an existing profile to a new `slug` and `name`.
- `DELETE /admin/api/style-library/{slug}` — reference-guarded delete (`409 Conflict` with referencing scopes unless `?force=true`).
- `POST /admin/api/style-library/extract` — synchronous/async-safe preview extraction from `1..5` source chats returning a draft profile + redaction highlight spans without persisting.
- `GET /admin/api/style-library/{slug}/export?include_stickers=false` — downloads a versioned `.envoy-style.json` file (`schema_version: 1`, `exported_at`, `style_profile` with `slug`, `name`, `description`, `metrics`, `curated`, `pragmatics`);
  omits `pragmatics.stickers` by default unless `include_stickers=true` is explicitly requested.
- `POST /admin/api/style-library/import?dry_run=true|false` — validates uploaded JSON (`<= 1 MiB`, strict `schema_version == 1`, bounded notes/excerpts/pragmatics, slug collision check with `overwrite` or `target_slug` override).
  When imported `pragmatics.stickers` is non-empty and `ro-token` is configured, Envoy probes local `tg-cadence` via `GET /media/sticker/{sticker_id}?thumb_only=true` (capped at `<= 30` stickers):
  known stickers (`200 OK`) retain their imported `disabled` flag, while missing stickers (`404` or connector unavailable) are imported with `disabled: true` plus an explicit import warning so imported profiles never trigger runtime `[sticker_not_found]` errors.
  `dry_run=true` returns the full human-readable preview (notes, excerpts, pragmatics, collision status, sticker warnings) before persisting.

### 6. Dashboard UI Architecture (Human UI Gate — Gear 1 Slices `SL3` & `SL4`)

- **Consistent `Style Profile` tab across all four policy tiers (`SL3`):**
  - **Global Defaults (`/defaults`):**
    `Policy` | `Style Profile` | `Pacing Workbench`.
  - **Primary Profiles (`/profiles`):**
    `Policy` | `Style Profile` | `Pacing Workbench`.
  - **Modifiers (`/modifiers`):**
    `Policy` | `Style Profile`.
  - **Contact Detail (`/contacts/:chatId`):**
    retains its existing `Style Profile` tab upgraded with the shared header.
  - **Single authoritative home & URL deep-linking:**
    `style_profile` and `defaults.style_curator.*` live exclusively under the `Style Profile` tab (relocated out of `PolicyScopeEditor` so there are zero duplicate switches, with Global Style Curator Settings remaining accessible inside `Defaults -> Style Profile` regardless of the active default mode), and tier pages plus `PolicyScopeEditor` honor `?tab=` and `?section=` query parameters (`/defaults?tab=style`, `?tab=policy&section=persona`).
  - **Three-option selector with implicit inheritance:**
    displays the resolved effective value across `Curator` | `Library` (+ resolved library profile dropdown) | `Off`, paired with a provenance badge (`Inherited from defaults` / `Inherited from profile: <name>` / `Inherited from modifier: <name>` vs. `Overridden · SQLite`), a **`Reset`** button once overridden on the current scope, and unified bottom `StickySaveBar` commits (matching `PolicyFieldEditor` conventions rather than a 4th `"Inherit"` choice or a separate `"Inherit | Override"` switch).
  - **Unified read-only-by-default 4-card profile document (`StyleLibraryDocument`, `StyleProfileTab`, `PragmaticsSection`):**
    when effective mode is `library:<slug>`, renders an in-place read-only 4-card preview of the active library profile (even when inherited) alongside **`Open in Style Library`** and **`Clone & Customize`** (`Pencil` icon — unlocks editing inline across those exact cards without a modal, reveals an inline new-profile identity block, and saves plus binds `library:<new-slug>` atomically via `StickySaveBar`).
    Per-chat `Curated Style Profile` and `Sticker, Emoji & Reaction Pragmatics` likewise start read-only by default with **`Pin & Customize`** / **`Edit Pinned`** (`Pencil` icon) unlocking them in place.
  - When effective mode is `curator` on non-contact tiers (`defaults`, `primary_profile`, `modifier`), displays a clear notice that Dynamic Curator runs autonomously per contact and individual curated profiles are viewed inside each Contact's **Style Profile** tab.
  - When effective mode is `off`, displays a compact status `Banner` above a dedicated **`Active Cold-Start Voice Notes`** card (with an **`Edit Voice Notes`** link to `?tab=policy&section=persona`).
- **Dedicated `Style Library` page (`/style-library` & `/style-library/:slug`, `SL4`):**
  - Top-level sidebar entry (`Style Library`) opening a full-width searchable card-grid index of saved profiles with note/reference/pragmatics counts and referencing-scope badges, plus **`New Blank Profile`**, **`Extract from Chats…`**, and **`Import JSON`**.
  - Clicking any profile (or arriving via `?slug=<slug>` deep-link redirect) opens a full-width detail view (`/style-library/:slug`) with a `← Back to Style Library` breadcrumb, inline profile-switcher dropdown, **`Edit`** (`Pencil` unlock + bottom `StickySaveBar`), **`Clone`**, **`Export JSON`** (opt-in connector-local stickers checkbox defaulting off), and reference-safe **`Delete`** (`409` referencing-scope display + confirmed `?force=true`).
  - Multi-chat Extraction Wizard with searchable chat picker (`1..5` chats via `AdminContactsController` / `get_inbox_status`, including `ignore`/`observe_only`), extraction toggles, and an interactive **Redaction Diff Review** highlighting every deterministic replacement before saving.
  - Full free-text editor for library profile metadata, `pragmatic_notes`, synthetic **Style References** (unified heading across Library and per-chat `StyleProfileTab`: edit text, role, slot, reorder, trim, add/remove with sequential `msg_id` normalization), and `emojis` / `reactions` / `stickers` (`disabled` toggles and hints).
  - Shared Dashboard primitive polish landed alongside `SL4`:
    custom C2 `Checkbox` (`6px` radius, recessed `75%` `--surface-subtle`/`--surface-canvas` well, exact-length `220ms` stroke-draw check) adopted across all checkbox sites, R2 smooth-gliding `RadioGroup` (`210ms` ease-out, zero overshoot), and default `5000ms` `autoDismissMs` on dismissible `tone="ok"` `Banner`s.

## Rejected Alternatives

- **Building a parallel Pacing Preset Library (`pacing_presets` table, pacing extraction/copy-on-apply, and `.envoy-profile.json` combined pacing+style bundles):**
  Rejected because pacing is already 3-tier (`defaults`, `primary_profiles`, `modifiers`, `chat`), local/free/fast to Auto-Fit, and compact (~10 scalars behind 4 sliders where modifiers already act as reusable overlays), whereas operators rarely want to clone/export personal latency habits rather than intentionally setting faster client delays.
  If arbitrary-chat calibration is ever needed for empty tags later, a lightweight custom-source-chat picker inside the existing Pacing Workbench suffices without a separate library subsystem.
- **Splitting the existing per-chat Style Curator into "generalizable voice" and "person-specific lore" sections:**
  Rejected because per-chat curation is intentionally overfitted to one relationship (where slang, inside jokes, and banter cadence are entangled) and continuously auto-refreshed, whereas reusable templates require deliberate person-neutral selection and static operator stability.
- **Splitting `style_profile` into two separate policy fields (`style_mode` + `style_library_slug`):**
  Rejected because quarantining a deleted `style_library_slug` row on a lower scope (for example, chat `123` under `friend: curator` and `defaults: library:general`) would leave `style_mode: library` active and fall through to `defaults`'s `general` slug instead of falling back cleanly to the nearest valid parent (`friend: curator`).
  One atomic `style_profile` leaf field (`curator` | `off` | `library:<slug>`) makes single-row quarantine and nearest-valid-parent inheritance exact by construction.
- **Anonymous scope-attached static style override profiles (living outside the Style Library and deleted on scope reset):**
  Rejected to avoid a third style-profile persistence lifecycle with orphan-cleanup complexity;
  inline **`Clone & Customize`** (backed by `POST /admin/api/style-library/{slug}/clone`) achieves the one-step scoped-edit workflow while keeping every customized profile visible, reusable, and exportable in `style_library_profiles`.
- **Auto-installing missing Telegram sticker packs on the owner's account during `.envoy-style.json` import:**
  Rejected as low ROI and architecturally invasive (would require a new Cadence Protocol MTProto write RPC and silent personal-account mutation during an admin JSON upload);
  probing `GET /media/sticker/{sticker_id}?thumb_only=true` and auto-disabling missing stickers with a warning is safe and zero-protocol-change.
- **Freeform LLM rewriting of extracted excerpts without raw-row anchoring:**
  Rejected because freeform rewriting smooths away authentic owner casing, punctuation, and slang;
  deterministic exact-substring redactions applied onto reconstructed raw rows preserve authentic voice while allowing optional operator free-text polish in the review UI.
- **Retiring per-chat Curator pinning/editing in favor of forced "Snapshot to Library":**
  Deferred because forcing every per-chat tweak or sticker/emoji disable into `style_library_profiles` would clutter the reusable person-neutral library with private contact snapshots, stop 14-day autonomous refreshes for contacts that only needed a minor tweak, and route contact-specific excerpts through the reference-template anti-bleed Block 2 framing;
  keeping per-chat `Pin & Customize` read-only by default gives visual parity with Library's `Clone & Customize` without sacrificing either lifecycle.

## Consequences

- Operators gain 3-tier style control (`curator` | `off` | `library:<slug>`) across `defaults`, `primary_profiles`, `modifiers`, and `chat` with zero breaking changes to existing deployments (`defaults.style_profile` defaults to `"curator"`).
- Per-chat autonomous curation remains untouched and overfitted for personal relationships, while register-oriented tags (`client`, `colleague`) can run immediately on day 1 using de-identified multi-chat extracted or hand-authored library profiles.
- Portable `.envoy-style.json` `v1` bundles enable safe cross-instance sharing and backup with dry-run review and fail-safe cross-account sticker handling, requiring zero `tg-cadence` or Cadence Protocol changes.
