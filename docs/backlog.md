---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-15 commit=766df0b -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Block 1 runtime-rules & tool-schema hygiene** ([ADR 0021](adr/0021-llm-reasoning-cache-optout-and-runtime-guardrails.md), [ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/resources/tools/dialog-tools.yaml`](../src/main/resources/tools/dialog-tools.yaml), [`config/policies.yaml`](../config/policies.yaml)):
  Trim duplicated tool-argument mechanics and the duplicated `reply_to_msg_id` paragraph out of Rule 2 in `dm-runtime-rules.md` (keeping concise parameter guidance in `dialog-tools.yaml`, plus fire-and-forget, ordered batching, and `aborted_draft_recovery` behavior in Rule 2), make Rule 3 and Rule 5's humor/warmth carve-out register-neutral (removing `"banter, teasing"` and `"repetitive 1-word backchannels"` after verifying `friend.instructions` in `config/policies.yaml` still covers banter/hooks), and add concise non-verbatim directive phrasing and anti-re-asking guidance to Rule 8 (do not parrot directive wording unless requested; do not mechanically re-ask unanswered questions turn after turn).
  Verification: `./mvnw test` (ensuring `PromptFormatVariantWireMockTest` still sees zero em-dashes in `dm-runtime-rules.md`).

- **Unified cold/warm `v4` history rendering, explicit `TOOL_RESULT` origin attribution, & dangling-session cleanup** ([ADR 0021](adr/0021-llm-reasoning-cache-optout-and-runtime-guardrails.md), [ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java)):
  Retire the device-inaccurate `[owner phone reply]` prefix in `PromptAssembler` (always emit `owner (human): `);
  unify cold-start and warm-session `v4` synthetic `USER`/`ASSISTANT`/`TOOL_RESULT` turn segmentation into one shared code path or dedicated utility (strict anti-spaghetti constraint: zero duplicated history-rendering logic), strictly append-only on warm reconciliation while preserving `[delivered #id]` daemon compaction, `[edited]` deltas, and non-grounded media in `userLines`;
  tag synthetic `v4` `TOOL_RESULT`s with explicit `"origin":"owner (human)"` (`"status":"sent"`) and live Envoy write `TOOL_RESULT`s with `"origin":"envoy (proxy)"` (aligning Rules 4 and 5 wording across both `<conversation_history>` lines and multi-turn `TOOL_RESULT`s);
  and stop persisting `turnCount == 0` or pre-commit-cancelled `CacheSession`s (and eager `reconcileWarmSession` mutations on cancelled wakes) so aborted wakes never leave dangling consecutive `user` turns.
  Verification: `./mvnw test`.

- **Explicit `[ONE-SHOT]` directive confirmation (retiring blind `send_message` auto-confirm)** ([ADR 0021](adr/0021-llm-reasoning-cache-optout-and-runtime-guardrails.md), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java`](../src/main/java/com/impatient0/envoy/mission/DraftResolutionService.java), [`src/main/resources/tools/dialog-tools.yaml`](../src/main/resources/tools/dialog-tools.yaml), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md)):
  Remove blind `resolveActiveOneShotDirectives` auto-confirm on `send_message` (which suffers from an in-flight SQLite race and mid-thread false confirmation);
  allow `record_directive_outcome(status="confirmed")` without `evidence_msg_id` strictly when `directive.oneShot() == true`, requiring a same-turn outbound write and deferring persistence of the `confirmed` outcome until that write succeeds (so aborted or takeover turns never falsely confirm it), and sync `dialog-tools.yaml`, `dm-runtime-rules.md`, [`docs/owner-control-protocol.md`](owner-control-protocol.md), and [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md).
  Open detail to verify against live code before editing:
  exact `DraftResolutionService.approveDraft` behavior when a `[ONE-SHOT]` directive is fulfilled via `save_shadow_draft` in `shadow_draft` mode (whether confirmation defers until owner approval sends the draft).
  Verification: `./mvnw test && rig check-docs && rig reflow-docs --check` (plus live `LlmLiveProviderContractTest` gate since `dialog-tools.yaml` changes).

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Remove remaining MCP client convenience overloads on `DialogClient` and `TgCadenceControlClient`** ([`src/main/java/com/impatient0/envoy/mcp/DialogClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java)):
  Remove the zero-production-caller `DialogClient.readChat()` convenience overload and the delegating `TgCadenceControlClient.mintDialogToken(long)`, `mintDialogToken(long, Integer)`, and `cancelOutboundJobs(long)` convenience overloads, updating all in-repo callers and tests to invoke the canonical signatures directly with zero compatibility shims.
  Verification: `./mvnw -q test`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Mission-Scoped Temporary Autonomy (opt-in autonomy for `observe_only` / `shadow_draft` targets)** ([`docs/roadmap.md`](roadmap.md#cross-service-memory--mission-autonomy), [ADR 0004](adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md)):
  Scoped direction recorded in [`docs/roadmap.md`](roadmap.md#cross-service-memory--mission-autonomy);
  needs `/ground` to settle the Owner Control Protocol `v2.x` opt-in parameter shape (`temporary_autonomy` boolean vs. `execution_mode` enum), Dashboard Live Monitor / Missions visual badge, Hermes confirmation guardrails in [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md), and post-resolution tail-message behavior.

- **Closed-Loop Alignment Eval Suite (Roleplay Peer Engine + LLM-as-Judge)** ([`docs/roadmap.md`](roadmap.md#alignment--behavioral-evaluation), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [`docs/replay-eval.md`](replay-eval.md)):
  Scoped direction recorded in [`docs/roadmap.md`](roadmap.md#alignment--behavioral-evaluation) (superseding the deferred `M5.1` judge/simulated-peer trigger);
  needs `/ground` to settle CLI packaging (sibling entrypoint vs. `ReplayEvalCli` subcommand), scenario fixture schema (YAML vs. JSON), peer-simulator model and beat-drift controls, judge model and `pass@k` variance handling, and report output format.

## Waiting on an external trigger
<!-- Blocked on an upstream release, real-world usage data, or a measured bottleneck; must state the trigger metric or event. -->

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
