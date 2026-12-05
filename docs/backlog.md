---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-03 commit=ce19065 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Prompt Inspector Hover Origin-Trace UI** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007 §7](adr/0007-policy-overrides-admin-api-and-dashboard.md#7-read-only-last-assembled-4-block-prompt-inspector-per-contact)):
  - **Scope:**
    Freeze parallel turn-time provenance metadata (`sources`, header `field_origins`, and contiguous Block 1–2 `spans` including per-tier YAML vs. SQLite `instructions` attribution) on `CacheSession` / `LastPromptSnapshot` without altering LLM wire bytes, and render 1-color-per-source cross-block hover highlighting with centered Option A floating top-edge riders, click-to-pin, and a `Hover only` / `Always show` toggle (no full legend) in `PromptInspectorTab.tsx`.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideService.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideService.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/CacheSession.java`](../src/main/java/com/impatient0/envoy/runner/CacheSession.java), [`src/main/java/com/impatient0/envoy/runner/LastPromptSnapshotStore.java`](../src/main/java/com/impatient0/envoy/runner/LastPromptSnapshotStore.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/features/contacts/PromptInspectorTab.tsx`](../frontend/src/features/contacts/PromptInspectorTab.tsx).
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

*(None — optional YAML `description` metadata completed and merged to `main`.)*

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **3-Tier GUI Pacing Curve Fitting & Auto-Fit Workbench** ([`docs/roadmap.md`](roadmap.md#operator-ux--policy-management), [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Unblocking condition:**
    Slice E4 (3-Tier Behavioral Control Dashboard GUI) and the Cadence Protocol `v1.4` `get_pacing_history` wire specification have landed on `main`;
    remains gated on implementing `get_pacing_history` in `tg-cadence`.
  - **Scope:**
    - Back the GUI with an Envoy admin simulation endpoint running `OfflinePacingSimulator` (pooled multi-seed ECDF for smooth slider response plus single-seed `SimulationTrace` for timeline inspection) showing historical vs. simulated curves across all three tiers:
      global (random sampling across recent chats so tuning never fits stale year-old owner behavior), per-profile (sampling across recent chats tagged with that profile), and per-chat (historical data for that specific chat).
    - Add a preview-only **Auto-fit** action minimizing log-space Kolmogorov–Smirnov distance between simulated and historical reply-latency ECDFs before saving overrides.
    - Enforce statistical guardrails surfacing clear insufficiency warnings when sample size is too small to fit reliably (for example, *"not enough chats tagged with this profile"* or *"not enough messages in chat history"*).
    - Fetch privacy-safe chat timing history via Cadence Protocol `v1.4` `/mcp/ro` `get_pacing_history` (`msg_id`, `is_outgoing`, `origin`, `timestamp`, `char_len`, `ends_with_question` without plaintext bodies) filtered by `chat_ids` resolved from Envoy's `chat_settings` rather than mounting `messages.db` directly in Envoy ([ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md)).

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
- **`"immediate"` proactive outreach vs. `allow_emergency_quiet_hours_bypass` quiet-hours clamping** ([`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Open decision:**
    `MissionService.scheduleOutreachWake` schedules `urgency = "immediate"` proactive wakes unclamped with `WakeUrgency.EMERGENCY`, whereas `ScheduledWakeService.reclampPendingWakes` and `pollDueWakes()`'s dispatch-time availability guard check `urgency == EMERGENCY && policy.allowEmergencyQuietHoursBypass()`, which re-clamps `"immediate"` wakes for contacts whose `allow_emergency_quiet_hours_bypass` is `false` (for example, `colleague` or `client`) during quiet hours;
    decide whether owner-initiated `"immediate"` outreach should honor `allow_emergency_quiet_hours_bypass` at `dispatch_outreach` time or remain unconditionally exempt from quiet-hours clamping.

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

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
