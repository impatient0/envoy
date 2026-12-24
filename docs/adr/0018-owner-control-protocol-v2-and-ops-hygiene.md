---
description: Consolidates Owner Control Protocol v2.0 /mcp tools from 16 to 11 with uniform mission envelopes and always-populated contact eligibility, aligns Live Monitor summary-row focus with cached viewport state, and defines the decoupled live-llm GitHub Actions wire-contract workflow.
---

# ADR 0018: Owner Control Protocol `v2.0` `/mcp` Consolidation, Live Monitor Summary Focus Alignment, and Decoupled Live LLM Contract CI

## Status

Accepted (supersedes the `v1.3` 16-tool `/mcp` surface in [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md) and [`docs/owner-control-protocol.md`](../owner-control-protocol.md); `v2.0` 11-tool mission/directive `/mcp` surface subsequently superseded by Owner Control Protocol `v3.0` `11 -> 9` tools in [ADR 0022](0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md); refines [ADR 0009](0009-live-contact-monitor-and-control-plane.md) and [ADR 0010](0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md) summary-row `focus` semantics; adds standalone CI coverage for `LlmLiveProviderContractTest` decoupled from `.github/workflows/publish-ghcr.yaml`).

## Context

Three operational and protocol-surface refinements across Envoy's backend, MCP seam, and CI pipeline were queued together as Bucket A (zero Flyway migrations, zero Dashboard UI edits):

1. **Owner Control Protocol `/mcp` tool sprawl (`16` tools):**
   Every turn of the driving agent (reference: Hermes Agent) pays prompt-token overhead for 16 MCP tool definitions, several of which are symmetric pairs (`pause_chat`/`resume_chat`, `approve_draft`/`discard_draft`, `list_missions`/`get_mission_status`), redundant lookups (`check_contacts_eligibility` alongside `list_contacts`), or superseded by automatic `mtime` reload and the `/admin` Dashboard (`reload_policies`).
   Because Hermes Agent is currently the sole production consumer and re-vendoring [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md) is cheap, executing the `v2.0` tool-surface consolidation now avoids carrying bloated tool schemas while keeping cosmetic `envoy.hermes.*` Owner Control-Plane Decoupling deferred until a second consumer or Cadence `v2` arrives.
2. **Live Monitor summary-row `focus` mismatch:**
   `LiveContactQueryService.getContactLiveSnapshotCached` (the zero-RPC SSE endpoint) and `getContactLive` both apply `FocusPacingEngine.snapshot(policy, chatId, daemonInChat, lastDaemonInChatAt, now)` using viewport state, whereas `buildActiveChatSummary` (backing `GET /admin/api/live/summary`) already receives `cachedConnector` from `ConnectorActivityCache` yet calls `focusPacingEngine.snapshot(policy, chatId, now)` without the viewport floor.
   As a result, the Contacts list and the per-contact Live Monitor view can display different `focus` values for the same contact even when zero connector RPCs are made.
3. **Upstream LLM provider wire-contract drift detection:**
   `LlmLiveProviderContractTest` (`@Tag("live")`) exercises real wire contracts across all 5 `LlmPreset` providers (`google`, `anthropic`, `openrouter`, `moonshot`, `aitunnel`), but runs only manually.
   Putting it inside `.github/workflows/publish-ghcr.yaml` would let transient upstream `429`/`503` outages block GHCR container builds, so it requires a strictly decoupled, non-blocking workflow with isolated spending-capped credentials.

## Decision

### 1. Owner Control Protocol `v2.0` `/mcp` Tool-Surface Consolidation (`16 -> 11` Tools)

Envoy performs a clean breaking cutover of its inbound `/mcp` surface from `v1.3` (`16` tools) to `v2.0` (`11` tools), updating [`docs/owner-control-protocol.md`](../owner-control-protocol.md) (`<!-- owner-control-protocol-version: 2.0 -->`), [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md), `EnvoyMcpServerConfiguration.ENVOY_MCP_SERVER_INSTRUCTIONS`, and all MCP tool registrations and tests in lockstep:

- **Retained unchanged (`7` tools):**
  `update_contact_settings`, `dispatch_outreach`, `continue_mission`, `cancel_mission`, `set_chat_directive`, `clear_chat_directive`, `get_envoy_status`.
- **Merged / replaced (`4` consolidated tools replacing `8` legacy tools):**
  1. **`list_contacts(chat_ids?, tags?, mode?, paused_only?, include_unconfigured?)`** *(absorbs `check_contacts_eligibility`)*:
     - Uses a dedicated MCP-only contact response record so `/admin/api/contacts/**`'s governed `ContactControlService.ContactSummary` JSON shape remains strictly unchanged.
     - Always populates `found` (`boolean`), `outreach_eligible` (`boolean`), `shadow_draft_eligible` (`boolean`), and optional `ineligible_reason` (`string`, omitted when `outreach_eligible == true`) on every returned contact row.
     - When `chat_ids` (non-empty array of positive integers, deduplicated preserving order) is supplied, performs exact batch pre-flight lookup via `tg-cadence` `/mcp/ro` `get_inbox_status` with `last_human_message_at` reconciliation, emitting `found: false` and `ineligible_reason: "not_found"` for any missing `chat_id`.
     - Rejects (`isError: true`) combining `chat_ids` with `tags`, `mode`, `paused_only: true`, or `include_unconfigured: true` so pre-flight eligibility checks stay unambiguous.
     - When `chat_ids` is omitted, preserves existing filtering (`tags`, `mode`, `paused_only`, `include_unconfigured`) and sets `found: true` with eligibility computed deterministically from Envoy's resolved policy and pause state (`autonomy_paused` -> `"autonomy_paused"`, `IGNORE` -> `"policy_mode_ignore"`, `OBSERVE_ONLY` -> `"policy_mode_observe_only"`, `SHADOW_DRAFT` -> `"shadow_draft_only"`, `AUTONOMOUS` -> eligible).
  2. **`set_chat_pause(chat_id, paused, reason?)`** *(replaces `pause_chat` + `resume_chat`)*:
     - `chat_id` (required positive integer), `paused` (required boolean), `reason` (optional string).
     - When `paused == true`, requires a non-blank `reason` and executes the full pause sequence (SQLite latch, pending burst/wake cancellation, in-flight turn cancellation, `tg-cadence` `cancel_outbound_jobs`).
     - When `paused == false`, rejects a non-blank `reason` (`isError: true`) and clears the pause latch idempotently.
     - Returns `ContactSummary`.
  3. **`resolve_draft(draft_id, decision, edited_bubbles?)`** *(replaces `approve_draft` + `discard_draft`)*:
     - `draft_id` (required non-blank string), `decision` (required enum `"approve" | "discard"`), `edited_bubbles` (optional array of strings).
     - When `decision == "approve"`, executes `DraftResolutionService.approveDraft(draft_id, edited_bubbles)` and returns `ApproveDraftResult`.
     - When `decision == "discard"`, rejects non-null `edited_bubbles` (`isError: true`), executes `DraftResolutionService.discardDraft(draft_id)`, and returns `DiscardDraftResult`.
  4. **`get_missions(mission_id?, status?)`** *(replaces `list_missions` + `get_mission_status`)*:
     - Always returns the uniform envelope `{"missions": [MissionDetails, ...]}` (retiring `MissionSummary` from `/mcp`; `MissionService` already loads per-mission directives when listing, so returning `MissionDetails` adds zero extra SQLite queries).
     - `mission_id` and `status` are mutually exclusive (`isError: true` if both are non-blank).
     - When `mission_id` is supplied, returns a 1-element `{"missions": [MissionDetails]}` array or `isError: true` (`"Mission not found: <id>"`) when absent.
     - When `mission_id` is omitted, lists all missions (optionally filtered by `status`).
- **Retired (`1` tool):**
  `reload_policies` is removed from `/mcp`;
  operators rely on automatic `config/policies.yaml` `mtime` hot-reload and `POST /admin/api/policies/reload`.

### 2. Live Monitor Summary-Row `focus` Viewport Floor Alignment

Inside `LiveContactQueryService.buildActiveChatSummary`, compute `focus` using `cachedConnector` whenever present:

- When `cachedConnector != null`, call `focusPacingEngine.snapshot(policy, chatId, cachedConnector.daemonInChat(), cachedConnector.lastDaemonInChatAt(), now)`.
- When `cachedConnector == null`, call `focusPacingEngine.snapshot(policy, chatId, now)`.

This aligns `GET /admin/api/live/summary` (`ActiveChatSummary.focus`) with `GET /admin/api/contacts/{chatId}/live/stream` (`getContactLiveSnapshotCached`) and `GET /admin/api/contacts/{chatId}/live` with zero additional `tg-cadence` RPCs and zero JSON contract changes.

### 3. Decoupled `live-llm` GitHub Actions Wire-Contract Workflow

Add a standalone, non-blocking workflow (`live-llm-contracts.yaml` under `.github/workflows/`) kept strictly separate from `.github/workflows/publish-ghcr.yaml`:

- **Triggers:**
  - `push` to `main` filtered by `paths`:
    `src/main/java/com/impatient0/envoy/llm/**`, `src/main/resources/tools/dialog-tools.yaml`, `src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`, and the new `live-llm-contracts.yaml` workflow file itself.
  - `schedule`:
    weekly cron (`0 6 * * 1`, Mondays 06:00 UTC) for upstream provider wire-drift detection.
  - `workflow_dispatch`:
    with an optional `preset` input (`all` default, or `google` / `anthropic` / `openrouter` / `moonshot` / `aitunnel`) to run one preset or all configured presets on demand.
- **Credentials & Environment Isolation:**
  - Job binds to `environment: live-llm` (configured on GitHub with `main`-only deployment branch restriction and spending-capped provider API keys).
  - Maps all 5 `LlmPreset` secrets (`GEMINI_API_KEY`, `ANTHROPIC_API_KEY`, `OPENROUTER_API_KEY`, `MOONSHOT_API_KEY`, `AITUNNEL_API_KEY`) plus optional `vars.*` overrides (`GOOGLE_GEMINI_BASE_URL`, `ANTHROPIC_BASE_URL`, `OPENROUTER_BASE_URL`, `MOONSHOT_BASE_URL`, `AITUNNEL_BASE_URL`, `ENVOY_LIVE_GOOGLE_MODEL`, `ENVOY_LIVE_ANTHROPIC_MODEL`, `ENVOY_LIVE_OPENROUTER_MODEL`, `ENVOY_LIVE_MOONSHOT_MODEL`, `ENVOY_LIVE_AITUNNEL_MODEL`, `ENVOY_LIVE_AUDIO_MODEL`).
  - Includes a pre-flight check that fails fast with a clear error message if zero provider API key secrets are populated, preventing a misconfigured environment from reporting green via 100% JUnit `assumeTrue` skips.
  - Runs `MAVEN_USER_HOME="${HOME}/.m2" ./mvnw -B test -Dtest=LlmLiveProviderContractTest -Dgroups=live -DexcludedGroups=none` (narrowed to the selected preset's parameterized tests when `workflow_dispatch` specifies a single `preset`).

## Consequences

- Driving agents (Hermes Agent) drop 5 MCP tool definitions per turn (`16 -> 11`), gain uniform `{"missions": [MissionDetails]}` parsing, and get eligibility directly on `list_contacts` without a separate round-trip.
- Downstream Hermes deployments must re-vendor the updated [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md) and refresh their MCP tool cache when upgrading Envoy to `v2.0`.
- Contacts list and per-contact Live Monitor views report consistent `focus` values from `ConnectorActivityCache` with zero extra RPCs.
- Live LLM provider wire regressions are detected automatically on `llm/**` / `dialog-tools.yaml` pushes and weekly crons without ever blocking GHCR image publishing.

## Rejected Alternatives

- **Deferring Owner Control Protocol `v2.0` consolidation to Owner Control-Plane Decoupling:**
  Rejected because Owner Control-Plane Decoupling (`envoy.hermes.*` renames) is cosmetic until a second consumer exists, whereas Hermes pays the 16-tool schema tax on every turn today and re-vendoring [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md) is trivial.
- **Polymorphic `get_missions` return shape (`MissionDetails` vs. `{"missions": [MissionSummary]}`):**
  Rejected in favor of the uniform `{"missions": [MissionDetails, ...]}` envelope so MCP clients parse a single mission schema and a single top-level wrapper across both single-ID and filtered queries.
- **Populating eligibility only when `chat_ids` is passed on `list_contacts` (or mutating `/admin/api/contacts/**` `ContactSummary`):**
  Rejected because always populating eligibility on an MCP-only projection eliminates follow-up tool calls during normal contact browsing while preserving `/admin/api/contacts/**`'s governed JSON contract untouched.
- **Keeping `buildActiveChatSummary` `focus` unfloored:**
  Rejected because `getContactLiveSnapshotCached` already uses `ConnectorActivityCache` for zero-RPC SSE snapshots, making the Contacts list inconsistency an unintended bug rather than a meaningful distinction.
- **Repository-level Actions secrets or daily cron for `live-llm-contracts.yaml`:**
  Rejected in favor of the `live-llm` GitHub Environment (enforcing `main`-only branch isolation and keeping paid API keys away from `publish-ghcr.yaml`) and a weekly cron (lower token spend while `push` path filters still catch every local `llm/**` change immediately).
