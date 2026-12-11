---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-10 commit=2a2f54c -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **M5 Epic 2 — Slice `E2d`: Winning Format Promotion, Bounded-Tail `v4` Knob, & M5 Closure (Wave 4, Gear 2 or Gear 1)** ([ADR 0014 §6](adr/0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict), [`docs/roadmap.md`](roadmap.md#post-mvp-validation--quality-m5)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java`](../src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/PolicyLoader.java`](../src/main/java/com/impatient0/envoy/policy/PolicyLoader.java), [`src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java`](../src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`frontend/src/api/policySections.ts`](../frontend/src/api/policySections.ts), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java), [`docs/replay-eval.md`](replay-eval.md), [`docs/roadmap.md`](roadmap.md), and [`docs/backlog.md`](backlog.md).
  - **Acceptance criteria:**
    Promote the locked `E2c` winning representation from [ADR 0014 §6](adr/0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict) into production:
    (1) `v1_clean` hygiene (strip em-dashes in `dm-runtime-rules.md` and Block 2 `Sticker library:`, `MessageReaction.chosen` attribution in Block 2/3, grounded Block 2 excerpt sticker `sticker_id` + `visual_summary`, and compact enriched mid-turn `read_chat` output), (2) `v2_b2_tool_excerpts` (structured tool-call rendering of Block 2 excerpts, gating `send_sticker` on active grounded catalog IDs rather than visual-cache presence), (3) `v3_b3_compact_echo` (`[delivered #id]` warm-turn echo compaction in `DialogTurnRunner` / `PromptAssembler`), (4) bounded-tail `v4` cold-start Block 3 (flat `USER` `<conversation_history>` prefix + most recent `N` authentic `owner (human)` turns and pure reaction-only peer bursts inside that tail emitted as synthetic `ASSISTANT`/`TOOL_RESULT` turns with `synthetic = true`, stripping `chosen` from synthesized peer lines and leaving `origin = "daemon"` in `USER` chunks) controlled by a single Global Defaults knob `defaults.cold_start_multiturn_owner_turns` (default `12`, range `0..50`, `0` = off) wired into `config/policies.yaml`, `PolicyOverrideSchema` (`DEFAULTS_FIELDS`), and Admin Dashboard **Global Defaults** (`frontend/src/api/policySections.ts`), (5) align `ReplayEvalCli` `baseline` with the new production behavior and close M5 in [`docs/roadmap.md`](roadmap.md).
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Harden async polling flakes in `DialogTurnRunnerStyleCurationTest` & `ScheduledWakeServiceIntegrationTest`:**
  - **Core files:**
    [`src/test/java/com/impatient0/envoy/runner/DialogTurnRunnerStyleCurationTest.java`](../src/test/java/com/impatient0/envoy/runner/DialogTurnRunnerStyleCurationTest.java), [`src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java`](../src/test/java/com/impatient0/envoy/scheduler/ScheduledWakeServiceIntegrationTest.java).
  - **Acceptance criteria:**
    Replace or harden tight wall-clock polling loops (`DialogTurnRunnerStyleCurationTest` line 285–296 and `ScheduledWakeServiceIntegrationTest` line 334–344) that occasionally flake under full-suite CPU contention with deterministic latches/futures or generous completion synchronization so full `./mvnw test` runs pass reliably without timing sensitivity.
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

*(None currently.)*

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Ordered Multi-Tool Write Batching (`send_message` + `send_sticker` + `send_reaction` Composable in One Turn)** ([ADR 0014 §6](adr/0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/resources/tools/dialog-tools.yaml`](../src/main/resources/tools/dialog-tools.yaml), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java)):
  - **Open decision:**
    Keep narrow flat-schema outbound tools (`send_message`, `send_sticker`, `send_reaction`, and future `send_media`/`send_voice_note`) instead of a polymorphic `send_content` tool, while allowing the LLM to emit an ordered batch of ≥ 1 write tools in a single `ASSISTANT` response that executes sequentially under one `markCommitted()` lock and ends the turn after the batch completes;
    ground via `/ground` the exact pacing/hold boundary across batched `/mcp/dialog` calls (zero viewport hold on intermediate writes vs. final-write `hold_in_chat_sec`/`offline_delay_sec`, confirming `tg-cadence` FIFO outbound job ordering and takeover abort handling mid-batch), how `turn_telemetry` / `LiveMonitorTab` records multi-write turns, how `v4` bounded history and Block 2 `v2` excerpts render mixed `reaction + text` and `text + sticker` multi-tool turns, and whether `shadow_draft` mode supports batched sticker/reaction previews.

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
    decide the Flyway `V11` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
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
