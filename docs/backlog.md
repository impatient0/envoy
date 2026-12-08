---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-07 commit=ee85231 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Cadence Protocol `v1.6` — Slice `E1` (Wave 1, parallel with `E4`): 3-Tier `takeover_cooldown` Policy, `TakeoverBlackoutRegistry`, & Takeover Telemetry** ([ADR 0011 §1–§2](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java`](../src/main/java/com/impatient0/envoy/webhook/ConnectorActivityCache.java), [`src/main/java/com/impatient0/envoy/mcp/ReadChatResponse.java`](../src/main/java/com/impatient0/envoy/mcp/ReadChatResponse.java)):
  Add the top-level 3-tier `takeover_cooldown` block (`outgoing_message: 15m` with `0s` on `instant_pickup`, `read_receipt: 2m`, `draft: 3m`) across `config/policies.yaml`, `PolicyCatalog`, `PolicyLoader`, `ResolvedPolicy`, `PolicyResolver`, `PolicyOverrideSchema` (not `/mcp`-writable), and `CompositePolicyCatalogProvider`;
  introduce in-memory `TakeoverBlackoutRegistry` (mirroring `ComposingHoldRegistry`, zero Flyway migration) tracking per-chat `blackoutUntil`, `triggerReason`, and `startedAt`;
  add optional nullable `human_takeover_until` (Unix epoch seconds) to `HumanTakeoverWebhookPayload` and `ReadChatResponse`, and update `ConnectorActivityCache` to decay cached `humanActiveInChatRecently` against `human_takeover_until` without polling;
  verify with `./mvnw test`.
- **Cadence Protocol `v1.6` — Slice `E4` (Wave 1, parallel with `E1`; lockstep with `tg-cadence` `v1.6` for live loopback): Structured Per-Bubble `send_message` & `OutboundJobRecord`** ([ADR 0011 §1, §4](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`src/main/resources/tools/dialog-tools.yaml`](../src/main/resources/tools/dialog-tools.yaml), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/java/com/impatient0/envoy/mcp/OutboundJobRecord.java`](../src/main/java/com/impatient0/envoy/mcp/OutboundJobRecord.java), [`src/main/java/com/impatient0/envoy/mcp/DialogClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
  Cut over Envoy's LLM-facing `send_message` tool (`dialog-tools.yaml`, `dm-runtime-rules.md`), `DialogTurnRunner`, `DialogClient` / `DialogMcpClient`, `OutboundJobRecord`, and `PromptAssembler` from `text` + top-level `reply_to_msg_id` to structured `bubbles: list[{ text: string, reply_to_msg_id?: integer }]` (leaving `aborted_draft.sent_bubbles`/`unsent_bubbles` as `list[str]` and `save_shadow_draft` unchanged);
  verify with `./mvnw test` (requires sibling `../tg-cadence` updated to `v1.6` when `TgCadenceCrossSdkLoopbackTest` runs).
- **Cadence Protocol `v1.6` — Slice `E2` (Wave 2, after `E1`): Unified Blackout Availability, 3-Invariant Emergency Race Guard, Admin Clear API, & Wake Integration Test Hardening** ([ADR 0011 §3, §5](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`src/main/java/com/impatient0/envoy/scheduler/MacroAvailabilityPlanner.java`](../src/main/java/com/impatient0/envoy/scheduler/MacroAvailabilityPlanner.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java`](../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java`](../src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java)):
  Unify `TakeoverBlackoutRegistry` with recurring `availability_windows` in `MacroAvailabilityPlanner` and `ScheduledWakeService` (`isAvailable`, `clampToAvailability`, `reclampPendingWakes`, `pollDueWakes`, uniform `shouldBypassAvailability`);
  enforce the 3-invariant live-owner race guard (cancel pre-takeover bursts, pending `incoming_burst` wakes, and in-flight pre-commit turns with `CancelReason.HUMAN_TAKEOVER` on any `human_takeover`; floor `EMERGENCY` bypass against `ConnectorActivityCache`'s active `~5s` `human_takeover_until`; retain `DialogTurnRunner` turn-entry guards);
  auto-clear Envoy's behavioral blackout on `LiveContactService.forceWake`, add `DELETE /admin/api/contacts/{chatId}/takeover-blackout` (clearing blackout + running `reclampPendingWakes` + publishing SSE), expose `takeover_blackout_until`, `takeover_blackout_reason`, and pending-wake `clamp_reason` (`"quiet_hours" | "takeover_blackout" | "both"`) on live DTOs, and harden the tight `3s` polling window in `ScheduledWakeServiceIntegrationTest.webhookReturns202ImmediatelyWhileAsyncUrgencyClassifierAcceleratesEmergencyWake`;
  verify with `./mvnw test`.
- **Cadence Protocol `v1.6` — Slice `E3` (Wave 3, after `E2` and `E4`): Dashboard Takeover Blackout Controls, Clamp Badges, 3-Tier Cooldown Editor, & Per-Bubble Job Quotes** ([ADR 0011 §4, §5](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx)):
  Update frontend API types and UI to render the active takeover-blackout banner/countdown + trigger reason + one-click "Clear Blackout" button (`DELETE /admin/api/contacts/{chatId}/takeover-blackout`), pending-wake clamp-cause badges (`quiet hours` / `takeover blackout` / `both`), structured `active_outbound_job.bubbles` with per-bubble quote chips in `LiveMonitorTab`, compact takeover-blackout live badges in `ContactsPage`, and 3-tier `takeover_cooldown.*` fields in `PolicyFieldEditor`;
  verify with `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Model `defaults.burst_settle.media_grace` and in-chat `settleElapsedSec` `read_beat` deduction in `OfflinePacingSimulator`** ([ADR 0005 §1, §3](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java)):
  Update `settleNextBurst` and `computeInChatReadBeatSec` in `OfflinePacingSimulator` to reflect `defaults.burst_settle.media_grace` (`photo`/`video`/`document`) and deduct in-chat settle elapsed time down to the `0.5s` floor;
  verify with `./mvnw test`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

*(None currently.)*

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Owner Control Protocol `v2` `/mcp` Tool-Surface Consolidation (`16 -> ~11-12` tools)** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`docs/roadmap.md`](roadmap.md#owner-control-plane-decoupling)):
  - **Open decision:**
    Slice E4 (3-Tier Behavioral Control Dashboard) has landed on `main`;
    confirm whether to approve the breaking Owner Control Protocol `v2` tool merges now or batch them with Owner Control-Plane Decoupling:
    - Merge `list_missions` + `get_mission_status` into `get_missions(mission_id?, status?)`.
    - Merge `pause_chat` + `resume_chat` into `set_chat_pause(chat_id, paused, reason?)`.
    - Merge `approve_draft` + `discard_draft` into `resolve_draft(draft_id, decision, edited_bubbles?)`.
    - Fold `check_contacts_eligibility` into `list_contacts(chat_ids=[...])` with eligibility fields.
    - Retire `reload_policies` from `/mcp` in favor of automatic `mtime` reload and `/admin/api/policies/reload`.
- **Provider-backed search-as-you-type model picker for Dashboard model fields** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java`](../src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java), [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx)):
  - **Open decision:**
    Hand-roll provider catalog fetchers for `openrouter`, `google`, and `anthropic` (plus configured `model-routes` aliases), cache fetched model lists in SQLite, and expose a search-as-you-type admin query endpoint backing a Dashboard combobox for `model`, `stt_model`, `vision_summary_model`, and `semantic_classifier.model` that still accepts arbitrary free-text input and per-field sentinel values (`"none"`, `"same"`, blank `""`);
    decide the Flyway `V8` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
- **Dashboard Owner Profile (`config/owner-profile.md`) Editor** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java`](../src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java), [`docs/deployment.md`](deployment.md)):
  - **Open decision:**
    `PromptResourceLoader` currently loads `config/owner-profile.md` once at startup from read-only `/app/config` into prompt-cache Block 1;
    decide whether Dashboard edits should live as a SQLite override layered over `config/owner-profile.md` (preserving `/app/config:ro`) and whether saving should immediately evict active `CacheSession`s or take effect on each chat's next cold wake.

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

- **Normalize `/admin/api/contacts/{chatId}` resource/parameter naming (`/chats/{chatId}` or `/contacts/{contactId}`)** ([ADR 0007 §5](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java)):
  Triggered if a future breaking `/admin/api/v2` cleanup pass is undertaken;
  until then, all Admin REST routes keep the established `/admin/api/contacts/{chatId}` convention for consistency.
- **Dashboard Custom Theme Builder & Scoped Sparse YAML Patch Editor** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Triggered if operators outgrow the 4 curated APCA-verified palettes (`Nordic Slate`, `Warm Stone`, `Mist Cobalt`, `Porcelain Plum`) or need bulk text-based overrides for a single scope beyond the structured 3-tier forms and read-only Effective YAML preview.

- **M5.1 LLM-as-judge rubric scorer (`--judge-model`) & `--mode simulated-peer` continuation** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`docs/roadmap.md`](roadmap.md#post-mvp-validation--quality-m5)):
  Triggered if large-scale prompt/model configuration sweeps or aggressive cost-optimization grids exceed what manual Markdown review and agent-assisted transcript inspection can cover sustainably, or if multi-turn divergence recovery must be benchmarked in closed-loop peer simulation.
- **Suppress MCP SDK `2.2.0` background `re-initializing` `onErrorDropped` noise on HTTP 404 session resets** ([`src/main/java/com/impatient0/envoy/mcp/McpTransportSupport.java`](../src/main/java/com/impatient0/envoy/mcp/McpTransportSupport.java)):
  Triggered if an upstream `io.modelcontextprotocol.sdk:mcp` release adds a cancellation/suppression hook or if `Operator called default onErrorDropped: Client failed to initialize re-initializing` log noise on connector restarts becomes operationally distracting.

- **Hermes `media_thumbnail` visual preview bridge** ([`docs/deployment.md`](deployment.md), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered once Envoy runs in a permanent production deployment and the owner wants Envoy's base64 escalation thumbnails rendered visually inside Hermes Telegram alerts (via a Hermes webhook `--script` or media-inspection helper) rather than text-only summaries.
- **Self-hosted SearXNG `WebSearchClient` adapter & live integration test** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered once a self-hosted SearXNG instance is deployed alongside Envoy;
  adds a `searxng` provider implementation behind the existing `WebSearchClient` SPI plus an opt-in `@Tag("live")` verification test against the self-hosted endpoint.
- **Local `faster-whisper` `SpeechToTextClient` adapter** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered if benchmarking self-hosted Whisper on the production host demonstrates acceptable accuracy/latency and meaningful cost savings over cloud Gemini 3 Flash;
  adds an OpenAI-compatible `POST /v1/audio/transcriptions` adapter behind `SpeechToTextClient` with zero changes to `InboundMediaPipeline`.
- **Native-video captioner route behind `VideoMediaProcessor`** ([ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md)):
  Triggered if live production dialogs show motion-heavy clips or UI screencasts where STT + 3–4 `ffmpeg` keyframes miss critical temporal context;
  adds an optional Gemini native-video captioning path behind the existing `VideoMediaProcessor` seam.

## Not sanctioned
<!-- Recorded so the idea is not forgotten, but explicitly out of scope unless priorities change. -->

- **Embedding MTProto clients (`telethon` / TDLib) or duplicating `tg-cadence`'s `messages.db` inside Envoy:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md);
  `tg-cadence` is the single owner of Telegram session state and mirrored message history.
- **Routing DM persona turns through Spring AI `ChatClient` / `ChatMemory` advisors or per-turn auto-RAG:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md) and [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md) to protect byte-exact prompt-cache prefixes and avoid uncanny trivia injection.
- **Sharing `tg-cadence`'s `MCP_SECRET` with Envoy or exposing private Hermes owner sessions to Envoy `recall_memory` scopes:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), and [ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md) in favor of `mint_dialog_token(chat_id, mode, ttl_sec)` and strict tag-gated Honcho Scopes.
- **Secondary Telegram Control Bot inside Envoy:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md);
  all owner escalations, draft approvals, and mission reports route through Hermes Agent.
- **Local Testcontainers stack for self-hosted Honcho in unit/CI tests:**
  Rejected because Honcho requires a 4-container stack (API, Deriver worker, PostgreSQL + `pgvector`, Redis) plus live LLM/embeddings API keys and offline sandboxes have no Docker daemon;
  use OpenAPI-grounded WireMock in offline `./mvnw test` and an opt-in `@Tag("live")` suite against a live Honcho instance instead.
- **Unauthenticated internal-network mode for Envoy, `tg-cadence`, and Hermes:**
  Rejected in [ADR 0002](adr/0002-java25-stack-and-system-topology.md) to protect against lateral SSRF once a `browser` role or agent is introduced;
  fail-closed Bearer/HMAC auth stays mandatory across all inter-service seams with secret wiring automated by the deployment's own tooling.
- **Exposing raw `patience` or `focus` dwell controls to the main persona LLM, or maintaining distributed viewport leases:**
  Rejected in [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md) in favor of Envoy-internal `TurnPacingClassifier` (sharing `semantic_classifier`) and survival-sampled `hold_in_chat_sec` / `offline_delay_sec` plus runner-internal `leave_chat`.
- **Full-file raw Effective YAML round-trip editing in the Dashboard GUI:**
  Rejected in [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md) in favor of read-only Effective YAML preview and download (`GET /admin/api/policies/export`) because `config/policies.yaml` owns non-overridable structural definitions (`toolpacks`, profile/modifier creation) while SQLite `policy_overrides` stores sparse leaf rows with per-field `updated_by` provenance and quarantine state.
