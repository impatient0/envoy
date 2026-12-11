---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-12 commit=88cebfa -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **`LiveContactService` Slice A: remove in-repo compatibility shims and test-shaped production code** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0011](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java`](../src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java), [`src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java`](../src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java), [`src/main/java/com/impatient0/envoy/admin/LiveMonitorSseHub.java`](../src/main/java/com/impatient0/envoy/admin/LiveMonitorSseHub.java), [`src/test/java/com/impatient0/envoy/mission/LiveContactServiceTest.java`](../src/test/java/com/impatient0/envoy/mission/LiveContactServiceTest.java), [`src/test/java/com/impatient0/envoy/admin/AdminLiveMonitorControllerMockMvcTest.java`](../src/test/java/com/impatient0/envoy/admin/AdminLiveMonitorControllerMockMvcTest.java).
  - **Acceptance criteria:**
    - Before any refactoring, characterization tests pin the current JSON shapes of every `LiveContactService`-backed response (all `AdminLiveMonitorController` routes, SSE snapshot payloads, and the takeover-blackout clear endpoint) so the locked Dashboard contract stays byte-identical.
    - `LiveContactService` and every nested record keep only their canonical constructor;
      all collaborators that production always registers are required (`Objects.requireNonNull`) and injected directly instead of through `ObjectProvider.getIfAvailable()`.
    - Test-only fallback branches are deleted (the `wakeService`-absent `forceWake` path, the `MacroAvailabilityPlanner`-absent clamp classification, the `wakeService`-absent `sendHumanMessage` / `cancelTurn` paths, and all `null` guards on always-registered collaborators).
    - `AdminLiveMonitorController` and `LiveMonitorSseHub` declare exactly one constructor each;
      keep an `ObjectProvider` only where it lazily breaks a verified bean cycle, with an inline comment citing the cycle.
    - Test convenience moves into `src/test` fixtures/builders, and service tests run against the production collaborator set (real in-memory registries or explicit test doubles, never `null`).
    - A reflection-based JUnit ratchet test fails when any `src/main` record declares a non-canonical constructor or any Spring-managed class declares more than one constructor, with an explicit test-side allowlist of pre-existing violators (about 68 records and 49 classes at authoring time) that may only shrink.
    - [`AGENTS.md`](../AGENTS.md) Project Context points to the ratchet test and the fixtures location.
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Strip future `chosen == true` owner reactions on evaluated `peerBurst` messages in `HistoricalReplayEvaluator`** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0016](adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java).
  - **Acceptance criteria:**
    In `evaluateWindow` and `advanceTeacherForcedBlock3`, strip historical `chosen == true` owner reactions from the currently evaluated turn's `peerBurst` messages before rendering `renderColdStartHistory` / `renderHistoryChunk` so `PromptAssembler` does not synthesize a future `ASSISTANT(send_reaction)` turn before the turn is evaluated (while preserving peer-origin reactions and restoring authentic owner reactions during teacher forcing), with unit/WireMock regression coverage.
  - **Verification:**
    `./mvnw test`.

- **Audit Admin Dashboard frontend for instant non-animated layout shifts** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Core files:**
    [`frontend/src/ui/primitives/Banner.tsx`](../frontend/src/ui/primitives/Banner.tsx), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/pacing/PacingWorkbench.tsx`](../frontend/src/features/pacing/PacingWorkbench.tsx), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx), [`frontend/src/features/shell/DashboardShell.tsx`](../frontend/src/features/shell/DashboardShell.tsx).
  - **Acceptance criteria:**
    Extract a reusable collapsible/animated reveal primitive (CSS `grid-template-rows` + `opacity` + `margin` transition matching `LiveMonitorTab` and `StyleProfileTab`, respecting `prefers-reduced-motion`), audit all interactive state transitions across the Admin Dashboard (inline feedback/error banners, warning callouts, filter/action bars, expandable cards/panels, and save bars) that currently mount or unmount abruptly and cause jarring layout jumps, migrate them to smooth height/opacity transitions without phantom collapsed margins, and add Vitest regression coverage.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **`LiveContactService` Slice B: split by responsibility and extract wire DTOs** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0011](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md)):
  - **Unblocking condition:**
    Slice A is merged to `main`.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java), [`src/main/java/com/impatient0/envoy/admin/AdminExceptionHandler.java`](../src/main/java/com/impatient0/envoy/admin/AdminExceptionHandler.java), [`src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java`](../src/main/java/com/impatient0/envoy/admin/AdminLiveMonitorController.java), [`src/main/java/com/impatient0/envoy/admin/LiveMonitorSseHub.java`](../src/main/java/com/impatient0/envoy/admin/LiveMonitorSseHub.java).
  - **Acceptance criteria:**
    - Split into a read-model query service (summary, snapshots, `deriveState`, DTO mapping), a message-history service (`read_chat` proxy and media enrichment), and a control service (force wake, cancel turn, compose hold, send human message, clear blackout, evict session), living in the admin live-monitor area rather than `mission`.
    - Wire DTOs become top-level records in their own package with JSON output byte-identical to the Slice A characterization tests.
    - `LiveControlConflictException` is replaced by the existing `AdminConflictException`, keeping the `409` envelope and machine-readable `code` values unchanged.
    - Closed string sets (`state`, force-wake `source`, clamp reasons) become enums serialized to the identical wire values.
    - Ratchet allowlist entries for the touched classes are removed.
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

- **Codebase audit for in-repo compatibility shims, test-shaped production code, and cross-slice duplication** ([`.rig/rules/contract-change-gate.md`](../.rig/rules/contract-change-gate.md), [`AGENTS.md`](../AGENTS.md#governed-contract-boundaries)):
  - **Unblocking condition:**
    `LiveContactService` Slice A is merged to `main`, so the ratchet allowlist exists as the audit's seed inventory and the slice serves as the reference fix.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java`](../src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java), [`src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java).
  - **Acceptance criteria:**
    - A cold, read-only `architect` session inventories new-rule violations across `src/main`:
      in-repo compatibility overloads and telescoping constructors, `ObjectProvider.getIfAvailable()` on unconditionally registered beans (89 call sites against 8 `@ConditionalOnProperty` registrations at authoring time), `null` fallbacks re-implementing collaborator logic, logic-bearing convenience constructors, tests running against impossible `null` configurations, duplicated types or derivations across slices, and fallback code contradicting ADR single-source-of-truth invariants.
    - Findings cite `<file>:<line>` evidence and are grouped into dispatchable cleanup slices (Core files, acceptance criteria, verification command) inserted into this backlog, with generic style observations excluded.
    - No source code is modified during the audit.
  - **Verification:**
    `rig check-docs && rig reflow-docs --check`.

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Live Monitor summary-row `focus` ignores cached viewport state** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java)):
  - **Open decision:**
    `buildActiveChatSummary` computes `focus` via `FocusPacingEngine.snapshot(policy, chatId, now)` without the viewport floor, while the per-contact snapshot applies `daemonInChat` / `lastDaemonInChatAt`, so the Contacts list and the contact detail can disagree;
    decide whether the zero-RPC summary should apply the viewport floor from cached `ConnectorActivityCache` state (aligning both views) or keep the unfloored value intentionally and document why.

- **Per-Reaction & Per-Emoji Disable Toggles in `StyleProfileTab`** ([ADR 0015](adr/0015-per-chat-reaction-pragmatics.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx)):
  - **Open decision:**
    Decide whether to add `disabled: boolean` flags (preserved across refreshes, filtered out of Block 2 before per-chat caps) and per-row `Switch` toggles in `StyleProfileTab` for curated inline emojis and curated reactions (matching stickers), and whether toggle mutations should ride on `PUT /admin/api/contacts/{chatId}/pragmatics` (avoiding URL-encoded emoji path segments) or dedicated `PATCH` routes.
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
    decide the Flyway `V12` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
- **Dashboard Owner Profile (`config/owner-profile.md`) Editor** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java`](../src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java), [`docs/deployment.md`](deployment.md)):
  - **Open decision:**
    `PromptResourceLoader` currently loads `config/owner-profile.md` once at startup from read-only `/app/config` into prompt-cache Block 1;
    decide whether Dashboard edits should live as a SQLite override layered over `config/owner-profile.md` (preserving `/app/config:ro`) and whether saving should immediately evict active `CacheSession`s or take effect on each chat's next cold wake.
- **Decoupled GitHub Actions Workflow for `@Tag("live")` LLM Provider Wire-Contract Suite** ([ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`.github/workflows/publish-ghcr.yaml`](../.github/workflows/publish-ghcr.yaml), [`src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`](../src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java)):
  - **Open decision:**
    Add a standalone non-blocking GitHub Actions workflow (kept strictly decoupled from `publish-ghcr.yaml` so transient upstream `429`/`503` outages never block GHCR image builds) running `LlmLiveProviderContractTest` on `push` touching `src/main/java/com/impatient0/envoy/llm/`, `src/main/resources/tools/dialog-tools.yaml`, or `src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`, plus `workflow_dispatch` and a scheduled cron for upstream provider drift detection;
    decide whether to store spending-capped test API keys in a dedicated `live-llm` GitHub Environment, which provider presets (`google`, `openrouter`, `anthropic`, `moonshot`, `aitunnel`) to enroll, and the cron cadence (`weekly` vs. `daily`).

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

- **Normalize `/admin/api/contacts/{chatId}` resource/parameter naming (`/chats/{chatId}` or `/contacts/{contactId}`)** ([ADR 0007 §5](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java)):
  Triggered if a future breaking `/admin/api/v2` cleanup pass is undertaken;
  until then, all Admin REST routes keep the established `/admin/api/contacts/{chatId}` convention for consistency.
- **Promote remaining inline tuning constants & directive snippets to config/resources** ([`src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java`](../src/main/java/com/impatient0/envoy/scheduler/TurnPacingClassifier.java), [`src/main/java/com/impatient0/envoy/media/ImageSummaryService.java`](../src/main/java/com/impatient0/envoy/media/ImageSummaryService.java), [`src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java`](../src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java), [`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java)):
  Triggered if operators need to tune remaining hardcoded thresholds or directive/MCP text without code edits (`CLOSING_TOKENS` / `MAX_RECENT_TURNS` in `TurnPacingClassifier`, `256` vision `maxTokens` in `ImageSummaryService`, `SILENCE_THRESHOLD_DB = -55.0` in `FfmpegMediaProcessor`, `GAP_ANNOTATION_THRESHOLD_SEC = 300` in `PromptAssembler`, `WRAP_UP_INSTRUCTION` in `MissionService`, `ENVOY_MCP_SERVER_INSTRUCTIONS` in `EnvoyMcpServerConfiguration`, and `CONTACTS_VOLUME_WINDOW_DAYS = 7` in `AdminContactsController`).
- **3-Tier `engagement` Policy Posture (`minimal` / `conversational` / `engaged`)** ([ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0014 §6](adr/0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
  Triggered only if **real production field trials** show persistent per-contact verbosity or reciprocity mismatch across distinct chats sharing the same primary profile that curated Block 2 excerpts and bounded `v4` cannot resolve (note from `E2c`: teacher-forced `ReplayEvalCli` re-injects canonical owner replies every turn and prevents real multi-turn drift, so offline replay alone is not a reliable trigger for `engagement`);
  adds a discrete 3-tier `engagement` enum across `config/policies.yaml`, SQLite `policy_overrides`, Block 2 compilation, and the Dashboard.
- **Dashboard Custom Theme Builder & Scoped Sparse YAML Patch Editor** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  Triggered if operators outgrow the 4 curated APCA-verified palettes (`Nordic Slate`, `Warm Stone`, `Mist Cobalt`, `Porcelain Plum`) or need bulk text-based overrides for a single scope beyond the structured 3-tier forms and read-only Effective YAML preview.

- **M5.1 LLM-as-judge rubric scorer (`--judge-model`) & `--mode simulated-peer` continuation** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`docs/roadmap.md`](roadmap.md#completed-milestones)):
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
