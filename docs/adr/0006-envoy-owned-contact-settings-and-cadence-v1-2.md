---
description: Moves all mutable per-chat settings, tags, identity links, typing patience, and pause latches from tg-cadence into Envoy, adopts Cadence Protocol v1.2 and Owner Control Protocol v1.1, and separates transport visibility fuses from Envoy 3-tier mode.
---

# ADR 0006: Envoy-Owned Contact Settings, 3-Tier Access Mode, and Cadence Protocol `v1.2`

## Status

Accepted (refines the cross-repo contact metadata, write-policy, pause-latch, and token-minting boundaries of [ADR 0002](0002-java25-stack-and-system-topology.md), [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0004](0004-policy-engine-media-pacing-and-missions.md), and [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md); `chat_settings.mode_override` superseded by unified `policy_overrides`, selective `v1.3` `/mcp` overrides, and `/admin/api/**` + Dashboard GUI in [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md)).

## Context

After [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) moved behavioral timing out of `tg-cadence` and retired standalone `tg-cadence` operation, six mutable per-chat policy columns remained in `tg-cadence`'s `contacts` table (`tags_json`, `external_peer_id`, `ignored`, `allow_write`, `autonomy_paused` + `autonomy_paused_reason`, and `typing_patience`).
Keeping those fields inside the transport connector created four structural problems:

1. **Split-brain policy and Dashboard friction:**
   Policy profiles, modifiers, and `chat_overrides` lived in Envoy while contact tags, write flags, and pause state lived in `tg-cadence`, forcing the planned 3-Tier Behavioral Control Dashboard either to stay incomplete or to proxy mutations into `tg-cadence` across two SQLite databases.
2. **The `shadow_draft` vs. `allow_write` contradiction:**
   Envoy degraded `allow_write == false` contacts to `save_shadow_draft`, yet `approve_draft` minted a `/mcp/dialog` token derived from `contact.allow_write` and failed with `[allow_write_disabled]`, forcing operators to enable `allow_write = true` in `tg-cadence` on `shadow_draft` contacts and handing untrusted LLM turns a `"rw"` token anyway.
3. **Orphaned fields and round-trip drift:**
   `tg-cadence` ran zero logic on `external_peer_id` (a Honcho peer ID that cannot belong to a single connector under multi-messenger `v2`), `ignored` duplicated Envoy `mode: ignore` without preventing SQLite ingestion or `read_chat`, and `typing_patience` bounced from `tg-cadence` (`0.85` default) into Envoy (`0.65` default) and straight back on `send_message`.
4. **Over-broad control-plane credentials:**
   Hermes needed a `tg-cadence` `admin` token solely to call `update_contact`, while Envoy lacked `/mcp` tools to configure contacts or unpause escalated chats.

## Decision

### 1. Clean Cross-Repo Boundary (Cadence Protocol `v1.2`)

Per [`docs/cadence-protocol.md`](../cadence-protocol.md) (`v1.2`), `tg-cadence` becomes a pure mechanical transport mirror with immutable/static safety fuses, and Envoy becomes the single authority for per-chat contact settings and pause state:

- **Static transport visibility & global write fuses in `tg-cadence` (never mutable over MCP):**
  - Immutable denylist (`777000`, `42777`, `me.id`, non-allowlisted bots) plus optional `DENYLISTED_CHAT_IDS` (hard non-ingest privacy blocklist invisible to both Envoy and Hermes).
  - Optional `ALLOWED_CHAT_IDS` (when unset/blank, mirror all non-denylisted private chats; when non-empty, `tg-cadence` strictly ingests, indexes, and exposes only those chats, with denylist taking precedence).
  - Optional `READ_ONLY_MODE` (global transport write kill switch rejecting all outbound write RPCs with `[read_only_mode]`).
- **Token mode & client rebrand (`"admin"` → `"control"`):**
  Because `tg-cadence` no longer owns contact administration (`update_contact` is deleted), `tg-cadence` rebrands token mode `"admin"` to `"control"` (`ro < rw < control`).
  Envoy rebrands `TG_CADENCE_ADMIN_TOKEN` (`envoy.tg-cadence.admin-token`) to `TG_CADENCE_CONTROL_TOKEN` (`envoy.tg-cadence.control-token`) and `TgCadenceAdminClient` to `TgCadenceControlClient`, scoped strictly to `mint_dialog_token` and `cancel_outbound_jobs`.
- **Caller-scoped `/mcp/dialog` token minting & tokenless `peer_message` webhooks:**
  `tg-cadence` `/mcp` `mint_dialog_token(chat_id, mode="ro", ttl_sec=None)` accepts explicit `mode: "ro" | "rw"` (defaulting fail-closed to `"ro"`).
  `peer_message` webhooks omit `tags`, `external_peer_id`, `allow_write`, `typing_patience`, `dialog_mcp_url`, and `dialog_mcp_token`.
  Envoy filters `ignore`, `observe_only`, and `autonomy_paused` chats immediately at webhook ingress (before `IncomingBurstSettler`) and mints scoped `/mcp/dialog` tokens via `TgCadenceControlClient` (`mode="ro"` for `shadow_draft` turns, `mode="rw"` for `autonomous` turns and `approve_draft`).
  `shadow_draft` LLM turns therefore execute inside a cryptographically read-only `/mcp/dialog` sandbox, while owner-approved `approve_draft` mints a short-lived `"rw"` token on demand.
- **Mechanical job cancellation & factual `last_human_message_at`:**
  `pause_autonomy` is replaced by mechanical `cancel_outbound_jobs(reason=None)` on `/mcp/dialog` (requiring `mode in {"rw", "control"}`) and `cancel_outbound_jobs(chat_id, reason=None)` on `/mcp` (requiring `mode == "control"`), which drains queued jobs, aborts active jobs, and closes any open viewport hold without persisting policy state in `tg-cadence`.
  `tg-cadence` exposes factual `last_human_message_at` (Unix epoch seconds of latest `origin == 'human'` outgoing message, untouched by read receipts) on `read_chat` and `get_inbox_status`.

### 2. Envoy `chat_settings` Persistence (`Flyway V4`) & `ContactSettingsService`

Envoy adds a dedicated `chat_settings` table in `data/envoy.db` via Flyway migration `V4__chat_settings.sql`:

```sql
CREATE TABLE chat_settings (
    chat_id                 INTEGER PRIMARY KEY,
    tags_json               TEXT    NOT NULL DEFAULT '[]',
    mode_override           TEXT    CHECK (mode_override IS NULL OR mode_override IN ('ignore', 'observe_only', 'shadow_draft', 'autonomous')),
    external_peer_id        TEXT,
    autonomy_paused         INTEGER NOT NULL DEFAULT 0 CHECK (autonomy_paused IN (0, 1)),
    autonomy_paused_reason  TEXT,
    paused_at               TEXT,
    created_at              TEXT    NOT NULL,
    updated_at              TEXT    NOT NULL
);
```

All mutations and lookups flow through a transport-agnostic `ContactSettingsService` (backed by Jdbi `ChatSettingsRepository`) so Envoy's `/mcp` tools and the future Dashboard REST controllers share one service seam.
Chats absent from `chat_settings` resolve with `tags = []`, `mode_override = null`, `external_peer_id = null`, and `autonomy_paused = false`.

### 3. Three-Tier `mode`, `modifiers.shadow`, Opt-In Active `untagged`, & Three-Tier `typing_patience`

- **Three-tier `mode` resolution (`untagged` → `primary_profiles` / `modifiers` → `chat_overrides` → `chat_settings.mode_override`):**
  Envoy retains `PolicyMode.IGNORE` distinct from `tg-cadence`'s `DENYLISTED_CHAT_IDS` so personal accounts can mirror everyday chats for read-only Hermes browsing while keeping Envoy silent and out of Honcho by default.
  `chat_settings.mode_override` (when non-null) applies last atop `config/policies.yaml` `chat_overrides[chat_id]`, matching the future sparse SQLite Dashboard overlay model.
- **`modifiers.shadow` replacing `primary_profiles.shadow`:**
  In `config/policies.yaml`, `shadow` moves from `primary_profiles` (where `friend`/`colleague`/`client` overrode it by priority) to `modifiers.shadow` (`priority: 90`, `mode: shadow_draft`), allowing `["friend", "shadow"]` and `["client", "shadow"]` to keep the primary profile's model, toolpack, and Honcho scopes while restricting execution to `shadow_draft`.
- **Opt-in active `untagged` interlock (`defaults.allow_untagged_active_mode`):**
  Shipped `config/policies.yaml` sets `defaults.allow_untagged_active_mode: false` and keeps `untagged` fail-closed (`mode: ignore`, `honcho_sync: false`, `allowed_honcho_scopes: []`).
  When `defaults.allow_untagged_active_mode` is `false` (default), `PolicyLoader` enforces the existing fail-closed `untagged` check.
  When an operator running a dedicated inbound-leads account explicitly sets `defaults.allow_untagged_active_mode: true`, `untagged` may configure `observe_only`, `shadow_draft`, or `autonomous` provided `model` is non-blank and not `"none"` (and for `shadow_draft`/`autonomous`, `toolpack` is valid and non-`"none"`).
  `PolicyLoader` also rejects literal `"none"` models whenever `mode` is `shadow_draft` or `autonomous`, and `ContactSettingsService.updateContactSettings` rejects setting `mode_override` to `shadow_draft` or `autonomous` when the resulting resolved policy has no runnable model (`model == "none"`).
- **Three-tier `typing_patience`:**
  `config/policies.yaml` adds `defaults.typing_patience` (default `0.65`, finite `[0.0, 1.0]`), overridable in `primary_profiles`, `modifiers`, and `chat_overrides`.
  `TurnPacingClassifier.resolvePatience(level, resolvedPolicy.typingPatience())` resolves `NORMAL` from Envoy's resolved policy rather than a connector field.

### 4. Envoy-Owned Pause Latch & Offline Auto-Unpause Reconciliation

- **Pausing:**
  `StealthEscalationHandler` persists `autonomy_paused = true`, `autonomy_paused_reason`, and `paused_at = now` in `envoy.db` via `ContactSettingsService.pauseChat`, cancels pending Envoy burst-settling/wake timers, invokes `tg-cadence` `cancel_outbound_jobs` (after draining any Soft-Stall `send_message` job), and alerts the owner control plane.
- **Live auto-unpause:**
  `ScheduledWakeService.onHumanTakeover` clears `autonomy_paused` in `envoy.db` when `trigger_reason` is `"outgoing_message"` and preserves the pause on `"read_receipt"`.
- **Offline crash recovery:**
  Whenever Envoy observes `last_human_message_at` on `read_chat` or `get_inbox_status` (during passive Honcho sync, wake pre-check, or `check_contacts_eligibility`) and `autonomy_paused == true` with `last_human_message_at > paused_at`, Envoy clears the pause latch deterministically even if Envoy missed a webhook while offline.

### 5. Owner Control Protocol `v1.1` (`/mcp` Contact Management) & Simulator Decoupling

- **Envoy `/mcp` tools (`12 → 16`):**
  Per [`docs/owner-control-protocol.md`](../owner-control-protocol.md) (`v1.1`), Envoy adds `list_contacts`, `update_contact_settings`, `pause_chat`, and `resume_chat` backed by `ContactSettingsService`.
  Hermes no longer needs a `tg-cadence` control/admin token (keeping only Envoy `/mcp` plus optional `tg-cadence` `/mcp/ro` `mode: "ro"`).
  Admin HTTP REST endpoints (`/admin/contacts`, `/admin/policies`) are deferred to the 3-Tier Behavioral Control Dashboard milestone so REST auth and provenance DTOs are designed holistically.
- **Offline pacing simulator (`MessagesDbTraceReader` & `PacingSimulatorCli`):**
  Stops querying retired columns (`tags_json`, `ignored`, `allow_write`) from `messages.db`, accepts optional `--envoy-db <path>` to read `chat_settings` from `envoy.db`, and keeps `--tag <profile>` as a direct override for simulating against a raw `messages.db`.

## Rejected Alternatives

- **Keeping mutable `allow_write` / `tags` / `autonomy_paused` in `tg-cadence` and proxying via Envoy's Dashboard:**
  Rejected because it preserves dual-SQLite split-brain state, breaks `shadow_draft` + `approve_draft` isolation, and forces every future Cadence Protocol `v2` connector to implement contact-policy CRUD.
- **Static `WRITE_ALLOWLIST_CHAT_IDS` in `tg-cadence`:**
  Rejected as awkward and overly granular when fail-closed and redundant when fail-open;
  replaced by pure transport visibility (`DENYLISTED_CHAT_IDS` + optional `ALLOWED_CHAT_IDS`) plus global `READ_ONLY_MODE`.
- **Merging Envoy `mode: ignore` into `tg-cadence` `DENYLISTED_CHAT_IDS`:**
  Rejected because personal accounts need everyday un-automated chats mirrored in `tg-cadence` for read-only Hermes queries/digests while keeping `DENYLISTED_CHAT_IDS` an immutable non-ingest privacy vault.
- **Mandatory orthogonal `access_mode` column removing `mode` from `policies.yaml` profiles:**
  Rejected in favor of 3-tier `mode` (`untagged` → profile/modifier → `chat_settings.mode_override`), which keeps one-step tag onboarding and matches Envoy's 3-tier Dashboard overlay natively.
- **Shipping standalone `/admin/contacts` REST endpoints ahead of the Dashboard:**
  Rejected to avoid premature REST auth and provenance DTO churn before `CompositePolicyCatalogProvider` and the Dashboard UI are designed.
- **Retaining `dialog_mcp_token` inside `peer_message` webhooks:**
  Rejected because `autonomous` turns would still require an extra `"ro" → "rw"` upgrade RPC, whereas tokenless webhooks avoid minting credentials for ignored/paused chats and unify Envoy onto a single `mint_dialog_token` lifecycle.

## Consequences

`tg-cadence` shrinks to a pure mechanical MTProto mirror and motor executor with static visibility/write fuses, Envoy owns all per-chat access, tags, Honcho identity links, `typing_patience`, and pause latches in one SQLite store, `shadow_draft` turns gain cryptographic `"ro"` isolation without breaking `approve_draft`, Hermes drops privileged `tg-cadence` credentials, and the upcoming 3-Tier Behavioral Control Dashboard and Cadence Protocol `v2` multi-messenger work sit directly atop `ContactSettingsService`.
