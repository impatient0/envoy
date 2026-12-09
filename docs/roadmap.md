---
description: Directional post-MVP roadmap and multi-slice epics for Envoy.
---

# Roadmap

<!-- Directional only: multi-milestone goals and rough sequencing, never normative and never dispatched directly. Use /ground to decompose an item into concrete slices in docs/backlog.md. -->

This document tracks directional post-MVP initiatives and multi-slice epics for Envoy;
concrete slice-level work lives in [`docs/backlog.md`](backlog.md) and normative contracts live in [`docs/adr/README.md`](adr/README.md).

## Post-MVP Validation & Quality (M5)

- **Per-Chat Sticker & Emoji Pragmatics Library (`send_sticker` + Context-Grounded Emojis, Cadence Protocol `v1.7` + Envoy)** ([`docs/cadence-protocol.md`](cadence-protocol.md)):
  Adds context-aware sticker sending and emoji usage without relying on bare symbol lists or frequency counts, since authentic sticker and emoji usage (for example, ironic `✨` versus sincere warmth) depends heavily on local memes, meta-irony, and per-chat history.
  Expected multi-slice scope (ground via `/ground` before dispatch):
  - **Connector sticker/emoji context sampling & `send_sticker` (`tg-cadence` / Cadence Protocol):**
    mirror stable sticker identifiers/pack metadata alongside surrounding message context windows in `messages.db`, expose a read-only `/mcp/ro` helper for sampling historical owner-sent stickers and recurring emojis with their surrounding turns per chat, and add a scoped `/mcp/dialog` `send_sticker` write tool respecting normal pacing, `human_takeover`, and `READ_ONLY_MODE` invariants.
  - **Envoy per-chat sticker & emoji pragmatics library and bounded tool exposure:**
    periodically or on-demand summarize each owner-used sticker's visual appearance and each recurring emoji's pragmatic/ironic register into a compact per-chat catalog, ground a bounded subset in Block 2 (or via a read-only lookup tool) without bloating cache prefixes, and expose `send_sticker` only when a chat actually has a grounded sticker library.
- **LLM Dialog Representation Consistency Audit & A/B Evaluation** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`docs/replay-eval.md`](replay-eval.md)):
  Speculative research initiative to audit how conversations are formatted across Block 3 history, Block 2 curated style excerpts, Block 4 incoming bursts, and outbound tool calls (`send_message.bubbles`, `send_reaction`), and evaluate whether aligning context representation more closely with the structured tool-call output shape improves reply fidelity and voice transfer.
  Requires careful A/B testing via `ReplayEvalCli` before committing to any prompt-format migration.

## Multi-Messenger Transport Decoupling (Cadence Protocol v2)

- **Multi-connector Envoy runtime (one Envoy instance serving multiple Cadence-compatible messengers)** ([`docs/cadence-protocol.md`](cadence-protocol.md), [ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Decouples Envoy from `tg-cadence` and Telegram-specific assumptions so a single Envoy instance can serve multiple heterogeneous messenger connectors (for example, Telegram, WhatsApp, Signal, Slack, or Matrix) implementing the Cadence Protocol concurrently.
  Expected multi-wave scope (ground via `/ground` into concrete slices and a settled protocol `v2` ADR before dispatch):
  - **Opaque string IDs & composite `(connector_id, chat_id)` keys:**
    migrate `chat_id` and `msg_id` from positive integers to opaque strings paired with a `connector_id` across SQLite operational tables (`chat_settings`, `policy_overrides`, `admin_contact_favorites`, `honcho_watermarks`, `media_artifacts`, `surfaced_aborts`, `scheduled_wakes`, `shadow_drafts`, `directives`, `turn_telemetry`), `PolicyCatalog` `chat_overrides`, `DialogActorCoordinator`, `ScheduledWakeService`, `MissionService`, and Envoy's Hermes `/mcp` server;
    replace monotonic integer `msg_id` ordering assumptions with opaque sync cursors or `(timestamp, msg_id)` watermarks.
  - **Connector registry & multi-connector routing:**
    replace the single `envoy.tg-cadence.*` / `POST /webhooks/tg-cadence` wiring with a named connector registry (`envoy.connectors.<connector_id>.*`, `POST /webhooks/cadence/{connector_id}` plus `v1` compatibility alias) routing webhooks, `/mcp` token minting, `/mcp/ro` passive Honcho sync, and HTTP media downloads to the owning connector.
  - **Channel-scoped Honcho namespaces & neutral prompts/headers:**
    replace hardcoded `tg_` / `tg_dm_` Honcho prefixes in `HonchoPeerIdResolver` with per-connector channel prefixes (`<connector_id>_dm_<chat_id>`), neutralize Telegram/`tg-cadence` wording in `dm-runtime-rules.md` and `dialog-tools.yaml`, accept generic `X-Cadence-Media-Type` / `X-Cadence-Thumb` headers alongside `X-Tg-Cadence-*`, and support optional connector capability flags (for example, synchronous sends without `get_job_status` polling or connectors omitting `send_reaction`, `edit_message`, or `get_style_profile`).

## Owner Control-Plane Decoupling

- **Neutral owner control-plane naming with Hermes Agent as reference consumer** ([`docs/owner-control-protocol.md`](owner-control-protocol.md), [`docs/deployment.md`](deployment.md), [ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  The owner-facing wire seam is already generic (V2 HMAC-signed outbound JSON webhooks plus an inbound Bearer-guarded Streamable HTTP MCP server) and specified canonically in [`docs/owner-control-protocol.md`](owner-control-protocol.md);
  only names, configuration keys, and ADR wording still assume Hermes Agent, which is cosmetic until a second consumer exists.
  Triggered when a non-Hermes owner control plane is actually integrated, or batched into the Cadence Protocol v2 connector-registry wave (which already renames configuration keys and webhook paths), whichever comes first;
  ground via `/ground` and settle naming and alias compatibility in an ADR before dispatch, since it changes configuration contracts:
  - **Neutral configuration & code naming:**
    rename `envoy.hermes.*` / `HERMES_WEBHOOK_URL` / `HERMES_WEBHOOK_SECRET` and `Hermes*` classes (`HermesWebhookClient`, `HermesWebhookEvent`, `HermesShadowDraftNotifier`) to control-plane-neutral names with deprecated aliases for one release.
  - **Neutral ADR wording:**
    replace Hermes-specific wording in ADR 0002 / ADR 0004 decisions with control-plane terminology, keeping Hermes as the documented reference implementation.

## Cross-Service Memory & Mission Autonomy

- **Hermes periodic daily-status briefing into `personal_shareable` Honcho scope** ([`docs/deployment.md`](deployment.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md)):
  Sequenced after a permanent production deployment (building on Honcho Scopes and Hermes MCP/webhook integration verified in M4.2);
  allows Hermes (which holds trusted private owner context) to periodically publish a pre-sanitized, 2–3 sentence public-safe daily status note into the `personal_shareable` Honcho scope so `friend` Envoys can ground casual *"how was your day"* replies without exposing raw private Hermes sessions.
- **Bounded Envoy Mission Supervisor (internal multi-round mission coordinator)** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered only if live multi-round Hermes-as-Coordinator missions in production prove too slow or noisy;
  adds a bounded internal coordinator scoped strictly to a single `mission_id`'s sanitized `outcome_summary` structs (never raw peer chat transcripts) that can issue follow-up directive rounds without waking Hermes between rounds.

## Operator UX & Policy Management

- **Dashboard Post-Launch Extensions (Owner Profile Editor & Model Picker)** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Extends the embedded 3-Tier Behavioral Control Dashboard with editable Owner Profile (`config/owner-profile.md`) management with Block 1 cache-invalidation awareness and a provider-backed search-as-you-type model picker (Read-only 4-Block Prompt Inspector and 3-Tier Pacing Workbench completed).
- **Full Dashboard CRUD for Structural `policies.yaml` Entities (Profiles, Modifiers, & Toolpacks)** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Gradually eliminates remaining `policies.yaml`-only and read-only surfaces in the Dashboard so operators can create and delete `primary_profiles` and `modifiers`, create and edit `toolpacks`, and manage any remaining YAML-only settings directly from the control panel.
  Requires amending [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)'s overlay-only structural boundary via `/ground` to define how SQLite-created/deleted entities and toolpack edits coexist with `/app/config/policies.yaml:ro` baselines, hot reloads, and drift quarantine.
  Both backend validation and the Dashboard UI must strictly prevent adding `ToolpackShaper.FORBIDDEN_LLM_TOOLS` (`get_job_status`, `get_message_media`, `leave_chat`, `cancel_outbound_jobs`) to any toolpack and keep toolpacks unreachable from `/mcp` (optional advisory UI warnings for empty or unusual toolpacks may be considered during grounding).

## Completed Milestones

- **Prompt Framing Overhaul, Cadence Protocol `v1.7` Style Candidates, Async LLM Style Curator (`S1`–`S3`), & Native `GoogleGeminiLlmClient`** ([ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across two waves plus Phase 1 Gemini wire hardening:
  Block 1–3 prompt framing overhaul (`owner (human):` / `envoy (proxy):`, explicit Block 2 owner-vs-peer framing, rebalanced `dm-runtime-rules.md`, enriched `friend` profile instructions) (`S1`), native `GoogleGeminiLlmClient` (`/v1beta/models/{model}:generateContent` with `thoughtsTokenCount`, `cachedContentTokenCount`, and multi-round `thoughtSignature` preservation across both native Gemini and OpenAI-compat gateways), and Cadence Protocol `v1.7` `StyleProfile` cutover + Flyway `V8__chat_style_profiles.sql` + `defaults.style_curator` + async `StyleProfileCuratorService` with verbatim raw-candidate reconstruction, targeted `CacheSession` eviction, `/admin/api/contacts/{chatId}/style-profile` (`GET` + `POST /refresh`), and `ReplayEvalCli` curated/fallback reporting (`S3`).

- **Cadence Protocol `v1.6` (Envoy-Owned Behavioral Takeover Blackouts, Un-Suppressed Peer Events, Draft Takeover Signal, & Structured Per-Bubble Quote-Replies, Waves 1–3, `E1`–`E4`)** ([ADR 0011](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across three waves plus live visual polish:
  3-tier `takeover_cooldown` policy block (`outgoing_message: 15m` / `0s` on `instant_pickup`, `read_receipt: 2m`, `draft: 3m`) + in-memory `TakeoverBlackoutRegistry` + `human_takeover_until` / `"draft"` telemetry (`E1`), lockstep structured per-bubble `send_message.bubbles` and `OutboundJobRecord.bubbles` across `dialog-tools.yaml`, `dm-runtime-rules.md`, `DialogClient`/`DialogMcpClient`, `DialogTurnRunner`, `PromptAssembler`, and `HistoricalReplayEvaluator` (`E4`), unified `MacroAvailabilityPlanner` blackout clamping + 3-invariant live-owner emergency race guard (`CancelReason.HUMAN_TAKEOVER`, `~5s` mechanical fuse floor, turn-entry guards) + `DELETE /admin/api/contacts/{chatId}/takeover-blackout` + Force Wake blackout auto-clear + `ScheduledWakeServiceIntegrationTest` hardening (`E2`), and Dashboard UI controls (1s live countdowns, `LiveMonitorTab` blackout banner & Clear Blackout button, per-bubble quote chips, pending-wake clamp badges, unified `ContactsPage` wake-countdown + joined constraint pills, and 3-tier `takeover_cooldown.*` editor) (`E3`).

- **Live Contact Monitor Post-`v1` (SSE Push, Live Typing Status, Brief Manual Takeover, & 7-Day Volume Sort over Cadence Protocol `v1.5`, Waves 1–3, `S1a`–`S2c`)** ([ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0006 §4](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across three waves:
  delayed-burst reactive-ack guard (`S1a`), typed `CancelReason` turn interruptions with auto-clearing banners and interleaved `Recent Turn Events` timeline (`S1b`), Cadence Protocol `v1.5` `daemon_activity` push webhooks + `ConnectorActivityCache` + pre-ingress `peer_typing` observability + snapshot-based SSE stream (`GET /admin/api/contacts/{chatId}/live/stream`) with automatic 3s polling fallback (`S2a`), opt-in 7-day `volume_window_days` + SQLite `media_artifacts` STT transcript join and Contacts 7-day volume sort (`S2b`), and brief manual takeover (`TgCadenceControlClient.sendHumanMessage`, in-memory `ComposingHoldRegistry`, `POST /admin/api/contacts/{chatId}/{compose-hold,send-human}`, `409 composing_hold_active` Force Wake guard, same-second-safe `reconcileHumanMessage` auto-unpause, and focus-bound `LiveMonitorTab` manual composer with quote-reply and smooth collapse/expand animation) verified against live `tg-cadence` (`S2c`).

- **Live Contact Monitor & Control Plane (`v1`, Waves 1–3, `LM1`–`LM3`) & Immediate Wake Bypass** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Completed across three waves plus prerequisite fixes:
  unconditional quiet-hours bypass for owner-initiated `"immediate"` proactive wakes, bounded in-memory `ChatActivityTracker`, `DialogActorCoordinator` inspection and granular `cancelChat` (also closing the `pauseChat` in-flight turn race), `IncomingBurstSettler` peek/flush, `LiveContactService`, authenticated `/admin/api/**` endpoints (`GET /admin/api/live/summary`, `GET /admin/api/contacts/{chatId}/{live,messages}`, `POST /admin/api/contacts/{chatId}/{wake,cancel-turn}`, `DELETE /admin/api/contacts/{chatId}/session`, `POST /admin/api/drafts/{draftId}/approve`, `DELETE /admin/api/drafts/{draftId}`, and `404`/`409` `{"error","code"}` handling), and the React `LiveMonitorTab` + `ContactsPage` live badges + `OverviewPage` clickable KPI drill-downs with disposable `/mcp/ro` preview stub.

- **3-Tier GUI Pacing Curve Fitting & Auto-Fit Workbench (Waves 1–3, `P1a`–`P3`)** ([ADR 0008](adr/0008-pacing-workbench-and-three-tier-focus.md), [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across three waves:
  3-tier behavioral `focus.*` inheritance (7 relationship-dependent fields across `defaults` → `primary_profile` → `modifier` → `chat`), `/mcp/ro` `get_pacing_history` client (`TG_CADENCE_RO_TOKEN`) with loopback interop, session-level `origin == "daemon"` exclusion (`>= 1h` idle boundaries, per-session baseline reset, unbiased duty-cycle denominator), human-concept macro mapping (`Cold Pickup Range`, `Chat Engagement`, `Warm-Up Eagerness`) & preview-only bounded Auto-Fit (`KS + 0.15 * log10_W1 + 0.01 * anchor_L2`) behind `/admin/api/pacing/{simulate,autofit}` with warning-only 2-level sufficiency guardrails and 5m LRU history cache, and the zero-dependency React SVG 3-Tier Pacing Workbench UI (shared `UnderlineTabs`, live throttled sliders, animated log-scale ECDF with Saved Baseline ghost curve, quantile & regime strip, and on-demand 3-track single-seed Timeline Inspector).

- **3-Tier Behavioral Control Dashboard (Stages 1–2, Waves 1–4, E1–E4)** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`docs/deployment.md`](deployment.md)):
  Completed across four waves:
  Flyway `V6__policy_overrides.sql` (leaf-path EAV `policy_overrides`, unified per-chat `mode`, `scheduled_wakes.raw_wake_at`), `CompositePolicyCatalogProvider` with single-field drift quarantine, provenance, and effective YAML export, exact pending-wake re-clamping, Owner Control Protocol `v1.3` selective `/mcp` overrides (`16` tools), authenticated `/admin/api/**` REST API (`ENVOY_ADMIN_TOKEN`, `HttpOnly; SameSite=Strict` signed cookie + Bearer auth, CSRF guard, login rate limit, canonical schema field descriptions), and the embedded modular **React + TypeScript + Vite + Tailwind v4** Dashboard SPA (`frontend/`, `AdminUiController`, `ENVOY_ADMIN_UI_ENABLED` toggle, 4 APCA-verified palettes × System/Light/Dark, multi-stage `Dockerfile` + GHCR CI gate, and `scripts/preview-dashboard.sh`).

- **M5.1 — Offline Historical Replay Eval Harness & 2026-12-02 Live-Trial Polish** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across 3 waves: preset-aware `ReasoningEffort` (`OPENROUTER` `reasoning`, `MOONSHOT` `thinking: disabled`), wire-stable Block 3 `USER` cache serialization, `LlmUsage` (`costUsd`, `reasoningTokens`), legacy `DelayedBurstTrigger` / `DelayedBurstWakePayload` cleanup, Micrometer + structured `INFO` lifecycle logging + Bearer-guarded `/actuator/metrics` + Flyway `V5` `turn_telemetry` + Owner Control Protocol `v1.2`, standalone teacher-forced `ReplayEvalCli` (`com.impatient0.envoy.eval`), and Weibull-shaped decaying-focus survival holds (`hold_shape`), saturating outbound boosts, Cadence Protocol `v1.3` `typing_delay_sec` char-scaled read beat, `active_outbound_job` Block 4 visibility, `reply_to_msg_id` guidance, and duplicate-`EMERGENCY` urgency guards.
- **Envoy-Owned Contact Settings, 3-Tier Access Mode, & Cadence Protocol `v1.2` Cutover** ([ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md)):
  Completed across Wave 1 (`tg-cadence` slices T1–T2: pure 8-column mirror `contacts` + `last_human_message_at`, static `DENYLISTED_CHAT_IDS`/`ALLOWED_CHAT_IDS`/`READ_ONLY_MODE` fuses, `"control"` token mode, caller-scoped `mint_dialog_token`, mechanical `cancel_outbound_jobs`, tokenless `peer_message` webhooks) and Wave 2 (`envoy` slices E1–E3: Flyway `V4__chat_settings.sql` + `ContactSettingsService`, 3-tier `mode`/`typing_patience` + `modifiers.shadow` + `allow_untagged_active_mode`, `TG_CADENCE_CONTROL_TOKEN` / `TgCadenceControlClient`, fast ingress filtering, scoped `"ro"`/`"rw"` token minting, Envoy-owned pause latch with `last_human_message_at` reconciliation, Owner Control Protocol `v1.1` `/mcp` contact tools, and decoupled `OfflinePacingSimulator`).
- **Human-Natural Presence & Cross-Repo Delay-Boundary Overhaul (M5)** ([ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  Completed across Stage 1 (`tg-cadence` slices T1–T3) and Stage 2 (`envoy` slices E1–E3: raw V2-signed webhooks and typing-aware burst settler, unified probabilistic `focus` attention engine with closed-form survival holds, 3-mode `early_read_before_llm`, unified `semantic_classifier` / `TurnPacingClassifier`, and pure-Java offline `messages.db` pacing simulator).
