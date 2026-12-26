<!-- AGENT-RIG:START -->
<!-- Managed by `rig init` / `rig update`. Do not edit between AGENT-RIG:START and AGENT-RIG:END. -->
# Universal Agentic Engineering Rules (`agent-rig`)

## Epistemic Hygiene & Investigation First

Never speculate about code, configuration, or behavior you have not opened and read.
During direct interactive pairing, state the root cause and cite the exact file and line that proves it before proposing or executing a fix.
When preparing tasks for autonomous delegation, ground requirements against live core files and existing ADRs until zero open product, UX, or architectural decisions remain before writing a task brief.
If a requirement has genuine ambiguity that changes data structures, governed contracts ([`rules/contract-change-gate.md`](rules/contract-change-gate.md)), runtime schemas, or user-visible behavior, stop and ask a brief, direct question before writing code.
When implementing a non-obvious domain invariant or ADR decision in code, add a concise comment next to the code citing the governing doc or ADR during implementation.
Do not gold-plate, add speculative abstractions, or refactor code your change does not require.
Code your change *does* require is in scope:
callers of signatures you changed, and tests or fixtures that construct changed types.
Update them directly;
never add compatibility shims (overloads, telescoping or defaulted constructors, optional parameters, or adapters) for in-repo callers.
A default, overload, or optional dependency is legitimate only if production uses that default or absent branch as its real behavior (with an inline comment citing the conditional registration when a collaborator can be omitted in production), or if it is required by a governed external boundary or runtime framework;
tests may override production defaults, but production must never be the only caller supplying what tests leave defaulted.
Test convenience lives in test fixtures and builders, never in test-only production constructors, branches, or fallback re-implementations.

---

## Session-Per-Worktree Isolation

By default, parallel agent sessions never share a working tree:

1. **Root checkout stays attached to `main` as a merge-only trunk for code** and code files are never edited directly.
   Documentation, backlog, and project context files (`docs/`, `README.md`, `AGENTS.md`) may be edited and committed directly on `main`, guarded by automated doc linters in `.rig/hooks/pre-commit`.
   `hooks/guard-main-checkout-edits.mjs` blocks direct code edits and edits to the demarcated agent-rig block in `AGENTS.md`, and `.rig/hooks/pre-commit` (along with `.rig/hooks/pre-merge-commit`) ensures only Cold-Verifier-stamped merge commits, verified doc-only commits, or `.rig/` / vendored harness asset updates land on `main`.
   Standard operations (`git pull`, `git status`) work natively in the root checkout.
2. **Work happens in a linked git worktree** on a `<type>/<slug>` branch (`feature/<slug>`, `fix/<slug>`, `docs/<slug>`, `chore/<slug>`):
   - When dispatching subagents, spawn each Worker in an isolated worktree using the harness's native worktree-isolation option (or create a worktree under `.worktrees/<slug>`).
   - When working directly in a session, enter a linked worktree via the harness's native worktree tool or `git worktree add .worktrees/<slug> -b <type>/<slug>` before editing any file.
   - If the repository has a `node_modules` directory at the root, symlink it into the worktree (`ln -s ../../node_modules node_modules`) unless the branch modifies dependencies.
     `hooks/guard-symlinked-node-modules.mjs` blocks `npm`/`pnpm`/`yarn`/`bun` installs against a symlinked `node_modules`.
3. **Merging to `main` happens only when requested by the user**:
   - **Local single-developer workflow:**
     Merges verified worktree branches in the attached root checkout via [`skills/merge-to-main/SKILL.md`](skills/merge-to-main/SKILL.md).
   - **Multi-developer / team Pull Request workflow:**
     Still develops and verifies every slice inside an isolated linked worktree (`<type>/<slug>`) and runs the Cold Verifier ([`agents/verifier.md`](agents/verifier.md)).
     When authorized by the user, push the worktree branch to the remote to open a Pull Request verified by CI (`rig-verify.yml`, seeded from templates/ci/rig-verify.yml) before merging into `main`.
     After merge, the root checkout runs `git pull` and removes the linked worktree.

---

## Two-Gear Execution Model & `Executor != Verifier`

Work is structured into two explicit, user-selected operational gears while preserving `Executor != Verifier` and session-per-worktree isolation across both gears:

1. **Gear 1 — Interactive Pairing (Default Mode):**
   The main session operates as a hands-on **Player-Coach** in the `architect` tier.
   It reads code deeply alongside the user, co-designs domain contracts, algorithms, and interfaces, edits files directly inside a linked git worktree, and commits with `Unmandated-call:` trailers.
   Before declaring a slice complete or merging to `main`, it must spawn a fresh **Verifier** subagent governed by [`agents/verifier.md`](agents/verifier.md) with command execution enabled to run the verification gate live in the worktree without editing files.
2. **Gear 2 — Autonomous Dispatch ([`skills/dispatch/SKILL.md`](skills/dispatch/SKILL.md)):**
   Invoked explicitly when the user requests `/dispatch`, "sweep the backlog", or runs a multi-slice implementation plan.
   The main session operates as a **Tech Lead Orchestrator**:
   it grounds candidate items only until the `Open Decisions = 0` boundary, partitions tasks into **Bucket 1 (Dispatch Now)** and **Bucket 2 (Ask User First)**, dispatches isolated **Worker** subagents governed by [`agents/worker.md`](agents/worker.md) in linked worktrees, and audits each completed Worker branch with a fresh **Verifier** subagent.
   The Tech Lead must stop investigating as soon as high-level ambiguity is cleared rather than pre-solving local implementation details or writing code in Task Briefs, must verify a clean `main` working tree before spawning subagents, must dispatch independent slices concurrently while sequencing slices that have functional dependencies or anticipated structural/code-motion conflicts, and updates the backlog (`docs/`) directly on `main` after a wave is merged rather than delegating backlog edits to Workers.

### Verification Hygiene & Delta Scoping

1. **Skip redundant re-verification on byte-for-byte identical stamped trees:**
   Never re-run test suites on a tree that is byte-for-byte identical to a commit already stamped by a Cold Verifier (for example, a zero-delta [`skills/merge-to-main/SKILL.md`](skills/merge-to-main/SKILL.md) merge where `main` is already an ancestor of the stamped branch tip).
   This never exempts the Cold Verifier from running live verification on unstamped Executor changes (`Executor != Verifier`).
2. **Verify only the delta since the last verified commit & proactively maintain scoped gates:**
   Scope Cold Verifier audits and test runs to `<verify-base>..HEAD`, where `<verify-base>` is the most recent Cold-Verifier-stamped ancestor (at worst `main` / the last verified merge, at best the previous stamped commit on the branch).
   When initializing a multi-stack repository or introducing a new independent subsystem (such as adding a `frontend/` alongside a backend or a separate workspace package), proactively define and maintain path-scoped verification gates alongside the full gate in `AGENTS.md` (mapping each subsystem path to its targeted test/build command and stating which shared contracts, build roots, or cross-cutting config files require the full gate) so Workers and Verifiers run only the gates covering touched subsystems.
3. **Never ingest raw test output into the main `architect` session:**
   When the main `architect` session needs to run a test suite (such as Gear 1 local checks or a true 3-way `merge-to-main`), either delegate the run to a subagent (`verifier` / `utility`) or redirect stdout/stderr to a scratch log file and read only the exit status plus a bounded failure tail on non-zero exit.
   This restriction applies strictly to the main `architect` session and does **not** apply to isolated `worker` or `verifier` subagents, which must run verification commands directly in their worktree and inspect failure output directly on non-zero exit.

### Human-Gated Boundaries (UI & Domain Contracts)

Autonomous subagents may not mutate visual layouts or system contracts without prior human authorization:
- **UI & Interaction Boundary:**
  Governed by [`rules/ui-change-gate.md`](rules/ui-change-gate.md).
- **Domain & Schema Contract Boundary:**
  Governed by [`rules/contract-change-gate.md`](rules/contract-change-gate.md).

### Execution Tiers & Subagent Model Selection

Work is structured across four canonical execution tiers whose active model and effort bindings are configured per harness via `rig profile` (and hydrated into your harness's active skills and subagent definitions):
- **`architect`**: Main session / Tech Lead, interactive milestone and backlog grounding ([`skills/ground/SKILL.md`](skills/ground/SKILL.md)), fresh-session handoff ([`skills/handoff/SKILL.md`](skills/handoff/SKILL.md)), triage, backlog management, doc auditing ([`skills/doc-audit/SKILL.md`](skills/doc-audit/SKILL.md)), code auditing ([`skills/code-audit/SKILL.md`](skills/code-audit/SKILL.md)), repo onboarding ([`skills/rig-onboard/SKILL.md`](skills/rig-onboard/SKILL.md)), session wrap-up ([`skills/wrap-up/SKILL.md`](skills/wrap-up/SKILL.md)), ADR authoring, and handling Worker stop triggers.
- **`worker`**: Isolated implementation subagents running in linked worktrees governed by [`agents/worker.md`](agents/worker.md).
- **`verifier`**: Cold audit subagent governed by [`agents/verifier.md`](agents/verifier.md).
- **`utility`**: Fast mechanical procedures ([`skills/merge-to-main/SKILL.md`](skills/merge-to-main/SKILL.md), [`skills/rig-update/SKILL.md`](skills/rig-update/SKILL.md), [`skills/secure-credential-handoff/SKILL.md`](skills/secure-credential-handoff/SKILL.md)) and targeted read-only research subagents.
  Whenever launching a subagent, explicitly pass the tier's resolved subagent model selector from the hydrated subagent definition or skill instructions (or query `rig model resolve <role>`) rather than defaulting to `inherit`.

---

## CLI Entry Points (`rig`)

Agents can discover and run core `rig` CLI commands directly across sessions and worktrees:
- `rig status [<target-dir>]` — inspect repository rig configuration, active hooks, and installed skills.
- `rig check-docs [<target-dir>] [--fix]` — verify internal Markdown link resolution, heading anchors, and doc reachability (pass `--fix` to refresh managed documentation index blocks).
- `rig reflow-docs [<target-dir>] [--check]` — enforce or verify one-sentence-per-line Markdown formatting.
- `rig attach [<target-dir>]` — configure `core.hooksPath .rig/hooks`, attach `main` in the root checkout, and register a cloned repository without creating scaffolding worktrees.
- `rig verify-stamp [<target-dir>]` — record a Cold Verifier pass stamp (`<git-common-dir>/rig/verified/<head-sha>.json`, with automatic fallback to `${XDG_CACHE_HOME:-~/.cache}/agent-rig/verified/` when `.git` is mounted read-only) on a clean non-`main` branch before merging.
- `rig context [--conversation-id <id>] [--json]` — read the live session context token count (`input_tokens + cache_read_tokens`) from the latest `PLANNER_RESPONSE` entry in the active Antigravity transcript, exiting non-zero when unavailable so skills fall back cleanly.
- `rig allow remote <host> [--ttl <duration> | --permanent]` — temporarily allowlist a remote host in `<git-common-dir>/rig/allowed-remotes.json` (default `24h`, shared across worktrees; use `--list`, `--revoke <host>`, or `--clear` to inspect or revoke, or annotate exact `Host` stanzas in `~/.ssh/config` with `# agent-rig: allow` as a permanent manual fallback).
- `rig update [--all] [--repo <target-dir>]` — refresh global harness plugins, check initialized repositories for pending updates, or selectively update clean repositories ([`skills/rig-update/SKILL.md`](skills/rig-update/SKILL.md)).
- `rig eject [<target-dir>]` — cleanly remove `.rig/` and unset `core.hooksPath` while preserving `AGENTS.md` and `docs/`.

---

## Commit Discipline & Attribution Trailers

- Use Conventional Commits (`feat(scope): ...`, `fix(scope): ...`, `docs: ...`, `test: ...`, `chore: ...`).
- Keep commits atomic: one logical slice per commit, with tests passing before commit.
- On delegated or autonomous slices, record `Unmandated-call: <choice> — <rationale> (<file>:<line>)` (or `Unmandated-call: none`) on every commit per the canonical trailer rules, positive/negative examples, and Stop Trigger #2 boundary in [`agents/worker.md`](agents/worker.md).

---

## Documentation Graph Rules

Every Markdown file in a rigged repository follows two mechanical invariants enforced by `scripts/check-doc-links.mjs` and `scripts/reflow-docs.mjs` plus one authority hierarchy:

1. **One sentence per line:**
   Do not hard-wrap mid-sentence or put multiple sentences on one line.
2. **Resolved, reachable link graph:**
   - Every relative link and `#fragment` heading anchor must resolve.
   - Cross-references to repo docs must use standard Markdown links, never wiki-style brackets, wildcard globs, or bare backticked doc paths.
   - Every file under `docs/` must be reachable from `AGENTS.md`, `CLAUDE.md`, a `SKILL.md` file under `skills/`, or a rule file under `rules/`.
   - Every backticked repo path (`src/...`, `scripts/...`, `bin/...`, `hooks/...`, `skills/...`, `agents/...`) must exist on disk or be struck through (`~~\`scripts/removed.mjs\`~~`) when documenting a deletion.
3. **Truth & authority hierarchy (`docs/` >> code >> `README.md`):**
   - Normative intent flows from `docs/` (with ADRs under `docs/adr/` as the primary authority for architectural decisions, contracts, schemas, invariants, and rejected alternatives) >> live code (truth for current runtime behavior) >> `README.md` (human overview).
   - `AGENTS.md` `# Project Context` owns operational facts (build/test commands, environment caveats, concise guardrails) and links *inward* to `docs/`;
     `README.md`, slice-level backlog docs, and any optional directional `roadmap.md` under `docs/` likewise link *inward* to `docs/adr/`, and an ADR must never depend on `README.md`, the backlog, or a roadmap for normative details.
   - Keep `docs/` work-tracking lifecycles separate:
     an optional `roadmap.md` under `docs/` holds directional multi-milestone epics (edited directly on `main` by humans or interactive planning sessions, never dispatched directly), while the repository backlog holds concrete slice-level work items ready for execution or blocked on one concrete condition or decision (use [`skills/ground/SKILL.md`](skills/ground/SKILL.md) to turn a milestone into grounded slices).
   - When live code and `docs/` disagree, treat it as explicit drift to resolve (fix the code or update/supersede the doc) rather than treating `README.md` as normative or letting `AGENTS.md` outgrow `docs/adr/`.
<!-- AGENT-RIG:END -->

<!-- AGENT-RIG:DOCS:START -->
<!-- Managed by `rig update` / `rig check-docs`. Do not edit between AGENT-RIG:DOCS:START and AGENT-RIG:DOCS:END. -->
## Documentation Index

- [`docs/alignment-eval.md`](docs/alignment-eval.md) — Closed-Loop Alignment Evaluation Guide — Guide for running Envoy's standalone Closed-Loop Alignment Evaluation Suite (AlignmentEvalCli) to test multi-turn behavioral alignment, directive lifecycle, and safety boundaries.
- [`docs/backlog.md`](docs/backlog.md) — Backlog — Actionability-tiered slice-level engineering backlog for Envoy.
- [`docs/cadence-protocol.md`](docs/cadence-protocol.md) — Cadence Protocol Specification (`v1`) — Canonical Cadence Protocol v1 wire specification between Envoy and messenger transport connectors.
- [`docs/deployment.md`](docs/deployment.md) — Deployment Guide — Deployment-tool-agnostic guide for running Envoy in production, covering companion services, network topology, configuration reference, secret pairing, connector and owner control-plane wiring, storage, backups, and upgrades.
- [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md) — Owner Control Protocol Specification (`v3.0`) — Canonical Owner Control Protocol v3.0 wire specification between Envoy and owner control-plane consumers.
- [`docs/replay-eval.md`](docs/replay-eval.md) — Offline Historical Replay Evaluation Guide — Guide for running Envoy's standalone offline historical replay evaluator (ReplayEvalCli) to benchmark models, reasoning levels, and prompt changes.
- [`docs/roadmap.md`](docs/roadmap.md) — Roadmap — Directional post-MVP roadmap and multi-slice epics for Envoy.
- [`docs/adr/README.md`](docs/adr/README.md) — Architecture Decision Records (`docs/adr/`) — Architecture Decision Records governing Envoy's Java 25 runtime stack, three-tier memory and prompt caching, observer-scoped Honcho isolation, policy engine, media pipeline, probabilistic focus pacing, Envoy-owned contact settings, sparse SQLite policy overrides, 3-tier admin dashboard, pacing workbench, live contact monitor, behavioral takeover blackouts, LLM-curated style profiles and reusable style library, sticker/emoji/reaction pragmatics, dialog representation A/B and closed-loop alignment evaluation, ordered multi-tool write batching, Dashboard Owner Profile editing and provider-backed model picker, universal content-aware ingestion delays, LLM reasoning continuity and runtime guardrails, and Owner Control Protocol v3.0 mission-scoped temporary autonomy.
<!-- AGENT-RIG:DOCS:END -->

# Project Context

**Envoy** (`com.impatient0.envoy`) is a single-process **Java 25 LTS** (`Spring Boot` + Virtual Threads, Maven Wrapper `./mvnw`) per-dialog Telegram DM agent runtime, declarative YAML policy engine, passive Honcho memory synchronizer, and bidirectional **Hermes Agent** mission runner.
It is deployed as a single container on a private container network alongside a Cadence Protocol connector (reference: `tg-cadence` — MTProto transport, SQLite conversation mirror, humanized micro-cadence, and capability tokens), optional self-hosted **Honcho** (PostgreSQL + `pgvector`), and an owner control plane (reference: **Hermes Agent** — owner Telegram control plane and scheduler), independent of any specific host or provisioning pipeline ([`docs/deployment.md`](docs/deployment.md)).

Canonical specifications live in [`docs/adr/README.md`](docs/adr/README.md), [`docs/cadence-protocol.md`](docs/cadence-protocol.md), and [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md), while slice-level work and post-MVP direction live in [`docs/backlog.md`](docs/backlog.md) and [`docs/roadmap.md`](docs/roadmap.md) (summarized for humans in [`README.md`](README.md)):
- Canonical Cadence Protocol `v1` wire specification (Envoy owns the protocol; messenger transport connectors such as `tg-cadence` vendor and implement it):
  [`docs/cadence-protocol.md`](docs/cadence-protocol.md).
- Canonical Owner Control Protocol `v3.0` wire specification (Envoy owns the protocol; owner control-plane consumers such as Hermes Agent implement it):
  [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md).
- Canonical harness-agnostic driving-agent skill for Envoy's Owner Control Protocol (vendored by control-plane deployments; must stay in sync with [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md) and live `/mcp` / webhook behavior):
  [`skills/envoy/SKILL.md`](skills/envoy/SKILL.md).
- Java 25 runtime flags, thin-adapter rules, and bidirectional `tg-cadence` / Hermes topology:
  [`docs/adr/0002-java25-stack-and-system-topology.md`](docs/adr/0002-java25-stack-and-system-topology.md).
- 4-block session-pinned prompt caching, multi-provider cache affinity, 3-peer Honcho provenance, and Scope firewall:
  [`docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md`](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md).
- YAML multi-tag policy resolution, cache-safe media pipeline, persistent macro-pacing, two-mode stealth escalation, and Hermes missions:
  [`docs/adr/0004-policy-engine-media-pacing-and-missions.md`](docs/adr/0004-policy-engine-media-pacing-and-missions.md).
- Unified probabilistic `focus` pacing engine, cross-repo delay boundary (Cadence Protocol `v1.1` raw webhooks + survival-sampled viewport holds + `leave_chat`), policy-gated `early_read_before_llm`, unified `semantic_classifier`, and pure-Java offline pacing simulator:
  [`docs/adr/0005-focus-pacing-and-cross-repo-delay-boundary.md`](docs/adr/0005-focus-pacing-and-cross-repo-delay-boundary.md).
- Envoy-owned per-chat settings (`chat_settings`), 3-tier access `mode` / `typing_patience`, pause latch with `last_human_message_at` reconciliation, Cadence Protocol `v1.2` (`control` token + scoped `mint_dialog_token` + `cancel_outbound_jobs`), and Owner Control Protocol `v1.1` (`/mcp` contact management):
  [`docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md`](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md).
- Sparse leaf-path SQLite `policy_overrides` overlay (`CompositePolicyCatalogProvider`), unified per-chat `mode`, `raw_wake_at` pending-wake re-clamping, Owner Control Protocol `v1.3` selective `/mcp` overrides, authenticated `/admin/api/**` (`ENVOY_ADMIN_TOKEN` + signed `HttpOnly` cookie), and React + TypeScript + Vite Dashboard GUI:
  [`docs/adr/0007-policy-overrides-admin-api-and-dashboard.md`](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md).
- 3-tier behavioral `focus.*` inheritance (7 relationship-dependent fields), privacy-safe Cadence Protocol `v1.4` `/mcp/ro` `get_pacing_history` client with session-level daemon exclusion, human-concept macro wrapper & preview-only Auto-Fit behind `/admin/api/pacing/**`, and 3-tier Dashboard Pacing Workbench UI:
  [`docs/adr/0008-pacing-workbench-and-three-tier-focus.md`](docs/adr/0008-pacing-workbench-and-three-tier-focus.md).
- Envoy-only Live Contact Monitor & Control Plane (stealth `/mcp/ro` `read_chat` viewer, live per-contact status/turn-phase/focus/patience/decision-log observability, inline shadow-draft review, Force Wake with optional Block 4 steering hint, granular abort/evict controls, `pauseChat` in-flight turn cancel fix) and unconditional quiet-hours bypass for owner-initiated `"immediate"` wakes:
  [`docs/adr/0009-live-contact-monitor-and-control-plane.md`](docs/adr/0009-live-contact-monitor-and-control-plane.md).
- Cadence Protocol `v1.5` (`daemon_activity` push webhooks, `ReadChatResponse` motor telemetry, control-surface `send_human_message` with `origin = "human"` and `suppress_takeover_cooldown`, opt-in `get_inbox_status(volume_window_days)`), delayed-burst reactive-ack guard, typed turn interruptions merged into `Recent Turn Events`, snapshot-based SSE Live Monitor stream, Envoy composing-hold lock, and 7-day Contacts volume sort:
  [`docs/adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md`](docs/adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md).
- Cadence Protocol `v1.6` (un-suppressed `peer_message`/`peer_typing` during takeover, `~5s` mechanical connector fuse, coalesced `UpdateDraftMessage` `"draft"` trigger, optional `human_takeover_until`, structured per-bubble `send_message.bubbles`), Envoy-owned 3-tier `takeover_cooldown` blackouts via in-memory `TakeoverBlackoutRegistry`, unified `MacroAvailabilityPlanner` + 3-invariant emergency-vs-takeover race guard, and Dashboard blackout/clamp/quote controls:
  [`docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md`](docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md).
- Prompt framing overhaul (`owner (human)` / `envoy (proxy)` Block 3 labels, explicit Block 2 owner-vs-peer framing, balanced `dm-runtime-rules.md`), Cadence Protocol `v1.7` clean `get_style_profile` cutover (`metrics` + gap-bounded `candidates[]`, retiring `descriptors`/`sample_turns`), and Envoy's async SQLite-cached LLM Style Curator (`V8__chat_style_profiles.sql`, `defaults.style_curator`, deterministic raw-row verbatim reconstruction, targeted session eviction):
  [`docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md`](docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md).
- Cadence Protocol `v1.8` (multi-turn `get_style_profile` `max_exchange_turns` `1..12` default `6`, opaque stable `sticker_id` metadata, `/mcp/ro` `get_sticker_emoji_context`, and standalone `/mcp/dialog` `send_sticker`), Flyway `V9` global `sticker_visual_cache` + decoupled `chat_pragmatics_profiles`, hybrid 3-format sticker vision summarization (`.webp`, `.webm` keyframes, `.tgs` thumbnails), configurable `envoy.style-curator.max-output-tokens: 8192`, bounded inline Block 2 sticker/emoji pragmatics grounding, fail-closed `send_sticker` catalog validation, and Dashboard Style Profile visibility:
  [`docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md`](docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md).
- M5 Epic 2 dialog representation audit, `ReplayEvalCli` `v1.8+` parity & Gemini-scoped synthetic `ToolUsePart` `thoughtSignature` handling, 5-arm isolated prompt-format A/B matrix, deterministic diff & interactive HTML comparison artifacts, and 3-model empirical promotion protocol:
  [`docs/adr/0014-dialog-representation-eval-and-ab-framework.md`](docs/adr/0014-dialog-representation-eval-and-ab-framework.md).
- Cadence Protocol `v1.9` (owner-chosen `reactions` context on `get_sticker_emoji_context`, `kind: "reaction"` pure reaction-only candidates on `get_style_profile`, `outbound_jobs` daemon-reaction exclusion), Flyway `V10__reaction_pragmatics.sql` (`reactions_json`), Run 2 reaction pragmatics curation + soft-grounded Block 2 `Reaction pragmatics:` retiring bare `Top reactions:`, Run 1 `reaction` slot support, and `StyleProfileTab` Reaction Pragmatics editing:
  [`docs/adr/0015-per-chat-reaction-pragmatics.md`](docs/adr/0015-per-chat-reaction-pragmatics.md).
- Ordered Multi-Tool Write Batching (`MAX_WRITES_PER_TURN = 10`, hybrid prefix pre-validation + retry with strict-prefix deduplication, single turn-level cumulative saturating focus/patience pacing + `5.0s` intermediate bridge holds, Flyway `V11` `executed_actions_json` + `"write_batch"` low-cardinality `terminal_action`, chronological multi-tool `v4` cold-start history with `>= 5m` owner-burst gap splitting, Block 4 `time_since_last_message`, `ReplayEvalCli` + Dashboard multi-action parity, and Cadence Protocol `v1.10` batch-wide `aborted_new_message` queue drain + `choosing_sticker` / reaction / inter-job motor cadence):
  [`docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md`](docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md).
- Reusable SQLite Style Profile Library (`V12__style_library.sql`, `style_library_profiles`), single 3-tier `style_profile` selector (`curator` | `off` | `library:<slug>`) with nearest-parent quarantine (`off` at top-level `defaults`), reference-template Block 2 framing & `CacheSession` eviction, multi-chat de-identifying style extraction with deterministic span-level redactions, cloning, portable `.envoy-style.json` `v1` export/import with cross-account sticker probing, and 3-tier Dashboard `Style Profile` tabs + `/style-library` UI:
  [`docs/adr/0017-style-profile-library-and-three-tier-style-control.md`](docs/adr/0017-style-profile-library-and-three-tier-style-control.md).
- Owner Control Protocol `v2.0` `/mcp` consolidation (`16 -> 11` tools: `list_contacts` with always-populated MCP-only eligibility & `chat_ids` lookup, `set_chat_pause`, `resolve_draft`, uniform `get_missions` returning `{"missions": [MissionDetails]}`, retiring `reload_policies`), Live Monitor summary-row `focus` cached viewport alignment, and decoupled `live-llm` GitHub Actions live wire-contract workflow:
  [`docs/adr/0018-owner-control-protocol-v2-and-ops-hygiene.md`](docs/adr/0018-owner-control-protocol-v2-and-ops-hygiene.md).
- Dashboard Owner Profile Editor (`V13` allowlisted `config_overrides` table layered over `/app/config:ro` `config/owner-profile.md`, opt-in Block 1 `CacheSessionStore.evictAll()`, `/admin/api/owner-profile`, `/owner-profile` UI) and protocol-dispatched Provider Model Catalog & Search-as-You-Type Model Picker (`V14` `llm_model_catalog_providers` / `llm_model_catalog_entries`, lazy TTL coalesced refresh, cross-provider metadata enrichment, strict `supported`-only capability filtering, `/admin/api/models`, reusable `ModelCombobox` across all 5 model fields):
  [`docs/adr/0019-owner-profile-editor-and-provider-model-picker.md`](docs/adr/0019-owner-profile-editor-and-provider-model-picker.md).
- Universal Envoy ingestion-delay calculator (`defaults.focus.{min_ingestion_delay,max_ingestion_delay,reading_chars_per_sec,media_ingestion_speed}`), retirement of `early_read_before_llm` (`EarlyReadMode`) in favor of uniform in-chat-only pre-LLM reads, Cadence Protocol `v1.11` (`reading_pause_sec`, `media_ingestion_speed`, `tg-cadence`-native async `ReadMessageContents` listen receipts, optional `get_pacing_history` `media_type` / `media_duration_sec`), Simulator/Workbench parity, and `aborted_draft_recovery` quote-reply interruption nudges:
  [`docs/adr/0020-universal-ingestion-delay-and-cadence-v1-11.md`](docs/adr/0020-universal-ingestion-delay-and-cadence-v1-11.md).
- OpenRouter `reasoning` / `reasoning_details` continuity, extended `ReasoningEffort` (`xhigh` | `max`), nullable `LlmRequest.cacheTtl` opt-out (`cacheControl: {"mode": "OFF"}` on Gemini, no `cache_control` / `prompt_cache_key` on OpenRouter/Anthropic across all one-shot utility callers), Block 1 owner-authority / consequential-truth / force-majeure guardrails, and unified cold/warm `v4` + explicit `[ONE-SHOT]` confirmation hygiene:
  [`docs/adr/0021-llm-reasoning-cache-optout-and-runtime-guardrails.md`](docs/adr/0021-llm-reasoning-cache-optout-and-runtime-guardrails.md).
- Honcho deduplicated 3-peer observer-scoped topology (zero per-chat `scope.tg_dm_<chat_id>`, active-mode `contact.observe_others`, fail-closed `contact != owner` guard), Flyway `V15` `peer_config_fingerprint` convergence with `404` self-heal, passive owner-in-chat `/card?target=` + shared-scope wake recall, and `subject`-routed `recall_memory`:
  [`docs/adr/0022-honcho-observer-scoped-topology-and-shared-scope-recall.md`](docs/adr/0022-honcho-observer-scoped-topology-and-shared-scope-recall.md).
- Mission-scoped temporary autonomy (`V16`, mandatory `deadline_at`, `EffectiveModeResolver`), Owner Control Protocol `v3.0` unified mission surface (`11 -> 9` tools: `start_mission`, `execution_mode` enum, `cancel_mission(chat_id?)`), Block 2 `Recently Completed Owner Directives`, `"ro"` escalation-only tail watch on `observe_only`, Dashboard badges, and targeted confirmation guardrails:
  [`docs/adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md`](docs/adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md).
- Closed-loop Alignment Evaluation Suite (`AlignmentEvalCli` driving real `DialogTurnRunner` over ephemeral SQLite, YAML scenario fixtures, beat-anchored peer roleplay engine, evidence-typed `quote | absent` binary LLM-as-Judge with `pass@k` / `pass^k`, rich single-file HTML report + `--diff`, and 6 seed scenarios):
  [`docs/adr/0023-closed-loop-alignment-eval-suite.md`](docs/adr/0023-closed-loop-alignment-eval-suite.md) and [`docs/alignment-eval.md`](docs/alignment-eval.md).

## Product Direction & Development Priorities

Envoy is an always-on, server-hosted, security-jailed cognitive and policy layer sitting between a trusted owner control plane (reference: **Hermes Agent**) and a messenger transport connector implementing the [Cadence Protocol](docs/cadence-protocol.md) (reference: `tg-cadence`), supporting both owner-voice proxy and planned disclosed-assistant postures per relationship ([`docs/roadmap.md`](docs/roadmap.md)).
Evaluate proposed features, dashboard surfaces, and backlog slices against these ranked use cases:

1. **Executive / personal-assistant operations & client/consultant DMs:**
   24/7 headless outreach and autonomous inbound handling for operational contacts (such as clients, concierge/service bookings, household staff or contractors, and colleagues) with per-peer capability jailing, Honcho scope firewalls, quiet hours, multimodal media processing, and seamless live owner takeover.
2. **Voice-faithful shadow-draft copilot & inbox triage:**
   Stealth reading without accidental read receipts, burst settling, voice/media transcription, and drafts written in the owner's authentic texting voice (`shadow_draft`) for contacts where the owner wants final approval before sending.
3. **Covert personal social proxy:**
   Authentic owner-voice mimicry, pragmatic emoji/sticker/reaction habits, and probabilistic focus pacing for casual personal chats and external contacts or vendors that reject overt AI assistants.

**Explicit anti-goal:**
Envoy does not try to compete as a local general-purpose desktop or OS assistant (Calendar, Gmail, OS automation, or local client UI widgets belong in the owner control plane or dedicated desktop tools).

## Domain & Java 25 Engineering Invariants

- **Strict transport boundary & wire protocol ownership:**
  Envoy embeds zero MTProto clients, zero secondary Telegram bots, and zero duplicate conversation mirror tables;
  `tg-cadence` owns Telegram history and micro-cadence, while Envoy's local SQLite WAL store (`data/envoy.db`, migrated via Flyway) holds strictly Envoy operational state ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md)).
  Envoy is the canonical source of truth for [`docs/cadence-protocol.md`](docs/cadence-protocol.md), [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md), and the harness-agnostic driving-agent skill [`skills/envoy/SKILL.md`](skills/envoy/SKILL.md);
  any wire-level MCP, webhook, or media-route change must update the corresponding specification (and [`skills/envoy/SKILL.md`](skills/envoy/SKILL.md) for owner-control changes) first and be synced to downstream Cadence connectors (`tg-cadence`, etc.) or owner control-plane consumers (Hermes Agent, etc.).
- **Java 25 runtime baseline:**
  Target Java 25 LTS (`<maven.compiler.release>25</maven.compiler.release>`), Spring Boot `4.0.x` (Jackson 3 `tools.jackson.*`), and Jdbi 3 over SQLite WAL (`spring.threads.virtual.enabled=true` relying on JEP 491 non-pinning `synchronized` monitors), `-XX:+UseCompactObjectHeaders` (JEP 519), and Leyden AOT caches (`-XX:AOTCacheOutput` / `-XX:AOTCache`) in container builds ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md)).
  Keep policy/toolpack defaults strictly in YAML (`config/policies.yaml`), never hardcoded in Java loaders.
- **Spring wiring & record shape discipline:**
  Records in `src/main` declare only their canonical constructor (compact constructors for normalization are fine), and Spring-managed classes declare exactly one constructor.
  Inject `ObjectProvider` / `getIfAvailable()` only for beans registered conditionally (`@ConditionalOnProperty`, profiles);
  `@ConditionalOnMissingBean` always yields a bean and does not make a collaborator optional.
  This invariant (along with `ObjectProvider.getIfAvailable()` restricted strictly to allowlisted conditional Spring Boot auto-configurations and a JDK 25 `ClassFile` ratchet forbidding zero-`src/main`-caller overloaded `public` methods) is enforced by `src/test/java/com/impatient0/envoy/SpringWiringAndRecordConstructorRatchetTest.java` with empty allowlists, and test-only DTO/service builders belong in `src/test/java/com/impatient0/envoy/testsupport/`.
- **Narrow runner collaborator SPIs & `.noop()` / `.disabled()` factories:**
  Heavyweight `DialogTurnRunner` and control-plane collaborators with external transport, media binaries, or background LLM curation (`InboundMediaPipeline` via `TurnMediaProcessor`, `StyleProfileCuratorService` via `StyleCurationPort`, `StickerEmojiPragmaticsService` via `PragmaticsPort`, `HermesWebhookClient` via `HermesEventSink`) expose narrow interfaces with `.noop()` / `.disabled()` static factories (matching `ContactMemoryProvider.noop()`, `JailedDocumentStore.disabled()`, `WebSearchClient.disabled()`, and `EnvoyMetrics.noop()`) rather than nullable constructor fields or dummy `http://*.invalid` transport instances in offline/eval harnesses.
- **Static report template & DTO nesting hygiene:**
  Keep static HTML, CSS, JS, and SVG report templates under `src/main/resources/` (loaded via `PromptResourceLoader.loadClasspathResource`, enforced by `src/test/java/com/impatient0/envoy/InlineMarkupRatchetTest.java`) rather than embedding multi-line markup or stylesheet blocks inside `src/main/java`.
  Keep `@RestController` and `@Service` classes free of large clusters (`> 4`) of cross-package `public record` DTOs (extract shared REST/domain DTO clusters to dedicated top-level records or `dto/` / `*Models` namespaces), and keep distinct report roots (such as run report vs. diff report) in separate files.
- **No Spring AI `ChatClient` / `ChatMemory` magic on the DM prompt path:**
  Never route per-dialog persona completions through high-level Spring AI `ChatClient` advisors or `ChatMemory` wrappers;
  use the explicit JDK 25 `HttpClient` + Jackson 3 wire adapters (`OpenAiCompletionsLlmClient`, `AnthropicMessagesLlmClient`, and `GoogleGeminiLlmClient` behind `LlmRouter`) with provider logistics kept strictly in `src/main/resources/application.yaml` rather than `config/policies.yaml` ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md), [ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md)).
- **Programmatic per-dialog MCP isolation & zero `MCP_SECRET` sharing:**
  Per-dialog actors connect exclusively to `tg-cadence`'s `chat_id`-free `/mcp/dialog` surface (and `GET /media/dialog/{msg_id}`) via programmatic `HttpClientStreamableHttpTransport` instances per single-chat Bearer token;
  Envoy never holds `tg-cadence`'s `MCP_SECRET` and mints scoped single-chat `"ro"` (for `shadow_draft` and `observe_only` post-mission tail watch) or `"rw"` (for `autonomous`, active `temporary_autonomy`, and approved shadow drafts via `resolve_draft`) tokens solely via `mint_dialog_token(chat_id, mode, ttl_sec)` on `tg-cadence` `/mcp` using `TG_CADENCE_CONTROL_TOKEN` ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md), [ADR 0006](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0022](docs/adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)).
- **Prompt-cache prefix immutability & three-layer prompt separation:**
  Keep Block 1 mechanics-only (`src/main/resources/prompts/dm-runtime-rules.md` plus optional gitignored `config/owner-profile.md` or its SQLite `config_overrides` `owner_profile` override), author canonical tool schemas in `src/main/resources/tools/dialog-tools.yaml` without provider-dialect keys (parsed into required-first `LlmParameterSchema.ObjectSchema` ASTs on `LlmToolDefinition.parameters` and projected per wire protocol via `LlmSchemaWireFormats`; never enable `SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS` on LLM `JsonMapper`s or wrap schema `properties` in `Map.copyOf`, as alphabetical property sorting breaks schema-order constrained decoders), freeze `StyleProfile` and additive `instructions` in per-chat Block 2 on wake-up, keep Block 3 strictly append-only, and never mutate in-session image blocks mid-session ([ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0019](docs/adr/0019-owner-profile-editor-and-provider-model-picker.md)).
- **Honcho 3-peer observer-scoped topology, shared-scope firewall, & Uvicorn HTTP/1.1 hygiene:**
  Enforce deduplicated 3-peer provenance (`owner_peer` `observe_me=true, observe_others=false`; `envoy_peer` `observe_me=false, observe_others=false`; `contact_peer` `observe_me=true, observe_others=(autonomous|shadow_draft)`) with fail-closed `contact_peer != owner_peer` distinctness, zero per-chat `scope.tg_dm_<chat_id>` creation/attachment, durable `V15` `peer_config_fingerprint` convergence in `honcho_watermarks`, chat-local `session_id` reads on `contact_peer` plus fail-closed `HonchoScopeFirewall`-gated shared-scope reads on `owner_peer`, and pin cleartext `http://` Honcho calls to `HTTP_1_1` with split connect/request/chat timeouts ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md), [ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0022](docs/adr/0022-honcho-observer-scoped-topology-and-shared-scope-recall.md)).
- **Stealth escalation & takeover race discipline:**
  Never expose `get_job_status`, `get_message_media`, `leave_chat`, or `cancel_outbound_jobs` to the LLM (`ToolpackShaper.FORBIDDEN_LLM_TOOLS`);
  drain `send_message` via runner-internal `get_job_status(job_id)` polling before persisting Envoy's local `chat_settings` pause latch and calling `cancel_outbound_jobs(reason)` on Soft-Stall escalations, and treat `tg-cadence` `[human_takeover_active]` errors as clean silent aborts ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0006](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md)).
- **Security & deployment hygiene:**
  Never read, log, or print secrets (`.env`, Bearer tokens, `WEBHOOK_SECRET`, API keys, session files, or real phone numbers);
  evaluate media policies on webhook metadata before fetching binaries, wrap STT transcripts and PDFBox/POI text in untrusted-peer delimiters, and confine business doc tools to a symlink-rejecting `DOCS_JAIL_DIR`.
- **Deployment-target neutrality:**
  Keep this repository's docs and code free of host-, VPS-, or pipeline-specific details (hostnames, host paths of other services, provisioning-repo variable names);
  generic deployment contracts live in [`docs/deployment.md`](docs/deployment.md), and consumer-specific wiring belongs in the consuming deployment repository.

## Governed Contract Boundaries

Beyond the default categories in [`.rig/rules/contract-change-gate.md`](.rig/rules/contract-change-gate.md) (Flyway migrations, dependency manifests, deployment descriptors), Envoy locks these observable shapes:
- Cadence Protocol and Owner Control Protocol wire payloads ([`docs/cadence-protocol.md`](docs/cadence-protocol.md), [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md), [`skills/envoy/SKILL.md`](skills/envoy/SKILL.md)).
- `/admin/api/**` JSON shapes (field names, presence, and semantics) consumed by the Dashboard.
- `config/policies.yaml` leaf paths, which `policy_overrides` persists as keys ([ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md)).

Java signatures between Envoy packages are not governed, including the Java constructors of DTOs serialized onto the shapes above:
a DTO's JSON field set is the contract;
its constructor arity and parameter order are not.

## Test & Verification Gate

- **Full verification gate** (required when touching shared `/admin/api/**` wire contracts or DTOs, `Dockerfile`, `.github/workflows/publish-ghcr.yaml`, or cross-stack backend + frontend slices):
  `./mvnw test && npm --prefix frontend test && npm --prefix frontend run build && rig check-docs && rig reflow-docs --check`.
- **Path-scoped subsystem gates:**
  - **Backend (`src/`, `config/policies.yaml`, `pom.xml`, without `/admin/api/**` contract changes or `frontend/` edits):**
    `./mvnw test` (plus `rig check-docs && rig reflow-docs --check` when Markdown docs change; uses a pre-warmed gitignored `.m2/` directory inside the workspace root so linked `.worktrees/<slug>` branches verify offline inside restricted sandboxes; `TgCadenceCrossSdkLoopbackTest` runs live Java↔Python loopback interop automatically when sibling `../tg-cadence` is present and skips gracefully via JUnit `Assumptions` otherwise; opt-in `@Tag("live")` suites such as `LlmLiveProviderContractTest`, `LlmLiveCacheSmokeTest`, and `HonchoLiveIntegrationTest` are excluded by default via `<excludedGroups>live</excludedGroups>` and run via `-Dgroups=live -DexcludedGroups=none`).
  - **Live LLM wire-contract gate (`architect` session only, when touching `src/main/java/com/impatient0/envoy/llm/` or `src/main/resources/tools/dialog-tools.yaml`):**
    Before running `/wrap-up` on any slice or wave that modifies `src/main/java/com/impatient0/envoy/llm/` or `src/main/resources/tools/dialog-tools.yaml`, the main `architect` session must run (or prompt the user to run via `/secure-credential-handoff` or local environment credentials, redirecting raw Maven output to a scratch log) `./mvnw test -Dtest=LlmLiveProviderContractTest -Dgroups=live -DexcludedGroups=none` against available configured providers, while isolated `worker` and `verifier` subagents remain strictly offline (`./mvnw test`).
  - **Frontend (`frontend/`, `scripts/preview-dashboard.sh`, without backend edits):**
    `npm --prefix frontend test && npm --prefix frontend run build` (plus `rig check-docs && rig reflow-docs --check` when Markdown docs change).
  - **Documentation (`docs/`, [`README.md`](README.md), [`AGENTS.md`](AGENTS.md), [`skills/envoy/SKILL.md`](skills/envoy/SKILL.md)):**
    `rig check-docs && rig reflow-docs --check`.
- **Configuration file naming:**
  Prefer `.yaml` over `.yml` for project configuration files (e.g., `application.yaml`, `config/policies.yaml`).
