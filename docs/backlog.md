---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-09 commit=0f65445 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **M5 Epic 1 — Slice `E1a`: Cadence Protocol `v1.8` DTOs/Clients, Multi-Turn Excerpt Config, & `send_sticker` Tool Plumbing** (Gear 2, Wave 1; [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/mcp/MediaMetadata.java`](../src/main/java/com/impatient0/envoy/mcp/MediaMetadata.java), [`src/main/java/com/impatient0/envoy/mcp/StyleCandidateMessage.java`](../src/main/java/com/impatient0/envoy/mcp/StyleCandidateMessage.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/ToolpackShaper.java`](../src/main/java/com/impatient0/envoy/policy/ToolpackShaper.java), [`config/policies.yaml`](../config/policies.yaml), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/resources/tools/dialog-tools.yaml`](../src/main/resources/tools/dialog-tools.yaml), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java).
  - **Acceptance criteria:**
    Add `v1.8` optional sticker fields (`sticker_id`, `sticker_set_name`, `sticker_animated`) to `MediaMetadata` and `StyleCandidateMessage`, `max_exchange_turns` (`1..12`, default `6`) on `getStyleProfile`, `/mcp/ro` `get_sticker_emoji_context` DTOs and client method, `/mcp/dialog` `send_sticker` client method and `sticker_not_found` `WritePolicyReason`, `defaults.style_curator` knobs (`max_exchange_turns: 6`, `pragmatics_enabled: true`, `max_stickers_per_chat: 12`, `max_emojis_per_chat: 8`) + `toolpacks.personal` `send_sticker` + `envoy.style-curator.{max-output-tokens: 8192, max-vision-summaries-per-run: 15}`, `ToolpackShaper` `DIALOG_WRITE_TOOLS` + dynamic `hasGroundedStickerCatalog` gating, `dialog-tools.yaml` `send_sticker` schema, and `HistoricalReplayEvaluator` in-memory `send_sticker` handling per [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md).
  - **Verification:**
    `./mvnw test` (cross-repo live interop requires sibling `tg-cadence` `v1.8` `T1`–`T2`).
- **M5 Epic 1 — Slice `E1b`: Flyway `V9` Sticker Vision Cache & Decoupled Pragmatics/Multi-Turn Curator** (Gear 2, Wave 2 after `E1a`; [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)):
  - **Core files:**
    [`src/main/resources/db/migration/V8__chat_style_profiles.sql`](../src/main/resources/db/migration/V8__chat_style_profiles.sql) (add `V9__sticker_pragmatics.sql`), [`src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java), [`src/main/java/com/impatient0/envoy/media/ImageSummaryService.java`](../src/main/java/com/impatient0/envoy/media/ImageSummaryService.java), [`src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java`](../src/main/java/com/impatient0/envoy/media/FfmpegMediaProcessor.java), [`src/main/java/com/impatient0/envoy/media/TgCadenceMediaClient.java`](../src/main/java/com/impatient0/envoy/media/TgCadenceMediaClient.java), [`src/main/resources/prompts/style-curator-contract.md`](../src/main/resources/prompts/style-curator-contract.md), [`src/main/resources/prompts/style-curator-instructions.md`](../src/main/resources/prompts/style-curator-instructions.md).
  - **Acceptance criteria:**
    Add Flyway `V9__sticker_pragmatics.sql` (`sticker_visual_cache` + `chat_pragmatics_profiles`) and Jdbi repositories;
    update `StyleProfileCuratorService` to pass `max_exchange_turns`, deduplicate selected owner `msg_id`s across excerpts, use configurable `envoy.style-curator.max-output-tokens` (`8192`), and leave per-emoji irony to pragmatics when enabled;
    implement async `StickerEmojiPragmaticsService` with hybrid 3-format global sticker vision caching (`.webp` full image, `.webm` `2–3` keyframes via `FfmpegMediaProcessor`, `.tgs` `?thumb_only=true` JPEG thumbnail with graceful fallback, bounded by `max-vision-summaries-per-run`), focused pragmatics LLM curation (skipped on sticker/emoji-free chats), per-sticker disable/pin/delete operations, and targeted `CacheSession` eviction per [ADR 0013 §2](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md).
  - **Verification:**
    `./mvnw test`.
- **M5 Epic 1 — Slice `E1c`: Runtime `send_sticker` Execution & Context-Grounded Block 2 Assembly** (Gear 2, Wave 3 after `E1b`; [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/ResolvedStyleProfile.java`](../src/main/java/com/impatient0/envoy/runner/ResolvedStyleProfile.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md).
  - **Acceptance criteria:**
    Retire bare `Top emojis:` in curated Block 2 when pragmatics curation is active, render bounded `Emoji pragmatics:` (`<= max_emojis_per_chat`) and `Sticker library:` (`<= max_stickers_per_chat`, gated on `send_sticker` in `activeToolNames`), and enrich Block 3 sticker tags with cached `sticker_visual_cache` descriptions;
    wire `hasGroundedStickerCatalog` into `ToolpackShaper`, fail-closed validate `send_sticker.sticker_id` against the chat's active grounded catalog before calling `/mcp/dialog` `send_sticker` with `FocusPacingEngine` / `TurnPacingClassifier` presence timings, trigger async pragmatics refresh on cold wake, and update `dm-runtime-rules.md` per [ADR 0013 §3](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md).
  - **Verification:**
    `./mvnw test`.
- **M5 Epic 1 — Slice `E1d`: Lean Admin API & Dashboard Style Profile Tab Pragmatics Visibility** (Gear 1, Wave 4 after `E1c`; [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx).
  - **Acceptance criteria:**
    Expose persisted sticker & emoji pragmatics (status, visual summaries, pragmatic notes, per-sticker enable/disable toggle, manual refresh/reset) on authenticated `/admin/api/contacts/{chatId}/style-profile` (or `/pragmatics`), surface a compact Sticker & Emoji Pragmatics section inside `ContactDetailPage`'s **Style Profile** tab (`?tab=style`), and expose the new `defaults.style_curator` knobs in **Global Defaults** per [ADR 0013 §3.4](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md).
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- _(None.)_

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- _(None.)_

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
    decide the Flyway `V9` cache table schema, refresh cadence (startup + TTL vs. manual refresh button), and whether per-field capability filtering (STT / vision vs. full catalog search) is needed.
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
- **3-Tier `engagement` Policy Posture (`minimal` / `conversational` / `engaged`)** ([ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
  Triggered after evaluating live post-overhaul conversational baseline from Slices S1–S3;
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
