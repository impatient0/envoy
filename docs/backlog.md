---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-06 commit=e5c50c3 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Live Monitor `v1` — Slice LM1: Runtime Tracking, Pause-Cancel & Live Control Primitives** (Wave 1, Gear 2; [ADR 0009 §3](adr/0009-live-contact-monitor-and-control-plane.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java`](../src/main/java/com/impatient0/envoy/runner/DialogActorCoordinator.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java`](../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java), [`src/main/java/com/impatient0/envoy/mission/ContactControlService.java`](../src/main/java/com/impatient0/envoy/mission/ContactControlService.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java`](../src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java), [`src/main/java/com/impatient0/envoy/state/MediaArtifactRepository.java`](../src/main/java/com/impatient0/envoy/state/MediaArtifactRepository.java), [`src/main/java/com/impatient0/envoy/state/ShadowDraftRepository.java`](../src/main/java/com/impatient0/envoy/state/ShadowDraftRepository.java).
  - **Acceptance criteria:**
    Add bounded in-memory `ChatActivityTracker` (LRU cap `200`, phases `READING_CHAT`, `PROCESSING_MEDIA`, `CALLING_LLM(round, startedAt)`, `EXECUTING_TOOL(toolName, startedAt)`, `ESCALATING`, last `noop` reason + timestamp, last turn error/abort + timestamp) wired into `DialogTurnRunner`;
    add read-only inspection (`isRunning`, `activeChatIds`, `pendingCount`) and granular `cancelChat(chatId)` on `DialogActorCoordinator`;
    add `peekPendingBurst(chatId)`, `pendingChatIds()`, and `flushNow(chatId)` on `IncomingBurstSettler`;
    wire `DialogActorCoordinator.cancelChat(chatId)` into `ContactControlService.pauseChat` so pausing cancels in-flight turns alongside burst timers, pending wakes, and `tg-cadence` outbound jobs;
    add read-only focus/pickup/hold snapshot inspection on `FocusPacingEngine`, batch lookup `findByChatIdAndMsgIds` on `MediaArtifactRepository`, and `findAllPending` on `ShadowDraftRepository`;
    implement Envoy-local live snapshot assembly, Force Wake (flushing pending burst / claiming pending wake / triggering fresh turn with optional `steering_hint` <= `500` chars in Block 4 `proactivePayloadJson`, bypassing quiet hours per [ADR 0009 §1](adr/0009-live-contact-monitor-and-control-plane.md), guarding `ignore`, `observe_only`, `autonomy_paused`, `human_active_in_chat_recently`, and `turn_already_running`), granular `cancelTurn` (clearing burst, pending wakes, in-flight turn, and optionally `tg-cadence` outbound jobs without latching `autonomy_paused`), and `evictSession` (`CacheSessionStore.evict`) with unit tests covering every branch.
  - **Verification:**
    `./mvnw test`.
- **Live Monitor `v1` — Slice LM2: `/admin/api/**` Live Monitor, Stealth Messages, Drafts & Global Summary Endpoints** (Wave 2, Gear 2 after LM1; [ADR 0009 §2–§3](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0007 §5](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/admin/AdminExceptionHandler.java`](../src/main/java/com/impatient0/envoy/admin/AdminExceptionHandler.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java), [`src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java`](../src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java).
  - **Acceptance criteria:**
    Extend `AdminExceptionHandler` with `AdminNotFoundException` (`404`) and `AdminConflictException` (`409`) returning `{"error": "...", "code": "..."}` while preserving `"error"` compatibility;
    expose `GET /admin/api/live/summary` (strictly Envoy-local, zero connector calls), `GET /admin/api/contacts/{chatId}/live` (resilient `200 OK` with `connector.reachable = false` if `tg-cadence` fails), `GET /admin/api/contacts/{chatId}/messages` (`limit` default `30` max `100`, `before_msg_id`, `after_msg_id`, enriched from `MediaArtifactRepository`), `POST /admin/api/contacts/{chatId}/wake`, `POST /admin/api/contacts/{chatId}/cancel-turn` (`cancel_outbound_job` default `true`), `DELETE /admin/api/contacts/{chatId}/session`, `POST /admin/api/drafts/{draftId}/approve`, and `DELETE /admin/api/drafts/{draftId}` with MockMvc integration tests covering auth, CSRF, preconditions (`404`/`409`), connector failure resilience, and pagination/enrichment.
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build`.
- **Live Monitor `v1` — Slice LM3: React Dashboard `Live Monitor` Tab + Contacts & Overview Live UI** (Wave 3, Gear 1 interactive pairing + live preview after LM2; [ADR 0009 §3](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0007 §6–§7](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Core files:**
    [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/overview/OverviewPage.tsx`](../frontend/src/features/overview/OverviewPage.tsx).
  - **Acceptance criteria:**
    Add typed API bindings for all LM2 endpoints and a visibility-aware polling hook (`3s` on `Live Monitor`, `5s` on `ContactsPage`/`OverviewPage`, pausing when `document.hidden` or off-tab);
    sync `ContactDetailPage` `UnderlineTabs` with `?tab=live|policy|prompt|pacing` (`Live Monitor | Policy & Identity | Prompt Inspector | Pacing Workbench`, default `Policy & Identity` unless `?tab=live`);
    implement `LiveMonitorTab` with Option A layout (top Status/Focus/Patience/Controls strip, 60/40 responsive split with default-blurred Stealth Chat Stream + inline Shadow Draft review card on the left and Recent Turn Decision Log with `"View in Prompt Inspector"` jump + Pending Wake & Active Directives peek on the right);
    add live activity badges + `"Live / Active"` filter chip on `ContactsPage` and clickable KPI drill-downs on `OverviewPage` linking to `/contacts/:chatId?tab=live`;
    inspect live in browser preview before finalizing.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

*(None currently.)*

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Peer & Envoy live typing status, SSE live push, and high-frequency signals in Dashboard Live Monitor** ([ADR 0009 §4](adr/0009-live-contact-monitor-and-control-plane.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Unblocking condition:**
    Blocked until the Live Contact Monitor & Control Plane (`v1`) milestone lands on `main`;
    adds additive SSE streaming (`GET /admin/api/contacts/{chatId}/live/stream`, async-aware `EnvoyAdminAuthFilter`, `X-Accel-Buffering: no`, heartbeats) paired with Envoy-only peer `is_typing`, inferred Envoy pre-typing/active-job status, and sub-second tool-phase transitions immediately after `v1`, while exact connector-side `daemon_typing`, motor sub-phase (reading pause vs. active typing vs. yielding to peer typing vs. inter-bubble pause), and remaining viewport-hold duration additionally require a Cadence Protocol `v1.5` extension on `ReadChatResponse` synced to `tg-cadence`.
- **Brief manual takeover / Dashboard message composer (`origin = "human"`)** ([ADR 0009 §4](adr/0009-live-contact-monitor-and-control-plane.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Unblocking condition:**
    Blocked until the Live Contact Monitor & Control Plane (`v1`) milestone lands on `main` and Cadence Protocol `v1.5` (plus `tg-cadence`) provides an explicit `origin = "human"` manual-send path that does not trigger `human_active_in_chat_recently` lockout, paired with a short composing-hold lock in Envoy so autonomous replies cannot race the operator mid-message.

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
    decide the Flyway `V7` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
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
