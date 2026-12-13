---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-12 commit=33025a7 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **SL1 (Wave 1, Gear 2) — Style Profile Library `V12` Persistence, 3-Tier `style_profile` Policy Selector with Quarantine, & Runtime Resolution** ([ADR 0017](adr/0017-style-profile-library-and-three-tier-style-control.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0015](adr/0015-per-chat-reaction-pragmatics.md)):
  - **Core files:**
    [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java`](../src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java), [`src/main/java/com/impatient0/envoy/policy/PolicyLoader.java`](../src/main/java/com/impatient0/envoy/policy/PolicyLoader.java), [`src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java`](../src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java), [`src/main/java/com/impatient0/envoy/policy/PolicyResolver.java`](../src/main/java/com/impatient0/envoy/policy/PolicyResolver.java), [`src/main/java/com/impatient0/envoy/policy/ResolvedPolicy.java`](../src/main/java/com/impatient0/envoy/policy/ResolvedPolicy.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`src/main/java/com/impatient0/envoy/policy/CompositePolicyCatalogProvider.java`](../src/main/java/com/impatient0/envoy/policy/CompositePolicyCatalogProvider.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideService.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideService.java), [`src/main/java/com/impatient0/envoy/runner/CacheSession.java`](../src/main/java/com/impatient0/envoy/runner/CacheSession.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java), plus new `V12__style_library.sql`, `StyleLibraryProfile`, `StyleLibraryRepository`, and `StyleLibraryService`.
  - **Acceptance criteria:**
    Implement [ADR 0017 §1–§3](adr/0017-style-profile-library-and-three-tier-style-control.md#1-flyway-v12-sqlite-schema-style_library_profiles):
    add Flyway `V12__style_library.sql` (`style_library_profiles` keyed by `slug TEXT PRIMARY KEY`), `StyleLibraryRepository`, and `StyleLibraryService` (CRUD, slug validation `^[a-z0-9][a-z0-9_-]{0,63}$`, reference-guarded delete with `?force=true` clearing referencing `policy_overrides` rows and recomposing `CompositePolicyCatalogProvider`, and selective `CacheSession` eviction on update/delete);
    register canonical 3-tier leaf path `style_profile` (`curator` | `off` | `library:<slug>`, default `"curator"` on `defaults`, excluded from `MCP_WRITABLE_CHAT_FIELDS`) across `config/policies.yaml`, policy loader/serializer/resolver/schema, and `CompositePolicyCatalogProvider` (fail-closed `400` on unknown `library:<slug>` writes; single-row quarantine on missing `library:<slug>` falling back to nearest valid parent on non-`defaults` scopes and forcing `"off"` on top-level `defaults` with a `QuarantineWarning`);
    include `policy.styleProfile()` in `CacheSession.SessionFingerprint`;
    route `DialogTurnRunner` cold wake across `curator`, `off`, and `library:<slug>` (skipping Run 1/Run 2 curation and `get_style_profile` RPCs on `off` and `library:<slug>`, honoring `disabled` flags across stickers/emojis/reactions and active `toolpack` gating);
    render reference-template Block 2 framing with explicit anti-bleed guard and origin spans in `PromptAssembler`;
    and add `ReplayEvalCli` / `HistoricalReplayEvaluator` parity with full unit/integration test coverage.
  - **Verification:**
    `./mvnw test`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Strip future `chosen == true` owner reactions in mid-turn `HistoricalReplayEvaluator.executeReadChatInMemory`** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0016](adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java).
  - **Acceptance criteria:**
    When an evaluated turn invokes `read_chat` mid-turn, strip `chosen == true` owner reactions from the currently evaluated `turn.peerBurst()` messages inside `executeReadChatInMemory` before `PromptAssembler.renderReadChatCompact` runs (preserving peer-origin reactions and prior-turn owner reactions), with unit/WireMock regression coverage.
  - **Verification:**
    `./mvnw test`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **SL2 (Wave 2, Gear 2) — Multi-Chat De-Identifying Style Extraction, Cloning, `.envoy-style.json` `v1` Export/Import, & `/admin/api/style-library/**`** ([ADR 0017 §4–§5](adr/0017-style-profile-library-and-three-tier-style-control.md#4-multi-chat-de-identifying-extraction--cloning)):
  - **Unblocks when:**
    `SL1` merges to `main`.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java`](../src/main/java/com/impatient0/envoy/admin/AdminPoliciesController.java), [`src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java`](../src/main/java/com/impatient0/envoy/admin/AdminConfiguration.java), plus new `style-library-extractor-contract.md`, `pragmatics-library-extractor-contract.md`, `StyleProfileExtractorService`, `StyleLibraryTransferService`, and `AdminStyleLibraryController`.
  - **Acceptance criteria:**
    Implement [ADR 0017 §4–§5](adr/0017-style-profile-library-and-three-tier-style-control.md#4-multi-chat-de-identifying-extraction--cloning):
    add `StyleProfileExtractorService` supporting `1..5` manually chosen `source_chat_ids` (any mirrored chat including `ignore`/`observe_only`), turn-weighted `StyleMetrics` aggregation, proportional candidate pooling with synthetic snippet IDs, Run 1 `style-library-extractor-contract.md` emitting deterministic exact-substring redaction edits applied over reconstructed raw rows + synthetic `1..N` `msg_id` renumbering (returning a preview draft with highlighted redaction spans without persisting), and optional Run 2 `pragmatics-library-extractor-contract.md` (with `include_stickers` defaulting to `false`);
    add `POST /admin/api/style-library/{slug}/clone` and full authenticated `/admin/api/style-library/**` CRUD (`GET`, `GET /{slug}`, `POST`, `PUT /{slug}`, `DELETE /{slug}`, `POST /extract`, `GET /{slug}/export?include_stickers=false`, `POST /import?dry_run=true|false`);
    enforce `.envoy-style.json` `schema_version: 1` (`<= 1 MiB`) validation, slug-collision handling, and local `GET /media/sticker/{sticker_id}?thumb_only=true` probing on import (`<= 30` stickers, auto-disabling missing stickers with explicit warnings) with comprehensive unit/MockMvc/WireMock tests.
  - **Verification:**
    `./mvnw test`.

- **SL3 (Wave 3, Gear 1) — Dashboard 3-Tier `Style Profile` Tabs (`Defaults`, `Profiles`, `Modifiers`, `Contacts`) & Inline `Clone & Customize`** ([ADR 0017 §6](adr/0017-style-profile-library-and-three-tier-style-control.md#6-dashboard-ui-architecture-human-ui-gate--gear-1-slices-sl3--sl4)):
  - **Unblocks when:**
    `SL2` merges to `main`.
  - **Core files:**
    [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/api/policySections.ts`](../frontend/src/api/policySections.ts), [`frontend/src/features/policies/PolicyFieldEditor.tsx`](../frontend/src/features/policies/PolicyFieldEditor.tsx), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`scripts/preview-dashboard.sh`](../scripts/preview-dashboard.sh).
  - **Acceptance criteria:**
    Implement the [ADR 0017 §6](adr/0017-style-profile-library-and-three-tier-style-control.md#6-dashboard-ui-architecture-human-ui-gate--gear-1-slices-sl3--sl4) tier `Style Profile` tab architecture in Gear 1:
    add `Style Profile` tabs to Defaults, Primary Profiles, and Modifiers and upgrade Contact `StyleProfileTab` with the shared 3-option selector (`Curator` | `Library` + resolved profile picker | `Off`) using implicit inheritance, provenance badges, and a `Reset` action once overridden;
    render in-place read-only library previews (with `Open in Style Library` and atomic inline `Clone & Customize`), clear per-contact curator info notices on non-contact tiers, clean `Off` empty states, `PolicyFieldEditor` support for `style_profile`, and `scripts/preview-dashboard.sh` fixtures with unit tests.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build`.

- **SL4 (Wave 3/4, Gear 1) — Dedicated `Style Library` Page (`/style-library`), Multi-Chat Extraction Wizard, Redaction Review, & `.envoy-style.json` Import/Export UI** ([ADR 0017 §6](adr/0017-style-profile-library-and-three-tier-style-control.md#6-dashboard-ui-architecture-human-ui-gate--gear-1-slices-sl3--sl4)):
  - **Unblocks when:**
    `SL2` merges to `main` (recommended after `SL3` or in parallel once shared API client types are settled).
  - **Core files:**
    [`frontend/src/App.tsx`](../frontend/src/App.tsx), [`frontend/src/features/shell/DashboardShell.tsx`](../frontend/src/features/shell/DashboardShell.tsx), [`frontend/src/api/client.ts`](../frontend/src/api/client.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), plus new `StyleLibraryPage` and extraction/redaction/import-export components under `frontend/src/features/`.
  - **Acceptance criteria:**
    Implement the [ADR 0017 §6](adr/0017-style-profile-library-and-three-tier-style-control.md#6-dashboard-ui-architecture-human-ui-gate--gear-1-slices-sl3--sl4) `/style-library` UI in Gear 1:
    top-level `Style Library` sidebar entry, profile list with referencing-scope badges, `New Blank Profile`, `Clone`, reference-safe `Delete` (with force-clear confirmation when referenced), full free-text editor (metadata, `pragmatic_notes`, synthetic excerpts, and `emojis`/`reactions`/`stickers` with `disabled` toggles), Multi-Chat Extraction Wizard (`1..5` searchable chats including `ignore`/`observe_only`, options, interactive highlighted Redaction Diff Review before saving), and `.envoy-style.json` `v1` Export (opt-in stickers checkbox) & two-step dry-run Import preview modal with unit tests.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build`.

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Live Monitor summary-row `focus` ignores cached viewport state** ([ADR 0009](adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [`src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java`](../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java)):
  - **Open decision:**
    `buildActiveChatSummary` computes `focus` via `FocusPacingEngine.snapshot(policy, chatId, now)` without the viewport floor, while the per-contact snapshot applies `daemonInChat` / `lastDaemonInChatAt`, so the Contacts list and the contact detail can disagree;
    decide whether the zero-RPC summary should apply the viewport floor from cached `ConnectorActivityCache` state (aligning both views) or keep the unfloored value intentionally and document why.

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
    decide the Flyway `V13` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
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
