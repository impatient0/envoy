---
description: Defines the sparse leaf-path SQLite policy_overrides overlay (CompositePolicyCatalogProvider), unified per-chat mode authority, raw_wake_at pending-wake re-clamping, Owner Control Protocol v1.3 selective /mcp overrides, authenticated Admin REST API, and React + TypeScript + Vite Dashboard GUI architecture.
---

# ADR 0007: Sparse SQLite `policy_overrides`, Unified Per-Chat Mode, Admin REST API, and 3-Tier Dashboard GUI

## Status

Accepted (extends [ADR 0004](0004-policy-engine-media-pacing-and-missions.md), refines [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) wake clamping, supersedes the `chat_settings.mode_override` column and 3-argument `PolicyResolver.resolve` seam of [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md), and is extended by `/admin/api/pacing/**` and the 3-Tier Dashboard Pacing Workbench in [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md)).

## Context

After [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md) moved mutable per-chat contact settings and pause latches into Envoy, all behavioral policy tuning still required editing `config/policies.yaml` on disk (which is mounted read-only as `/app/config:ro` in production per [`docs/deployment.md`](../deployment.md)).
Operators needed three capabilities without breaking GitOps baseline inheritance:

1. **Sparse runtime policy overrides:**
   Tune global `defaults`, existing `primary_profiles`, existing `modifiers`, and per-`chat_id` policies in `data/envoy.db` while keeping `config/policies.yaml` as the immutable stock/GitOps baseline so untouched fields inherit upstream tuning updates and *"Reset to default"* has a clean baseline.
2. **Low-blast-radius conversational `/mcp` control:**
   Allow Hermes (Owner Control Protocol) to view and adjust per-chat `availability_windows`, `allow_emergency_quiet_hours_bypass`, and `instructions` without granting LLM-driven `/mcp` writes access to security- or spend-sensitive fields (`toolpack`, `allowed_honcho_scopes`, `model`, `media_rules`, `allow_untagged_active_mode`).
3. **Authenticated Admin REST API & 3-Tier Dashboard GUI:**
   Provide a full-capability operator REST API and browser SPA sitting directly atop `ContactSettingsService` and `CompositePolicyCatalogProvider`, with strong privilege separation from `ENVOY_MCP_TOKEN` so future live-state views (pending drafts, wakes, missions, telemetry) share one hardened admin boundary.

## Decision

### 1. Sparse Leaf-Path EAV `policy_overrides` Schema (`Flyway V6`) & Unified Per-Chat `mode`

Envoy adds `policy_overrides`, migrates and removes `chat_settings.mode_override`, and adds `scheduled_wakes.raw_wake_at` in Flyway migration `V6__policy_overrides.sql`:

```sql
CREATE TABLE policy_overrides (
    scope_type  TEXT NOT NULL CHECK (scope_type IN ('defaults', 'primary_profile', 'modifier', 'chat')),
    scope_key   TEXT NOT NULL,
    field_path  TEXT NOT NULL,
    value_json  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    updated_by  TEXT NOT NULL,
    PRIMARY KEY (scope_type, scope_key, field_path)
);

CREATE INDEX idx_policy_overrides_scope ON policy_overrides (scope_type, scope_key);
```

- **Canonical leaf paths only:**
  `scope_key` is `'global'` for `defaults`, the YAML profile name for `primary_profile`, the YAML modifier name for `modifier`, or the positive integer `chat_id` string for `chat`.
  `field_path` MUST be a canonical leaf path in the `policies.yaml` snake_case schema (for example, `focus.half_life`, `pickup_curve.availability_windows`, `media_rules.video.max_duration_sec`, `instructions`, `mode`), never an intermediate container object (`focus`, `pickup_curve`, `media_rules`).
  Arrays (`availability_windows`, `instructions`, `allowed_honcho_scopes`, `cold_start_voice_notes`, `allowed_extensions`, `allowed_mime_types`) are stored as atomic JSON array leaf values.
  A schema allowlist per `scope_type` validates every `field_path` at write time.
- **Overlay-only structural boundary:**
  SQLite overlays existing YAML-defined `defaults`, `primary_profiles`, and `modifiers` plus arbitrary positive `chat_id`s (merging field-by-field atop any YAML `chat_overrides[chat_id]`).
  Creating or deleting `toolpacks`, new `primary_profiles`, or new `modifiers` remains in `config/policies.yaml`.
  Within a tier, overriding an array leaf replaces that tier's YAML value (for example, overriding `friend.instructions` replaces YAML's `friend.instructions`), while `PolicyResolver` continues composing `instructions` additively across tiers (`primary -> modifiers -> chat`).
- **Unified per-chat `mode` authority (superseding `chat_settings.mode_override` in [ADR 0006 §2–§3](0006-envoy-owned-contact-settings-and-cadence-v1-2.md)):**
  `chat_settings` owns strictly contact identity/classification and live operational state (`tags_json`, `external_peer_id`, `autonomy_paused`, `autonomy_paused_reason`, `paused_at`).
  `policy_overrides` owns 100% of sparse policy field overrides across all tiers, including per-chat `mode` (`scope_type = 'chat'`, `field_path = 'mode'`).
  Because `chat_settings.mode_override` carried a column `CHECK` constraint in `V4__chat_settings.sql`, `V6` migrates any non-null `mode_override` rows into `policy_overrides` (`updated_by = 'migration'`) and rebuilds `chat_settings` without `mode_override`.
  `PolicyResolver.resolve(chatId, contactTags)` resolves all fields uniformly from `PolicyCatalog` without a special-case `modeOverride` parameter (keeping a deprecated 3-arg overload only if needed for internal compatibility, or updating all callers cleanly).
  Updating `tags` and `mode_override` together validates the combined `(nextTags, nextModeOverride)` against `PolicyResolver` and commits both `chat_settings` and `policy_overrides` inside one SQLite transaction.
  Offline `--envoy-db` readers (`MessagesDbTraceReader` and `ReplayMessagesDbReader`) compose `policies.yaml` with `envoy.db` `policy_overrides` so offline pacing simulations and replay evaluations automatically reflect runtime overrides.

### 2. `CompositePolicyCatalogProvider`, Provenance, & Single-Field Drift Quarantine

`PolicyConfiguration` wires `CompositePolicyCatalogProvider` (wrapping `ReloadingPolicyCatalogProvider` + `PolicyOverrideRepository`) as the active `PolicyCatalogProvider` bean so every runtime consumer (`PolicyResolver`, `ToolpackShaper`, `FocusPacingEngine`, `MacroAvailabilityPlanner`, `LlmUrgencyClassifier`, `TurnPacingClassifier`, `IncomingBurstSettler`, and `reload_policies`) observes live overrides through the lock-free `AtomicReference<PolicyCatalog>` snapshot:

- **Tree-level composition & single-place validation:**
  `CompositePolicyCatalogProvider` reconstructs nested JSON trees from `policy_overrides` leaf rows, deep-merges them onto the parsed `policies.yaml` baseline tree, and validates the merged document via `PolicyLoader` so all cross-field invariants (`explicitAvailabilityWindows` inheritance, `validateUntaggedFailClosed`, `min_delay <= max_delay`, `toolpack` references, `DANGEROUS_EXTENSIONS`, non-`"none"` active models) execute in one place.
  Every override write validates the candidate merged catalog **before** committing its SQLite transaction and immediately refreshes the live snapshot upon commit.
- **Granular single-field quarantine on upstream YAML drift:**
  If an upstream `config/policies.yaml` reload or cold boot invalidates a previously persisted override row (for example, referencing a removed toolpack or violating a new bound), `CompositePolicyCatalogProvider` isolates and skips only the offending `(scope_type, scope_key, field_path)` row(s), logs an `ERROR`, keeps Envoy bootable with all remaining valid overrides intact, and records active quarantine warnings for inspection in the Admin API.
- **Field-level provenance & effective YAML export:**
  `PolicyOverrideService` / `CompositePolicyCatalogProvider` exposes both:
  1. Per-scope and resolved per-chat provenance (value, stock/baseline value, source tier `default | profile | modifier | yaml_chat_override | sqlite_override`, `overridden` flag, `updated_at`, and `updated_by`), and
  2. Effective YAML export serializing the merged catalog back to valid `policies.yaml` syntax.
- **Hot-reload preservation:**
  Calling `reload()` (or `config/policies.yaml` `mtime` change) reloads the YAML baseline and atomically recomposes it with SQLite `policy_overrides` without discarding runtime overrides.

### 3. Pending Wake Re-Clamping via `scheduled_wakes.raw_wake_at`

Flyway `V6` adds `raw_wake_at TEXT` to `scheduled_wakes` (backfilling existing rows from `wake_at`) while retaining the indexed `wake_at` column (`idx_scheduled_wakes_due`) for 5-second `findDuePending(now)` polling:

- `raw_wake_at` stores the immutable unclamped pickup/stagger instant (`now + pickupDelay` or `now + staggerDelay`, updated only on burst coalescing or urgency acceleration).
- `wake_at` stores the materialized effective clamped instant.
- Whenever `availability_windows`, `allow_emergency_quiet_hours_bypass`, `availability_jitter`, or a chat's `tags` change (or on `reload_policies`), `ScheduledWakeService.reclampPendingWakes(chatId)` (or `reclampAllPendingWakes()` for non-chat overrides) recomputes `wake_at` for each pending wake without mutating `raw_wake_at`:
  ```text
  baseInstant = raw_wake_at.isAfter(now) ? raw_wake_at : now
  effectiveWakeAt = (urgency == EMERGENCY && policy.allowEmergencyQuietHoursBypass())
      ? baseInstant
      : availabilityPlanner.clampToAvailability(policy, chatId, baseInstant)
  ```
  It persists the updated `wake_at` and calls `scheduleWakeupIfSoon(effectiveWakeAt, now)` so newly opened windows fire immediately via the fast-path timer, newly tightened windows push forward cleanly, and reverting a tightening snaps back to the exact original `raw_wake_at`.
- `ScheduledWakeService.pollDueWakes()` additionally checks current availability before dispatching non-emergency-bypass wakes so direct `policies.yaml` `mtime` edits tightening quiet hours re-clamp instead of firing during quiet hours.

### 4. Selective `/mcp` Policy Overrides & Owner Control Protocol `v1.3`

Per [`docs/owner-control-protocol.md`](../owner-control-protocol.md) (`v1.2 -> v1.3`), Envoy keeps its `/mcp` tool count flat at **16 tools** while exposing a bounded, low-blast-radius conversational subset of per-chat overrides:

- **Enriched `ContactSummary` (returned by `list_contacts`, `update_contact_settings`, `pause_chat`, `resume_chat`):**
  Adds resolved `availability_windows` (`List<String>`), resolved `allow_emergency_quiet_hours_bypass` (`boolean`), optional `instructions_override` (`List<String>`, chat-level override only, omitted when unset), and optional `overridden_fields` (`List<String>`, MCP-visible overridden paths on that chat, omitted when empty).
  `mode_override` continues to report the chat's active `mode` override transparently.
- **Extended `update_contact_settings` (6 -> 10 args, non-breaking):**
  Retains `chat_id`, `tags`, `mode_override`, `clear_mode_override`, `external_peer_id`, `clear_external_peer_id`, and adds:
  - `availability_windows` (`array[string] | null`, opt — `"HH:MM-HH:MM"` entries),
  - `allow_emergency_quiet_hours_bypass` (`boolean | null`, opt),
  - `instructions` (`array[string] | null`, opt — replaces chat-level SQLite override),
  - `clear_policy_fields` (`array[string] | null`, opt — enum values strictly in `["availability_windows", "allow_emergency_quiet_hours_bypass", "instructions"]`, mutually exclusive with setting the same field in the same call).
- **Physical blast-radius isolation:**
  `/mcp` writes (`updated_by = "mcp"`) are strictly allowlisted to `mode`, `pickup_curve.availability_windows`, `pickup_curve.allow_emergency_quiet_hours_bypass`, and `instructions` on `scope_type = 'chat'`.
  Security- and spend-sensitive fields (`toolpack`, `allowed_honcho_scopes`, `model`, `media_rules`, `allow_untagged_active_mode`) are never writable or clearable over `/mcp`.

### 5. Authenticated Admin REST API (`/admin/api/**`) & Security Model

Envoy exposes a dedicated operator REST API under `/admin/api/**` backed directly by `ContactSettingsService`, `ContactControlService`, `PolicyOverrideService`, `CompositePolicyCatalogProvider`, and `EnvoyStatusService`:

- **Separate fail-closed `ENVOY_ADMIN_TOKEN` (`envoy.admin.token`):**
  Strictly independent of `ENVOY_MCP_TOKEN` so Hermes's LLM process never gains admin privileges over `toolpack`, `allowed_honcho_scopes`, `model`, `media_rules`, or future live-state admin endpoints.
  When `ENVOY_ADMIN_TOKEN` is blank, `EnvoyAdminAuthFilter` fails closed with HTTP `503 Service Unavailable` on all `/admin/api/**` routes.
- **Dual auth (stateless `HttpOnly; SameSite=Strict` HMAC-signed cookie + Bearer header):**
  - `POST /admin/api/auth/login` verifies `token` against `ENVOY_ADMIN_TOKEN` in constant time (protected by an in-memory per-IP sliding-window rate limiter returning `429` after 5 failed attempts/minute) and sets an `HttpOnly; SameSite=Strict; Path=/admin/api` cookie (`envoy_admin_session`) containing an HMAC-SHA256-signed expiry + token ID keyed from `ENVOY_ADMIN_TOKEN` (default TTL `24h`), surviving container restarts and invalidating globally on token rotation.
  - `POST /admin/api/auth/logout` clears the cookie and adds its token ID to an in-memory revocation set until expiry;
    `GET /admin/api/auth/session` reports authentication status without issuing a `401` challenge.
  - `envoy.admin.cookie-secure` defaults to `auto` (sets `Secure` when `request.isSecure()` or `X-Forwarded-Proto: https`, supporting both HTTPS reverse proxies and plain-HTTP SSH tunnels / Tailscale IPs).
  - Non-browser clients may authenticate directly with `Authorization: Bearer <ENVOY_ADMIN_TOKEN>`.
- **CSRF & response hardening:**
  Cookie-authenticated mutating requests (`POST`/`PUT`/`PATCH`/`DELETE`, excluding login) require the custom header `X-Envoy-Admin-Request: 1` (Envoy enables no permissive cross-origin CORS).
  Admin responses emit `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, strict `Content-Security-Policy` on `/admin/**`, and `Cache-Control: no-store` on `/admin/api/**`.
- **Core Stage 2a REST endpoints:**
  - `/admin/api/auth/{login,logout,session}`
  - `/admin/api/status` (operational snapshot + active override/quarantine counts)
  - `/admin/api/contacts` (`GET` list with filters + `include_unconfigured`), `/admin/api/contacts/{chatId}` (`GET` detail + resolved policy provenance, `PATCH` settings/tags/external_peer_id/mode), `/admin/api/contacts/{chatId}/{pause,resume}` (`POST`)
  - `/admin/api/policies` (`GET` full baseline + overrides + provenance + quarantine warnings), `/admin/api/policies/{scopeType}/{scopeKey}` (`PATCH` atomic leaf updates, `DELETE` reset scope), `/admin/api/policies/{scopeType}/{scopeKey}/fields/{fieldPath}` (`DELETE` reset single leaf), `/admin/api/policies/reload` (`POST`), `/admin/api/policies/export` (`GET` effective `application/yaml`)

### 6. Dashboard Web GUI Architecture (`React + TypeScript + Vite`) & Optional Serving

- **Single-image embedded SPA (`frontend/`):**
  The 3-Tier Behavioral Control Dashboard is built with **React + TypeScript + Vite** under `frontend/` and compiled in a `node:22-alpine` multi-stage build step in `Dockerfile`, copying the static bundle into Spring Boot's `/admin` static resources (`static/admin/`).
  Maven backend tests (`./mvnw test`) remain pure Java without invoking Node;
  frontend build and tests run independently via `npm --prefix frontend run build && npm --prefix frontend test`.
- **Runtime UI toggle (`ENVOY_ADMIN_UI_ENABLED`, default `true`):**
  Setting `ENVOY_ADMIN_UI_ENABLED=false` (`envoy.admin.ui-enabled: false`) disables serving `/admin` SPA routes (`404`) while keeping `/admin/api/**` available whenever `ENVOY_ADMIN_TOKEN` is configured, avoiding a duplicated headless container image/tag matrix.
- **Stage 3 Pacing Curve Fitting Workbench ([ADR 0008](0008-pacing-workbench-and-three-tier-focus.md)):**
  Interactive 3-tier pacing simulation, session-cleaned `/mcp/ro` `get_pacing_history` ingestion, human-concept macro sliders, preview-only Auto-Fit (`/admin/api/pacing/**`), and zero-dependency SVG visualizations are specified in [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md).

### 7. Read-Only Last-Assembled 4-Block Prompt Inspector per Contact

To let operators inspect the exact 4-block prompt Envoy sent to the LLM for a contact without triggering live prompt assembly, MCP reads, or LLM calls from the Dashboard:

- **Bounded in-memory snapshot store (`LastPromptSnapshotStore`):**
  Retains at most one snapshot per `chat_id` in a thread-safe bounded LRU map (default max `200` most recently active chats), cleared on container restart and never persisted to `data/envoy.db` (preserving [ADR 0002](0002-java25-stack-and-system-topology.md)'s zero-mirror-tables invariant).
  Snapshots survive `CacheSession` idle eviction so operators can still inspect a contact's latest completed turn after the session cools down.
- **Final-round capture & binary media stripping:**
  `DialogTurnRunner.executeTurnLoop` records a snapshot for the final LLM round of each completed turn (whose append-only Block 3 already includes prior tool-call/result rounds from that turn), storing Block 1 (shared reference), Block 2, sanitized Block 3 messages, Block 4 volatile suffix, exposed tool names, model/cache/reasoning metadata, `tool_rounds`, `terminal_action`, and aggregate `LlmUsage`.
  Binary `ImagePart` and `AudioPart` payloads in Block 3 are replaced at capture time with lightweight metadata placeholders (MIME type and approximate byte size) so raw base64 never resides in the snapshot store or crosses `/admin/api/**`.
- **Read-only Admin API (`GET /admin/api/contacts/{chatId}/prompt`):**
  Guarded by `EnvoyAdminAuthFilter` (`ENVOY_ADMIN_TOKEN`), returning `{ "available": false, "chat_id": ... }` (`200 OK`) when no turn has run for that contact since startup, or `{ "available": true, "snapshot": { ... } }` with per-block estimated token counts and cacheability metadata.
- **Contact Detail page-level tabs & uniform 4-block masking:**
  `ContactDetailPage` adopts a page-level underline tab bar (`UnderlineTabs`: `Policy & Identity` | `Prompt Inspector` | `Pacing Workbench`, extended across Global Defaults and Primary Profiles in [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md)) visually distinct from `PolicyScopeEditor`'s inner `SegmentedTabs`.
  All four blocks render uniformly at full height (no internal scrollbars) without collapsing a single block asymmetrically;
  Block 3's raw chat messages are masked inline behind a click-to-reveal placeholder (`Recent chat excerpt — click to reveal`) to prevent accidental shoulder-surfing while keeping layout height and visual rhythm consistent.
- **Turn-time origin-trace provenance & hover-to-highlight bubbles:**
  `LastPromptSnapshot` captures parallel provenance metadata frozen at session wake / turn capture time (zero changes to LLM wire bytes):
  deduplicated `sources` (`source_id`, `label`, `kind`), resolved `field_origins` for header policy pills (`model`, `mode`, `cache_ttl`, `reasoning_effort`, `toolpack`), and contiguous `spans` for Blocks 1 and 2 (attributing classpath rules, `config/owner-profile.md`, `chat_settings`, `tg-cadence` `StyleProfile` vs. fallback `cold_start_voice_notes`, Honcho Tier 2 memory, `directives`, and per-tier YAML vs. SQLite `policy_overrides` lines in `## Policy & Chat Instructions`).
  In `PromptInspectorTab`, each unique `source_id` receives a dedicated color (with no separate legend chrome);
  hovering or clicking any header pill or prompt line highlights **every matching pill and span across all blocks** using zero-reflow floating top-edge rider labels (`Option A`), with a `Hover only` / `Always show` toggle.

## Rejected Alternatives

- **Scoped JSON-patch blob rows `(scope_type, scope_key, patch_json)`:**
  Rejected in favor of canonical leaf-path EAV rows because EAV provides native per-field `updated_at`/`updated_by` audit trails, granular single-field quarantine on upstream YAML drift, single-row `DELETE` resets without empty-parent pruning, and physical SQL-level isolation of `/mcp`-writable leaf paths from Dashboard-only fields.
- **Keeping `chat_settings.mode_override` alongside `policy_overrides`:**
  Rejected because splitting one policy field (`mode`) into `chat_settings` while storing all other per-chat overrides in `policy_overrides` creates dual-authority drift and special-case resolution logic across `PolicyResolver`, Admin provenance DTOs, and offline `--envoy-db` tools.
- **Dropping `scheduled_wakes.wake_at` to compute clamping dynamically on every poll tick:**
  Rejected because `ScheduledWakePoller` relies on `idx_scheduled_wakes_due (status, wake_at)` for 5-second due-wake scans and logs/dashboards need an inspectable materialized `wake_at`;
  pairing immutable `raw_wake_at` with materialized `wake_at` gives exact bi-directional re-clamping without polling overhead.
- **Adding dedicated `get_chat_policy` and `update_chat_policy_overrides` MCP tools (`16 -> 18` tools):**
  Rejected for `v1.3` to avoid growing Hermes's multi-server tool footprint when `list_contacts` already carries per-chat summaries and `update_contact_settings` already writes across `chat_settings` and `policy_overrides` transactionally;
  using `clear_policy_fields: array[enum]` keeps `update_contact_settings` compact at 10 arguments.
- **Reusing `ENVOY_MCP_TOKEN` for `/admin/api/**` or storing raw admin tokens in browser `sessionStorage`:**
  Rejected because sharing `ENVOY_MCP_TOKEN` would allow Hermes's LLM process to bypass the `/mcp` low-blast-radius boundary, and `HttpOnly; SameSite=Strict` signed cookies protect the high-blast-radius admin token from browser JS/XSS exposure.
- **Zero-Node vanilla JS SPA or separate `-headless` GHCR container image:**
  Rejected because TypeScript + Vite provides stronger maintainability for complex 3-tier forms and the future Stage 3 pacing curve workbench, while `ENVOY_ADMIN_UI_ENABLED=false` makes the GUI optional without doubling the GHCR image matrix.
- **Full-file raw Effective YAML round-trip editing in the Dashboard GUI:**
  Rejected in favor of a read-only Effective YAML preview and download modal (`GET /admin/api/policies/export`) because `config/policies.yaml` owns non-overridable structural definitions (`toolpacks`, creating/deleting profiles and modifiers) while `policy_overrides` stores sparse leaf rows with per-field `updated_by` provenance (`mcp` vs. `admin`) and quarantine state.
- **Persisting 4-block prompt snapshots in SQLite `envoy.db` or storing redundant per-round copies:**
  Rejected because persisting rendered Block 3 chat transcripts in `envoy.db` violates [ADR 0002](0002-java25-stack-and-system-topology.md)'s no-mirror-tables boundary and adds PII retention overhead, while capturing only the final append-only round per turn in a bounded in-memory LRU (`max = 200` chats, base64 stripped) already captures all tool calls/results from earlier rounds with bounded heap overhead.

## Consequences

Envoy gains a clean, GitOps-preserving 3-tier override engine (`config/policies.yaml` baseline + sparse leaf-path `policy_overrides` in `envoy.db`), unified per-chat `mode` resolution, exact pending-wake re-clamping on availability edits, non-breaking Owner Control Protocol `v1.3` conversational overrides at zero added tool count, and a hardened `/admin/api/**` + embedded React/TypeScript Dashboard foundation ready for future live-state and pacing-workbench views.
