---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-07 commit=f85b8ce -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Slice S1a — Fix delayed burst wake `unread_count == 0` vs. live-viewport reactive ack race (Wave 1, parallel with S1b, Gear 2)** ([ADR 0010 §1](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0005 §3](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/test/java/com/impatient0/envoy/runner/DialogTurnWakeIntegrationTest.java`](../src/test/java/com/impatient0/envoy/runner/DialogTurnWakeIntegrationTest.java)):
  Move the non-proactive delayed-burst `unread_count == 0` cancellation check in `DialogTurnRunner.handleScheduledWake` after `awaitActiveOutboundSendAndRefreshRead`, and proceed instead of cancelling when either `outboundWait.waited()` is true or `daemon_in_chat` / `last_daemon_in_chat_at >= newestBurstTimestamp` proves Envoy's own live viewport sent the read ack (with no newer outgoing `origin == "human"` reply), while preserving manual-read suppression in `DialogTurnWakeIntegrationTest`;
  verify with `./mvnw test`.
- **Slice S1b — Typed turn interruptions, auto-clearing banners, & unified `Recent Turn Events` timeline (Wave 1, parallel with S1a, Gear 2)** ([ADR 0010 §2](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0009 §3](adr/0009-live-contact-monitor-and-control-plane.md), [`src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java`](../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnContext.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnContext.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/runner/ChatActivityTracker.java`](../src/main/java/com/impatient0/envoy/runner/ChatActivityTracker.java), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx)):
  Add typed `CancelReason` (`PEER_PREEMPTED`, `OPERATOR_CANCELLED`, `SHUTDOWN`) to `DialogActorCoordinator` / `DialogTurnContext`, route benign cancellations (`PEER_PREEMPTED`, `OPERATOR_CANCELLED`, `SHUTDOWN`, `Aborted: human_takeover_active`, `aborted_new_message`) to `ChatActivityTracker.recordInterruption(...)`, maintain a bounded per-chat in-memory `recent_events` ring buffer (cap `10`, zero Flyway migration, zero `turn_telemetry` distortion), auto-clear unresolved top `last_error` / `last_interruption` banners when a subsequent turn completes cleanly, expose `last_interruption`, `last_interruption_at`, and `recent_events` on `/admin/api/contacts/{chatId}/live` (and `last_interruption` / `last_interruption_at` on `/admin/api/live/summary`), render amber interruption callouts, and rename the right-column card to `Recent Turn Events` interleaving `recent_decisions` and `recent_events` chronologically newest-first;
  verify with `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Model `defaults.burst_settle.media_grace` and in-chat `settleElapsedSec` `read_beat` deduction in `OfflinePacingSimulator`** ([ADR 0005 §1, §3](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java)):
  Update `settleNextBurst` and `computeInChatReadBeatSec` in `OfflinePacingSimulator` to reflect `defaults.burst_settle.media_grace` (`photo`/`video`/`document`) and deduct in-chat settle elapsed time down to the `0.5s` floor;
  verify with `./mvnw test`.
- **Harden `ScheduledWakeServiceIntegrationTest` async urgency-acceleration polling window** ([`src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java`](../src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java)):
  Replace or relax the tight `3s` polling deadline in `webhookReturns202ImmediatelyWhileAsyncUrgencyClassifierAcceleratesEmergencyWake` (which occasionally flakes under full-suite CPU load) with deterministic synchronization or a safer ceiling;
  verify with `./mvnw test`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Slice S2a — Dashboard Contacts 7-day chat volume sort (text + STT transcript chars) (Wave 2, parallel with S2b, Gear 2)** ([ADR 0010 §5](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`src/main/java/com/impatient0/envoy/mcp/InboxStatusQuery.java`](../src/main/java/com/impatient0/envoy/mcp/InboxStatusQuery.java), [`src/main/java/com/impatient0/envoy/mcp/InboxDialogSummary.java`](../src/main/java/com/impatient0/envoy/mcp/InboxDialogSummary.java), [`src/main/java/com/impatient0/envoy/state/MediaArtifactRepository.java`](../src/main/java/com/impatient0/envoy/state/MediaArtifactRepository.java), [`src/main/java/com/impatient0/envoy/mission/ContactControlService.java`](../src/main/java/com/impatient0/envoy/mission/ContactControlService.java), [`frontend/src/features/contacts/contactsSort.ts`](../frontend/src/features/contacts/contactsSort.ts), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx)):
  - **Unblocking condition:**
    Gated on `tg-cadence` implementing Cadence Protocol `v1.5` opt-in `get_inbox_status(volume_window_days)` returning `volume_chars` and `volume_min_msg_id` per dialog.
  - **Scope & verification:**
    Pass `volume_window_days = 7` from admin `GET /admin/api/contacts`, batch-sum `LENGTH(COALESCE(transcript, ''))` in `MediaArtifactRepository` for `msg_id >= volume_min_msg_id` (falling back to `created_at >= now - 7d` when `volume_min_msg_id == null`), expose `volume_7d_chars`, `volume_7d_text_chars`, and `volume_7d_transcript_chars` on `ContactSummary`, and add `'volume'` (`7d volume`) sort + compact badge in `ContactsPage.tsx`;
    verify with `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.
- **Slice S2b — Live Monitor SSE push, `daemon_activity` webhook telemetry, & pre-ingress `peer_typing` observability (Wave 2, parallel with S2a, Gear 2)** ([ADR 0010 §3](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`src/main/java/com/impatient0/envoy/mcp/ReadChatResponse.java`](../src/main/java/com/impatient0/envoy/mcp/ReadChatResponse.java), [`src/main/java/com/impatient0/envoy/webhook/TgCadenceWebhookController.java`](../src/main/java/com/impatient0/envoy/webhook/TgCadenceWebhookController.java), [`src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java`](../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java), [`src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java), [`src/main/java/com/impatient0/envoy/admin/EnvoyAdminAuthFilter.java`](../src/main/java/com/impatient0/envoy/admin/EnvoyAdminAuthFilter.java), [`src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java`](../src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx)):
  - **Unblocking condition:**
    Gated on `tg-cadence` implementing Cadence Protocol `v1.5` `daemon_activity` webhooks and `ReadChatResponse` motor telemetry (`daemon_typing`, `motor_phase`, `viewport_hold_remaining_sec`), and sequenced after Slice S1b to avoid merge conflicts in `LiveContactService` / `LiveMonitorTab.tsx`.
  - **Scope & verification:**
    Parse `daemon_activity` webhooks into a bounded in-memory `ConnectorActivityCache` reconciled on `/mcp/ro read_chat`, capture `peer_typing` expiry pre-ingress for paused/`observe_only` observability, enable `DispatcherType.ASYNC` in `AdminConfiguration` / `EnvoyAdminAuthFilter` with `X-Accel-Buffering: no`, add cookie-authenticated `GET /admin/api/contacts/{chatId}/live/stream` emitting coalesced `live_snapshot`, `messages_hint`, and `15s` `heartbeat` events, surface `daemon_typing` / `motor_phase` / `viewport_hold_remaining_sec` / live peer typing in `LiveMonitorTab.tsx` (and connector badges in `GlobalLiveSummary`) with automatic `3s` polling fallback, and add `TgCadenceCrossSdkLoopbackTest` interop coverage;
    verify with `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.
- **Slice S2c — Brief manual takeover / Dashboard `origin = "human"` composer & composing-hold lock (Wave 3, after S2b, Gear 1 recommended)** ([ADR 0010 §4](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0006 §4](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java), [`src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java`](../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java`](../src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx)):
  - **Unblocking condition:**
    Gated on `tg-cadence` implementing Cadence Protocol `v1.5` `/mcp` `send_human_message` (`origin = "human"`, `suppress_takeover_cooldown = true`) and sequenced after Slice S2b so sent messages stream cleanly over SSE `messages_hint`.
  - **Scope & verification:**
    Add `TgCadenceControlClient.sendHumanMessage(...)`, in-memory `ComposingHoldRegistry` (TTL default `30s`, max `60s`, configurable in `application.yaml`) hooked into burst settling, wake dispatch, and pre-commit turn cancellation, `POST /admin/api/contacts/{chatId}/compose-hold` and `POST /admin/api/contacts/{chatId}/send-human` (releasing hold, clearing stale pre-send bursts/delayed wakes, and reconciling `last_human_message_at` so paused chats auto-unpause identically to phone replies), plus the `LiveMonitorTab.tsx` composer UI with reply-to support and hold indicator;
    verify with `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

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
