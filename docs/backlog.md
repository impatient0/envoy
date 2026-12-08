---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-08 commit=498cb2e -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Slice S1 — Block 1–3 Prompt Framing Overhaul, `owner (human)` / `envoy (proxy)` Labels, & Directive Hygiene (Wave 1, Gear 2)** ([ADR 0012 §1](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`config/policies.yaml`](../config/policies.yaml)):
  Overhaul Block 2 headers in `PromptAssembler` (`## Owner's Writing Style in This Chat (Imitate This Voice)` and `## About <display_name> (Contact Memory Snapshot)`), render bulleted owner-framed descriptors (omitting sticker habits when `send_sticker` is not in the shaped toolpack), replace `- Peer: ""` with clean `[Owner initiated]` formatting, update Block 3 speaker labels to `owner (human):` (mid-session `[owner phone reply] owner (human):`) and `envoy (proxy):`, rebalance `dm-runtime-rules.md` (adding explicit Block 2 style-priority over Block 3 `envoy (proxy)` turns, concise per-bubble `reply_to_msg_id` guidance, natural conversational reciprocity, and a guard against premature `record_directive_outcome` on hedging lead-ins), enrich `primary_profiles.friend.instructions` in `config/policies.yaml`, and update affected unit tests;
  verify with `./mvnw test`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Model `defaults.burst_settle.media_grace` and in-chat `settleElapsedSec` `read_beat` deduction in `OfflinePacingSimulator`** ([ADR 0005 §1, §3](adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [`src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java`](../src/main/java/com/impatient0/envoy/simulator/OfflinePacingSimulator.java)):
  Update `settleNextBurst` and `computeInChatReadBeatSec` in `OfflinePacingSimulator` to reflect `defaults.burst_settle.media_grace` (`photo`/`video`/`document`) and deduct in-chat settle elapsed time down to the `0.5s` floor;
  verify with `./mvnw test`.
- **Serialize `human_takeover_until` on `LiveContactService.ConnectorLiveState` JSON snapshots** ([ADR 0011 §1](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`src/main/java/com/impatient0/envoy/mission/LiveContactService.java`](../src/main/java/com/impatient0/envoy/mission/LiveContactService.java)):
  Propagate `ConnectorActivityCache.CachedConnectorState.humanTakeoverUntil()` / `ReadChatResponse.humanTakeoverUntil()` onto `ConnectorLiveState` (`@JsonProperty("human_takeover_until")`) so Live Monitor's client-side `~5s` mechanical fuse decay receives the authoritative expiry timestamp directly;
  verify with `./mvnw test`.
- **Distinguish `clamp_reason` (`takeover_blackout` / `both`) in `OverviewPage` Pending Wakes drill-down modal** ([ADR 0011 §5](adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [`frontend/src/features/overview/OverviewPage.tsx`](../frontend/src/features/overview/OverviewPage.tsx)):
  Update the Pending Wakes drill-down modal in `OverviewPage` to display `Takeover blackout` and `Quiet hours + takeover` badges from `PendingWakeSummary.clamp_reason` alongside `Quiet hours` instead of checking only `quiet_hours_clamped`;
  verify with `npm --prefix frontend test && npm --prefix frontend run build`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **Slice S3 — Cadence Protocol `v1.7` `StyleProfile` Cutover, Async LLM Style Curator, Flyway `V8` `chat_style_profiles`, & Lightweight Admin Refresh Endpoints (Wave 2, Gear 2)** ([ADR 0012 §2–3](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`docs/cadence-protocol.md`](cadence-protocol.md), [`src/main/java/com/impatient0/envoy/mcp/StyleProfile.java`](../src/main/java/com/impatient0/envoy/mcp/StyleProfile.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java)):
  Gated on Slice S1 merging to `main` (and coordinated deployment / loopback testing with sibling `tg-cadence` Slice S2 implementing Cadence Protocol `v1.7` `get_style_profile`).
  Cut Envoy's `StyleProfile` DTO and `/mcp/ro` client over to `v1.7` (`metrics`, `latest_owner_msg_id`, `candidates[]`, retiring `descriptors` and `sample_turns`), add Flyway `V8__chat_style_profiles.sql` + Jdbi repository, add `defaults.style_curator` to `config/policies.yaml` and `PolicyOverrideSchema` (`model` `""` disabled / `"same"` / explicit slug, `reasoning_effort`, `timeout`, `max_candidate_snippets`, `max_prompt_gap_sec`, `target_excerpts`, `refresh_min_new_turns`, `refresh_interval`), implement async `StyleProfileCuratorService` with strict raw-candidate `msg_id` validation and deterministic verbatim excerpt reconstruction + `3–5` pragmatic voice notes, integrate unified Block 2 curated/fallback rendering and targeted `CacheSession` eviction (immediate upgrade on fallback -> first curated and manual refresh; next-cold-wake on routine staleness refresh), expose authenticated `GET` and `POST /refresh` under `/admin/api/contacts/{chatId}/style-profile`, and update `ReplayEvalCli` (`--envoy-db` `chat_style_profiles` + `v1.7` `--style-profile-json`);
  verify with `./mvnw test` (and full gate if shared `/admin/api/**` DTOs affect `frontend/`).

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

- **Google Gemini (`LlmPreset.GOOGLE`) reasoning telemetry (`thoughtsTokenCount`) and multi-round `thoughtSignature` preservation** ([ADR 0003 §2](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [`src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java`](../src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java), [`src/main/java/com/impatient0/envoy/llm/LlmPreset.java`](../src/main/java/com/impatient0/envoy/llm/LlmPreset.java)):
  - **Open decision:**
    Live Google AI Studio traces confirm Gemini 4 Hydrogen runs with thinking enabled (`thoughtsTokenCount > 0`) and attaches `thoughtSignature` to `functionCall` parts, yet Envoy's OpenAI-compat route logs `reasoning_tokens=0`, omits thought summaries in Prompt Inspector, and strips `thought_signature` on multi-round tool calls;
    decide whether to extend `OpenAiCompletionsLlmClient` for Google's OpenAI-compat extensions (`extra_content.google.thought_signature`, `extra_body.google.thinking_config.include_thoughts`) or add a thin native `GoogleGeminiLlmClient` calling `/v1beta/models/{model}:generateContent` alongside `AnthropicMessagesLlmClient`.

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
- **Slice S4 — Dashboard Style Profile Inspector, Editor, & Pin Controls (Gear 1)** ([ADR 0012 §3](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx)):
  Triggered once Slice S3 curated profiles are validated live across 2–3 real contacts in `PromptInspectorTab`;
  extends `/admin/api/contacts/{chatId}/style-profile` with `PUT` edit/pin and `DELETE` reset plus an interactive Dashboard Style Profile UI.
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
