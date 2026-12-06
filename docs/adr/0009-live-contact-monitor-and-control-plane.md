---
description: Defines the Envoy-only Live Contact Monitor and Control Plane (stealth /mcp/ro chat viewer, live per-chat turn/wake/focus/patience observability, inline shadow-draft review, turn decision log, one-shot steering wake, granular abort/evict controls, and pause-time in-flight turn cancellation), clarifies unconditional quiet-hours bypass for owner-initiated immediate wakes, and defers typing-subphase and clean human-origin manual takeover to post-v1 / Cadence Protocol v1.5.
---

# ADR 0009: Live Contact Monitor, Control Plane, and Owner-Initiated Immediate Wake Bypass

## Status

Accepted (refines [ADR 0007 §3](0007-policy-overrides-admin-api-and-dashboard.md) pending-wake re-clamping and extends the Dashboard admin surface of [ADR 0007 §5–§7](0007-policy-overrides-admin-api-and-dashboard.md) while preserving [ADR 0002](0002-java25-stack-and-system-topology.md) transport isolation and [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md) / [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md) provenance invariants).

## Context

Operators experimenting with `autonomous` and `shadow_draft` contacts in the Dashboard currently have visibility into static 3-tier policy settings, the last completed 4-block prompt snapshot ([ADR 0007 §7](0007-policy-overrides-admin-api-and-dashboard.md)), and global runtime counters on `OverviewPage`, but lack live per-contact observability and intervention controls:

1. **Opaque per-chat runtime state:**
   Operators cannot see whether Envoy is settling a burst, actively running an LLM turn, sending bubbles, holding a viewport open, waiting on a scheduled wake (or clamped by quiet hours), suppressed by `tg-cadence`'s `human_active_in_chat_recently` window, or stalled after a `noop` or unhandled turn error.
2. **No stealth conversation view:**
   Opening Telegram to inspect an active autonomous conversation emits a read receipt and triggers `tg-cadence`'s `human_takeover` / `human_active_in_chat_recently` cooldown, cancelling Envoy's pending wakes and zeroing `focus`, whereas Block 3 in `LastPromptSnapshotStore` is formatted for LLM debugging, stale between turns, and empty while paused or waiting on a wake.
3. **Slow experimentation & missing granular controls:**
   Testing prompt or policy tweaks requires waiting out sampled pickup delays or quiet-hours clamping, switching to Hermes to approve or discard `shadow_draft` replies, and risking an in-flight turn race when clicking Pause because `ContactControlService.pauseChat` cancels timers and outbound jobs without cancelling an already-running `DialogActorCoordinator` turn.
4. **Ambiguous quiet-hours clamping on owner-initiated immediate wakes:**
   `MissionService` schedules `urgency = "immediate"` outreach unclamped with `WakeUrgency.EMERGENCY`, whereas `ScheduledWakeService.reclampPendingWakes` and `pollDueWakes()` checked `urgency == EMERGENCY && policy.allowEmergencyQuietHoursBypass()`, inadvertently re-clamping explicit owner-initiated `"immediate"` outreach for profiles where `allow_emergency_quiet_hours_bypass` is `false`.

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

All Live Monitor `v1` endpoints live under the existing `ENVOY_ADMIN_TOKEN`-authenticated `/admin/api/**` boundary ([ADR 0007 §5](0007-policy-overrides-admin-api-and-dashboard.md)) and use visibility-aware browser polling (pausing automatically when backgrounded or off-tab, avoiding SSE/WebSocket proxy complexity in `v1`):

- **Per-contact live runtime snapshot (`ChatActivityTracker` + existing stores):**
  A lightweight in-memory `ChatActivityTracker` records active turn phase (`READING_CHAT`, `PROCESSING_MEDIA`, `CALLING_LLM` with round number and elapsed start time, `EXECUTING_TOOL` with tool name, `ESCALATING`), the last `noop` `reason`, and the last unhandled turn error/abort per `chat_id`.
  Combined with read-only inspection hooks on `IncomingBurstSettler`, `DialogActorCoordinator`, `FocusPacingEngine` (live decayed `[0.0, 1.0]` `focus` reconciled read-only against viewport metadata, plus derived pickup range and expected mean hold), `CacheSessionStore`, `ScheduledWakeRepository` (`wake_at` vs. `raw_wake_at` to distinguish pickup delay from quiet-hours clamping), `ShadowDraftRepository`, `DirectiveRepository`, `TurnTelemetryRepository` (including policy baseline `typing_patience` and last-turn `pacing_patience` / `pacing_dwell` / `hold_in_chat_sec`), and `/mcp/ro` `read_chat` (`daemon_in_chat`, `human_active_in_chat_recently`, `active_outbound_job`, `last_aborted_draft`), Envoy exposes a unified per-contact state machine, recent turn decision log (linking the latest turn to `Prompt Inspector`), pending shadow drafts, and active directives/missions.
- **Per-contact live controls & pause-race fix:**
  1. **Force Wake Now (with optional one-shot steering hint):**
     Flushes any unsettled burst in `IncomingBurstSettler`, claims/dispatches a pending wake immediately (bypassing quiet hours per §1), or triggers a fresh turn on an idle chat;
     an optional single-line operator steering hint rides in uncached Block 4 (`proactivePayloadJson`) so it does not invalidate the Block 1–3 prompt cache and keeps `origin = "daemon"` honest.
     Guarded against `ignore`, `observe_only`, `autonomy_paused`, and `human_active_in_chat_recently`.
  2. **Inline Shadow Draft review:**
     Exposes `DraftResolutionService` (`approveDraft` with optional edited bubbles, `discardDraft`) inside `/admin/api/**` so `shadow_draft` replies can be reviewed and sent directly from the Live Monitor chat stream.
  3. **Granular abort & session reset controls:**
     Supports cancelling a pending wake or aborting an in-flight turn/outbound job without latching `autonomy_paused = true`, and evicting the warm `CacheSession` via `CacheSessionStore.evict(chatId)` to test cold wakes.
  4. **In-flight turn cancellation on `pauseChat`:**
     `ContactControlService.pauseChat` cancels any active in-flight turn in `DialogActorCoordinator` alongside burst timers, pending wakes, and `tg-cadence` outbound jobs so pausing mid-inference cannot queue a late `send_message`.
- **Global live activity visibility (zero N+1 connector calls):**
  `ContactsPage` live activity badges (`Thinking`, pending wake countdown, pending draft count, active `focus`) and `OverviewPage` drill-downs for active actors, pending wakes, and pending drafts are served strictly from Envoy-local in-memory/SQLite state without per-contact `/mcp/ro` `read_chat` fan-out.

### 4. Deferred Capabilities (Gated on Live Monitor `v1` & Cadence Protocol `v1.5`)

Two capabilities are intentionally deferred until Live Monitor `v1` lands on `main` (tracked in [`docs/backlog.md`](../backlog.md)):

- **Peer & Envoy live typing status:**
  Deferred until after Live Monitor `v1`;
  exact connector-side `daemon_typing`, motor sub-phase (reading pause vs. active typing vs. yielding to peer typing vs. inter-bubble pause), and remaining viewport-hold duration additionally require a Cadence Protocol `v1.5` extension on `ReadChatResponse` synced to `tg-cadence` (whereas Envoy-only peer `is_typing` plus inferred Envoy pre-typing/active-job status can ship immediately after `v1` without connector changes).
- **Brief manual takeover / Dashboard message composer:**
  Deferred until Live Monitor `v1` lands and Cadence Protocol `v1.5` (plus `tg-cadence`) provides an explicit `origin = "human"` manual-send mechanism that avoids triggering `human_active_in_chat_recently` lockout, paired with a short composing-hold lock in Envoy so autonomous replies cannot race the operator mid-message.

## Rejected Alternatives

- **Using Block 3 from `LastPromptSnapshotStore` as the live conversation viewer:**
  Rejected because Block 3 is formatted for prompt debugging, captures only completed LLM turns before the final round's outbound bubbles are mirrored, resets on container restart, and stays stale while paused, `observe_only`, or waiting on a scheduled wake.
- **Sending manual Dashboard takeover messages through existing `/mcp/dialog` `send_message`:**
  Rejected because `tg-cadence` stamps all `/mcp/dialog` writes as `origin = "daemon"`, which simultaneously distorts `PromptAssembler` speaker attribution (`envoy (you):` instead of `[manual owner phone reply] owner:`), Honcho 3-peer anti-poisoning (`envoy_peer` with `observe_me = false` instead of `owner_peer`), `StyleProfile` sampling, and `PacingSessionCleaner` session exclusion ([ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md)).
- **Re-clamping owner-initiated `"immediate"` outreach under `allow_emergency_quiet_hours_bypass == false`:**
  Rejected because `allow_emergency_quiet_hours_bypass` is a guardrail against false-positive LLM-classified incoming emergencies;
  manual `"immediate"` outreach and Dashboard Force Wake express explicit owner intent, while owners wishing to respect quiet hours can schedule `"normal"` or `"urgent"` outreach.
- **Introducing SSE or WebSocket streaming infrastructure for Live Monitor `v1`:**
  Rejected for `v1` because visibility-aware 2–3s polling over existing `HttpOnly` cookie auth avoids reverse-proxy buffering issues, async servlet filter edge cases, and connection-management complexity while meeting live monitoring needs.
- **Persisting live chat transcripts or transient turn-phase state in `data/envoy.db`:**
  Rejected to preserve [ADR 0002](0002-java25-stack-and-system-topology.md)'s zero-mirror-tables boundary and avoid Flyway schema churn for ephemeral runtime state.

## Consequences

Envoy settles the quiet-hours bypass boundary across Hermes `"immediate"` outreach, auto-detected emergencies, and Dashboard Force Wake, closes the `pauseChat` in-flight turn race, and establishes an Envoy-only, zero-migration Live Contact Monitor and Control Plane architecture ready to be grounded into backend-first Gear 2 slices and a final Dashboard UI slice while keeping Cadence Protocol `v1.5` typing-subphase and clean human-origin manual takeover cleanly gated in the backlog.
