---
description: Canonical Owner Control Protocol v2.0 wire specification between Envoy and owner control-plane consumers.
---

# Owner Control Protocol Specification (`v2.0`)

> [!IMPORTANT] **Canonical Authority:**
> Envoy owns this specification;
> owner control-plane consumers (with **Hermes Agent** as the `v2.0` reference implementation) implement the webhook receiver and MCP client against it.
> Wire changes to outbound owner webhooks, V2 HMAC signing, or Envoy's inbound `/mcp` tool surface MUST update this specification first.

<!-- owner-control-protocol-version: 2.0 -->
<!-- canonical-source: envoy -->

## 1. Overview & Roles

The **Owner Control Protocol** defines the bidirectional wire contract between **Envoy** (the per-dialog DM runtime, policy engine, contact-settings/pause store, stealth escalation handler, shadow-draft store, and mission engine) and an **owner control plane** (such as **Hermes Agent**).

- **Envoy responsibilities:**
  emit V2-HMAC-signed webhook notifications (`escalation`, `shadow_draft`, `mission_completed`, and `directive_resolved`), expose a Bearer-authenticated stateless Streamable HTTP MCP server at `/mcp`, own per-chat contact settings (`tags`, `mode_override`, `external_peer_id`), bounded per-chat behavioral overrides (`availability_windows`, `allow_emergency_quiet_hours_bypass`, `instructions`), and pause/resume latches, enforce pre-flight contact eligibility and availability-window clamping, execute shadow-draft resolutions against the Cadence connector, and expose live operational status.
- **Control-plane responsibilities:**
  receive and verify `POST` webhook events using V2 HMAC signatures within the replay window, present escalations, shadow drafts, and mission outcomes to the owner, and invoke Envoy's `/mcp` tools with `Authorization: Bearer <ENVOY_MCP_TOKEN>`.
- **Independent seam credentials:**
  outbound webhooks use a shared symmetric signing secret (`HERMES_WEBHOOK_SECRET` / `envoy.hermes.webhook-secret`), while inbound MCP calls use a separate static Bearer token (`ENVOY_MCP_TOKEN` / `envoy.mcp-server.token`);
  neither side shares `tg-cadence` connector secrets (`TG_CADENCE_WEBHOOK_SECRET`, `TG_CADENCE_CONTROL_TOKEN`, `TG_CADENCE_RO_TOKEN`, or `MCP_SECRET`).
- **Canonical driving-agent skill:**
  a self-contained, harness-agnostic skill derived from this specification lives at [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md) for direct vendoring into any MCP + webhook driving agent and MUST be updated whenever this specification or Envoy's `/mcp` / webhook behavior changes.

---

## 2. Transport Surfaces & Authentication

Envoy's owner-facing seam consists of two HTTP surfaces configured via `src/main/resources/application.yaml`:

| Direction | Surface | Transport | Auth Mechanism | Configuration |
| :--- | :--- | :--- | :--- | :--- |
| Envoy -> Control plane | `POST <webhook-url>` (reference: `/webhooks/envoy`) | HTTP/1.1 JSON `POST` | V2 HMAC (`X-Webhook-Timestamp`, `X-Webhook-Signature-V2`) | `HERMES_WEBHOOK_URL` (`envoy.hermes.webhook-url`), `HERMES_WEBHOOK_SECRET` (`envoy.hermes.webhook-secret`) |
| Control plane -> Envoy | `POST /mcp` (configurable endpoint) | Stateless MCP Streamable HTTP | `Authorization: Bearer <token>` | `ENVOY_MCP_ENDPOINT` (`envoy.mcp-server.endpoint`, default `/mcp`), `ENVOY_MCP_TOKEN` (`envoy.mcp-server.token`) |

### Configuration & Auth Invariants

1. **Fail-closed webhook startup:**
   if `HERMES_WEBHOOK_URL` (`envoy.hermes.webhook-url`) is non-blank while `HERMES_WEBHOOK_SECRET` (`envoy.hermes.webhook-secret`) is blank, Envoy refuses to start (`IllegalStateException`).
   The webhook URL MUST be a valid `http://` or `https://` URI with a non-null host.
2. **Optional disabled webhook mode:**
   when `HERMES_WEBHOOK_URL` is blank, Envoy logs a startup warning and drops all outbound owner webhook events (`emit()` returns `false` without network I/O).
3. **Cleartext HTTP/1.1 pinning:**
   Envoy builds its outbound `HttpClient` with `HTTP_1_1` and explicitly pins `http://` requests to `HttpClient.Version.HTTP_1_1` so Java's `HttpClient` never sends `h2c` `Upgrade` headers to Python Uvicorn/ASGI receivers.
4. **Fail-closed `/mcp` Bearer filter:**
   requests to `ENVOY_MCP_ENDPOINT` and `<endpoint>/*` pass through `EnvoyMcpBearerAuthFilter`:
   - Blank `ENVOY_MCP_TOKEN`:
     returns HTTP `503 Service Unavailable` with `Content-Type: application/json; charset=UTF-8` and body `{"error":"Envoy MCP server token is not configured"}`.
   - Missing `Authorization` header or header not starting with `"Bearer "` (case-insensitive prefix check):
     returns HTTP `401 Unauthorized` with `WWW-Authenticate: Bearer` and `{"error":"Missing or malformed Bearer authorization header"}`.
   - Empty token or token mismatch (compared via SHA-256 constant-time `MessageDigest.isEqual`):
     returns HTTP `401 Unauthorized` with `WWW-Authenticate: Bearer` and `{"error":"Invalid Bearer token"}`.

---

## 3. Outbound Owner Webhooks

### V2 Signature Headers & Verification Rules

Every outbound webhook request is an HTTP `POST` with `Content-Type: application/json` signed by `HermesWebhookClient` using `WebhookSignatureVerifier.computeV2SignatureHex`:

| Header | Format | Computation / Consumer Verification Rule |
| :--- | :--- | :--- |
| `X-Webhook-Timestamp` | ASCII Unix epoch seconds (digits only, UTC) | Computed fresh per delivery attempt; reject if missing, non-digit, unparseable, or `abs(now_sec - timestamp) > replay_window_sec` (standard `v1` replay window: `300s`). |
| `X-Webhook-Signature-V2` | 64-char lowercase hex | Computed over `"<timestamp>."` (UTF-8) concatenated with the exact raw UTF-8 JSON body bytes using `HMAC-SHA256(secret, "<timestamp>." \|\| raw_body_bytes)`; consumers MUST reject non-64-char or non-lowercase-hex headers and compare using constant-time equality. |

### Delivery Timeouts, HTTP Status Handling & Retry Semantics

Configured under `envoy.hermes.*` in `src/main/resources/application.yaml` (`HermesWebhookProperties`):

| Property | Default | Normalization Rule |
| :--- | :--- | :--- |
| `envoy.hermes.connect-timeout` | `3s` | Falls back to `3s` if null or `<= 0`. |
| `envoy.hermes.request-timeout` | `10s` | Falls back to `10s` if null or `<= 0`. |
| `envoy.hermes.max-attempts` | `3` | Falls back to `3` if `<= 0`. |
| `envoy.hermes.retry-base-delay` | `1s` | Falls back to `1s` if null or negative (`0` disables sleep between retries). |

Delivery attempt semantics in `HermesWebhookClient.emit`:

- **`2xx` (`200 <= status < 300`):**
  accepted;
  returns `true` immediately.
- **`4xx` (`400 <= status < 500`):**
  **non-retryable** client/auth refusal;
  logs the response body (whitespace-collapsed and truncated to 200 characters) and returns `false` immediately without retrying.
- **Transient HTTP (`5xx` or other non-2xx/4xx status) or `IOException` (connect/read/timeout error):**
  retried up to `max-attempts` total attempts (`3` by default).
- **Exponential backoff schedule:**
  after failed attempt `k` (`1 <= k < max_attempts`), Envoy sleeps `retry_base_delay * 2^min(k - 1, 10)` before attempt `k + 1` and recomputes both `X-Webhook-Timestamp` and `X-Webhook-Signature-V2` on each retry.
  With default settings (`max-attempts: 3`, `retry-base-delay: 1s`), Envoy sends attempt 1, sleeps `1s`, sends attempt 2, sleeps `2s`, sends attempt 3, and returns `false` if attempt 3 still fails.
- **Interruptions & serialization errors:**
  `InterruptedException` restores the thread interrupt flag and returns `false` immediately;
  JSON serialization failure logs an error and returns `false` without sending.

### Serialization Rules

All `HermesWebhookEvent` payloads serialize with Jackson `@JsonInclude(JsonInclude.Include.NON_NULL)`:
nullable fields with value `null` are **omitted** from the JSON object rather than emitted as explicit `null`.
All `Instant` timestamps serialize as ISO-8601 UTC strings (for example, `"2026-11-30T19:15:00Z"`).
Consumers MUST ignore unknown JSON fields for forward compatibility.

---

### 3.1 `escalation`

Emitted by `StealthEscalationHandler` when Envoy hands a dialog off to the owner under Mode 1 (`"silent"`) or Mode 2 (`"soft_stall"`).
If a Soft-Stall job ends in `aborted_human_takeover` (or `send_message` fails with `[human_takeover_active]`), Envoy performs a clean silent abort and **suppresses** this webhook.

- **Required fields:**
  `event` (`"escalation"`), `timestamp` (ISO-8601 UTC string), `chat_id` (int), `mode` (`"silent" | "soft_stall"`), `reason` (string), `summary` (string, `""` if null — written out-of-character in third person naming the contact, `"the owner"`, and `"Envoy"` so driving agents do not suffer pronoun or persona bleed), `unread_count` (int), `autonomy_paused` (boolean).
- **Optional fields (omitted when `null`):**
  `display_name` (string), `policy_profile` (string — resolved primary tag), `suggested_reply` (string), `soft_stall_status` (string — `null` for `"silent"`; terminal job status `"sent"`, `"completed"`, `"aborted_new_message"`, `"cancelled"`, `"failed"`, or `"timeout"` / `"interrupted"` for `"soft_stall"`), `media_thumbnail` (object `{ "mime_type": string, "base64": string }`).

```json
{
  "event": "escalation",
  "timestamp": "2026-11-30T19:15:00Z",
  "chat_id": 1001,
  "display_name": "Alex",
  "policy_profile": "friend",
  "mode": "soft_stall",
  "reason": "large_video",
  "summary": "Alex sent a 42 MB video clip asking if the owner can check the last 10 seconds; Envoy stalled and paused autonomy.",
  "suggested_reply": "Give me a bit to download and watch it on Wi-Fi, I'll reply properly soon.",
  "unread_count": 0,
  "autonomy_paused": true,
  "soft_stall_status": "sent",
  "media_thumbnail": {
    "mime_type": "image/jpeg",
    "base64": "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRof..."
  }
}
```

### 3.2 `shadow_draft`

Emitted by `HermesShadowDraftNotifier` whenever `DialogTurnRunner` persists a new pending `ShadowDraft` (for contacts whose resolved policy `mode` is `shadow_draft`).

- **Required fields:**
  `event` (`"shadow_draft"`), `timestamp` (ISO-8601 UTC string), `draft_id` (string), `chat_id` (int), `bubbles` (array of strings, `[]` if empty).
- **Optional fields (omitted when `null`):**
  `display_name` (string), `policy_profile` (string), `notes` (string), `trigger_msg_id` (int).

```json
{
  "event": "shadow_draft",
  "timestamp": "2026-11-30T19:18:12Z",
  "draft_id": "draft-a4f9c210e8b1",
  "chat_id": 2002,
  "display_name": "Dana",
  "policy_profile": "client",
  "bubbles": [
    "Hey Dana, I checked the Q4 scope doc.",
    "Thursday at 15:00 works for a quick review call if that still suits you."
  ],
  "notes": "Contact is in shadow_draft mode; awaiting owner approval via resolve_draft.",
  "trigger_msg_id": 884
}
```

### 3.3 `mission_completed`

Emitted by `MissionService` when a multi-contact mission transitions out of `"active"` into `"completed"`, `"failed"`, `"deadline_exceeded"`, or `"cancelled"`.

- **Required fields:**
  `event` (`"mission_completed"`), `timestamp` (ISO-8601 UTC string), `mission_id` (string), `objective` (string), `definition_of_done` (string, non-blank), `outcome` (`"completed" | "failed" | "deadline_exceeded" | "cancelled"`), `summary` (string, `""` if null), `results` (array of `MissionDirectiveResult`).
- **Optional top-level fields (omitted when `null`):**
  `deadline_at` (ISO-8601 UTC string), `completed_at` (ISO-8601 UTC string).
- **`MissionDirectiveResult` item fields:**
  required `directive_id` (string), `chat_id` (int), `status` (`"active" | "confirmed" | "declined" | "tentative" | "needs_owner_input" | "no_response" | "cancelled"`);
  optional (omitted when `null`) `display_name` (string), `outcome_summary` (string), `evidence_msg_id` (int), `evidence_quote` (string), `resolved_at` (ISO-8601 UTC string).

```json
{
  "event": "mission_completed",
  "timestamp": "2026-11-30T19:45:00Z",
  "mission_id": "mission-7c31b904d2a1",
  "objective": "Find someone free to cover Friday evening shift.",
  "definition_of_done": "Confirm exact availability for Friday 18:00-22:00.",
  "outcome": "completed",
  "summary": "1 confirmed, 1 declined, 1 cancelled",
  "deadline_at": "2026-11-30T21:00:00Z",
  "completed_at": "2026-11-30T19:45:00Z",
  "results": [
    {
      "directive_id": "dir-11a2b3c4d5e6",
      "chat_id": 1001,
      "display_name": "Alex",
      "status": "declined",
      "outcome_summary": "Alex is out of town on Friday.",
      "evidence_msg_id": 412,
      "evidence_quote": "sorry, flying out friday afternoon",
      "resolved_at": "2026-11-30T19:30:10Z"
    },
    {
      "directive_id": "dir-22b3c4d5e6f7",
      "chat_id": 1002,
      "display_name": "Sam",
      "status": "confirmed",
      "outcome_summary": "Sam confirmed coverage for Friday 18:00-22:00.",
      "evidence_msg_id": 905,
      "evidence_quote": "yeah I can take Friday 6 to 10pm",
      "resolved_at": "2026-11-30T19:44:58Z"
    },
    {
      "directive_id": "dir-33c4d5e6f7a8",
      "chat_id": 1003,
      "display_name": "Jordan",
      "status": "cancelled",
      "outcome_summary": "Cancelled: mission quorum met before outreach was sent",
      "resolved_at": "2026-11-30T19:45:00Z"
    }
  ]
}
```

### 3.4 `directive_resolved`

Emitted by `MissionService` whenever:
1. A directive belonging to a mission with `notify_on_progress: true` is resolved by `DialogTurnRunner`;
   or
2. A standalone chat directive (created via `set_chat_directive` with `mission_id = null`) resolves or expires past its `deadline_at` during the mission deadline sweep (`no_response`).

- **Required fields:**
  `event` (`"directive_resolved"`), `timestamp` (ISO-8601 UTC string), `directive_id` (string), `chat_id` (int), `instruction` (string), `definition_of_done` (string, non-blank), `status` (`"confirmed" | "declined" | "tentative" | "needs_owner_input" | "no_response" | "cancelled"`).
- **Optional fields (omitted when `null`):**
  `mission_id` (string — omitted for standalone directives), `display_name` (string), `outcome_summary` (string), `evidence_msg_id` (int), `evidence_quote` (string), `resolved_at` (ISO-8601 UTC string).

```json
{
  "event": "directive_resolved",
  "timestamp": "2026-11-30T19:30:10Z",
  "directive_id": "dir-11a2b3c4d5e6",
  "mission_id": "mission-7c31b904d2a1",
  "chat_id": 1001,
  "display_name": "Alex",
  "instruction": "Ask if Alex can cover Friday evening shift.",
  "definition_of_done": "Confirm exact availability for Friday 18:00-22:00.",
  "status": "declined",
  "outcome_summary": "Alex is out of town on Friday.",
  "evidence_msg_id": 412,
  "evidence_quote": "sorry, flying out friday afternoon",
  "resolved_at": "2026-11-30T19:30:10Z"
}
```

---

## 4. Inbound MCP Server (`/mcp`)

Envoy exposes a stateless Streamable HTTP MCP server (`McpStatelessSyncServer`, server info `name: "envoy"`, `version: "0.1.0"`, `capabilities.tools.listChanged = false`) at `ENVOY_MCP_ENDPOINT` (default `/mcp`) implemented in `EnvoyMcpServerConfiguration`.
Its MCP `InitializeResult.instructions` advertises the three-actor boundary (human owner vs. driving agent vs. Envoy DM proxy) and clarifies that driving agents manage autonomy, approve Envoy-created shadow drafts, and dispatch directives rather than sending Telegram messages or authoring shadow drafts directly.

### Call Result & Error Envelope

- **Successful tool call (`isError: false`):**
  returns `CallToolResult` containing both JSON-serialized `text` content and parsed `structuredContent` matching the JSON object.
  All result records use `@JsonInclude(JsonInclude.Include.NON_NULL)` (null fields are omitted).
- **Failed tool call (`isError: true`):**
  returns `CallToolResult` with JSON `text` content `{"error": "<message>"}`.
  When `dispatch_outreach`, `continue_mission`, or `set_chat_directive` fails pre-flight eligibility (`MissionEligibilityException`), the error payload also includes `"ineligible_targets": [ContactEligibility, ...]`.

### Exposed MCP Tools (11 Total)

Every tool's `inputSchema` is an `object` with `additionalProperties: false` and `openWorldHint: false`.

| Tool | Read-Only / Destructive / Idempotent | Arguments (`req` = required, `opt` = optional) | Returns |
| :--- | :--- | :--- | :--- |
| `list_contacts` | `ro` / non-destr / idemp | `chat_ids` (`array[int] \| null`, opt, positive IDs; mutually exclusive with filter params), `tags` (`array[string] \| null`, opt), `mode` (`string \| null`, opt), `paused_only` (`bool \| null`, opt, default `false`), `include_unconfigured` (`bool \| null`, opt, default `false`) | `{"contacts": [McpContactSummary, ...]}` |
| `update_contact_settings` | `rw` / non-destr / idemp | `chat_id` (`int`, req, positive), `tags` (`array[string] \| null`, opt), `mode_override` (`string \| null`, opt), `clear_mode_override` (`bool \| null`, opt, default `false`), `external_peer_id` (`string \| null`, opt), `clear_external_peer_id` (`bool \| null`, opt, default `false`), `availability_windows` (`array[string] \| null`, opt), `allow_emergency_quiet_hours_bypass` (`bool \| null`, opt), `instructions` (`array[string] \| null`, opt), `clear_policy_fields` (`array[enum] \| null`, opt) | `ContactSummary` |
| `set_chat_pause` | `rw` / non-destr / idemp | `chat_id` (`int`, req, positive), `paused` (`bool`, req), `reason` (`string \| null`, opt; req non-blank when `paused=true`, rejected when non-blank and `paused=false`) | `ContactSummary` |
| `dispatch_outreach` | `rw` / non-destr / non-idemp | `targets` (`array[int \| TargetOverride]`, req), `objective` (`string`, req), `definition_of_done` (`string`, req, non-blank), `one_shot` (`bool \| null`, opt, default `false`), `completion_mode` (`string \| null`, opt), `quorum_count` (`int \| null`, opt), `urgency` (`string \| null`, opt), `allow_shadow_drafts` (`bool \| null`, opt), `notify_on_progress` (`bool \| null`, opt), `context_notes` (`string \| null`, opt), `deadline_at` (`string \| null`, opt ISO-8601 UTC) | `MissionDetails` |
| `continue_mission` | `rw` / non-destr / non-idemp | `mission_id` (`string`, req), `updates` (`array[ContinuationUpdate]`, req), `deadline_at` (`string \| null`, opt ISO-8601 UTC), `urgency` (`string \| null`, opt), `allow_shadow_drafts` (`bool \| null`, opt) | `MissionDetails` |
| `cancel_mission` | `rw` / destr / idemp | `mission_id` (`string`, req), `reason` (`string \| null`, opt) | `MissionDetails` |
| `set_chat_directive` | `rw` / non-destr / non-idemp | `chat_id` (`int`, req, positive), `instruction` (`string`, req), `definition_of_done` (`string`, req, non-blank), `one_shot` (`bool \| null`, opt, default `false`), `deadline_at` (`string \| null`, opt ISO-8601 UTC), `trigger_proactive_wake` (`bool \| null`, opt), `urgency` (`string \| null`, opt) | `MissionTargetOutcome` |
| `clear_chat_directive` | `rw` / destr / idemp | `directive_id` (`string`, req) | `MissionTargetOutcome` |
| `get_missions` | `ro` / non-destr / idemp | `mission_id` (`string \| null`, opt, mutually exclusive with `status`), `status` (`string \| null`, opt, mutually exclusive with `mission_id`) | `{"missions": [MissionDetails, ...]}` |
| `resolve_draft` | `rw` / non-destr / non-idemp | `draft_id` (`string`, req), `decision` (`"approve" \| "discard"`, req), `edited_bubbles` (`array[string] \| null`, opt; rejected if non-null when `decision="discard"`) | `ApproveDraftResult \| DiscardDraftResult` |
| `get_envoy_status` | `ro` / non-destr / idemp | *(empty object `{}`)* | `EnvoyStatusSnapshot` |

---

### 4.1 Tool Argument & Result Schemas

#### `list_contacts`

- **Arguments:**
  - `chat_ids` (`array[int] | null`, opt):
    non-empty array of positive Telegram `chat_id` integers (duplicates are deduplicated preserving order) for exact batch pre-flight lookup via `tg-cadence` `/mcp/ro` `get_inbox_status` with `last_human_message_at` reconciliation, emitting `found: false` and `ineligible_reason: "not_found"` for any missing `chat_id`.
    Combining `chat_ids` with `tags`, `mode`, `paused_only: true`, or `include_unconfigured: true` (or passing an empty `chat_ids` array) is rejected (`isError: true`).
  - `tags` (`array[string] | null`, opt — returns contacts containing all specified tags), `mode` (`string | null`, opt — filter by resolved `policy_mode`: `"ignore"`, `"observe_only"`, `"shadow_draft"`, or `"autonomous"`), `paused_only` (`bool | null`, opt, default `false`), `include_unconfigured` (`bool | null`, opt, default `false` — when `true`, merges visible dialogs from `tg-cadence` `/mcp/ro` `get_inbox_status` that have no `chat_settings` row yet).
- **Result (`{"contacts": [McpContactSummary, ...]}`):**
  each `McpContactSummary` contains `chat_id` (int), `found` (bool — always `true` when `chat_ids` is omitted), `configured` (bool), `tags` (array of strings), `autonomy_paused` (bool), `availability_windows` (array of `"HH:MM-HH:MM"` strings — resolved effective windows, `[]` when `found == false`), `allow_emergency_quiet_hours_bypass` (bool — resolved effective flag, `false` when `found == false`), `outreach_eligible` (bool), `shadow_draft_eligible` (bool), and optional (omitted when `null`) `policy_profile` (string — omitted when `found == false`), `policy_mode` (string — resolved `"ignore" | "observe_only" | "shadow_draft" | "autonomous"`, omitted when `found == false`), `ineligible_reason` (string — omitted when `outreach_eligible == true`; otherwise `"not_found"`, `"autonomy_paused"`, `"policy_mode_ignore"`, `"policy_mode_observe_only"`, or `"shadow_draft_only"`), `display_name` (string), `username` (string), `mode_override` (string), `external_peer_id` (string), `autonomy_paused_reason` (string), `paused_at` (ISO-8601 UTC string), `unread_count` (int), `last_message_at` (int — Unix epoch seconds of latest message when dialog metadata is fetched), `instructions_override` (array of strings — chat-level SQLite override only, omitted when unset), and `overridden_fields` (array of canonical MCP-visible leaf paths overridden on that chat in `policy_overrides`, omitted when empty).

#### `update_contact_settings`

- **Arguments:**
  `chat_id` (positive int, required), `tags` (`array[string] | null`, opt — replaces tags when non-null; pass `[]` to clear), `mode_override` (`string | null`, opt — `"ignore" | "observe_only" | "shadow_draft" | "autonomous"`), `clear_mode_override` (`bool | null`, opt, default `false` — mutually exclusive with non-null `mode_override`), `external_peer_id` (`string | null`, opt), `clear_external_peer_id` (`bool | null`, opt, default `false` — mutually exclusive with non-null `external_peer_id`), `availability_windows` (`array[string] | null`, opt — non-empty `"HH:MM-HH:MM"` entries replacing the chat-level `pickup_curve.availability_windows` override), `allow_emergency_quiet_hours_bypass` (`bool | null`, opt — sets the chat-level `pickup_curve.allow_emergency_quiet_hours_bypass` override), `instructions` (`array[string] | null`, opt — replaces the chat-level SQLite `instructions` override), and `clear_policy_fields` (`array[string] | null`, opt — enum values strictly in `["availability_windows", "allow_emergency_quiet_hours_bypass", "instructions"]`, mutually exclusive with setting the same field in the same call).
  Rejects setting a `mode_override` of `"shadow_draft"` or `"autonomous"` when the resulting resolved policy has no runnable model (`model == "none"`).
  Rejects unknown `clear_policy_fields` entries and never exposes or mutates Dashboard-only fields (`toolpack`, `allowed_honcho_scopes`, `model`, `media_rules`, `allow_untagged_active_mode`).
  Validates the combined `(tags, policy_overrides)` state before committing `chat_settings` and `policy_overrides` atomically in a single SQLite transaction, and re-clamps pending wakes for `chat_id` against updated availability or tags.
- **Result (`ContactSummary`):**
  same contact fields as `McpContactSummary` except omitting MCP eligibility fields (`found`, `outreach_eligible`, `shadow_draft_eligible`, `ineligible_reason`).

#### `set_chat_pause`

- **Arguments:**
  `chat_id` (positive int, required), `paused` (bool, required), `reason` (`string | null`, opt — required non-blank when `paused == true`; rejected with `isError: true` if non-blank when `paused == false`).
- **Behavior & Result:**
  - When `paused == true`, sets `autonomy_paused = true`, `autonomy_paused_reason`, and `paused_at = now` in `envoy.db`, cancels pending Envoy burst-settling and wake timers and interrupts any active in-flight turn for `chat_id`, calls `tg-cadence` `/mcp` `cancel_outbound_jobs(chat_id, reason)`, and returns the updated `ContactSummary`.
  - When `paused == false`, clears `autonomy_paused`, `autonomy_paused_reason`, and `paused_at` in `envoy.db` (idempotent if already unpaused) and returns the updated `ContactSummary`.

#### `dispatch_outreach`

- **Arguments:**
  - `targets` (required, non-empty array):
    each item is either a positive `integer` (`chat_id`) or an object `{"chat_id": int (req), "objective": string|null (opt), "definition_of_done": string|null (opt), "one_shot": bool|null (opt)}`.
    Duplicate `chat_id` values are rejected.
  - `objective` (string, required, non-blank).
  - `definition_of_done` (string, required, non-blank):
    explicit condition required before Envoy may resolve a target directive (still overridable per target when a non-blank per-target `definition_of_done` is provided).
  - `one_shot` (`boolean | null`, opt, default `false`):
    set `true` for fire-and-forget announcements or verbatim deliveries that require no peer confirmation (Envoy confirms the `[ONE-SHOT]` directive explicitly only when the turn calls `record_directive_outcome(status="confirmed")` without `evidence_msg_id` and commits an outbound write or `save_shadow_draft` — annotating `outcome_summary` with `(shadow_draft=<draft_id>, pending owner approval)` in `shadow_draft` mode — and never on `noop`, `escalate_to_owner`, `[human_takeover_active]`, or unrelated replies);
    leave `false` (default) for reply-awaiting outreach where Envoy enforces post-directive `origin == "peer"` `evidence_msg_id` validation before resolving.
  - `completion_mode` (`string | null`, opt):
    `"collect_all"` (default when null/blank), `"require_all_confirmed"`, `"quorum_confirmed"`, or `"first_confirmed"` (parsed as `completion_mode: "quorum_confirmed"` with `quorum_count: 1`).
  - `quorum_count` (`integer | null`, opt):
    required confirmation count when `completion_mode == "quorum_confirmed"` (defaults to `1`, must be in `1..targets.size()`).
  - `urgency` (`string | null`, opt):
    `"immediate"` (0s base + 5s/target stagger, `EMERGENCY` wake bypassing quiet hours — use only when the owner explicitly wants to message right now during quiet hours), `"urgent"` (10s base + 20s/target stagger, clamped to availability windows), or `"normal"` (default; 30s base + 120s/target stagger, clamped to availability windows).
    If a proactive wake fires while `human_active_in_chat_recently` is `true` and active directives remain on that chat, Envoy defers and reschedules the wake (`envoy.scheduler.proactive-takeover-defer-delay`, default `2m`, preserving quiet-hours clamping for non-`immediate` urgencies) instead of silently dropping it.
  - `allow_shadow_drafts` (`boolean | null`, opt, default `false`):
    allow targets whose eligibility is `shadow_draft_eligible` without `outreach_eligible`.
  - `notify_on_progress` (`boolean | null`, opt, default `false`):
    emit `directive_resolved` webhooks as individual target directives resolve.
  - `context_notes` (`string | null`, opt).
  - `deadline_at` (`string | null`, opt, ISO-8601 UTC timestamp).
- **Pre-flight all-or-nothing rule:**
  checks every target via `MissionService`'s pre-flight eligibility evaluation (matching `list_contacts(chat_ids)` semantics);
  if any target is ineligible, creates zero mission/directive rows and returns `isError: true` with `error` and `ineligible_targets`.
- **Result (`MissionDetails`):**
  `mission_id`, `objective`, `definition_of_done`, `completion_mode`, `quorum_count` (opt), `urgency`, `notify_on_progress`, `context_notes` (opt), `status` (`"active" | "completed" | "failed" | "deadline_exceeded" | "cancelled"`), `deadline_at` (opt), `report_summary` (opt), `created_at`, `updated_at`, `completed_at` (opt), `directives` (array of `MissionTargetOutcome`).

#### `continue_mission`

- **Arguments:**
  - `mission_id` (string, required).
  - `updates` (required, non-empty array of objects):
    `{"chat_id": int (req), "instruction": string|null (opt), "objective": string|null (opt), "definition_of_done": string|null (opt), "one_shot": bool|null (opt)}`.
    If `instruction` is blank/omitted, falls back to `objective`, then to the reopened mission's `objective`.
    If `definition_of_done` is blank/omitted, falls back to the reopened mission's `definition_of_done` (rejected if both are blank).
    `one_shot` defaults to `false` when omitted.
  - `deadline_at` (`string | null`, opt, ISO-8601 UTC).
  - `urgency` (`string | null`, opt: `"immediate" | "urgent" | "normal"`; defaults to existing mission `urgency`).
  - `allow_shadow_drafts` (`boolean | null`, opt, default `false`).
- **Behavior & Result (`MissionDetails`):**
  validates all update targets up front, reopens the mission for continuation, cancels pending mission wakes and supersedes active directives for those `chat_id`s as `"cancelled"` (`"Superseded by continue_mission"`), inserts fresh `"active"` directives, schedules staggered wakes, and returns updated `MissionDetails`.

#### `cancel_mission`

- **Arguments:**
  `mission_id` (string, required), `reason` (`string | null`, opt — defaults to `"Cancelled by owner"`).
- **Behavior & Result (`MissionDetails`):**
  if the mission is `"active"`, cancels pending wakes, resolves active directives to `"cancelled"`, updates mission status to `"cancelled"`, emits `mission_completed` (`outcome: "cancelled"`), and returns `MissionDetails`.
  If the mission is already non-active, returns its current `MissionDetails` without modifying state or emitting a duplicate webhook.

#### `set_chat_directive`

- **Arguments:**
  `chat_id` (positive int, required), `instruction` (non-blank string, required), `definition_of_done` (non-blank string, required), `one_shot` (`boolean | null`, opt, default `false` — set `true` for fire-and-forget announcements/verbatim sends requiring no peer reply so Envoy confirms when the turn explicitly records `outcome="confirmed"` alongside a committed outbound write or `save_shadow_draft`, annotating `outcome_summary` with `(shadow_draft=<draft_id>, pending owner approval)` when drafted; leave `false` when awaiting a peer reply), `deadline_at` (`string | null`, opt ISO-8601 UTC), `trigger_proactive_wake` (`boolean | null`, opt, default `false`), `urgency` (`string | null`, opt: `"immediate" | "urgent" | "normal"` [default]).
- **Result (`MissionTargetOutcome`):**
  `directive_id`, `chat_id`, `display_name` (opt), `instruction`, `definition_of_done`, `one_shot` (bool), `status` (`"active"` initially), `outcome_summary` (opt), `evidence_msg_id` (opt), `evidence_quote` (opt), `wrap_up_only` (bool), `deadline_at` (opt), `created_at`, `resolved_at` (opt).
  When `trigger_proactive_wake` is `true`, enforces contact eligibility (throwing `MissionEligibilityException` on failure) and schedules a proactive wake (`directive:<directive_id>`).

#### `clear_chat_directive`

- **Arguments:**
  `directive_id` (string, required).
- **Result (`MissionTargetOutcome`):**
  cancels any pending wake for the directive, resolves it to `"cancelled"` (`outcome_summary: "Cleared by owner"`), re-evaluates its parent mission if one exists and is `"active"` (emitting `mission_completed` if finalized), and returns the updated `MissionTargetOutcome`.

#### `get_missions`

- **Arguments:**
  `mission_id` (`string | null`, opt — fetch a specific mission; mutually exclusive with non-blank `status`), `status` (`string | null`, opt — filter by `"active"`, `"completed"`, `"failed"`, `"deadline_exceeded"`, or `"cancelled"`; returns all when both are omitted/blank).
  Providing both non-blank `mission_id` and non-blank `status`, or passing an unknown `mission_id`, returns `isError: true` (`"mission_id and status are mutually exclusive"` or `"Mission not found: <id>"`).
- **Result (`{"missions": [MissionDetails, ...]}`):**
  uniform envelope containing an array of `MissionDetails` objects (1-element array when `mission_id` is supplied; matching `MissionDetails` shape from `dispatch_outreach`).

#### `resolve_draft`

- **Arguments:**
  `draft_id` (non-blank string, required), `decision` (enum `"approve" | "discard"`, required), `edited_bubbles` (`array[string] | null`, opt — replaces the stored draft bubbles when `decision == "approve"` and non-null/non-empty; rejected with `isError: true` if non-null when `decision == "discard"`).
- **Behavior & Result:**
  - When `decision == "approve"`, verifies the draft is `"pending"`, mints a single-chat `"rw"` token via `tg-cadence` `/mcp` (`mint_dialog_token(chat_id, mode="rw")`), sends the effective bubbles via `tg-cadence` `/mcp/dialog` `send_message(..., mark_read=true)`, marks the draft `"approved"`, and returns `ApproveDraftResult` (`draft_id`, `chat_id`, `status` `"approved"`, `job_id`, `job_status`, `queue_position` int, `bubbles_count` int, `bubbles` array of strings).
  - When `decision == "discard"`, marks the draft `"discarded"` without sending anything to Telegram and returns `DiscardDraftResult` (`draft_id`, `chat_id`, `status` `"discarded"`).

#### `get_envoy_status`

- **Arguments:**
  empty object `{}`.
- **Result (`EnvoyStatusSnapshot`):**
  ```json
  {
    "timestamp": "2026-11-30T19:50:00Z",
    "active_cache_sessions": 3,
    "active_dialog_actors": 1,
    "pending_wakes": 2,
    "pending_shadow_drafts": 1,
    "active_missions": 1,
    "telemetry_24h": {
      "turn_count": 42,
      "input_tokens": 18500,
      "output_tokens": 4120,
      "reasoning_tokens": 320,
      "cache_creation_input_tokens": 12000,
      "cache_read_input_tokens": 240000,
      "cache_hit_ratio": 0.8872,
      "cost_rub": 64.15,
      "cost_usd": 0.1425
    }
  }
  ```
