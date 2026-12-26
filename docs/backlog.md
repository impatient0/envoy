---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-24 commit=609e518 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Fall back to `LastPromptSnapshotStore` post-round trace on warm `AlignmentEvalRunner` turns that skip `CacheSession` append** ([ADR 0023 §3](adr/0023-closed-loop-alignment-eval-suite.md), [`src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalRunner.java`](../src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalRunner.java)):
  When a warm turn already has a live `CacheSession` (`sessionOpt.isPresent()`) and `DialogTurnRunner` skips appending to `session.appendOnlyHistory()` (zero-tool response or `abortedByTakeover`), `history.size() == lastBlock3Count` causes `AlignmentEvalRunner` to slice an empty range and drop that turn's `toolCalls` and `reasoning`;
  fall back to `extractFallbackTrace(runtime.promptSnapshotStore(), scenario.chatId())` when the session-history delta is empty so warm-turn zero-tool completions and mid-turn aborts are captured in eval traces.
  Verification: `./mvnw test`.

- **Extract shared `DialogWriteBatchEngine` / `ValidatedWriteSpec` and cold-start budget-trimming helpers between `DialogTurnRunner` and `HistoricalReplayEvaluator`, and collapse `DialogTurnRunner` burst/wake preflight duplication** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0016](adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java)):
  Lift `ValidatedWriteSpec`, `WriteValidationResult`, write-call schema/argument validation, and the pure multi-tool write-batch orchestration protocol (mixed-exclusive rejection, trailing-`noop` strip, strict-prefix deduplication, hybrid prefix validation, and retry signaling) plus shared cold-start binary-search token-budget trimming and `extractGroundedStickerIds` out of `DialogTurnRunner` so `HistoricalReplayEvaluator` shares a single canonical implementation instead of duplicating ~350 LOC, and unify the duplicated post-read turn preflight between `DialogTurnRunner.handleIncomingBurst` and `DialogTurnRunner.handleScheduledWake` without altering per-turn commit/abort state invariants.
  Verification: `./mvnw test`.

- **Deduplicate style/pragmatics curation and sticker-vision internals across `StickerEmojiPragmaticsService`, `StyleProfileCuratorService`, `StyleProfileExtractorService`, and `StyleLibraryService`** ([ADR 0012 §3](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013 §2](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0017 §4](adr/0017-style-profile-library-and-three-tier-style-control.md), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java), [`src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java), [`src/main/java/com/impatient0/envoy/runner/StyleLibraryService.java`](../src/main/java/com/impatient0/envoy/runner/StyleLibraryService.java)):
  Extract a cohesive `StickerVisionSummarizer` (unifying the two ~100-LOC sticker vision loops in `StickerEmojiPragmaticsService` and the duplicate `findVisualSummaries` helper in `StyleLibraryService`), extract a package-private `PerChatCurationCoordinator` for the duplicated virtual-thread CAS `InFlightRun` / `launchCoalesced` state machine, deduplicate the ~80-LOC verbatim excerpt reconstruction loop between `StyleProfileCuratorService` and `StyleProfileExtractorService`, factor a generic hint-list merge helper in `StickerEmojiPragmaticsService.updatePersistedProfile`, and replace `StyleProfileCuratorService`'s private `loadClasspathResource` copy with `PromptResourceLoader.loadClasspathResource`.
  Verification: `./mvnw test`.

- **Un-nest public DTO clusters from `AdminContactsController`, `AlignmentEvalReport`, `StickerEmojiPragmaticsService`, and `StyleProfileExtractorService`** ([`AGENTS.md`](../AGENTS.md), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalReport.java`](../src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalReport.java), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java)):
  Move `AdminContactsController`'s 12 nested `public record` REST request/response DTOs into a dedicated `admin` DTO package (matching `admin/livemonitor/dto/`), extract `AlignmentDiffReport` and `ScenarioDiff` from `AlignmentEvalReport` into a standalone top-level `AlignmentDiffReport` record (matching `ReplayDiffReport`), and extract the cross-package `public record` update/preview DTOs from `StickerEmojiPragmaticsService` and `StyleProfileExtractorService` while preserving 100% of `/admin/api/**` and eval report JSON shapes.
  Verification: `./mvnw test`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Dashboard Mission Control Page (Backend `/admin/api/missions/**` + Frontend UI)** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0022](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)):
  Needs `/ground` to settle read-only vs. interactive control scope (listing/filtering active & historical missions, inline target/mission cancel and directive revocation vs. launching/continuing missions from the Dashboard), exact `/admin/api/missions/**` REST contract, navigation placement in `DashboardShell`, and relationship to `LiveMonitorTab`'s per-contact Active Directives card.

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

- **Repo-backed `PragmaticsPort.findVisualSummaries` adapter in `AlignmentEvalRuntimeFactory` for sticker-bearing alignment scenarios** ([ADR 0023 §2](adr/0023-closed-loop-alignment-eval-suite.md), [`src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalRuntimeFactory.java`](../src/main/java/com/impatient0/envoy/eval/alignment/AlignmentEvalRuntimeFactory.java)):
  Triggered if a future alignment scenario includes sticker messages and requires Block 3 / `TurnPacingClassifier` visual summaries from seeded `visualCacheRepo` rows (currently `PragmaticsPort.noop()` returns empty maps for `findVisualSummaries`, while Block 2 reads `visualCacheRepo` directly through `StyleLibraryService`).

- **Synthetic `ASSISTANT`/`TOOL_RESULT` formatting for Block 2 style excerpts** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0017 §3](adr/0017-style-profile-library-and-three-tier-style-control.md), [ADR 0020 §5](adr/0020-universal-ingestion-delay-and-cadence-v1-11.md), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
  Triggered if live production dialogs after `QR1` still show persistent quote-reply underuse (or severe cold-start style drift on zero-history library chats) that prompt nudges alone do not resolve;
  would evaluate rendering style reference excerpts as isolated synthetic `USER`/`ASSISTANT`/`TOOL_RESULT` tool-call pairs via `ReplayEvalCli` while verifying zero cross-topic bleed.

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
