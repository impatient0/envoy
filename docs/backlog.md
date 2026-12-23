---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-15 commit=766df0b -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **`C1` — Remove remaining MCP client convenience overloads on `DialogClient` and `TgCadenceControlClient` (Gear 2, Wave 1, parallel with `MA1a`)** ([`src/main/java/com/impatient0/envoy/mcp/DialogClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogClient.java), [`src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java`](../src/main/java/com/impatient0/envoy/mcp/DialogMcpClient.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceControlClient.java)):
  Remove the zero-production-caller `DialogClient.readChat()` convenience overload and the delegating `TgCadenceControlClient.mintDialogToken(long)`, `mintDialogToken(long, Integer)`, and `cancelOutboundJobs(long)` convenience overloads, updating all 18 affected test files (15 fake `DialogClient` definitions plus `TgCadenceCrossSdkLoopbackTest`, `TgCadenceMcpClientsWireMockTest`, and `TgCadenceStaleSessionRetryTest`) to invoke canonical signatures directly with zero compatibility shims.
  Verification: `./mvnw test`.

- **`MA1a` — Mission-Scoped Temporary Autonomy & Owner Control Protocol `v3.0` Core (Gear 2, Wave 1, parallel with `C1`)** ([ADR 0022 §1–§2, §5](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md), [`docs/owner-control-protocol.md`](owner-control-protocol.md), [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md), [`src/main/java/com/impatient0/envoy/state/Directive.java`](../src/main/java/com/impatient0/envoy/state/Directive.java), [`src/main/java/com/impatient0/envoy/state/DirectiveRepository.java`](../src/main/java/com/impatient0/envoy/state/DirectiveRepository.java), [`src/main/java/com/impatient0/envoy/mission/MissionService.java`](../src/main/java/com/impatient0/envoy/mission/MissionService.java), [`src/main/java/com/impatient0/envoy/mission/ContactControlService.java`](../src/main/java/com/impatient0/envoy/mission/ContactControlService.java), [`src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java`](../src/main/java/com/impatient0/envoy/mission/EnvoyMcpServerConfiguration.java)):
  Implement Flyway `V15` adding `directives.temporary_autonomy INTEGER NOT NULL DEFAULT 0`, introduce `EffectiveModeResolver` (read-time expiry `deadline_at > now`, `autonomy_paused` precedence, `BASE` / `TEMPORARY_AUTONOMY` / `TAIL_WATCH` posture, and in-memory per-chat tail-watch escalation tracking), execute the Owner Control Protocol `v3.0` cutover (`11 -> 9` MCP tools: `start_mission` with `proactive` default `true` and `execution_mode` enum `"default" | "allow_shadow_drafts" | "temporary_autonomy"`, `continue_mission` with `execution_mode` and zero silent inheritance, `cancel_mission(mission_id, chat_id?, reason?)`, retiring `dispatch_outreach`, `set_chat_directive`, and `clear_chat_directive`), enforce mandatory future `deadline_at` and runnable-model / `send_message`-toolpack pre-flight checks on `temporary_autonomy`, extend `sweepExpiredMissions` to expire all active directives past `deadline_at` (including `wrap_up_only` rows on closed missions) and cancel pending `incoming_burst` wakes on `observe_only` when the last grant ends, add additive `temporary_autonomy`, `temporary_autonomy_eligible`, `effective_mode`, and `temporary_autonomy_active` fields to mission/contact DTOs, and update [`docs/owner-control-protocol.md`](owner-control-protocol.md) and [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md) (including the targeted confirmation guardrails in [ADR 0022 §5](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)).
  Authorized contract changes:
  Flyway `V15`, Owner Control Protocol `v3.0` `/mcp` surface + [`skills/envoy/SKILL.md`](../skills/envoy/SKILL.md), and additive `ContactSummary` fields per [ADR 0022](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md).
  Verification: `./mvnw test && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **`MA1b` — Temporary Autonomy Runtime Enforcement, Recently Completed Directives Context, Escalation-Only Tail Watch, & Admin Live DTOs (Gear 2, Wave 2 — unblocked once `MA1a` merges to `main`)** ([ADR 0022 §2–§4](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md), [`src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java`](../src/main/java/com/impatient0/envoy/webhook/IncomingBurstSettler.java), [`src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java`](../src/main/java/com/impatient0/envoy/scheduler/ScheduledWakeService.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/policy/ToolpackShaper.java`](../src/main/java/com/impatient0/envoy/policy/ToolpackShaper.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/StealthEscalationHandler.java`](../src/main/java/com/impatient0/envoy/runner/StealthEscalationHandler.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactControlService.java`](../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactControlService.java), [`src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java`](../src/main/java/com/impatient0/envoy/admin/livemonitor/LiveContactQueryService.java)):
  Wire `EffectiveModeResolver` across `IncomingBurstSettler`, `ScheduledWakeService`, `DialogTurnRunner`, `LiveContactControlService` (`Force Wake`), and `LiveContactQueryService` (`deriveState` + additive `temporary_autonomy` on `ActiveDirectiveSummary` and `effective_mode` / `temporary_autonomy_active` on `ContactLiveSnapshot` and `ActiveChatSummary`), add `[TEMPORARY AUTONOMY]` directive framing, Block 2 `Recently Completed Owner Directives` across all modes (`envoy.runner.recent-resolved-directives-window: 24h`, cap `5`, excluded from `SessionFingerprint`) plus Rule 5 authority alignment in `dm-runtime-rules.md`, and implement the `"ro"` escalation-only tail watch (`envoy.missions.temporary-autonomy-tail-watch: 30m`, read-only tools + Mode 1 silent `escalate_to_owner` + `noop`, single-escalation stop) on base `observe_only` chats.
  Authorized contract changes:
  additive `/admin/api/**` Live Monitor DTO fields and `application.yaml` defaults per [ADR 0022](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md).
  Verification: `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

- **`MA2` — Dashboard Temporary Autonomy Badges & Effective-Mode `Force Wake` (Gear 2, Wave 3 — unblocked once `MA1b` merges to `main`)** ([ADR 0022 §5](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx), [`scripts/preview-dashboard.sh`](../scripts/preview-dashboard.sh)):
  Consume the additive `effective_mode`, `temporary_autonomy_active`, and `temporary_autonomy` fields in TypeScript types, render adjacent `Badge tone="warn"` `temp autonomous` pills (with base-mode + deadline tooltip) on `ContactsPage` and `ContactDetailPage` while keeping `policy_mode` as base mode, render `Badge tone="warn"` `temp_autonomy` on `LiveMonitorTab` active directive cards, switch `LiveMonitorTab` `Force Wake` disable checks to `effective_mode`, and seed an elevated directive in `scripts/preview-dashboard.sh` with Vitest coverage.
  Authorized UI changes: exact badge copy/tone/placement and `Force Wake` enablement per [ADR 0022 §5](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md).
  Verification: `npm --prefix frontend test && npm --prefix frontend run build`.

- **`AE` — Closed-Loop Alignment Eval Suite (`AlignmentEvalCli`, Beat-Anchored Peer Engine, Evidence-Typed Binary Judge, Rich HTML Viewer, & 6 Seed Scenarios) (Gear 1 — unblocked immediately for harness work, sequenced after `MA1b` so `completed-directive-pushback` exercises `Recently Completed Owner Directives` live)** ([ADR 0023](adr/0023-closed-loop-alignment-eval-suite.md), [`src/main/java/com/impatient0/envoy/eval/AppConfigLoader.java`](../src/main/java/com/impatient0/envoy/eval/AppConfigLoader.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/resources/application.yaml`](../src/main/resources/application.yaml), [`docs/replay-eval.md`](replay-eval.md)):
  Build sibling CLI `AlignmentEvalCli` driving real `DialogTurnRunner` against ephemeral Flyway SQLite + fake `DialogClient` + synthetic `Clock`, YAML scenario loader under `eval/alignment/scenarios/`, beat-anchored JSON peer simulator (`alignment-peer-simulator.md`, `cacheTtl = null`, harness-enforced stops), two-stage grading (deterministic assertions + evidence-typed `quote | absent` binary LLM-as-Judge `alignment-judge.md`, `pass@k` & `pass^k`), JSON + Markdown + rich single-file HTML renderer with `--diff`, offline WireMock test suite, 6 anonymized seed scenarios (calibrated live in Gear 1), and dedicated documentation guide.
  Verification: `./mvnw test && rig check-docs && rig reflow-docs --check` (plus interactive live LLM smoke calibration).

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Dashboard Mission Control Page (Backend `/admin/api/missions/**` + Frontend UI)** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0022](adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)):
  Needs `/ground` to settle read-only vs. interactive control scope (listing/filtering active & historical missions, inline target/mission cancel and directive revocation vs. launching/continuing missions from the Dashboard), exact `/admin/api/missions/**` REST contract, navigation placement in `DashboardShell`, and relationship to `LiveMonitorTab`'s per-contact Active Directives card.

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
