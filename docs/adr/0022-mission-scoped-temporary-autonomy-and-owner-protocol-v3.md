---
description: Defines Mission-Scoped Temporary Autonomy (Flyway V16, mandatory deadline_at, EffectiveModeResolver), Owner Control Protocol v3.0 unified mission surface (start_mission, execution_mode enum, cancel_mission per-chat targeting, 11 to 9 tools), Recently Completed Owner Directives Block 2 context across all modes, escalation-only ro tail watch on observe_only chats, Dashboard temporary-autonomy badges, and targeted driving-agent confirmation guardrails.
---

# ADR 0022: Mission-Scoped Temporary Autonomy, Owner Control Protocol `v3.0`, Recently Completed Directives Context, and Escalation-Only Tail Watch

## Status

Accepted (supersedes the `v2.0` 11-tool mission/directive `/mcp` surface in [ADR 0018](0018-owner-control-protocol-v2-and-ops-hygiene.md) and extends [ADR 0004](0004-policy-engine-media-pacing-and-missions.md), [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0009](0009-live-contact-monitor-and-control-plane.md), [ADR 0021](0021-llm-reasoning-cache-optout-and-runtime-guardrails.md), [`docs/owner-control-protocol.md`](../owner-control-protocol.md), and [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md); implemented across Gear 2 waves `MA1a` -> `MA1b` -> `MA2`).

## Context

Three operational gaps surfaced around Envoy's mission engine, contact autonomy boundaries, and post-directive prompt continuity:

1. **No bounded temporary autonomy for `observe_only` / `shadow_draft` contacts:**
   Operators keep sensitive or low-trust contacts in `observe_only` or `shadow_draft` during normal operation, yet periodically need Envoy to handle a single bounded outreach mission autonomously (for example, while the owner sleeps) without permanently mutating `policy_overrides.mode` or risking leaked autonomy afterward.
2. **Overlapping mission vs. directive MCP surface and inconsistent naming:**
   Under Owner Control Protocol `v2.0`, `dispatch_outreach` and `set_chat_directive(trigger_proactive_wake: true)` overlapped on single-chat proactive outreach with asymmetric eligibility (`set_chat_directive` lacked `allow_shadow_drafts`), standalone directives (`mission_id = NULL`) were invisible to `get_missions` and `continue_mission`, and the tool vocabulary mixed `dispatch_outreach` with `continue_mission`, `cancel_mission`, and `get_missions`.
   Because Hermes Agent remains the sole production consumer and adding an `execution_mode` enum already requires replacing `allow_shadow_drafts`, consolidating into a single `v3.0` mission surface eliminates both ambiguities at once.
3. **Resolved-directive amnesia and silent post-resolution pushback on `observe_only`:**
   `CacheSession.SessionFingerprint` hashes `activeDirectives`, so the instant a directive resolves (such as a `[ONE-SHOT]` directive telling a peer the owner is held up at work and cannot make an earlier 7pm plan), the next turn evicts `CacheSession` and cold-starts with zero directive context.
   Combined with [ADR 0021](0021-llm-reasoning-cache-optout-and-runtime-guardrails.md)'s Owner-Authority Invariant in `src/main/resources/prompts/dm-runtime-rules.md`, Envoy sees an earlier `owner (human)` promise followed by an unexplained `envoy (proxy)` contradiction and risks retracting the owner-authorized update under peer pushback.
   Separately, on `observe_only` contacts whose temporary autonomy just ended, an immediate hard drop would leave an urgent or angry peer reply unseen by Hermes.

## Decision

### 1. Owner Control Protocol `v3.0` Unified Mission Surface (`11 -> 9` MCP Tools)

Envoy performs a clean breaking cutover of its inbound `/mcp` surface from `v2.0` (`11` tools) to `v3.0` (`9` tools), updating [`docs/owner-control-protocol.md`](../owner-control-protocol.md) (`<!-- owner-control-protocol-version: 3.0 -->`), [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md), `EnvoyMcpServerConfiguration.ENVOY_MCP_SERVER_INSTRUCTIONS`, and `MissionService` in lockstep:

- **Retained unchanged (`5` tools):**
  `list_contacts` (with additive fields below), `update_contact_settings`, `set_chat_pause`, `resolve_draft`, `get_envoy_status`.
- **Unified mission tools (`4` tools replacing `6`):**
  1. **`start_mission`** *(replaces `dispatch_outreach` and `set_chat_directive`)*:
     - Accepts `targets` (non-empty array of positive `chat_id` integers or `{chat_id, objective?, definition_of_done?, one_shot?, execution_mode?}` objects; duplicates rejected), `objective` (req), `definition_of_done` (req non-blank), `one_shot` (`bool | null`, default `false`), `proactive` (`bool | null`, default `true` — when `false`, inserts mission + directives without scheduling proactive wakes, covering passive standing instructions), `execution_mode` (`"default" | "allow_shadow_drafts" | "temporary_autonomy"`, default `"default"`, overridable per target), `completion_mode` (`collect_all` | `require_all_confirmed` | `quorum_confirmed` | `first_confirmed`), `quorum_count`, `urgency` (`normal` | `urgent` | `immediate`), `notify_on_progress`, `context_notes`, and `deadline_at` (ISO-8601 UTC; **required and strictly in the future** whenever any target has effective `execution_mode == "temporary_autonomy"`).
     - Enforces all-or-nothing pre-flight eligibility on every target (rejecting with `MissionEligibilityException` and `ineligible_targets` before writing any row):
       - Always hard-blocks `not_found`, `autonomy_paused` (`"autonomy_paused"`), and `ignore` (`"policy_mode_ignore"`).
       - Under `execution_mode == "default"`:
         requires `autonomous` when `proactive == true` (when `proactive == false`, permits `autonomous` and `shadow_draft`, still rejecting `ignore` and `observe_only` unless `temporary_autonomy` is requested).
       - Under `execution_mode == "allow_shadow_drafts"`:
         permits `autonomous` and `shadow_draft`.
       - Under `execution_mode == "temporary_autonomy"`:
         permits `autonomous`, `shadow_draft`, and `observe_only`, **provided** the contact's resolved policy has a runnable model (non-blank and not `"none"`, failing with `"no_runnable_model"` otherwise) and a resolved toolpack containing `send_message` (failing with `"no_send_tool"` otherwise).
       - Note: `temporary_autonomy` is persisted as `1` on the directive row whenever effective `execution_mode == "temporary_autonomy"` and the contact's base mode is `observe_only` or `shadow_draft` (or uniformly whenever `execution_mode == "temporary_autonomy"` — persisting `true` whenever requested keeps intent explicit and auditable on `MissionTargetOutcome`).
  2. **`continue_mission`**:
     - Replaces `allow_shadow_drafts` with `execution_mode` (`"default" | "allow_shadow_drafts" | "temporary_autonomy"`, default `"default"`, overridable per update item in `updates[]`).
     - Never silently inherits `temporary_autonomy` from superseded directives;
       re-granting `temporary_autonomy` requires a future effective `deadline_at` (either supplied on `continue_mission` or still in the future on the reopened mission).
  3. **`cancel_mission(mission_id, chat_id?, reason?)`** *(absorbs `clear_chat_directive`)*:
     - When `chat_id` is omitted, cancels all active directives in the mission, cancels pending wakes, finalizes the mission as `"cancelled"`, and emits `mission_completed` (`outcome: "cancelled"`).
     - When `chat_id` (positive integer) is supplied, cancels active directive(s) for that `chat_id` under `mission_id`, cancels its pending mission wake, re-evaluates the parent mission (finalizing and emitting `mission_completed` if completion conditions trigger or zero active directives remain — finalizing as `"cancelled"` when every directive in the mission has status `"cancelled"`), and returns the updated `MissionDetails`.
     - Idempotent on already non-active missions without emitting duplicate webhooks.
  4. **`get_missions(mission_id?, status?)`**:
     - Unchanged envelope `{"missions": [MissionDetails, ...]}` — now covers every active and passive mission uniformly.
- **Webhook contract:**
  Every mission (1-target or N-target, proactive or passive) concludes with `mission_completed`;
  `directive_resolved` is emitted strictly for `notify_on_progress: true` per-target updates (plus any legacy `mission_id IS NULL` rows still in SQLite at upgrade time).
- **Additive response fields (preserving `policy_mode` strictly as the base configured mode):**
  - `MissionTargetOutcome` & `ActiveDirectiveSummary`:
    `temporary_autonomy` (`boolean`).
  - `McpContactSummary` & `ContactEligibility`:
    `temporary_autonomy_eligible` (`boolean` — true iff `found && !autonomy_paused && policy_mode in {observe_only, shadow_draft, autonomous}` with a runnable model and `send_message` in toolpack).
  - `McpContactSummary`, `ContactSummary`, `ContactLiveSnapshot`, & `ActiveChatSummary`:
    `effective_mode` (`string`) and `temporary_autonomy_active` (`boolean`).

### 2. Persistence (`V16`), Single `EffectiveModeResolver`, & Revocation Semantics

- **Flyway `V16` migration:**
  Adds `temporary_autonomy INTEGER NOT NULL DEFAULT 0` to `directives` (`V16__directive_temporary_autonomy.sql`, sequenced after `V15__honcho_peer_config_fingerprint.sql`).
  Temporary autonomy **never** mutates `policy_overrides.mode` or `config/policies.yaml`, so crashes, restarts, or concurrent operator edits cannot leak permanent autonomy.
- **Zero `tg-cadence` changes:**
  `DialogTurnRunner` already mints `"rw"` vs. `"ro"` tokens via `mint_dialog_token(chat_id, mode, ttl_sec)` and checks `requiredMode.equalsIgnoreCase(cached.mode())` on cached endpoints, while `CacheSession.SessionFingerprint` hashes `policy.mode()` and `activeDirectives`.
- **Single `EffectiveModeResolver`:**
  Centralizes runtime mode elevation and read-time expiry:
  - A chat has active temporary autonomy iff `autonomy_paused == false`, base `policy.mode() != PolicyMode.IGNORE`, and `directives` contains at least one row for `chat_id` with `status = 'active' AND temporary_autonomy = 1 AND (deadline_at IS NULL OR deadline_at > now)`.
  - Checking `deadline_at > now` at evaluation time guarantees immediate revocation on deadline expiry without waiting up to `15s` for `MissionDeadlineSweeper`.
  - When active, effective mode resolves to `PolicyMode.AUTONOMOUS` across `IncomingBurstSettler`, `ScheduledWakeService`, `DialogTurnRunner`, `LiveContactControlService` (`Force Wake`), and `LiveContactQueryService` (`deriveState`).
  - `autonomy_paused == true` always supersedes `temporary_autonomy` (including after `escalate_to_owner`).
- **Complete deadline sweep & `wrap_up_only` handling:**
  - `sweepExpiredMissions` is extended to expire **any** active directive whose `deadline_at <= now` — closing the latent gap where `wrap_up_only = 1` directives left active on already-`completed` or `failed` missions were never swept.
  - When a `temporary_autonomy` directive converts to `wrap_up_only = 1` (quorum met after outreach was already sent), it retains temporary autonomy strictly until the wrap-up resolves or `deadline_at` passes so Envoy can politely close the loop instead of ghosting.
  - Whenever `cancel_mission`, `recordOutcome`, or `sweepExpiredMissions` ends the last active unexpired `temporary_autonomy` directive on a chat whose base mode is `observe_only`, Envoy cancels any pending `incoming_burst` wakes for that chat.
- **Block 2 scope cue:**
  `PromptAssembler` annotates elevated directives with `[TEMPORARY AUTONOMY]` and a concise scope reminder instructing Envoy to keep autonomous replies strictly scoped to the directive and avoid starting unrelated autonomous threads.

### 3. Recently Completed Directives Context (All Modes) & Rule 5 Authority Clarification

- **Bounded Block 2 context across all modes (`autonomous`, `shadow_draft`, and `temporary_autonomy`):**
  `DialogTurnRunner` queries `directives` for recently resolved rows on `chat_id` with `status IN ('confirmed', 'declined', 'tentative', 'needs_owner_input')` and `resolved_at >= now - envoy.runner.recent-resolved-directives-window` (default `24h` in `src/main/resources/application.yaml`), capped at the latest `5` rows (zero new Flyway columns).
- `PromptAssembler` renders them in Block 2 under `## Recently Completed Owner Directives (Context Only — Already Completed, Do Not Re-Execute)` showing `[directive_id] (resolved <timestamp>, status=<status>): <instruction> | outcome: <outcome_summary>`.
- Recently completed directives are **excluded** from `CacheSession.SessionFingerprint`:
  when an active directive resolves, `SessionFingerprint` naturally invalidates once (because `activeDirectives` changed), the next cold start freezes the completed directive into Block 2, and subsequent warm turns remain prefix-cached without invalidating when the `24h` window ages out.
- **Rule 5 update (`src/main/resources/prompts/dm-runtime-rules.md`):**
  Clarifies that active and recently completed owner directives carry full `owner (human)` authority and supersede earlier `owner (human)` statements on the same topic when the owner updated plans.

### 4. Escalation-Only `"ro"` Tail Watch on `observe_only` Chats

- **Base `shadow_draft` chats:**
  Revert immediately to `shadow_draft` on directive resolution (already `"ro"`, zero writes, alerts Hermes with a shadow draft or escalation).
- **Base `observe_only` chats:**
  For `envoy.missions.temporary-autonomy-tail-watch` (default `30m` in `src/main/resources/application.yaml`; `0s` disables) after a `temporary_autonomy` directive resolves with `status IN ('confirmed', 'declined', 'tentative', 'needs_owner_input')` (never on `cancelled` or `no_response`), when `autonomy_paused == false` and no active unexpired `temporary_autonomy` directive remains:
  - `EffectiveModeResolver` classifies the chat into an internal `TAIL_WATCH` execution posture (never a `policies.yaml` `PolicyMode`).
  - `IncomingBurstSettler`, `ScheduledWakeService`, and `DialogTurnRunner` allow incoming bursts through using a strictly **`"ro"`** `tg-cadence` dialog token.
  - `ToolpackShaper` exposes **only** read-only tools (`read_chat`, `search_chat_history`, `recall_memory`, etc. per policy) plus `escalate_to_owner` and `noop` — stripping all `DIALOG_WRITE_TOOLS` and `save_shadow_draft`.
  - `StealthEscalationHandler` enforces Mode 1 Silent Escalation strictly (never `soft_stall_bubbles`, never marking messages read).
  - Block 2 includes `Recently Completed Owner Directives` plus a `[POST-MISSION ESCALATION WATCH]` cue instructing Envoy to call `noop` on benign acknowledgments and call Mode 1 silent `escalate_to_owner` only on strong pushback, concrete logistical follow-ups needing the owner, or urgent issues.
  - Once one tail-watch escalation fires for a chat (tracked in-memory by recording `lastTailEscalatedAt >= latestResolvedAt` on `EffectiveModeResolver`, without latching `autonomy_paused` or adding Flyway columns), or once `resolved_at + tailWatchWindow` expires, the watch ends immediately.

### 5. Dashboard Visual Badges (`MA2`) & Driving-Agent Confirmation Guardrails

- **Dashboard UI (`MA2`, authorized under `.rig/rules/ui-change-gate.md`):**
  - Keep existing `policy_mode` pills displaying the **base** configured mode (`ContactsPage` mode filters remain base-mode).
  - When `temporary_autonomy_active` is `true`, render an adjacent `Badge tone="warn"` labeled `temp autonomous` (tooltip noting base mode and earliest active temporary-autonomy deadline) in `frontend/src/features/contacts/ContactsPage.tsx` and `frontend/src/features/contacts/ContactDetailPage.tsx`.
  - Inside `frontend/src/features/contacts/LiveMonitorTab.tsx` active directive cards, render `Badge tone="warn"` labeled `temp_autonomy` alongside `one_shot` and `wrap_up_only`.
  - Use `effective_mode` for `LiveContactQueryService.deriveState` and `Force Wake` enablement (`LiveContactControlService` + `LiveMonitorTab.tsx`), and update `scripts/preview-dashboard.sh` fixtures with a sample elevated directive.
  - A full dedicated **Mission Control** page (backend `/admin/api/missions/**` + frontend UI) is intentionally out of scope here and tracked separately in [`docs/backlog.md`](../backlog.md).
- **Driving-agent guardrails ([`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md)):**
  - Direct owner commands that **explicitly name** a target contact (for example, *"Message Kathy..."* or *"Message all clients including Kathy"*) dispatch directly with `execution_mode: "temporary_autonomy"` and a tight task-bounded `deadline_at` regardless of that contact's base `policy_mode`, reporting the temporary elevation and deadline in the reply.
  - Require explicit owner confirmation **only** when:
    1. A non-`autonomous` contact (`observe_only` / `shadow_draft`) is **transitively** pulled into mission scope (for example, via tag/group expansion) without being explicitly named by the owner;
    2. The trigger is **unattended or reactive** (webhook callback, cron/scheduled job, or `continue_mission` round 2 without fresh owner approval);
    3. Key commitments or **timing / `deadline_at`** are ambiguous.

## Rejected Alternatives

- **Additive `v2.1` `temporary_autonomy` boolean alongside `allow_shadow_drafts` (or keeping passive `set_chat_directive` separate):**
  Rejected because `allow_shadow_drafts` + `temporary_autonomy` introduces overlapping boolean interaction rules, standalone directives stayed invisible to `get_missions` / `continue_mission` and any future Mission Control page, and Hermes is the sole production consumer so a clean `v3.0` cutover (`11 -> 9` tools, `start_mission` + `execution_mode` enum + `cancel_mission(chat_id?)`) removes all vocabulary and schema asymmetry at once.
- **Optional `deadline_at` with a server-side default TTL on `temporary_autonomy`:**
  Rejected because the core safety invariant of temporary autonomy is preventing unbounded or leaked autonomy;
  an explicit future `deadline_at` is mandatory.
- **Cancelling `temporary_autonomy` directives immediately instead of `wrap_up_only` on quorum completion:**
  Rejected because an already-messaged peer would be left without a polite wrap-up;
  fixing `sweepExpiredMissions` to sweep all active directives past `deadline_at` keeps `wrap_up_only` strictly time-bounded.
- **Pure immediate drop on `observe_only` chats (or a write-capable post-resolution grace window):**
  Pure drop hides angry or urgent post-mission peer pushback from Hermes, while a write-capable grace window leaks autonomy past resolution;
  the `"ro"` escalation-only tail watch (`escalate_to_owner | noop`) gives Hermes visibility on urgent pushback with zero write capability.
- **Keeping completed directives only inside warm `CacheSession` (or mutating `policy_overrides.mode`):**
  In-session retention vanishes on cold start or idle expiry (failing to solve resolved-directive amnesia), and mutating `policy_overrides.mode` risks leaking permanent autonomy on crashes or concurrent edits.
- **Replacing the base `policy_mode` pill or adding `DELETE /admin/api/directives/{id}` in `MA2`:**
  Deferred to the dedicated Mission Control backlog item so `MA2` stays a minimal additive badge slice and operators always see both base mode and temporary elevation clearly.
- **Requiring confirmation on explicitly named `observe_only` / `shadow_draft` contacts in [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md):**
  Rejected as unnecessary friction when the owner explicitly names the target contact;
  confirmation is targeted strictly at transitive/unmentioned non-autonomous inclusion, unattended/reactive triggers, and ambiguous commitments or timing.

## Consequences

- Operators can safely dispatch bounded autonomous outreach to any runnable `observe_only` or `shadow_draft` contact with guaranteed deadline enforcement, read-time revocation, zero `tg-cadence` changes, and `"ro"` escalation-only tail triage on `observe_only`.
- Resolved-directive amnesia is eliminated across all modes via Block 2's `Recently Completed Owner Directives` context and Rule 5 authority alignment.
- Downstream Hermes deployments must re-vendor [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md) and refresh their MCP tool cache when upgrading to Owner Control Protocol `v3.0`.
