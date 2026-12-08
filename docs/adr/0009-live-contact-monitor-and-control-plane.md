---
description: Defines the Envoy-only Live Contact Monitor and Control Plane (stealth /mcp/ro chat viewer, live per-chat turn/wake/focus/patience observability, inline shadow-draft review, turn decision log, one-shot steering wake, granular abort/evict controls, and pause-time in-flight turn cancellation), clarifies unconditional quiet-hours bypass for owner-initiated immediate wakes, and defers typing-subphase and clean human-origin manual takeover to post-v1 / Cadence Protocol v1.5.
---

# ADR 0009: Live Contact Monitor, Control Plane, and Owner-Initiated Immediate Wake Bypass

## Status

Accepted (refines [ADR 0007 §3](0007-policy-overrides-admin-api-and-dashboard.md) pending-wake re-clamping and extends the Dashboard admin surface of [ADR 0007 §5–§7](0007-policy-overrides-admin-api-and-dashboard.md) while preserving [ADR 0002](0002-java25-stack-and-system-topology.md) transport isolation and [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md) / [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md) provenance invariants; extended by [ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md) and [ADR 0011](0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md)).

## Context

Prior to Live Contact Monitor `v1`, operators experimenting with `autonomous` and `shadow_draft` contacts in the Dashboard had visibility into static 3-tier policy settings, the last completed 4-block prompt snapshot ([ADR 0007 §7](0007-policy-overrides-admin-api-and-dashboard.md)), and global runtime counters on `OverviewPage`, but lacked live per-contact observability and intervention controls:

1. **Opaque per-chat runtime state:**
   Operators could not see whether Envoy was settling a burst, actively running an LLM turn, sending bubbles, holding a viewport open, waiting on a scheduled wake (or clamped by quiet hours), suppressed by `tg-cadence`'s `human_active_in_chat_recently` window, or stalled after a `noop` or unhandled turn error.
2. **No stealth conversation view:**
   Opening Telegram to inspect an active autonomous conversation emitted a read receipt and triggered `tg-cadence`'s `human_takeover` / `human_active_in_chat_recently` cooldown, cancelling Envoy's pending wakes and zeroing `focus`, whereas Block 3 in `LastPromptSnapshotStore` was formatted for LLM debugging, stale between turns, and empty while paused or waiting on a wake.
3. **Slow experimentation & missing granular controls:**
   Testing prompt or policy tweaks required waiting out sampled pickup delays or quiet-hours clamping, switching to Hermes to approve or discard `shadow_draft` replies, and risking an in-flight turn race when clicking Pause because `ContactControlService.pauseChat` cancelled timers and outbound jobs without cancelling an already-running `DialogActorCoordinator` turn.
4. **Ambiguous quiet-hours clamping on owner-initiated immediate wakes:**
   `MissionService` scheduled `urgency = "immediate"` outreach unclamped with `WakeUrgency.EMERGENCY`, whereas `ScheduledWakeService.reclampPendingWakes` and `pollDueWakes()` checked `urgency == EMERGENCY && policy.allowEmergencyQuietHoursBypass()`, inadvertently re-clamping explicit owner-initiated `"immediate"` outreach for profiles where `allow_emergency_quiet_hours_bypass` was `false`.

## Decision

### 1. Unconditional Quiet-Hours Bypass for Owner-Initiated Immediate Wakes (Refining [ADR 0007 §3](0007-policy-overrides-admin-api-and-dashboard.md))

Envoy draws a single, consistent boundary in `ScheduledWakeService` between auto-detected peer emergencies and explicit owner-initiated immediate wakes:

- **`allow_emergency_quiet_hours_bypass` governs auto-detected emergencies only:**
  Incoming peer bursts (`reason == "incoming_burst"`) promoted to `WakeUrgency.EMERGENCY` by `LlmUrgencyClassifier` continue to respect `policy.allowEmergencyQuietHoursBypass()` during scheduling, `reclampPendingWakes`, and `pollDueWakes()`.
- **Owner-initiated immediate wakes always bypass quiet hours:**
  Proactive outreach scheduled with `urgency == "immediate"` (`reason != "incoming_burst"` with `WakeUrgency.EMERGENCY`, matching [`docs/owner-control-protocol.md`](../owner-control-protocol.md)) and Dashboard-triggered **Force Wake Now** bypass quiet-hours clamping regardless of `allow_emergency_quiet_hours_bypass`.
  Operators who want proactive outreach to respect quiet hours schedule it as `"normal"` or `"urgent"` instead.

### 2. Stealth Live Chat Stream via `/mcp/ro` `read_chat` (Zero Read Receipts, Zero Mirror Tables)

The Dashboard's per-contact live conversation viewer proxies structured history directly from `TgCadenceReadOnlyOperations.readChat(...)` rather than scraping Block 3 from `LastPromptSnapshotStore`:

- **Guaranteed stealth:**
  Per [`docs/cadence-protocol.md`](../cadence-protocol.md) (`v1.4` §2 Invariant #4), `/mcp/ro` `read_chat` reads strictly from `tg-cadence`'s local SQLite mirror with zero MTProto I/O, zero read receipts, and zero `human_takeover` / `human_active_in_chat_recently` side effects.
- **Origin clarity & local media enrichment:**
  `MessageRecord.origin` (`"peer"`, `"human"`, `"daemon"`) is surfaced directly so operators distinguish peer, manual-owner, and Envoy bubbles;
  attachments are enriched on the fly from Envoy's local `MediaArtifactRepository` (transcripts, tone notes, visual summaries, document extracts), and `ReadChatResponse.activeOutboundJob` bubbles render as an in-progress sending indicator without duplicating message tables in `data/envoy.db` ([ADR 0002](0002-java25-stack-and-system-topology.md)).
- **Cursor pagination & privacy hygiene:**
  Incremental refresh and scroll-back reuse `read_chat`'s existing `after_msg_id` and `before_msg_id` cursors, with an inline privacy-blur toggle matching [ADR 0007 §7](0007-policy-overrides-admin-api-and-dashboard.md)'s shoulder-surfing ergonomics.

### 3. Envoy-Only Live Runtime Observability & Control Surface (`v1`, Zero `tg-cadence` Changes, Zero Flyway Migrations)

All Live Monitor `v1` endpoints live under the existing `ENVOY_ADMIN_TOKEN`-authenticated `/admin/api/**` boundary ([ADR 0007 §5](0007-policy-overrides-admin-api-and-dashboard.md), retaining the established `/admin/api/contacts/{chatId}/...` convention) and use visibility-aware browser polling (`3s` on `Live Monitor`, `5s` on `ContactsPage`/`OverviewPage`, pausing automatically when `document.hidden` or off-tab; SSE streaming is deferred together with live typing and high-frequency signals in §4):

- **Per-contact live runtime snapshot (`ChatActivityTracker` + existing stores):**
  A lightweight bounded in-memory `ChatActivityTracker` (LRU cap `200`, matching `LastPromptSnapshotStore`) records active turn phase (`READING_CHAT`, `PROCESSING_MEDIA`, `CALLING_LLM` with round number and start instant, `EXECUTING_TOOL` with tool name and start instant, `ESCALATING`), the last `noop` `reason` + timestamp, and the last unhandled turn error/abort + timestamp per `chat_id`.
  Combined with read-only inspection hooks on `IncomingBurstSettler` (`peekPendingBurst`, `pendingChatIds`), `DialogActorCoordinator` (`isRunning`, `activeChatIds`, `pendingCount`), `FocusPacingEngine` (live decayed `[0.0, 1.0]` `focus` reconciled read-only against viewport metadata, plus derived pickup range and expected mean hold), `CacheSessionStore`, `ScheduledWakeRepository` (`wake_at` vs. `raw_wake_at` to distinguish pickup delay from quiet-hours clamping), `ShadowDraftRepository`, `DirectiveRepository`, `TurnTelemetryRepository` (including policy baseline `typing_patience` and last-turn `pacing_patience` / `pacing_dwell` / `hold_in_chat_sec`), and lightweight `/mcp/ro` `read_chat(chatId, limit=1)` (`daemon_in_chat`, `human_active_in_chat_recently`, `active_outbound_job`, `last_aborted_draft`), Envoy exposes `GET /admin/api/contacts/{chatId}/live` with a unified per-contact state machine, recent turn decision log (last 10 turns, linking the latest turn to `Prompt Inspector` when `prompt_snapshot_available`), pending shadow drafts, and active directives.
  If `tg-cadence` is temporarily unreachable, `GET /admin/api/contacts/{chatId}/live` still returns `200 OK` with `connector: { reachable: false, error: "..." }` so Envoy-local runtime state and controls remain usable (whereas `GET /admin/api/contacts/{chatId}/messages` returns `502 Bad Gateway`).
- **Stealth chat stream endpoint (`GET /admin/api/contacts/{chatId}/messages`):**
  Accepts `limit` (default `30`, max `100`), `before_msg_id`, and `after_msg_id`, proxies `/mcp/ro` `read_chat`, enriches returned messages on the fly via batch lookup on `MediaArtifactRepository`, and includes `active_outbound_job` and `last_aborted_draft`.
- **Per-contact live controls, REST routes, semantic error codes, & pause-race fix:**
  `AdminExceptionHandler` extends its `{"error": "..."}` JSON envelope with an optional machine-readable `"code"` field and adds `AdminNotFoundException` (`404 Not Found`) and `AdminConflictException` (`409 Conflict`) for preconditions (`contact_ignored`, `contact_observe_only`, `contact_paused`, `human_active_recently`, `turn_already_running`, `draft_not_found`, `draft_already_resolved`):
  1. **Force Wake Now (`POST /admin/api/contacts/{chatId}/wake`, optional `{ "steering_hint"?: string }`, max `500` chars):**
     Flushes any unsettled burst in `IncomingBurstSettler`, claims/dispatches a pending wake immediately (bypassing quiet hours per §1), or triggers a fresh turn on an idle chat;
     an optional single-line operator steering hint rides in uncached Block 4 (`proactivePayloadJson`) so it does not invalidate the Block 1–3 prompt cache and keeps `origin = "daemon"` honest.
     Rejects with `409 Conflict` when the contact is `ignore`, `observe_only`, `autonomy_paused`, `human_active_in_chat_recently`, or already executing an active turn (`turn_already_running`, requiring an explicit cancel first).
  2. **Inline Shadow Draft review (`POST /admin/api/drafts/{draftId}/approve` + `DELETE /admin/api/drafts/{draftId}`):**
     Exposes `DraftResolutionService` (`approveDraft` with optional `{ "edited_bubbles"?: string[] }`, `discardDraft`) inside `/admin/api/**` so `shadow_draft` replies can be reviewed and sent directly from the Live Monitor chat stream, mapping missing drafts to `404 draft_not_found` and already-resolved drafts to `409 draft_already_resolved`.
  3. **Granular turn/activity cancel (`POST /admin/api/contacts/{chatId}/cancel-turn`, optional `{ "cancel_outbound_job"?: boolean }`, default `true`) & session eviction (`DELETE /admin/api/contacts/{chatId}/session`):**
     `POST .../cancel-turn` cancels any unsettled burst, pending `scheduled_wakes`, in-flight `DialogActorCoordinator` turn, and (by default) `tg-cadence` outbound jobs via `cancel_outbound_jobs("admin_cancel")` without latching `autonomy_paused = true`;
     `DELETE .../session` evicts the warm `CacheSession` via `CacheSessionStore.evict(chatId)` to test cold wakes.
  4. **In-flight turn cancellation on `pauseChat`:**
     `ContactControlService.pauseChat` cancels any active in-flight turn in `DialogActorCoordinator` alongside burst timers, pending wakes, and `tg-cadence` outbound jobs so pausing mid-inference cannot queue a late `send_message`.
- **Global live activity summary (`GET /admin/api/live/summary`, zero N+1 connector calls):**
  Serves strictly Envoy-local in-memory and SQLite active state (`timestamp`, `active_chats[]`, `pending_wakes[]`, `pending_drafts[]`) with zero `tg-cadence` calls, leaving `GET /admin/api/status` and `GET /admin/api/contacts` untouched so `ContactsPage` live badges and `OverviewPage` KPI drill-downs can poll every `5s` without triggering `/mcp/ro get_inbox_status`.
- **Dashboard `Live Monitor` layout & defaults (`ContactDetailPage`, `ContactsPage`, `OverviewPage`):**
  `ContactDetailPage` syncs `UnderlineTabs` with `?tab=live|policy|prompt|pacing`, ordering tabs `Live Monitor | Policy & Identity | Prompt Inspector | Pacing Workbench` (defaulting to `Policy & Identity` when `?tab=` is omitted, while `ContactsPage` live badges and `OverviewPage` drill-downs deep-link directly to `/contacts/:chatId?tab=live`).
  `LiveMonitorTab` uses a full-width top Status/Focus/Patience/Controls strip above a responsive 60/40 split (left: Stealth Chat Stream blurred by default with one-click `Reveal / Mask` + inline Pending Shadow Draft card; right: Recent Turn Decision Log with `"View in Prompt Inspector"` jump + Pending Wake & Active Directives peek).

### 4. Post-`v1` Deferred Capabilities (SSE Push, Live Typing, & Cadence Protocol `v1.5`)

Two capabilities remained intentionally outside Live Monitor `v1` and were subsequently delivered in [ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md):

- **Peer & Envoy live typing status, SSE live push, and high-frequency signals:**
  Sequenced behind Live Monitor `v1`;
  adds an additive SSE push stream (`GET /admin/api/contacts/{chatId}/live/stream`, async-aware `EnvoyAdminAuthFilter`, `X-Accel-Buffering: no`, and periodic heartbeats) together with Envoy-only peer `is_typing`, inferred Envoy pre-typing/active-job status, and sub-second tool-phase transitions, while exact connector-side `daemon_typing`, motor sub-phase (reading pause vs. active typing vs. yielding to peer typing vs. inter-bubble pause), and remaining viewport-hold countdown additionally require a Cadence Protocol `v1.5` extension on `ReadChatResponse` synced to `tg-cadence`.
- **Brief manual takeover / Dashboard message composer:**
  Gated until Cadence Protocol `v1.5` (plus `tg-cadence`) provides an explicit `origin = "human"` manual-send mechanism that avoids triggering `human_active_in_chat_recently` lockout, paired with a short composing-hold lock in Envoy so autonomous replies cannot race the operator mid-message.

## Rejected Alternatives

- **Using Block 3 from `LastPromptSnapshotStore` as the live conversation viewer:**
  Rejected because Block 3 is formatted for prompt debugging, captures only completed LLM turns before the final round's outbound bubbles are mirrored, resets on container restart, and stays stale while paused, `observe_only`, or waiting on a scheduled wake.
- **Sending manual Dashboard takeover messages through existing `/mcp/dialog` `send_message`:**
  Rejected because `tg-cadence` stamps all `/mcp/dialog` writes as `origin = "daemon"`, which simultaneously distorts `PromptAssembler` speaker attribution (`envoy (you):` instead of `[manual owner phone reply] owner:`), Honcho 3-peer anti-poisoning (`envoy_peer` with `observe_me = false` instead of `owner_peer`), `StyleProfile` sampling, and `PacingSessionCleaner` session exclusion ([ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md)).
- **Re-clamping owner-initiated `"immediate"` outreach under `allow_emergency_quiet_hours_bypass == false`:**
  Rejected because `allow_emergency_quiet_hours_bypass` is a guardrail against false-positive LLM-classified incoming emergencies;
  manual `"immediate"` outreach and Dashboard Force Wake express explicit owner intent, while owners wishing to respect quiet hours can schedule `"normal"` or `"urgent"` outreach.
- **Introducing SSE or WebSocket streaming infrastructure for Live Monitor `v1`:**
  Rejected for `v1` because WebSockets duplicate REST control semantics while SSE still requires connector polling for `/mcp/ro read_chat` plus `EnvoyAdminAuthFilter` async-dispatch and proxy-buffering plumbing;
  visibility-aware `3s`/`5s` polling covers `v1`'s multi-second state transitions cleanly, and additive SSE streaming (`GET /admin/api/contacts/{chatId}/live/stream`) is co-deferred with live typing and other high-frequency signals immediately behind `v1` (§4).
- **Embedding global live-activity polling into `GET /admin/api/contacts` or `GET /admin/api/status`, or RPC-verb `POST` routes for pure resource deletion (`session/evict`, `drafts/{id}/discard`):**
  Rejected because `GET /admin/api/contacts` queries `/mcp/ro get_inbox_status` on `tg-cadence`, whereas a dedicated `GET /admin/api/live/summary` stays strictly Envoy-local with zero connector traffic;
  `DELETE /admin/api/contacts/{chatId}/session` and `DELETE /admin/api/drafts/{draftId}` express resource eviction/discard cleanly while `POST /admin/api/contacts/{chatId}/cancel-turn` matches the existing verb-RPC contact actions (`pause`, `resume`, `wake`).
- **Silently interrupting an active in-flight turn on Force Wake (`POST /admin/api/contacts/{chatId}/wake`):**
  Rejected in favor of returning `409 Conflict` (`code: "turn_already_running"`) so operators explicitly invoke `POST .../cancel-turn` before restarting a turn rather than accidentally aborting a running LLM call.
- **Persisting live chat transcripts or transient turn-phase state in `data/envoy.db`:**
  Rejected to preserve [ADR 0002](0002-java25-stack-and-system-topology.md)'s zero-mirror-tables boundary and avoid Flyway schema churn for ephemeral runtime state.

## Consequences

Envoy enforces a single quiet-hours bypass boundary across Hermes `"immediate"` outreach, auto-detected emergencies, and Dashboard Force Wake, eliminates the `pauseChat` in-flight turn race, and provides an Envoy-only, zero-migration Live Contact Monitor and Control Plane over `/admin/api/**` and `/mcp/ro` `read_chat` while deferring SSE push, connector typing sub-phases, and clean `origin = "human"` manual takeover to Cadence Protocol `v1.5` ([ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md)).
