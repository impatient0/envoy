---
description: Adopts Cadence Protocol v1.6 (un-suppressed peer_message/peer_typing during takeover, ~5s mechanical connector write-collision fuse, coalesced UpdateDraftMessage trigger_reason="draft", optional human_takeover_until, and structured send_message bubbles with per-bubble reply_to_msg_id), introduces Envoy-owned 3-tier behavioral takeover_cooldown blackouts via in-memory TakeoverBlackoutRegistry unified in MacroAvailabilityPlanner with a 3-invariant emergency-vs-takeover race guard, and defines Dashboard Live Monitor / Contacts / Policy UI controls.
---

# ADR 0011: Cadence Protocol `v1.6`, Envoy-Owned Behavioral Takeover Blackouts, and Per-Bubble Quote-Replies

## Status

Accepted (extends [ADR 0004](0004-policy-engine-media-pacing-and-missions.md), [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0006 §4](0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0009](0009-live-contact-monitor-and-control-plane.md), and [ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md); advances [`docs/cadence-protocol.md`](../cadence-protocol.md) from `v1.5` to `v1.6`).

## Context

Three operational limitations surfaced during live trials of Cadence Protocol `v1.5` ([ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md)):

1. **Connector-side behavioral takeover suppression creates a blind spot and manual-reply reset loop:**
   Under Cadence Protocol `v1.5`, `tg-cadence` holds a single `20m` `human_active_in_chat_recently` cooldown and suppresses all `peer_message` and `peer_typing` webhooks for its duration.
   When a peer replies during those `20m`, Envoy never receives the message, cannot schedule a post-cooldown wake, and leaves the `v1.5` SSE Live Monitor blind — forcing the owner to reply manually again and repeatedly reset the `20m` blackout.
   In addition, `tg-cadence` has no pre-send draft signal when the owner starts composing in Telegram, and [`ConnectorActivityCache.java`](../../src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java) sets `humanActiveInChatRecently = true` on `human_takeover` with no expiry timestamp until a subsequent `read_chat` call reconciles it.
2. **In-flight LLM and urgency-classifier races when shrinking the connector fuse:**
   Shrinking `tg-cadence`'s mechanical write-collision fuse to `~5s` exposes two races if Envoy does not coordinate pre-takeover work:
   - [`ScheduledWakeService.java`](../../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java) (`onHumanTakeover`) currently cancels pending `incoming_burst` wakes and resets `focus`, but does not cancel an in-flight pre-commit LLM turn in [`DialogActorCoordinator.java`](../../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java);
     a turn taking `6–10s` could finish after the `5s` connector fuse expires and send over the owner.
   - If a peer sends an `EMERGENCY`-classified message while the owner is actively looking at the chat, an asynchronous `LlmUrgencyClassifier` call could race with the owner's `read_receipt` or `draft` takeover webhook.
3. **Single per-burst `reply_to_msg_id` limits multi-topic replies:**
   [`dialog-tools.yaml`](../../src/main/resources/tools/dialog-tools.yaml) and `/mcp/dialog` `send_message` currently accept a single top-level `reply_to_msg_id` applied only to bubble `0`, preventing Envoy from quote-replying to two different earlier peer messages within one natural multi-bubble burst.

## Decision

### 1. Cadence Protocol `v1.6` Cross-Repo Contract ([`docs/cadence-protocol.md`](../cadence-protocol.md))

Advance [`docs/cadence-protocol.md`](../cadence-protocol.md) to `v1.6` as a coordinated lockstep upgrade between `tg-cadence` and Envoy:

- **Strictly mechanical connector takeover boundary (§1, §3, §3.3, §5, §6):**
  - Connectors MUST stop suppressing `peer_message` and `peer_typing` webhooks on `human_active_in_chat_recently` (suppressing only on denylist and `ALLOWED_CHAT_IDS`).
  - Connectors shrink the default mechanical write-collision fuse (`human_takeover_cooldown_sec`) from `1200s` to `5s`, while preserving immediate mid-typing peer/owner abort and `v1.5` `send_human_message(suppress_takeover_cooldown = true)`.
  - Extend `human_takeover.trigger_reason` with `"draft"`, emitted on non-empty MTProto `UpdateDraftMessage` updates and coalesced/throttled per chat (empty/cleared draft updates MUST NOT emit `"draft"`).
  - Add optional nullable `human_takeover_until` (Unix epoch seconds) to both `human_takeover` webhooks and `ReadChatResponse` so Envoy's [`ConnectorActivityCache.java`](../../src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java) accurately decays the `~5s` mechanical fuse without polling.
- **Structured per-bubble `send_message` & `OutboundJobRecord` (§4.3, §5, §6):**
  - Replace `/mcp/dialog` `send_message`'s `text` + top-level `reply_to_msg_id` parameters with `bubbles: list[{ text: str, reply_to_msg_id?: int | null }]` (keeping `mark_read`, `patience`, `hold_in_chat_sec`, `offline_delay_sec`, and `typing_credit_sec`).
  - Update `OutboundJobRecord` to carry `bubbles: list[{ text: str, reply_to_msg_id?: int | null }]` and drop top-level `reply_to_msg_id`.
  - Keep `aborted_draft.sent_bubbles` and `aborted_draft.unsent_bubbles` as `list[str]` (plain prompt summaries of already-sent vs. dropped copy).

### 2. 3-Tier Behavioral `takeover_cooldown` Policy & In-Memory `TakeoverBlackoutRegistry`

- **Dedicated top-level 3-tier policy block (`config/policies.yaml` & [`PolicyOverrideSchema.java`](../../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java)):**
  Add a top-level `takeover_cooldown` block (separate from `pickup_curve`, inheriting across `defaults` → `primary_profiles` → `modifiers` → `chat_overrides`, editable in the Dashboard, and **not** `/mcp`-writable by default) with three `Duration` leaves (`0s` disables Envoy's blackout for that trigger):
  - `takeover_cooldown.outgoing_message`:
    default `15m` (`0s` on the `instant_pickup` modifier).
  - `takeover_cooldown.read_receipt`:
    default `2m`.
  - `takeover_cooldown.draft`:
    default `3m`.
- **In-memory operational blackout state (zero Flyway migration):**
  Store active per-chat behavioral blackouts (`blackoutUntil`, `triggerReason`, `startedAt`) in an in-memory `TakeoverBlackoutRegistry` (mirroring [`ComposingHoldRegistry.java`](../../src/main/java/com/impatient0/envoy/state/ComposingHoldRegistry.java)) rather than adding SQLite columns.
  On `human_takeover`, Envoy resolves the chat's effective `takeover_cooldown.<trigger_reason>` duration;
  if positive, it extends `blackoutUntil = max(existingBlackoutUntil, now + duration)` and records the latest `triggerReason`.
  Already-persisted `scheduled_wakes.wake_at` rows continue to survive container restarts in SQLite;
  only newly arriving bursts in the remaining minutes after a restart skip the pre-restart blackout.
  Changing `takeover_cooldown.*` in `config/policies.yaml` or `policy_overrides` does not retroactively recompute already-active blackout deadlines, but clearing a blackout explicitly via Admin REST or Force Wake triggers `reclampPendingWakes(chatId)` immediately.

### 3. Unified Availability Clamping, Uniform Emergency Bypass, & 3-Invariant Race Guard

- **Unified unavailability model in [`MacroAvailabilityPlanner.java`](../../src/main/java/com/impatient0/envoy/scheduler/MacroAvailabilityPlanner.java):**
  Model recurring `availability_windows` and one-time per-chat `takeover_blackout` uniformly inside `MacroAvailabilityPlanner`:
  - `isAvailable(policy, chatId, instant, blackoutUntil)` returns `true` iff `(blackoutUntil == null || !instant.isBefore(blackoutUntil))` and `isInsideAvailability(policy, chatId, instant)`.
  - `clampToAvailability(policy, chatId, targetInstant, blackoutUntil)` computes `clampToRecurringWindows(policy, chatId, max(targetInstant, blackoutUntil))`.
  - `ScheduledWakeService.submitIncomingBurst` checks `isAvailable(..., blackoutUntil)` before allowing `immediateZeroDelay` bypass, so bursts arriving during an active blackout always persist/coalesce into `scheduled_wakes` with immutable `raw_wake_at` and clamped `wake_at`.
  - `reclampPendingWakes` and `pollDueWakes` evaluate the same unified availability check (and expose a clamp-cause classification for Live Monitor: `quiet_hours`, `takeover_blackout`, or `both`).
- **Uniform `EMERGENCY` bypass & 3-invariant live-owner race guard:**
  Keep a single `shouldBypassAvailability(reason, urgency, policy)` rule covering both recurring quiet hours and behavioral takeover blackouts (`urgency == EMERGENCY && policy.allowEmergencyQuietHoursBypass()`, plus unconditional bypass for owner-initiated `"immediate"` proactive wakes), protected against live-owner races by three interlocking invariants:
  1. **Cancel pre-takeover work on any `human_takeover`:**
     On `outgoing_message`, `read_receipt`, or `draft`, [`IncomingBurstSettler.java`](../../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java) cancels unsettled bursts, [`ScheduledWakeService.java`](../../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java) cancels existing pending `incoming_burst` wakes, resets `focus`, and cancels any in-flight pre-commit turn in [`DialogActorCoordinator.java`](../../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java) with a new typed `CancelReason.HUMAN_TAKEOVER` (recorded as a benign amber interruption in `ChatActivityTracker`).
     Only `outgoing_message` clears Envoy's `autonomy_paused` latch ([ADR 0006 §4](0006-envoy-owned-contact-settings-and-cadence-v1-2.md)).
     Because pre-takeover wakes transition to `cancelled` immediately, any in-flight `LlmUrgencyClassifier` thread for those pre-takeover messages sees `status != "pending"` and cannot race;
     meanwhile, any **new** peer message arriving **after** `human_takeover` schedules a fresh wake clamped past `blackout_until`.
  2. **Connector mechanical-fuse floor on `EMERGENCY` bypass:**
     Even when a post-takeover `EMERGENCY` bypasses Envoy's `15m`/`2m`/`3m` behavioral blackout, `ScheduledWakeService` (`classifyAndAccelerate` and `pollDueWakes`) never dispatches earlier than `ConnectorActivityCache`'s active `human_takeover_until` (`~5s` mechanical fuse).
     If the owner is actively in the chat during those `5s`, their phone's `read_receipt`/`draft`/`outgoing_message` cancels the wake cleanly;
     if they put their phone down, Envoy responds immediately once the `5s` mechanical fuse expires.
  3. **Turn-entry defense-in-depth:**
     [`DialogTurnRunner.java`](../../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java) retains its `readResponse.humanActiveInChatRecently()` check and [ADR 0010 §1](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md)'s `unread_count == 0` guard so messages already read manually by the owner are silently cancelled at wake time.
- **Dashboard `Force Wake` during Envoy blackout:**
  [`LiveContactControlService.java`](../../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactControlService.java) (`forceWake`) automatically clears Envoy's behavioral `TakeoverBlackoutRegistry` entry on explicit operator click and dispatches immediately, returning `409 human_active_recently` only when `tg-cadence`'s `~5s` mechanical fuse is actively hot.

### 4. Structured Per-Bubble `send_message` in Envoy LLM Runtime

- Update [`dialog-tools.yaml`](../../src/main/resources/tools/dialog-tools.yaml) and [`dm-runtime-rules.md`](../../src/main/resources/prompts/dm-runtime-rules.md) so Envoy's LLM-facing `send_message` tool uses the exact same structured `bubbles: [{ text: string, reply_to_msg_id?: integer }]` schema (plus optional `mark_read: boolean`), with zero union types and zero array-alignment glue.
- Update [`DialogTurnRunner.java`](../../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), `DialogClient` / `DialogMcpClient`, `OutboundJobRecord`, [`PromptAssembler.java`](../../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), and [`LiveMonitorTab.tsx`](../../frontend/src/features/contacts/LiveMonitorTab.tsx) to pass, format, and display per-bubble quote-replies end-to-end.
- Leave `save_shadow_draft` (`bubbles: string[]`), the `shadow_drafts` SQLite table, and Owner Control Protocol `approve_draft` unchanged in `v1.6`.

### 5. Admin REST API & Dashboard UI Scope

- Add `DELETE /admin/api/contacts/{chatId}/takeover-blackout` (returning updated blackout status / reclamped wake count) which clears `TakeoverBlackoutRegistry` for `chatId`, runs `ScheduledWakeService.reclampPendingWakes(chatId)`, and publishes an SSE snapshot update.
- Extend `ContactLiveSnapshot` and `ActiveChatSummary` with `takeover_blackout_until` and `takeover_blackout_reason`, and extend `PendingWakeSummary` with nullable `clamp_reason` (`"quiet_hours" | "takeover_blackout" | "both"`).
- **Dashboard UI (`frontend/`):**
  - [`LiveMonitorTab.tsx`](../../frontend/src/features/contacts/LiveMonitorTab.tsx):
    render an active takeover-blackout status banner/pill with live countdown + trigger reason (`outgoing_message` / `read_receipt` / `draft`) and a one-click **"Clear Blackout"** button;
    show pending-wake clamp-cause badges distinguishing quiet hours vs. takeover blackout;
    render per-bubble quote chips on `active_outbound_job.bubbles`.
  - [`ContactsPage.tsx`](../../frontend/src/features/contacts/ContactsPage.tsx):
    render a compact takeover-blackout live badge from `GlobalLiveSummary` (zero extra connector RPCs).
  - [`PolicyFieldEditor.tsx`](../../frontend/src/features/policies/PolicyFieldEditor.tsx) / Tier Pages:
    expose `takeover_cooldown.outgoing_message`, `takeover_cooldown.read_receipt`, and `takeover_cooldown.draft` across `defaults`, `primary_profiles`, `modifiers`, and `chat_overrides`.

## Rejected Alternatives

- **Nesting `takeover_cooldown.*` under `pickup_curve.*`:**
  Rejected because behavioral takeover blackouts are an unavailability mechanism orthogonal to cold-start pickup curves.
- **Re-clamping (instead of cancelling) pre-takeover `incoming_burst` wakes on `read_receipt` / `draft`:**
  Rejected because keeping pre-takeover wakes `"pending"` opens a race where an in-flight `LlmUrgencyClassifier` upgrades the wake to `EMERGENCY` and fires while the owner is actively reading or typing, and because `read_receipt` already sets `unread_count == 0` (so [ADR 0010 §1](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md) would cancel the wake anyway, leaving only a misleading ghost row).
- **Typed unavailability windows (`SCHEDULE` vs. `TAKEOVER`) blocking `EMERGENCY` during takeover blackouts:**
  Rejected in favor of uniform `MacroAvailabilityPlanner` availability + uniform `allow_emergency_quiet_hours_bypass`, paired with the 3-invariant live-owner race guard (pre-takeover cancel + `~5s` mechanical fuse floor + turn-entry guards).
- **Persisting `takeover_blackout_until` / `takeover_blackout_reason` in SQLite via Flyway `V8` on `chat_settings`:**
  Rejected because `TakeoverBlackoutRegistry` avoids a schema migration while already-persisted `scheduled_wakes.wake_at` rows still survive restarts in SQLite.
- **Returning `409 takeover_blackout_active` on Dashboard `Force Wake`:**
  Rejected because explicit operator `Force Wake` expresses direct intent to hand control back to Envoy immediately;
  only `tg-cadence`'s `~5s` mechanical fuse still returns `409 human_active_recently`.
- **Parallel `reply_to_msg_ids: list[int | null]` wire array on `/mcp/dialog` `send_message`:**
  Rejected because Envoy and `tg-cadence` upgrade in lockstep and structured `bubbles: [{ text, reply_to_msg_id? }]` makes array-length mismatches and mutual-exclusivity bugs unrepresentable while matching Envoy's LLM tool schema 1-to-1.
- **Bundling the Per-Chat Sticker & Emoji Pragmatics Library (`send_sticker`) into `v1.6`:**
  Deferred to a separate `v1.7` stage to keep `v1.6` bounded to 4 cohesive slices.

## Consequences

- Peer messages and typing indicators arriving during a human takeover cooldown are no longer silently dropped by `tg-cadence`;
  Envoy's Live Monitor stays live and schedules visible post-blackout wakes while [ADR 0010 §1](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md) still cancels replies to manually read messages.
- `tg-cadence` and Envoy upgrade in lockstep to `v1.6` for the structured `send_message.bubbles` / `OutboundJobRecord.bubbles` cutover, verified end-to-end by `TgCadenceCrossSdkLoopbackTest`.
- Zero Flyway migrations are required for `v1.6`.
