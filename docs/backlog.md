---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-13 commit=4e397bf -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Wave 1 (parallel) — Strip future `chosen == true` owner reactions in mid-turn `HistoricalReplayEvaluator.executeReadChatInMemory`** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0016](adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java).
  - **Acceptance criteria:**
    When an evaluated turn invokes `read_chat` mid-turn, strip `chosen == true` owner reactions from the currently evaluated `turn.peerBurst()` messages inside `executeReadChatInMemory` before `PromptAssembler.renderReadChatCompact` runs (preserving peer-origin reactions and prior-turn owner reactions), with unit/WireMock regression coverage.
  - **Verification:**
    `./mvnw test`.
- **Wave 1 (parallel) — Align Live Monitor summary-row `focus` with cached `ConnectorActivityCache` viewport state** ([ADR 0018 §2](adr/0018-owner-control-protocol-v2-and-ops-hygiene.md#2-live-monitor-summary-row-focus-viewport-floor-alignment), [ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java`](../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java).
  - **Acceptance criteria:**
    Update `buildActiveChatSummary` to pass `cachedConnector.daemonInChat()` and `cachedConnector.lastDaemonInChatAt()` to `focusPacingEngine.snapshot(...)` whenever `cachedConnector != null` (matching `getContactLiveSnapshotCached` with zero extra connector RPCs and zero `/admin/api/**` JSON contract changes), with unit tests verifying viewport-floor alignment and null-cache fallback.
  - **Verification:**
    `./mvnw test`.
- **Wave 1 (parallel) — Add decoupled `live-llm` GitHub Actions workflow for `@Tag("live")` LLM provider wire-contract suite** ([ADR 0018 §3](adr/0018-owner-control-protocol-v2-and-ops-hygiene.md#3-decoupled-live-llm-github-actions-wire-contract-workflow), [`.github/workflows/publish-ghcr.yaml`](../.github/workflows/publish-ghcr.yaml), [`src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`](../src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java)):
  - **Core files:**
    [`.github/workflows/publish-ghcr.yaml`](../.github/workflows/publish-ghcr.yaml) *(reference only — keep untouched)*, [`src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`](../src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java).
  - **Acceptance criteria:**
    Create `live-llm-contracts.yaml` under `.github/workflows/` bound to `environment: live-llm` with all 5 `LlmPreset` secret/variable mappings, a fail-fast zero-key pre-flight guard, `push` on `main` path filters (`llm/**`, `dialog-tools.yaml`, `LlmLiveProviderContractTest.java`, and the workflow file itself), weekly Monday `06:00 UTC` cron (`0 6 * * 1`), and `workflow_dispatch` with optional `preset` filter, strictly decoupled from `publish-ghcr.yaml`.
  - **Verification:**
    `rig check-docs && rig reflow-docs --check` (plus YAML syntax validation via Python `yaml.safe_load` or equivalent).
- **Wave 2 — Owner Control Protocol `v2.0` `/mcp` Tool-Surface Consolidation (`16 -> 11` tools)** ([ADR 0018 §1](adr/0018-owner-control-protocol-v2-and-ops-hygiene.md#1-owner-control-protocol-v20-mcp-tool-surface-consolidation-16---11-tools), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java`](../src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java), [`src/main/java/com/impatient0/envoy/mission/ContactControlService.java`](../src/main/java/com/impatient0/envoy/mission/ContactControlService.java), [`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md).
  - **Acceptance criteria:**
    Implement the authorized Owner Control Protocol `v2.0` cutover (`16 -> 11` tools) per [ADR 0018 §1](adr/0018-owner-control-protocol-v2-and-ops-hygiene.md#1-owner-control-protocol-v20-mcp-tool-surface-consolidation-16---11-tools):
    `list_contacts(chat_ids?, tags?, mode?, paused_only?, include_unconfigured?)` using an MCP-only projection that always populates `found` / `outreach_eligible` / `shadow_draft_eligible` / optional `ineligible_reason` (keeping `/admin/api/contacts/**` `ContactSummary` untouched and rejecting `chat_ids` combined with filter flags), `set_chat_pause(chat_id, paused, reason?)`, `resolve_draft(draft_id, decision, edited_bubbles?)`, `get_missions(mission_id?, status?)` always returning `{"missions": [MissionDetails, ...]}`, and retiring `reload_policies`;
    update `ENVOY_MCP_SERVER_INSTRUCTIONS`, [`docs/owner-control-protocol.md`](owner-control-protocol.md) (`v2.0`), [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md), and all in-repo MCP tests with zero compatibility shims.
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Provider-backed search-as-you-type model picker for Dashboard model fields** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java`](../src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java), [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx)):
  - **Open decision:**
    Hand-roll provider catalog fetchers for `openrouter`, `google`, and `anthropic` (plus configured `model-routes` aliases), cache fetched model lists in SQLite, and expose a search-as-you-type admin query endpoint backing a Dashboard combobox for `model`, `stt_model`, `vision_summary_model`, and `semantic_classifier.model` that still accepts arbitrary free-text input and per-field sentinel values (`"none"`, `"same"`, blank `""`);
    decide the Flyway `V13` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
- **Dashboard Owner Profile (`config/owner-profile.md`) Editor** ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [`src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java`](../src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java), [`docs/deployment.md`](deployment.md)):
  - **Open decision:**
    `PromptResourceLoader` currently loads `config/owner-profile.md` once at startup from read-only `/app/config` into prompt-cache Block 1;
    decide whether Dashboard edits should live as a SQLite override layered over `config/owner-profile.md` (preserving `/app/config:ro`) and whether saving should immediately evict active `CacheSession`s or take effect on each chat's next cold wake.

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
