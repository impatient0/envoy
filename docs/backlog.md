---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-14 commit=e0c1fbe -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Balanced multi-chat Style Library extraction pooling, stratified sampling, and per-chat diversity cap** ([ADR 0017 §4](adr/0017-style-profile-library-and-three-tier-style-control.md), [`src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileExtractorService.java), [`src/main/resources/prompts/style-library-extractor-contract.md`](../src/main/resources/prompts/style-library-extractor-contract.md), [`src/test/java/com/impatient0/envoy/runner/StyleProfileExtractorServiceTest.java`](../src/test/java/com/impatient0/envoy/runner/StyleProfileExtractorServiceTest.java)):
  Replace linear `sample_size_turns` candidate allocation and chronological `0..quota-1` prefix slicing in `StyleProfileExtractorService` with equal-per-chat candidate quotas (redistributing unused capacity from sparse chats) and stratified selection across each chat's candidates (fetching per-chat `max_candidates` sized to the quota or evenly stride/kind-stratifying rather than truncating to the oldest snippets), damp `computeWeightedMetrics` / `aggregateRankedStrings` with `sqrt(sample_size_turns)` so one high-volume chat cannot overwhelm four peer chats, interleave Run 2 `appendSamples` round-robin across source chats instead of filling `MAX_SAMPLES_PER_PRAGMATICS_ITEM` in sequential `source_chat_ids` order, and add an explicit per-chat excerpt diversity ceiling (`<= max(2, ceil(target_excerpts / active_chats) + 1)` from any single `cK_*` when multiple source chats supply valid candidates) in `style-library-extractor-contract.md` plus ADR 0017 §4 and unit-test updates.
  Verification: `./mvnw -q test -Dtest=StyleProfileExtractorServiceTest,AdminStyleLibraryControllerMockMvcTest,AdminStyleLibraryIntegrationTest` and `rig check-docs`.
- **Handle mandatory-reasoning OpenRouter endpoints in `OpenAiCompletionsLlmClient` and `ImageSummaryService`** ([ADR 0003 §2](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0004 §2](adr/0004-policy-engine-media-pacing-and-missions.md), [`src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java`](../src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java), [`src/main/java/com/impatient0/envoy/media/ImageSummaryService.java`](../src/main/java/com/impatient0/envoy/media/ImageSummaryService.java), [`src/test/java/com/impatient0/envoy/llm/LlmWireAdaptersWireMockTest.java`](../src/test/java/com/impatient0/envoy/llm/LlmWireAdaptersWireMockTest.java), [`src/test/java/com/impatient0/envoy/media/ImageSummaryServiceWireMockTest.java`](../src/test/java/com/impatient0/envoy/media/ImageSummaryServiceWireMockTest.java)):
  When an OpenRouter request sent with `ReasoningEffort.NONE` (`reasoning: {"enabled": false}`) returns HTTP 400 indicating mandatory reasoning (`"Reasoning is mandatory"` / `"cannot be disabled"`), retry once in `OpenAiCompletionsLlmClient` with `reasoning: {"effort": "low"}` and ensure a reasoning-safe output token floor (e.g. `Math.max(maxTokens, 1024)`) so reasoning tokens do not starve `textContent` on compact utility calls like `ImageSummaryService` (`maxTokens = 256` with `vision_summary_model: same`) or `LlmAudioSpeechToTextClient`.
  Verification: `./mvnw -q test -Dtest=LlmWireAdaptersWireMockTest,ImageSummaryServiceWireMockTest`.
- **`QR1` — Quote-reply interruption nudge in `aborted_draft_recovery` and `dm-runtime-rules.md` alignment** ([ADR 0020 §4](adr/0020-universal-ingestion-delay-and-cadence-v1-11.md), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/test/java/com/impatient0/envoy/runner/PromptAssemblerTest.java`](../src/test/java/com/impatient0/envoy/runner/PromptAssemblerTest.java)):
  Add a contextual quote-reply nudge inside Block 4 `aborted_draft_recovery` when an outbound burst is interrupted (highlighting `reply_to_msg_id` on the opening bubble when pivoting to an earlier peer message or resuming a split thread), rebalance the defensive quote-reply omission phrasing in `dm-runtime-rules.md`, and align rule #4's authoritative style header wording so it covers both `## Owner's Writing Style in This Chat` and `## Owner's Writing Style (Reference Template: ...)` library profiles.
  Verification: `./mvnw -q test -Dtest=PromptAssemblerTest,DialogTurnRunnerStyleLibraryTest`.
- **`IG1` — Universal Envoy ingestion delay, `early_read_before_llm` retirement, and Cadence Protocol `v1.11` wiring** ([ADR 0020 §1–§3](adr/0020-universal-ingestion-delay-and-cadence-v1-11.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java`](../src/main/java/com/impatient0/envoy/scheduler/FocusPacingEngine.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/mcp/DialogClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java), [`frontend/src/api/policySections.ts`](../frontend/src/api/policySections.ts), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts)):
  Document Cadence Protocol `v1.11` (`reading_pause_sec`, `media_ingestion_speed`, and `tg-cadence`-native async `ReadMessageContents` listen receipts) in [`docs/cadence-protocol.md`](cadence-protocol.md), replace `defaults.focus.read_beat_{min,max,cps}` with `min_ingestion_delay`, `max_ingestion_delay`, `reading_chars_per_sec`, and `media_ingestion_speed` (default `1.25`) driving one universal `MessageRecord`/`MediaArtifact` ingestion calculator, retire `early_read_before_llm` (`EarlyReadMode`) cleanly across all in-repo callers (including `frontend/src/api/{policySections,types}.ts` DTO cleanup with zero visual layout changes) in favor of uniform in-chat-only pre-LLM reads, dynamically expand in-chat `mark_as_read` `hold_in_chat_sec` when `ingestion_delay_sec` exceeds `early_read_headroom`, and pass `reading_pause_sec` + `media_ingestion_speed` on `/mcp/dialog` write calls.
  Deployment prerequisite: sibling `tg-cadence` repository MUST ship Cadence Protocol `v1.11` (`reading_pause_sec`, `media_ingestion_speed`, and async `ReadMessageContents` listen receipts with per-chat cooldown and chat-close/takeover cancellation) before or together with deploying Envoy `IG1`, and live `policies.yaml` must drop retired `early_read_before_llm` and `focus.read_beat_*` keys.
  Verification: `./mvnw -q test` and `npm --prefix frontend test` and `rig check-docs`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

- **Synthetic `ASSISTANT`/`TOOL_RESULT` formatting for Block 2 style excerpts** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0017 §3](adr/0017-style-profile-library-and-three-tier-style-control.md), [ADR 0020 §4](adr/0020-universal-ingestion-delay-and-cadence-v1-11.md), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java)):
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
