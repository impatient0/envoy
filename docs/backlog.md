---
description: Actionability-tiered slice-level engineering backlog for Envoy.
---

# Backlog

<!-- last-doc-audit: 2026-12-10 commit=65a7424 -->
<!-- Authoring rule: Check docs/adr/ for prior rejections and verify against live code (using a read-only utility research subagent if outside current session context) before inserting any item directly into its actionability tier below. -->

## Do next
<!-- High-leverage, unblocked, spec-complete items ready for immediate execution or dispatch (Open Decisions = 0, identified Core files, and verification command). -->

- **Per-Chat Reaction Pragmatics — Slice `R1`: Backend Persistence (`V10`), `v1.9` Wire Client, Config, Run 1/2 Curators, & Block 2 Grounding (Wave 1, Gear 2)** ([ADR 0015](adr/0015-per-chat-reaction-pragmatics.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`docs/cadence-protocol.md`](cadence-protocol.md)):
  - **Core files:**
    Flyway `V10__reaction_pragmatics.sql` (new under `src/main/resources/db/migration/`), [`src/main/java/com/impatient0/envoy/mcp/StickerEmojiContextResponse.java`](../src/main/java/com/impatient0/envoy/mcp/StickerEmojiContextResponse.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyOperations.java), [`src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java`](../src/main/java/com/impatient0/envoy/mcp/TgCadenceReadOnlyClient.java), [`config/policies.yaml`](../config/policies.yaml), [`src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java`](../src/main/java/com/impatient0/envoy/policy/PolicyCatalog.java), [`src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java`](../src/main/java/com/impatient0/envoy/policy/PoliciesConfigYaml.java), [`src/main/java/com/impatient0/envoy/policy/PolicyLoader.java`](../src/main/java/com/impatient0/envoy/policy/PolicyLoader.java), [`src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java`](../src/main/java/com/impatient0/envoy/policy/PolicyYamlSerializer.java), [`src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java`](../src/main/java/com/impatient0/envoy/policy/PolicyOverrideSchema.java), `CuratedReactionEntry` (new under `src/main/java/com/impatient0/envoy/state/`), [`src/main/java/com/impatient0/envoy/state/ChatPragmaticsProfile.java`](../src/main/java/com/impatient0/envoy/state/ChatPragmaticsProfile.java), [`src/main/java/com/impatient0/envoy/state/ChatPragmaticsProfileRepository.java`](../src/main/java/com/impatient0/envoy/state/ChatPragmaticsProfileRepository.java), [`src/main/java/com/impatient0/envoy/state/CuratedPragmaticsProfile.java`](../src/main/java/com/impatient0/envoy/state/CuratedPragmaticsProfile.java), [`src/main/java/com/impatient0/envoy/runner/ResolvedPragmaticsProfile.java`](../src/main/java/com/impatient0/envoy/runner/ResolvedPragmaticsProfile.java), [`src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java`](../src/main/java/com/impatient0/envoy/runner/StickerEmojiPragmaticsService.java), [`src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java`](../src/main/java/com/impatient0/envoy/runner/StyleProfileCuratorService.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/resources/prompts/pragmatics-curator-contract.md`](../src/main/resources/prompts/pragmatics-curator-contract.md), [`src/main/resources/prompts/style-curator-contract.md`](../src/main/resources/prompts/style-curator-contract.md), [`src/main/resources/prompts/style-curator-instructions.md`](../src/main/resources/prompts/style-curator-instructions.md).
  - **Acceptance criteria:**
    Implement [ADR 0015 §1–§3.3](adr/0015-per-chat-reaction-pragmatics.md) (all schema, wire, and interface changes explicitly authorized by the user):
    add Flyway `V10__reaction_pragmatics.sql` (`ALTER TABLE chat_pragmatics_profiles ADD COLUMN reactions_json TEXT;`), `CuratedReactionEntry(emoji, owner_reaction_count, when_to_use)`, and `reactions_json` persistence on `ChatPragmaticsProfile` / `ChatPragmaticsProfileRepository` / `CuratedPragmaticsProfile`;
    extend `StickerEmojiContextResponse` (`sample_size_reaction_msgs`, `reactions: List<ReactionContextEntry>`) and `TgCadenceReadOnlyOperations` / `TgCadenceReadOnlyClient` with optional `max_reactions` (`1..30`, transmitted only when `max_reactions_per_chat > 10` for rolling-deploy safety);
    add `defaults.style_curator.max_reactions_per_chat: 8` (`1..20`) across `config/policies.yaml`, `PolicyCatalog`, `PoliciesConfigYaml`, `PolicyLoader`, `PolicyYamlSerializer`, and `PolicyOverrideSchema`;
    extend Run 2 (`StickerEmojiPragmaticsService` + `pragmatics-curator-contract.md`) to curate and strictly validate `reactions[]`, avoid skipping reaction-only chats, store `sampleSizeStickerMsgs + sampleSizeReactionMsgs` in `source_sample_msgs`, bypass `refresh_min_new_turns` skip when `reactions_json IS NULL`, support `ReactionHintUpdate` in `updatePersistedProfile`, and expose `reactions` + `reactionsCurated` on `ResolvedPragmaticsProfile`;
    update `PromptAssembler` to render soft-grounded `Reaction pragmatics:` bullets gated on `send_reaction`, retire bare `Top reactions:` iff `hasCuratedReactions || (curated && pragmaticsCurationActive && reactionsCurated)` (keeping `formatReactions` untouched for [ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md) `E2c`), and add `"reaction"` to `CANONICAL_SLOT_ORDER`;
    extend Run 1 (`StyleProfileCuratorService`, `style-curator-contract.md`, `style-curator-instructions.md`, `config/policies.yaml` `defaults.style_curator.instructions`) with the `"reaction"` slot, pure reaction-only excerpt validation (`>= 1` actionable owner message OR `>= 1` message with `chosen == true` when `send_reaction` is available / on persisted `reaction` excerpts) with target `msg_id` deduplication, and explicit instruction guidance to include reaction examples;
    add full offline unit and integration test coverage.
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check`.
- **Per-Chat Reaction Pragmatics — Slice `R2`: Admin REST API, Preview Fixture, & Dashboard `StyleProfileTab` Reaction Pragmatics UI (Wave 2, after `R1`, Gear 2)** ([ADR 0015](adr/0015-per-chat-reaction-pragmatics.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md)):
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/admin/AdminContactsController.java`](../src/main/java/com/impatient0/envoy/admin/AdminContactsController.java), [`frontend/src/api/types.ts`](../frontend/src/api/types.ts), [`frontend/src/api/policySections.ts`](../frontend/src/api/policySections.ts), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`scripts/preview-dashboard.sh`](../scripts/preview-dashboard.sh).
  - **Acceptance criteria:**
    Implement [ADR 0015 §3.4](adr/0015-per-chat-reaction-pragmatics.md) (Admin REST DTOs and `StyleProfileTab.tsx` layout delta explicitly authorized by the user):
    extend `ContactPragmaticsResponse` with `reactions` and `PragmaticsUpdateRequest` (`PUT /admin/api/contacts/{chatId}/pragmatics`) with optional `reactions` (`ReactionHintUpdate` list), validating non-blank `when_to_use` and known reaction emojis fail-closed;
    update `frontend/src/api/types.ts` and `frontend/src/api/policySections.ts` (Style Curator section description);
    update `StyleProfileTab.tsx` to rename the pragmatics card to `Sticker, Emoji & Reaction Pragmatics` and metadata label to `Sampled msgs:`, add the editable **Reaction Pragmatics** subsection right below **Emoji Pragmatics** (matching its bordered list row layout `[emoji] [×count badge] [TextInput]` wired into the shared `Save Hints` / `Discard` bar), add a badge tone for the `reaction` slot, relax `trimBubble` so pure reaction-only excerpts remain valid when retaining at least one message with a `chosen: true` reaction, and keep read-only `Top reactions:` inside the Deterministic Style Metrics card;
    seed sample `reactions_json` in `scripts/preview-dashboard.sh` and add backend MockMvc + Vitest regression coverage.
  - **Verification:**
    `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Ready, unblocked
<!-- Clear scope, identified Core files, and unambiguous acceptance criteria (Open Decisions = 0); can be picked up by a Worker subagent at any time without human input. -->

- **Audit Admin Dashboard frontend for instant non-animated layout shifts** ([ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
  - **Core files:**
    [`frontend/src/ui/primitives/Banner.tsx`](../frontend/src/ui/primitives/Banner.tsx), [`frontend/src/features/contacts/LiveMonitorTab.tsx`](../frontend/src/features/contacts/LiveMonitorTab.tsx), [`frontend/src/features/contacts/StyleProfileTab.tsx`](../frontend/src/features/contacts/StyleProfileTab.tsx), [`frontend/src/features/contacts/ContactDetailPage.tsx`](../frontend/src/features/contacts/ContactDetailPage.tsx), [`frontend/src/features/contacts/ContactsPage.tsx`](../frontend/src/features/contacts/ContactsPage.tsx), [`frontend/src/features/pacing/PacingWorkbench.tsx`](../frontend/src/features/pacing/PacingWorkbench.tsx), [`frontend/src/features/policies/TierPages.tsx`](../frontend/src/features/policies/TierPages.tsx), [`frontend/src/features/shell/DashboardShell.tsx`](../frontend/src/features/shell/DashboardShell.tsx).
  - **Acceptance criteria:**
    Extract a reusable collapsible/animated reveal primitive (CSS `grid-template-rows` + `opacity` + `margin` transition matching `LiveMonitorTab` and `StyleProfileTab`, respecting `prefers-reduced-motion`), audit all interactive state transitions across the Admin Dashboard (inline feedback/error banners, warning callouts, filter/action bars, expandable cards/panels, and save bars) that currently mount or unmount abruptly and cause jarring layout jumps, migrate them to smooth height/opacity transitions without phantom collapsed margins, and add Vitest regression coverage.
  - **Verification:**
    `npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.

## Gated on an in-flight milestone
<!-- Clear scope, but blocked until a named feature or refactor lands; must state the exact unblocking condition. -->

- **M5 Epic 2 — Slice `E2a`: `ReplayEvalCli` `v1.8+` & Block 3 Parity + Gemini-Scoped Synthetic `thoughtSignature` (Wave 1, Gear 2)** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [`docs/replay-eval.md`](replay-eval.md)):
  - **Unblocking condition:**
    Blocked until **Per-Chat Reaction Pragmatics** lands across `tg-cadence` (`v1.9`) and Envoy (Slices `R1`–`R2`, [ADR 0015](adr/0015-per-chat-reaction-pragmatics.md): Flyway `V10`, Run 2 `reactions_json`, Block 2 `Reaction pragmatics:` retiring bare `Top reactions:`) so `ReplayMessagesDbReader` and `HistoricalReplayEvaluator` wire the complete Block 2 pragmatics surface once.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/ReplayMessagesDbReader.java`](../src/main/java/com/impatient0/envoy/eval/ReplayMessagesDbReader.java), [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java), [`src/main/java/com/impatient0/envoy/eval/ReplayReport.java`](../src/main/java/com/impatient0/envoy/eval/ReplayReport.java), [`src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java`](../src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java), [`src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java), [`src/main/java/com/impatient0/envoy/llm/LlmContentPart.java`](../src/main/java/com/impatient0/envoy/llm/LlmContentPart.java), [`src/main/java/com/impatient0/envoy/llm/GoogleGeminiLlmClient.java`](../src/main/java/com/impatient0/envoy/llm/GoogleGeminiLlmClient.java), [`src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java`](../src/main/java/com/impatient0/envoy/llm/OpenAiCompletionsLlmClient.java).
  - **Acceptance criteria:**
    Implement [ADR 0014 §2](adr/0014-dialog-representation-eval-and-ab-framework.md):
    load `chat_pragmatics_profiles` (emojis, stickers, and post-prerequisite reactions) and `sticker_visual_cache` from `--envoy-db`, wire `ResolvedPragmaticsProfile`, `pragmaticsCurationActive`, `hasGroundedStickerCatalog`, `stickerVisualSummariesByStickerId`, fail-closed `send_sticker` catalog validation, teacher-forced `send_sticker` for grounded historical owner sticker turns, and production-faithful warm-session `<new_messages>` reconciliation into `HistoricalReplayEvaluator`;
    add `boolean synthetic` (default `false`) to `LlmContentPart.ToolUsePart` emitting `"skip_thought_signature_validator"` strictly on Gemini routes when `synthetic == true && thoughtSignature == null` without leaking `extra_content.google` onto non-Gemini providers;
    extend `ReplayReport` (`WindowSummary` with `pragmatics_source`, `grounded_sticker_count`, bounded `prior_context`; `TurnResult` with per-bubble `reply_to_msg_id` and sticker tracking) and `StyleTellAnalyzer` (per-bubble quote-replies, sticker & invalid-ID counts, emoji rate, lowercase rate, short-backchannel rate);
    add full offline unit and WireMock coverage.
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check` (plus mandatory main-session `architect` live gate `./mvnw test -Dtest=LlmLiveProviderContractTest -Dgroups=live -DexcludedGroups=none` before `/wrap-up` since `src/main/java/com/impatient0/envoy/llm/` is modified).
- **M5 Epic 2 — Slice `E2b`: Pluggable 5-Arm Prompt-Format Variants, Deterministic A/B Diff Engine, & Interactive HTML Artifacts (Wave 2, Gear 2)** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [`docs/replay-eval.md`](replay-eval.md)):
  - **Unblocking condition:**
    Blocked on Slice `E2a` merging to `main`.
  - **Core files:**
    [`src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java`](../src/main/java/com/impatient0/envoy/eval/HistoricalReplayEvaluator.java), [`src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java), [`src/main/java/com/impatient0/envoy/eval/ReplayReport.java`](../src/main/java/com/impatient0/envoy/eval/ReplayReport.java), [`src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java`](../src/main/java/com/impatient0/envoy/eval/StyleTellAnalyzer.java), [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java) (read-only reuse or strictly opt-in eval hooks; zero change to production defaults), [`docs/replay-eval.md`](replay-eval.md).
  - **Acceptance criteria:**
    Implement [ADR 0014 §3–§4](adr/0014-dialog-representation-eval-and-ab-framework.md):
    add eval-only `PromptFormatVariant` strategy (`--prompt-variant` supporting `baseline`, `v1_clean`, `v2_b2_tool_excerpts`, `v3_b3_compact_echo`, `v4_b3_multiturn_tools`) without altering production `DialogTurnRunner` or `PromptAssembler` defaults;
    add multi-variant comparison (`--compare` / `--diff`) producing deterministic Markdown/JSON A/B delta tables (`Variant - Baseline` and distance-to-owner-baseline across style tells, backchannel rate, sticker/reaction/quote counts, cache-hit ratio, tokens, USD cost, and latency);
    add `--format html --out <dir>` rendering an aggregate `index.html` A/B summary matrix linking to per-window interactive `window-N.html` viewers matching the approved `data/eval/html-v2` UX (`1..N` keyboard tabs, `c` compare toggle, AI-tell highlight toggle, collapsible prior context, output-vs-reasoning token bars, per-bubble quote previews, and `send_sticker`/`send_reaction` badges);
    update [`docs/replay-eval.md`](replay-eval.md) and add unit + WireMock tests.
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check`.
- **M5 Epic 2 — Slice `E2c`: Controlled 3-Model Historical A/B Sweep & Voice-Fidelity Evaluation (Wave 3, Gear 1 Interactive)** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [`docs/replay-eval.md`](replay-eval.md)):
  - **Unblocking condition:**
    Blocked on Slice `E2b` merging to `main` plus fresh read-only post-Reaction-Pragmatics `messages.db` and `envoy.db` snapshots and live provider API keys.
  - **Core files:**
    Operational evaluation run via `ReplayEvalCli` writing gitignored Markdown/JSON/HTML artifacts under `data/eval/` (zero production code edits).
  - **Acceptance criteria:**
    Execute [ADR 0014 §5](adr/0014-dialog-representation-eval-and-ab-framework.md):
    run fixed-seed 5-arm sweeps (`5–8` windows × `6` turns across `2–3` active chats) on MiniMax M4 (OpenRouter), Claude 5.5 Sonnet (`anthropic/claude-sonnet-5.5`), and Gemini 4 Hydrogen (`google:gemini-4-hydrogen`), generate interactive HTML comparison artifacts (`index.html` + `window-N.html`), review deterministic A/B diffs and side-by-side transcripts with the owner, lock the empirically winning representation (and rejected variants) against the promotion bar, and record whether the deferred 3-tier `engagement` posture trigger fired.
  - **Verification:**
    Interactive owner review of generated `data/eval/` HTML/Markdown A/B diff artifacts and locked `E2d` promotion decision.
- **M5 Epic 2 — Slice `E2d`: Winning Format Promotion, Settled ADR Addendum, & M5 Closure (Wave 4, Gear 2 or Gear 1)** ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [`docs/roadmap.md`](roadmap.md#post-mvp-validation--quality-m5)):
  - **Unblocking condition:**
    Blocked on Slice `E2c` locking the empirically winning representation verdict.
  - **Core files:**
    Subset of [`src/main/java/com/impatient0/envoy/runner/PromptAssembler.java`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java), [`src/main/resources/prompts/dm-runtime-rules.md`](../src/main/resources/prompts/dm-runtime-rules.md), [`src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java`](../src/main/java/com/impatient0/envoy/runner/DialogTurnRunner.java), [`docs/adr/0014-dialog-representation-eval-and-ab-framework.md`](adr/0014-dialog-representation-eval-and-ab-framework.md), [`docs/roadmap.md`](roadmap.md), and [`docs/backlog.md`](backlog.md) determined by `E2c`.
  - **Acceptance criteria:**
    Promote ONLY empirically winning changes from `E2c` into production, keep `ReplayEvalCli` aligned with the new production baseline, amend [ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md) with empirical sweep results and rejected variants, update the deferred `engagement` posture backlog item per `E2c`'s verdict, and close M5 in [`docs/roadmap.md`](roadmap.md).
  - **Verification:**
    `./mvnw test && rig check-docs && rig reflow-docs --check` (plus full frontend gate if `LastPromptSnapshotStore` / Dashboard Prompt Inspector contracts change, and architect `LlmLiveProviderContractTest` gate if `llm/` or `dialog-tools.yaml` change).

## Needs a decision
<!-- Blocked on an explicit product, UX, or architectural question; must state the concrete question to ask the user. -->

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
