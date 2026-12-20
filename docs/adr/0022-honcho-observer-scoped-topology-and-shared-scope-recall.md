---
description: Deduplicates Honcho 3-peer session observation flags, retires per-chat scope.tg_dm_<chat_id> to eliminate scope_backfill Dream storms, adds Flyway V15 durable peer-config convergence, wires owner-in-chat and shared-scope passive/active recall, and enforces contact != owner isolation.
---

# ADR 0022: Honcho Observer-Scoped Topology, Durable `V15` Convergence, and Shared-Scope Recall

## Status

Accepted (amends [ADR 0003 §1, §3–5](0003-memory-prompt-caching-and-honcho-isolation.md) for Honcho `v3.6.2` observer topology, session convergence, passive Block 2 memory loading, and `recall_memory` routing).

## Context

Live production telemetry against Honcho `v3.6.2` revealed three cost and correctness defects in [ADR 0003 §4](0003-memory-prompt-caching-and-honcho-isolation.md#4-honcho-3-peer-session-topology--scope-firewall):
1. **7x per-chat Dream vault multiplication:**
   Each synced `tg_dm_<chat_id>` session registered `owner_peer` (`observe_me = true, observe_others = true`), `envoy_peer` (`observe_me = false, observe_others = true`), `contact_peer` (`observe_me = true, observe_others = false`), and a synthetic per-chat `scope.tg_dm_<chat_id>` observer (`observe_me = false, observe_others = true`).
   Envoy never queried `owner_peer` or `envoy_peer` as observers (zero read calls), `(scope.tg_dm_<chat_id> -> contact_peer)` duplicated `(contact_peer -> contact_peer)`, and `observe_only` chats still paid full multi-vault Dream overhead.
2. **Restart-induced `scope_backfill` `OMNI` Dream storms:**
   `PassiveHonchoSyncService` cached ensured sessions only in JVM memory (`ensuredChatSessions`) and invoked both `POST /sessions` with `scopes = [sessionId]` and `POST /scopes/{sessionId}/sessions` on every restart after the first new message in a chat.
   In Honcho `v3.6.2`, attaching a scope to a session that already contains messages unconditionally enqueues `scope_backfill`, triggering gate-bypassing `OMNI` Dreams.
3. **Unread isolated owner memory & misaligned shared-scope queries:**
   `HonchoContactMemoryProvider` always passed `target = null` on `/peers/{contact_peer}/*`, meaning Envoy never read isolated per-chat owner facts (`(contact_peer -> owner_peer)`), while passing `scope = ["tg_dm_<chat_id>", ...allowed_honcho_scopes]` on `contact_peer` searched for `contact_peer` inside shared scopes such as `personal_shareable` or `work` rather than owner-authored shared context (`(scope.<allowed> -> owner_peer)`).
   In addition, `HonchoMessageMapper` did not guard against `contact_peer == owner_peer`, creating a self-alias isolation hazard whenever an owner Telegram account is aliased to `owner_peer`.

## Decision

### 1. Deduplicated 3-Peer Observer-Scoped Topology (Zero Per-Chat Scopes)

Envoy retires per-chat `scope.tg_dm_<chat_id>` creation and enrollment completely for 1-on-1 DMs (`POST /sessions` passes `scopes = null`; Envoy never invokes `getOrCreateScope` or `addScopeSessions` for `tg_dm_<chat_id>`) and sets `session_peers` flags per chat as follows:
- **`contact_peer` (`observe_me = true`, `observe_others = (mode == autonomous || mode == shadow_draft)`):**
  Maintains the single canonical `(contact_peer -> contact_peer)` self-vault shared directly by both Envoy and the owner control plane (Hermes) with zero duplicate derivation.
  On active (`autonomous` or `shadow_draft`) chats only, `observe_others = true` maintains the chat-isolated directional vault `(contact_peer -> owner_peer)` capturing what the owner shared in this specific DM without ever reading `(owner_peer -> owner_peer)`.
  On `observe_only` chats, `observe_others = false` avoids unused per-chat owner Dreaming while preserving full Hermes mirroring of both self-vaults.
- **`owner_peer` (`observe_me = true`, `observe_others = false`):**
  Continues feeding the single workspace-wide `(owner_peer -> owner_peer)` self-vault read by Hermes from `origin == 'human'` messages, without generating unread `(owner_peer -> contact_peer)` duplicates.
- **`envoy_peer` (`observe_me = false`, `observe_others = false`):**
  Retains `envoy_peer` as a non-observed author label for `origin == 'daemon'` replies so proxy output never poisons `(owner_peer -> owner_peer)` and never spawns unread `(envoy_peer -> *)` Dream collections, while keeping daemon messages in raw session transcripts for context and search.

### 2. Fail-Closed Self-Alias Isolation Invariant

Both `HonchoMessageMapper` and `HonchoContactMemoryProvider` enforce strict 3-way peer distinctness (`contact_peer != owner_peer`, `envoy_peer != owner_peer`, and `envoy_peer != contact_peer`):
- `HonchoMessageMapper` rejects any attempt to map or configure a session where `contact_peer` equals `owner_peer`.
- `HonchoContactMemoryProvider` fails closed (returning `Optional.empty()` on `loadOnWake` and a disabled/rejected message on `recallMemory` without making Honcho HTTP calls) if `contact_peer` resolves to `owner_peer`, preventing any Envoy turn from reading `(owner_peer -> owner_peer)`.

### 3. Durable `V15` Session-Peer Convergence & 404 Self-Heal

Flyway `V15__honcho_peer_config_fingerprint.sql` adds a nullable `peer_config_fingerprint TEXT` column to `honcho_watermarks` storing the deterministic canonical fingerprint of `(workspaceId, sessionId, contactPeerId, contactObserveOthers, ownerPeerId, envoyPeerId)`.
`PassiveHonchoSyncService`:
- Updates all three peers (`contact_peer`, `owner_peer`, `envoy_peer`) via `PUT /sessions/{sessionId}/peers/{peerId}/config` whenever a chat's stored fingerprint is `NULL` (first boot after upgrade) or differs from the resolved target (for example, `observe_only` ↔ `autonomous`/`shadow_draft` mode flips or `external_peer_id` changes), then persists the new fingerprint.
- Sweeps local `watermarkRepository.findAll()` on sync ticks so quiet existing sessions converge immediately on startup and mode transitions converge without waiting for a new Telegram message, while steady-state ticks and subsequent restarts emit zero session/peer bootstrap HTTP calls for already-converged chats.
- Self-heals once if `addMessages` returns HTTP `404` (for example, if Honcho storage was recreated independently of `envoy.db`) by clearing the stale fingerprint, re-bootstrapping the session and all three peer configs without scopes, and retrying `addMessages` once.
- Legacy `scope.tg_dm_*` memberships created prior to this change are detached/removed via a one-time operator cleanup during deployment rather than carrying permanent destructive `DELETE /scopes/...` logic in Envoy's runtime.

### 4. Passive Block 2 Injection & `subject`-Routed Active `recall_memory`

- **`HonchoClient` target-card support:**
  `HonchoClient.getPeerCard(workspaceId, peerId, targetPeerId)` supports optional `?target=<targetPeerId>` query parameters on `GET /v3/workspaces/{ws}/peers/{peerId}/card` (omitting `target` when `null`).
- **Decoupled `HonchoScopeFirewall`:**
  Retires per-chat `tg_dm_<chat_id>` scope wrapping while keeping `allowed_honcho_scopes` (`config/policies.yaml`, `PolicyOverrideSchema`, Dashboard UI) intact:
  `HonchoScopeFirewall` resolves the chat-local `sessionId` (`"tg_dm_" + chatId`) separately from the validated list of owner-authorized shared scopes (`allowedSharedScopes(policy)`, e.g. `["personal_shareable"]` or `["work"]`).
- **Passive Tier 2 wake-up (`loadOnWake` → Block 2):**
  On active (`autonomous` / `shadow_draft`) chats with `honcho_sync = true`, `HonchoContactMemoryProvider.loadOnWake` loads:
  1. Contact self card: `GET /peers/{contact}/card` (`target = null`).
  2. Contact chat-scoped working representation:
     `POST /peers/{contact}/representation` (`session_id = "tg_dm_<chat_id>"`, `scope = null`, `target = null`).
  3. Owner-in-chat card: `GET /peers/{contact}/card?target={owner}` (`(contact -> owner)` only; no second `/representation` call on wake to keep Block 2 lean).
  4. Passive shared-scope owner representation (only when `allowedSharedScopes(policy)` is non-empty):
     `POST /peers/{owner}/representation` (`session_id = null`, `scope = allowedSharedScopes`, `target = null`, failing closed on `404` or empty response and never falling back to unscoped `owner_peer`).
     `PromptAssembler` renders contact memory under `## About <contactSubject> (Contact Memory Snapshot)`, owner-in-chat card under a distinct [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md)-safe `### What <contactSubject> Knows About the Owner (From This Chat)` subsection, and non-blank shared-scope context under `### Shared Owner Context`.
- **Active Tier 3 recall (`recall_memory(question, subject?)`):**
  `src/main/resources/tools/dialog-tools.yaml` adds an optional `subject` enum (`contact` | `owner` | `shared`, placed after required `question` per [ADR 0003 §1](0003-memory-prompt-caching-and-honcho-isolation.md#1-four-block-session-pinned-prompt-layout--prefix-caching)):
  - `contact` (default when omitted):
    `POST /peers/{contact}/chat` with `session_id = "tg_dm_<chat_id>"`, `scope = null`, `target = null`.
  - `owner`:
    `POST /peers/{contact}/chat` with `session_id = "tg_dm_<chat_id>"`, `scope = null`, `target = owner_peer`.
  - `shared`:
    strictly requires non-empty `allowedSharedScopes(policy)` (failing closed without an HTTP call when empty) and calls `POST /peers/{owner}/chat` with `session_id = null`, `scope = allowedSharedScopes`, `target = null` (never unscoped).

## Rejected Alternatives

- **Retaining per-chat `scope.tg_dm_<chat_id>` only on active chats with one-time attachment:**
  Rejected because it still duplicates `(contact -> contact)` into `(scope.tg_dm_<id> -> contact)`, lacks `/card` support, and re-triggers `scope_backfill` `OMNI` Dream storms whenever an `observe_only` chat with existing history is promoted to `shadow_draft` or `autonomous`.
- **Adding a separate `policies.yaml` boolean for `contact.observe_others`:**
  Rejected because `OBSERVE_ONLY` never runs LLM turns;
  deriving `observe_others` directly from `policy.mode()` (`AUTONOMOUS` | `SHADOW_DRAFT`) avoids governed policy-schema churn and prevents mode/config drift.
- **Parallel dual-vault fan-out inside a single parameterless `recall_memory(question)` call:**
  Rejected because an explicit optional `subject` parameter avoids firing redundant Honcho dialectic LLM calls on every memory lookup.
- **In-memory-only convergence cache without Flyway `V15`:**
  Rejected because persisting `peer_config_fingerprint` directly on `honcho_watermarks` (paired with `404` self-heal) eliminates repeated per-boot `PUT .../config` traffic across restarts and makes convergence state inspectable in SQLite.
- **Runtime `DELETE /scopes/tg_dm_*` cleanup inside `PassiveHonchoSyncService`:**
  Rejected to preserve deployment neutrality and avoid permanent destructive `DELETE` calls and `404` noise on fresh installations;
  existing legacy scopes are cleaned up once by the operator during rollout.

## Consequences

Per-chat Dream vaults across a mixed `observe_only` + active deployment drop sharply (eliminating all unread `envoy_proxy`, `owner_peer`, and `scope.tg_dm_*` duplicates), restart-induced `scope_backfill` storms drop to zero, Hermes and Envoy share single canonical `(contact -> contact)` and `(owner -> owner)` vaults, Envoy gains both passive and active isolated owner-in-chat and shared-scope recall (directly supporting future Hermes daily briefings into `personal_shareable`), and cross-chat/self-alias isolation stays fail-closed.
