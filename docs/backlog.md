---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-13 commit=4e397bf -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Slice `OP1`: Owner Profile SQLite Override (`V13`), Live Block 1 Resolution, Opt-In Session Eviction, & `/admin/api/owner-profile`** ([ADR 0019](adr/0019-owner-profile-editor-and-provider-model-picker.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Execution:**
    Gear 2, Wave 1 (parallel with `MP1`; merge `OP1` before `MP1` so Flyway `V13 -> V14` lands monotonically).
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java`](../src/main/java/com/impatient0/envoy/runner/PromptResourceLoader.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/CacheSessionStore.java`](../src/main/java/com/impatient0/envoy/runner/CacheSessionStore.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java`](../src/main/java/com/impatient0/envoy/runner/RunnerConfiguration.java), [`src/main/java/com/impatient0/envoy/admin/AdminUiController.java`](../src/main/java/com/impatient0/envoy/admin/AdminUiController.java), [`src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java), plus new Flyway `V13__config_overrides.sql`, `ConfigOverrideKey`, `ConfigOverrideRepository`, `OwnerProfileService`, and `AdminOwnerProfileController`.
  - **Acceptance criteria:**
    Implement the authorized `V13__config_overrides.sql` schema, `ConfigOverrideKey` allowlist (`OWNER_PROFILE`), `mtime`-checked `config/owner-profile.md` baseline coexistence, `CacheSessionStore.evictAll()`, Prompt Inspector provenance (`envoy.db · owner_profile (override)` vs. `file · config/owner-profile.md`), `ReplayEvalCli` `--envoy-db` override parity, `AdminUiController` `/admin/owner-profile` (and `/admin/style-library`, `/admin/style-library/{slug}`) route registration, and the `GET` / `PUT` / `DELETE /admin/api/owner-profile` contract in [ADR 0019 §1–§2](adr/0019-owner-profile-editor-and-provider-model-picker.md) with unit and MockMvc/integration tests (registering `ConfigOverrideRepository` in `RunnerConfiguration` to keep Wave 1 disjoint from `MP1`).
  - **Verification:**
    `./mvnw test`.

- **Slice `MP1`: Protocol-Dispatched Provider Model Catalog (`V14`), Lazy TTL Cache, & `/admin/api/models`** ([ADR 0019](adr/0019-owner-profile-editor-and-provider-model-picker.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Execution:**
    Gear 2, Wave 1 (parallel with `OP1`; merge after `OP1` so Flyway `V13 -> V14` lands monotonically).
  - **Core files:**
    [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/java/com/impatient0/envoy/llm/LlmProperties.java`](../src/main/java/com/impatient0/envoy/llm/LlmProperties.java), [`src/main/java/com/impatient0/envoy/llm/LlmConfiguration.java`](../src/main/java/com/impatient0/envoy/llm/LlmConfiguration.java), plus new Flyway `V14__model_catalog_cache.sql`, `ModelCatalogProperties`, `ModelCatalogRepository`, protocol-dispatched `ModelCatalogFetcher`, `ModelCatalogService`, and `AdminModelsController`.
  - **Acceptance criteria:**
    Implement the authorized `V14__model_catalog_cache.sql` tables (`llm_model_catalog_providers`, `llm_model_catalog_entries`, zero `CHECK` constraints on `provider_name`/`preset`), `LlmPreset.Protocol`-dispatched fetchers (`OPENAI_COMPLETIONS`, `GOOGLE_GEMINI` with `generateContent` filter & `models/` strip, `ANTHROPIC_MESSAGES` with pagination & known `["text","image"]` modalities), dynamic `envoy.llm.providers` reconciliation + `envoy.llm.model-routes` route aliases, `LlmRouter`-exact `policy_value` prefix formatting, lazy TTL coalesced refresh with zero startup network calls, soft capability filtering (`supported` / `unknown` / `unsupported`), and `GET /admin/api/models` + `POST /admin/api/models/refresh` per [ADR 0019 §3–§4](adr/0019-owner-profile-editor-and-provider-model-picker.md) with WireMock coverage across all 5 presets and pagination/failure paths (registering `ModelCatalogRepository` in `LlmConfiguration` to keep Wave 1 disjoint from `OP1`).
  - **Verification:**
    `./mvnw test` (plus architect-session `LlmLiveProviderContractTest` gate before `/wrap-up` per `AGENTS.md`).

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Slice `OP2`: Dashboard Owner Profile Editor UI (`/owner-profile`)** ([ADR 0019 §5](adr/0019-owner-profile-editor-and-provider-model-picker.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Unblocking condition:**
    Slice `OP1` merged on `main`.
  - **Execution:**
    Gear 1 (Interactive Pairing — human-gated UI under `.rig/rules/ui-change-gate.md`), Wave 2.
  - **Core files:**
    [`frontend/src/App.tsx`](../frontend/src/App.tsx), [`frontend/src/features/shell/DashboardShell.tsx`](../frontend/src/features/shell/DashboardShell.tsx), [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`scripts/preview-dashboard.sh`](../scripts/preview-dashboard.sh), plus new `OwnerProfilePage` feature module and Vitest tests.
  - **Acceptance criteria:**
    Add the `Owner Profile` navigation entry under `Global` (`/owner-profile`), Markdown editor with live token count, override vs. file-baseline provenance badge, baseline preview and Reset-to-baseline confirmation, sticky save bar with opt-in *"Also evict N active cache sessions now"* toggle defaulting to `false`, preview stub fixtures, and Vitest coverage.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build`.

- **Slice `MP2`: Dashboard Search-as-You-Type `ModelCombobox` Across All 5 Model Policy Fields** ([ADR 0019 §5](adr/0019-owner-profile-editor-and-provider-model-picker.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Unblocking condition:**
    Slice `MP1` merged on `main`.
  - **Execution:**
    Gear 1 (Interactive Pairing — human-gated UI under `.rig/rules/ui-change-gate.md`), Wave 2.
  - **Core files:**
    [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx), [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`scripts/preview-dashboard.sh`](../scripts/preview-dashboard.sh), plus new reusable `ModelCombobox` component and Vitest tests.
  - **Acceptance criteria:**
    Wire a keyboard-accessible search-as-you-type `ModelCombobox` across all 5 model fields (`model`, `stt_model`, `vision_summary_model`, `semantic_classifier.model`, `style_curator.model`) backed by `/admin/api/models`, supporting unrestricted free-text entry, per-field sentinel quick-picks (`"none"`, `"same"`, `""`), soft capability filtering (`audio` on `stt_model`, `image` on `vision_summary_model`) with a 1-click *"Show all models"* toggle, provider/capability/context/price metadata badges when present, inline Refresh button with per-provider status feedback, preview stub fixtures, and Vitest coverage.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build`.

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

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
