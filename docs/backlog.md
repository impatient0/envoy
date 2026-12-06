---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-03 commit=ce19065 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Pacing Workbench Wave 1a (`P1a`): 3-Tier Behavioral `focus.*` Inheritance** ([ADR 0008 §1](adr/0008-pacing-workbench-and-three-tier-focus.md), [ADR 0005](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Gear & Wave:**
    Gear 2 (`/dispatch`), Wave 1 (parallel with `P1b`).
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/PolicyLoader.java`](../src/main/java/com/impatient0/envoy/policy/PolicyLoader.java), [`src/main/java/com/impatient0/envoy/policy/PolicyResolver.java`](../src/main/java/com/impatient0/envoy/policy/PolicyResolver.java), [`src/main/java/com/impatient0/envoy/policy/ResolvedPolicy.java`](../src/main/java/com/impatient0/envoy/policy/ResolvedPolicy.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java`](../src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java), [`src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java`](../src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java), [`frontend/src/api/policySections.ts`](../frontend/src/api/policySections.ts).
  - **Acceptance criteria:**
    - Promote the 7 behavioral `focus.*` leaf fields (`focus.half_life`, `focus.peer_message_boost`, `focus.pickup_exponent`, `focus.warm_min_delay`, `focus.warm_max_delay`, `focus.high_focus_mean_hold`, `focus.low_focus_mean_hold`) to optional sparse overrides on `primary_profiles`, `modifiers`, and `chat_overrides` (and `PolicyOverrideSchema` `PRIMARY_PROFILE`, `MODIFIER`, `CHAT`), keeping the other 12 mechanical/offline/read-beat fields `defaults`-only.
    - Merge `defaults.focus -> primary.focus -> modifiers.focus -> chat.focus` in `PolicyResolver` onto `ResolvedPolicy.focus()` with cross-field validation (`warm_min_delay <= warm_max_delay`, `low_focus_mean_hold <= high_focus_mean_hold`, `high_focus_mean_hold <= max_hold`), YAML round-trip serialization, and provenance inspection support.
    - Wire `FocusPacingEngine` per-chat methods to accept `ResolvedPolicy` / resolved `Focus` (keeping legacy overloads delegating to `defaults().focus()`), update `ScheduledWakeService`, `DialogTurnRunner`, and `OfflinePacingSimulator` to pass `policy`, and match `focus.*` in `frontend/src/api/policySections.ts` under the `pickup` section for non-defaults scopes.
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

- **Pacing Workbench Wave 1b (`P1b`): `/mcp/ro` `get_pacing_history` Client & Loopback Interop** ([ADR 0008 §2](adr/0008-pacing-workbench-and-three-tier-focus.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Gear & Wave:**
    Gear 2 (`/dispatch`), Wave 1 (parallel with `P1a`).
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java), [`src/test/java/com/impatient0/envoy/mcp/TgCadenceCrossSdkLoopbackTest.java`](../src/test/java/com/impatient0/envoy/interop/TgCadenceCrossSdkLoopbackTest.java).
  - **Acceptance criteria:**
    - Add `PacingHistoryQuery` and `PacingHistoryResponse` (with nested chat and message records carrying `msg_id`, `is_outgoing`, `origin`, `timestamp`, `char_len`, `ends_with_question`, zero plaintext fields) matching Cadence Protocol `v1.4`.
    - Implement `getPacingHistory(PacingHistoryQuery)` on `TgCadenceReadOnlyOperations` and `TgCadenceReadOnlyClient` over `/mcp/ro` (`TG_CADENCE_RO_TOKEN`) with client-side argument validation matching protocol bounds (`chat_ids` positive & `<= 100`, `since/until >= 0`, `until >= since`, `max_chats` in `[1, 100]`, `max_messages_per_chat` in `[1, 2000]`, `max_total_messages` in `[1, 25000]`).
    - Add unit tests covering argument validation, serialization/deserialization, and stale-session retry plus a live interop test case in `TgCadenceCrossSdkLoopbackTest`.
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

*(None — Wave 1 slices are queued in `Do next`, and Waves 2–3 are sequenced in `Gated on an in-flight milestone`.)*

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Pacing Workbench Wave 2 (`P2`): Session-Cleaned Pooled Simulator, Human-Concept Auto-Fit, & `/admin/api/pacing/**` REST API** ([ADR 0008 §2–§4](adr/0008-pacing-workbench-and-three-tier-focus.md)):
  - **Unblocks when:**
    Wave 1 (`P1a` + `P1b`) is merged to `main`.
  - **Gear & Wave:**
    Gear 2 (`/dispatch`), Wave 2.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/simulator/MessagesDbTraceReader.java`](../src/main/java/com/impatient0/envoy/simulator/MessagesDbTraceReader.java), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java), [`src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java`](../src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java), [`src/main/java/com/impatient0/envoy/admin/EnvoyAdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java).
  - **Acceptance criteria:**
    - Extend `TraceMessage` with explicit `(charLen, endsWithQuestion)` and nullable `text`;
      add `includeNonAutonomous` to `SimulationConfig` (default `false` for CLI);
      implement session-level `origin == "daemon"` exclusion (`>= 1h` idle gaps, per-session `F_hist` extraction resetting `pendingPeerTurn` at session boundaries, subtracting excluded daemon-session span from `online_duty_cycle` denominator) plus pooled multi-seed ECDF runner (`K = 5` preview / `K = 8` autofit) and single-seed `SimulationTrace` extraction.
    - Implement `PacingMacroMapper` (exact [ADR 0008 §3](adr/0008-pacing-workbench-and-three-tier-focus.md) mappings for `engagement` & `eagerness` plus custom-raw-mix detection), `PacingSufficiencyEvaluator` (2-level warning-only thresholds), `PacingAutoFitService` (deterministic grid/LHS + bounded Powell/coordinate search minimizing `ks + 0.15 * log10_w1 + 0.01 * anchor_l2`, 2D Global / 4D Profile / 2D or opt-in 4D Contact, `<= 5s` cap, preview-only), bounded in-memory LRU history cache (`5m` TTL, max `16` entries, `refresh_history` bypass), and `AdminPacingController` (`POST /admin/api/pacing/simulate`, `POST /admin/api/pacing/autofit`).
    - Cover all invariants with deterministic unit and MockMvc tests (including auth enforcement, daemon-session exclusion, unbiased duty cycle, macro round-trip, sufficiency levels, and Auto-Fit convergence on synthetic traces).
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check`.

- **Pacing Workbench Wave 3 (`P3`): Frontend 3-Tier Pacing Workbench UI** ([ADR 0008 §3–§4](adr/0008-pacing-workbench-and-three-tier-focus.md)):
  - **Unblocks when:**
    Wave 2 (`P2`) is merged to `main`.
  - **Gear & Wave:**
    Gear 1 (Interactive Pairing), Wave 3.
  - **Core files:**
    [`frontend/src/ui/primitives.tsx`](../frontend/src/ui/primitives/index.ts), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts).
  - **Acceptance criteria:**
    - Extract shared `UnderlineTabs` (`role="tablist"`) and mount `Pacing Workbench` consistently across Global Defaults (`Policy | Pacing Workbench`), Primary Profiles (below profile `SegmentedTabs`: `Policy | Pacing Workbench`), and Contact Detail (`Policy & Identity | Prompt Inspector | Pacing Workbench`).
    - Implement human-concept sliders (`Cold Pickup Range`, `Chat Engagement`, `Warm-Up Eagerness`, plus manual context controls and expandable Advanced/Raw Fields drawer), lookback selector (`30d | 90d | 180d | All`), Refresh History control, warning-only 2-level sufficiency banners with clean/excluded session counts, preview-only Auto-Fit with explicit leaf-diff Save modal (`PATCH /admin/api/policies/{scopeType}/{scopeKey}`), and zero-dependency theme-aware React SVG charts (Log-Scale ECDF, Quantile & Regime Strip, Single-Seed 3-Track Timeline Inspector with session jump and quiet-hours shading).
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build && ./mvnw test && rig check-docs && rig reflow-docs --check`.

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
