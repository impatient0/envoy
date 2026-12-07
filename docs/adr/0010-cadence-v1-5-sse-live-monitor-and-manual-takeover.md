---
description: Adopts Cadence Protocol v1.5 (daemon_activity live-motor push webhooks, ReadChatResponse motor telemetry, control-surface send_human_message with origin="human" and suppress_takeover_cooldown, and opt-in get_inbox_status rolling volume_window_days), fixes delayed burst wake reactive-ack races, introduces typed turn interruptions merged into a Recent Turn Events timeline, and defines Envoy's SSE Live Monitor stream, composing-hold lock, and 7-day chat volume Contacts sort.
---

# ADR 0010: Cadence Protocol `v1.5`, SSE Live Monitor Push, Brief Manual Takeover, Turn Interruptions, and 7-Day Chat Volume Sort

## Status

Accepted (extends [ADR 0009](0009-live-contact-monitor-and-control-plane.md) Live Contact Monitor `v1`, refines [ADR 0005 §3](0005-focus-pacing-and-cross-repo-delay-boundary.md) delayed burst wake handling, preserves [ADR 0006 §4](0006-envoy-owned-contact-settings-and-cadence-v1-2.md) factual `last_human_message_at` pause reconciliation, and advances [`docs/cadence-protocol.md`](../cadence-protocol.md) from `v1.4` to `v1.5`).

## Context

With Live Contact Monitor `v1` ([ADR 0009](0009-live-contact-monitor-and-control-plane.md)) running in production, five closely coupled operational gaps surfaced across Envoy's turn runner, Dashboard Live Monitor, Contacts list, and the Cadence Protocol boundary:

1. **Delayed burst wake false cancellation on live-viewport reactive acks:**
   In [`DialogTurnRunner.java`](../../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), `handleScheduledWake` currently cancels non-proactive delayed burst wakes whenever `readResponse.unreadCount() == 0` **before** waiting on any in-flight `active_outbound_job` (`awaitActiveOutboundSendAndRefreshRead`).
   When a peer sends a follow-up while Envoy is finishing an outbound `send_message` job (with `mark_read: true`) or while `tg-cadence` holds `daemon_in_chat = true` (which emits `0.1–0.3s` reactive live-viewport read acks), `unread_count` drops to `0` before the delayed wake runs, silently dropping the peer's follow-up.
2. **Benign turn preemptions pinned as permanent red errors:**
   `DialogActorCoordinator` and `DialogTurnContext` expose only a boolean `isCancelled()`, causing `DialogTurnRunner` to record normal mid-turn peer-message preemptions, operator cancellations, and `human_takeover_active` aborts via `ChatActivityTracker.recordError(...)`.
   `LiveMonitorTab` pins these as a red `Last turn error` banner that persists even after subsequent turns succeed, obscuring real LLM or transport failures.
3. **Polling latency and blind spots on connector motor phases:**
   Live Monitor `v1` polls `/admin/api/contacts/{chatId}/{live,messages}` every `3s` and receives no connector-side `daemon_typing`, motor sub-phase, or remaining viewport-hold countdown.
   Meanwhile, `IncomingBurstSettler` already receives `peer_typing` webhooks but drops them for `paused` / `observe_only` / `ignore` chats and only exposes typing expiry while an unsettled burst exists.
4. **No safe brief manual takeover from the Dashboard:**
   Operators watching an autonomous conversation in Live Monitor cannot inject a quick manual message without opening Telegram on their phone — which triggers `human_active_in_chat_recently` cooldown lockout and drops Envoy's `focus` to zero.
   Routing manual Dashboard text through `/mcp/dialog` `send_message` was already rejected in [ADR 0009](0009-live-contact-monitor-and-control-plane.md) because it stamps `origin = "daemon"` and corrupts prompt attribution, Honcho 3-peer provenance, `StyleProfile`, and pacing calibration.
5. **No activity-volume sort on Contacts:**
   `ContactsPage` sorts unpinned contacts only by recency, name, or `chat_id`, making it hard to identify the highest-traffic contacts across both text-heavy and voice-heavy (STT-transcribed) dialogs without violating [ADR 0002](0002-java25-stack-and-system-topology.md)'s zero-mirror-tables invariant.

## Decision

### 1. Delayed Burst Wake `unread_count == 0` vs. Live-Viewport Reactive Ack Guard (Stage 1)

In `DialogTurnRunner.handleScheduledWake`, move the non-proactive `unread_count == 0` cancellation check **after** `awaitActiveOutboundSendAndRefreshRead` so any active `send_message` job drains and refreshes `readResponse` first.
When `readResponse.unreadCount() == 0` on a non-proactive delayed burst wake (with blank `proactivePayloadJson`), Envoy proceeds instead of cancelling iff **either**:

1. `outboundWait.waited()` is `true` (an active daemon `send_message` job just completed and marked the chat read) **and** there is a peer message in `readResponse` or `burstMessages` not superseded by a newer outgoing `origin == "human"` message;
   **or**
2. `readResponse.daemonInChat()` is `true` — or `readResponse.lastDaemonInChatAt()` is non-null and at or after the newest burst message's timestamp (proving Envoy's own live viewport, not the owner's phone, sent the read receipt) — **and** no outgoing `origin == "human"` message postdates the burst.

Otherwise (for example, the owner read or replied from their phone while the daemon viewport was closed), `handleScheduledWake` silently cancels, preserving the existing manual-read suppression contract in [`DialogTurnWakeIntegrationTest.java`](../../src/test/java/com/impatient0/envoy/runner/DialogTurnWakeIntegrationTest.java).

### 2. Typed Turn Interruptions, Auto-Clearing Banners, & Unified `Recent Turn Events` Timeline (Stage 1)

- **Typed cancellation reason:**
  Extend `DialogActorCoordinator` and `DialogTurnContext` with a typed `CancelReason` (`PEER_PREEMPTED`, `OPERATOR_CANCELLED`, `SHUTDOWN`) distinguishing benign peer-message preemption from operator cancellation and shutdown.
- **In-memory event ring buffer & banner auto-clear (zero SQLite migration):**
  Extend [`ChatActivityTracker.java`](../../src/main/java/com/impatient0/envoy/runner/ChatActivityTracker.java) with:
  - Separate `last_interruption` / `last_interruption_at` fields alongside `last_error` / `last_error_at`.
  - A bounded per-chat in-memory ring buffer (`recent_events`, cap `10` entries per chat, matching the existing `200`-chat LRU cap) storing `{ kind: "interruption" | "error", code, message, at }`.
  - Routing of benign cancellations (`PEER_PREEMPTED`, `OPERATOR_CANCELLED`, `SHUTDOWN`, `Aborted: human_takeover_active`, `aborted_new_message`) to `recordInterruption(...)`, reserving `recordError(...)` strictly for unexpected exceptions (`RuntimeException`/`Error`) and non-benign transport/tool failures.
  - Automatic clearing of unresolved top-level `last_error` / `last_interruption` banners in `ChatActivityTracker` once a subsequent turn on that `chat_id` completes cleanly (`sent`, `noop`, `shadow_draft`, `escalated`), while keeping the event entry visible in `recent_events` so operators still see recovery history without staring at stale red banners.
- **Admin API & Dashboard UI:**
  Preserve `recent_decisions` on `ContactLiveSnapshot` verbatim for backward compatibility and add `last_interruption`, `last_interruption_at`, and `recent_events` (plus `last_interruption` / `last_interruption_at` on `ActiveChatSummary`).
  In [`LiveMonitorTab.tsx`](../../frontend/src/features/contacts/LiveMonitorTab.tsx), render unresolved `last_interruption` as an **amber** callout (distinct from red `last_error`), rename the right-column card from `Recent Turn Decisions` to **`Recent Turn Events`**, and interleave `recent_decisions` (`turn_telemetry`) with in-memory `recent_events` (amber `interruption` / red `error` badges) chronologically newest-first (capped to `15` visible entries), leaving `turn_telemetry` row counts and cost aggregations completely untouched.

### 3. Cadence Protocol `v1.5` Push Telemetry (`daemon_activity` + `ReadChatResponse`) & Snapshot-Based SSE Stream (Stage 2)

- **Cadence Protocol `v1.5` connector telemetry ([`docs/cadence-protocol.md`](../cadence-protocol.md) §3.4, §5, §6):**
  - Add three optional, backward-compatible fields to `ReadChatResponse` for initial load and reconnect truth:
    `daemon_typing` (`boolean`, default `false`), `motor_phase` (`"idle" | "reading_pause" | "pre_typing_delay" | "typing" | "inter_bubble_pause" | "yielding_to_peer_typing" | "viewport_hold" | "offline_teardown"`), and `viewport_hold_remaining_sec` (`float | null`, `>= 0.0`).
  - Add V2-signed, non-blocking, best-effort `daemon_activity` webhooks carrying `chat_id`, `daemon_in_chat`, `daemon_typing`, `motor_phase`, `viewport_hold_remaining_sec`, `last_daemon_in_chat_at`, `active_outbound_job`, `latest_msg_id`, and `timestamp` whenever connector viewport, typing, motor phase, active job, or delivered outbound `msg_id` transitions.
- **Envoy live state cache & pre-ingress peer typing:**
  - Introduce a bounded in-memory `ConnectorActivityCache` updated by `daemon_activity` webhooks and reconciled authoritatively whenever `/mcp/ro read_chat` runs (eliminating stuck-state risk across restarts or dropped webhooks).
  - Record `peer_typing` expiry (`typing_expires_at`) in an observability tracker **before** `IncomingBurstSettler.shouldDropIngress` short-circuits `paused` / `observe_only` / `ignore` chats so Live Monitor displays peer typing even on paused or `observe_only` contacts without altering burst suppression.
  - Surface `daemon_typing`, `motor_phase`, `viewport_hold_remaining_sec`, and live `peer_typing` on `ContactLiveSnapshot` (and connector `daemon_typing` / `sending_outbound` state on `GlobalLiveSummary` from `ConnectorActivityCache` with zero connector RPCs).
- **Envoy SSE stream (`GET /admin/api/contacts/{chatId}/live/stream`):**
  - Update [`AdminConfiguration.java`](../../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java) and [`EnvoyAdminAuthFilter.java`](../../src/main/java/com/impatient0/envoy/admin/EnvoyAdminAuthFilter.java) to handle `DispatcherType.ASYNC` cleanly (authenticating on `REQUEST`, bypassing re-filtering on `ASYNC` completion dispatches) and emit `X-Accel-Buffering: no` and `Cache-Control: no-cache, no-store`.
  - Authenticate native browser `EventSource` strictly via the existing `HttpOnly; SameSite=Strict` session cookie (never query-string tokens).
  - Use a simple **snapshot-based 3-event SSE taxonomy** with `~100ms` per-chat coalescing:
    - `live_snapshot`:
      full `ContactLiveSnapshot` payload on Envoy phase, burst, wake, draft, composing-hold, peer-typing, or `daemon_activity` transitions (zero client-side patch drift).
    - `messages_hint`:
      `{ "latest_msg_id": <long> }` on new `peer_message` or `daemon_activity` deliveries, prompting the browser to run an immediate incremental `GET /admin/api/contacts/{chatId}/messages?after_msg_id=...`.
    - `heartbeat`:
      periodic keepalive event/comment every `15s` (configurable in `application.yaml` via `EnvoyAdminProperties`).
  - `LiveMonitorTab` connects via `EventSource` when auto-refresh is enabled and degrades automatically to existing `3s` visibility-aware REST polling if SSE disconnects or fails.

### 4. Brief Manual Takeover (`origin = "human"`) & Envoy Composing-Hold Lock (Stage 2)

- **Cadence Protocol `v1.5` control-surface tool ([`docs/cadence-protocol.md`](../cadence-protocol.md) §4.1):**
  Add `send_human_message(chat_id, text, reply_to_msg_id?, mark_read=true, suppress_takeover_cooldown=true)` strictly on `POST /mcp` (`mode: "control"`, taking Envoy's control-surface usage from `2 → 3` tools with zero LLM visibility and hard isolation from `/mcp/dialog`).
  The connector enforces denylist, `ALLOWED_CHAT_IDS`, `!READ_ONLY_MODE`, and contact existence, does **not** block on `human_active_in_chat_recently`, cancels any queued/active daemon outbound jobs for `chat_id` first, sends the message immediately and synchronously (bypassing daemon motor typing/cadence), mirrors `origin = "human"` and updates factual `last_human_message_at`, skips setting `human_active_in_chat_recently` or emitting `human_takeover` when `suppress_takeover_cooldown == true`, and emits `daemon_activity` with the new `latest_msg_id`.
- **Envoy composing-hold lock & Admin REST routes:**
  - Add an in-memory `ComposingHoldRegistry` with runtime-configurable TTL in `application.yaml` (default `30s`, max `60s`), toggled/refreshed via `POST /admin/api/contacts/{chatId}/compose-hold` (`{ "active": true | false }`) while the operator is focused/typing in the Live Monitor composer.
  - While a composing hold is active on `chat_id`, Envoy cancels any pre-commit in-flight turn and defers settling bursts and due scheduled wakes until the hold is released or expires, without latching `autonomy_paused`.
  - Add `POST /admin/api/contacts/{chatId}/send-human` (`{ "text": string, "reply_to_msg_id"?: long, "mark_read"?: boolean }`) which calls `/mcp` `send_human_message(suppress_takeover_cooldown = true)`, releases the composing hold, cancels stale pre-send bursts and delayed-burst wakes so Envoy does not double-reply to the peer turn the operator just answered, and reconciles `last_human_message_at` via `ContactSettingsService.reconcileHumanMessage` — **matching native phone replies by auto-unpausing** a paused chat ([ADR 0006 §4](0006-envoy-owned-contact-settings-and-cadence-v1-2.md)) so operators can resolve escalations directly from the Dashboard composer without an extra Resume click.

### 5. Opt-In 7-Day Chat Volume Contract & Envoy STT Transcript Join (Stage 2)

- **Cadence Protocol `v1.5` `/mcp/ro get_inbox_status` extension ([`docs/cadence-protocol.md`](../cadence-protocol.md) §4.2, §5):**
  Add optional `volume_window_days` (`1..90`, default `null` = omitted so non-Dashboard callers pay zero SQL cost).
  When provided, each `InboxDialogSummary` includes `volume_chars` (`SUM(LENGTH(COALESCE(text, '')))` over all non-deleted `peer + human + daemon` messages in `[now - window, now]`) and `volume_min_msg_id` (`MIN(msg_id)` in that window, or `null` if none).
- **Envoy STT join & `ContactsPage` sort:**
  - `GET /admin/api/contacts` requests `volume_window_days = 7` via `ContactControlService`, then queries [`MediaArtifactRepository.java`](../../src/main/java/com/impatient0/envoy/state/MediaArtifactRepository.java) in a single SQLite batch to sum `LENGTH(COALESCE(transcript, ''))` per `chat_id` for rows with `msg_id >= volume_min_msg_id` (falling back to `created_at >= now - 7d` only when `volume_min_msg_id == null` so voice-only chats still rank accurately).
  - Expose additive `volume_7d_chars` (total), `volume_7d_text_chars`, and `volume_7d_transcript_chars` on `ContactSummary` (omitted/`null` when connector volume metadata is unavailable).
  - Extend [`contactsSort.ts`](../../frontend/src/features/contacts/contactsSort.ts) and [`ContactsPage.tsx`](../../frontend/src/features/contacts/ContactsPage.tsx) with a `'volume'` (`"7d volume"`) sort mode (preserving pinned favorites on top) and a compact 7-day volume badge on contact rows.

## Rejected Alternatives

- **Shipping an intermediate Envoy-only SSE + peer typing slice before Cadence Protocol `v1.5`:**
  Rejected to avoid touching the SSE transport, `LiveContactService`, and `LiveMonitorTab` twice when Stage 1 (`S1a`, `S1b`) already delivers immediate runner/observability fixes while `tg-cadence` `v1.5` is built in parallel.
- **Persisting turn interruptions/errors into `turn_telemetry` or a new Flyway `V8` table:**
  Rejected because inserting cancelled/preempted turns into `turn_telemetry` corrupts `TurnTelemetryRepository.summarizeSince` turn counts and cost metrics, while a new SQLite table violates [ADR 0009](0009-live-contact-monitor-and-control-plane.md)'s zero-transient-table boundary for data already captured in structured logs.
- **Polling `/mcp/ro read_chat` every `1s` per open SSE tab instead of `daemon_activity` push webhooks:**
  Rejected because subscriber-scoped polling caps connector motor-phase responsiveness at the poll interval and cannot feed global `ContactsPage` live badges across unopened chats, whereas `daemon_activity` webhooks paired with `ReadChatResponse` reconciliation deliver sub-50ms push with zero stuck-state risk.
- **Fine-grained incremental SSE patch events (`phase`, `typing`, `motor`, `wake`) instead of coalesced `live_snapshot` + `messages_hint`:**
  Rejected because parallel React patch reducers duplicate `GET /live` hydration logic and risk silent client-state desync for negligible bandwidth savings on an internal admin surface.
- **Minting a special `"human"` token mode on `/mcp/dialog` or routing manual Dashboard sends through the async daemon motor queue:**
  Rejected because `POST /mcp` is never exposed to LLMs (`2 → 3` control tools causes zero LLM schema bloat), avoids an extra mint + throwaway MCP session round-trip, preserves cryptographic separation between `/mcp/dialog` and `origin = "human"`, and avoids artificial typing lag after the operator already typed the message.
- **Keeping `autonomy_paused` latched after a Dashboard `send-human` reply by bumping `paused_at`:**
  Rejected in favor of preserving [ADR 0006 §4](0006-envoy-owned-contact-settings-and-cadence-v1-2.md)'s uniform auto-unpause rule across phone and Dashboard manual replies so operators can resolve escalations directly in Live Monitor without an extra Resume step.
- **Adding a separate `/mcp/ro get_chat_volumes` tool or excluding `daemon` text from 7-day chat volume:**
  Rejected because opt-in `volume_window_days` on `get_inbox_status` avoids an extra MCP tool and round-trip per `ContactsPage` load while costing zero SQL when omitted, and counting all non-deleted origins ranks active autonomous and human dialogs evenly.
- **Ignoring `unread_count == 0` globally whenever `human_active_in_chat_recently == false`:**
  Rejected because a silent manual phone read whose cooldown window later expires before a long delayed wake must still suppress stale replies (`DialogTurnWakeIntegrationTest`).

## Consequences

- Envoy fixes the delayed-burst reactive-ack race and benign-preemption error noise immediately in Stage 1 (`S1a`, `S1b`) with zero `tg-cadence` dependency and zero Flyway migrations.
- [`docs/cadence-protocol.md`](../cadence-protocol.md) advances cleanly to `v1.5` with strictly additive fields and tools, allowing `tg-cadence` to implement `v1.5` in an independent repository session before Envoy's Stage 2 consumer slices (`S2a`, `S2b`, `S2c`) land with full `TgCadenceCrossSdkLoopbackTest` interop coverage.
