# Envoy

**Envoy** is a single-process **Java 25 LTS** (`Spring Boot` + Virtual Threads) per-dialog Telegram DM agent runtime, declarative policy engine, passive Honcho memory bridge, and bidirectional **Hermes Agent** mission runner.
It sits atop **`tg-cadence`** (which owns MTProto transport, SQLite message mirroring, micro-cadence humanization, and deterministic capability firewalls) to automate personal and business Telegram conversations with authentic owner voice, high prompt-cache efficiency, and strict cross-chat privacy boundaries.

---

## System Topology

```text
Telegram MTProto <──> tg-cadence (transport & micro-cadence)
                         │   ▲   webhooks / capability-scoped MCP
                         ▼   │
                       Envoy (per-dialog runtime & policy) <──> Honcho (scoped memory)
                         │   ▲   alerts & reports / mission MCP
                         ▼   │
                       Hermes Agent <──> Owner Telegram Bot
```

Canonical port bindings, HTTP/MCP surfaces, and V2 HMAC signing contracts are specified in [ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md#3-end-to-end-system-topology--bidirectional-control-plane), [ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0008](docs/adr/0008-pacing-workbench-and-three-tier-focus.md), [ADR 0009](docs/adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](docs/adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0011](docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [ADR 0012](docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0014](docs/adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0015](docs/adr/0015-per-chat-reaction-pragmatics.md), [ADR 0016](docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md), the Cadence Protocol specification ([`docs/cadence-protocol.md`](docs/cadence-protocol.md), `v1.10`, with `tg-cadence` as the reference connector), and the Owner Control Protocol specification ([`docs/owner-control-protocol.md`](docs/owner-control-protocol.md), `v1.3`, with Hermes Agent as the reference consumer).

1. **`tg-cadence` (Transport & Micro-Cadence Layer):**
   Mirrors DMs without implicit read receipts, emits raw replay-protected V2-signed webhooks, enforces static transport fuses (`DENYLISTED_CHAT_IDS`, `ALLOWED_CHAT_IDS`, `READ_ONLY_MODE`), `human_takeover` aborts, and OTP-denylist guards, and paces typing, read acks, reactions, self-edits, and single-focus chat switching.
2. **Envoy (Per-Dialog Cognitive Runtime, Policy Engine, & Operator Dashboard — this repository):**
   Owns per-chat contact settings (`chat_settings` in `data/envoy.db`: tags, pause state, and Honcho peer mapping) and sparse 3-tier behavioral overrides (`policy_overrides` layered over `config/policies.yaml`), serves an authenticated `/admin/api/**` REST API and embedded `/admin` Dashboard SPA, runs isolated virtual-thread dialog actors jailed to `tg-cadence`'s `chat_id`-free `/mcp/dialog` surface with least-privilege `ro`/`rw` tokens, manages 4-block session-pinned prompt caching across OpenRouter (default), Anthropic, Google, Moonshot, and AI Tunnel models, syncs opted-in chats into Honcho under a 3-peer anti-poisoning model, and executes multi-contact outreach missions for Hermes.
3. **Hermes Agent + Self-Hosted Honcho (Owner Orchestrator & Shared Memory):**
   Hermes serves as the owner's conversational control plane and Telegram UI (managing contacts, bounded per-chat overrides, pauses, escalations, shadow drafts, and missions via Envoy `/mcp`), backed by a shared Honcho workspace partitioned by explicit Honcho Scopes.

---

## Core Capabilities

- **4-Block Session-Pinned Prompt Caching, Ordered Multi-Tool Write Batching, & Async LLM Style / Pragmatics Curators:**
  Separates prompts into (1) Global Static toolpack + DM runtime rules + optional Owner Identity Card, (2) Session-Pinned owner writing style (async SQLite-cached LLM-curated multi-turn `chat_style_profiles` with deterministic raw-row verbatim reconstruction and structured tool-call excerpts, or mechanical `v1.10` `StyleProfile` fallback, plus decoupled per-chat `chat_pragmatics_profiles` and global `sticker_visual_cache` grounding inline emoji and reaction pragmatics and fail-closed `send_sticker` catalogs) + Honcho `peer_card` & `representation` + policy/chat `instructions` + active Hermes `Directive`, (3) Append-Only Tier 1 conversation history (`window_start_msg_id`, `owner (human)` / `envoy (proxy)` speaker attribution, bounded-tail chronological multi-tool `v4` cold-start synthesis, and compact `[delivered #id]` warm-turn daemon echoes), and (4) an uncached volatile suffix (current time, `time_since_last_message`, deduplicated `aborted_draft`, edit diffs)—paired with composable ordered multi-tool write batches (`MAX_WRITES_PER_TURN = 10` with hybrid prefix retry and strict-prefix deduplication), sticky `session_id` / `prompt_cache_key` routing, and per-tag `5m` vs. `1h` cache TTLs ([ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0012](docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0014](docs/adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0015](docs/adr/0015-per-chat-reaction-pragmatics.md), [ADR 0016](docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)).
- **3-Peer Honcho Memory & Tag-Gated Scope Firewall:**
  Mirrors opted-in dialogs (`origin = 'peer'`, `'human'`, and `'daemon'`) into Honcho via idempotent `/mcp/ro` watermarks while logging `origin = 'daemon'` turns under a dedicated `envoy_peer` (`observe_me = false`) so AI replies never poison the owner's biographical `peer_card`, and gates `recall_memory` strictly by contact-tag Honcho Scopes ([ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md)).
- **3-Tier YAML + Sparse SQLite Policy Engine & Embedded Control Dashboard:**
  Pre-seeded with `friend`, `colleague`, `client`, and fail-closed `untagged` Primary Profiles plus composable Modifier Overlays (including `shadow`, resolved deterministically by `priority`), layered at runtime with sparse leaf-path SQLite `policy_overrides` (`CompositePolicyCatalogProvider`) and Envoy-owned `chat_settings` in `data/envoy.db`—controlling 3-tier access `mode` (`ignore`, `observe_only`, `shadow_draft`, `autonomous`), 3-tier `typing_patience`, 3-tier `takeover_cooldown` blackouts, model/TTL/effort routing, Honcho scopes, jailed toolpacks, per-chat curated Style Profile and Sticker, Emoji & Reaction Pragmatics inspection/editing (with pass-through sticker thumbnail previews), 3-tier behavioral `focus.*` pacing (with an interactive Pacing Curve Fitting & Auto-Fit Workbench), SSE stealth live contact monitoring & manual takeover controls, and media rules via `/admin` (React + TypeScript + Vite SPA over `/admin/api/**`) or bounded per-chat `/mcp` tools without code changes ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0006](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0008](docs/adr/0008-pacing-workbench-and-three-tier-focus.md), [ADR 0009](docs/adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](docs/adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0011](docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [ADR 0012](docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0015](docs/adr/0015-per-chat-reaction-pragmatics.md)).
- **Cache-Safe Multimodal Media Pipeline:**
  Pre-evaluates `(media_type, tags, duration_sec, size_bytes, mime_type)` before fetching bytes from `tg-cadence` `/media/dialog/{msg_id}`:
  runs cached STT for voice and `video_note` audio, feeds native vision on active turns without mid-session prefix mutation, extracts short-video `ffmpeg` keyframes, attaches `?thumb_only=true` previews on oversized video escalations, and parses safe documents inside untrusted-peer delimiters ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md)).
- **Unified Focus Pacing & Two-Mode Stealth Escalation:**
  Persists quiet-hour, behavioral takeover-blackout, and probabilistic focus pickup delays in SQLite (`scheduled_wakes`, minting fresh least-privilege `/mcp/dialog` tokens via `tg-cadence` `mint_dialog_token`) so peers see natural `offline + unread (✓)` intervals, applies single turn-level cumulative saturating focus pacing with `5.0s` intermediate bridge holds across batched writes, and supports both Silent Escalation (`unread_count > 0` or high-stakes) and race-safe Soft-Stall Escalation (`send_message` drained via `get_job_status` before setting Envoy's local pause latch and calling `cancel_outbound_jobs`) ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0005](docs/adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0006](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0011](docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [ADR 0016](docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md)).
- **Bidirectional Hermes Outbound Missions:**
  Exposes an authenticated MCP server (`/mcp`) so Hermes can dispatch multi-contact outreach (*"Ask Alice, Bob, Charlie, and Deborah about tomorrow's hangout and report back"*), staggering outreach per contact in their authentic register, tracking multi-hour async replies via `record_directive_outcome`, and delivering a single consolidated report back to Hermes ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md), [ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md)).

---

## Repository & Package Layout

```text
envoy/
├── .github/workflows/publish-ghcr.yaml  # CI Maven + frontend test gate + GHCR Docker image build & push
├── Dockerfile                           # Multi-stage Node 22 + Java 25 JRE + ffmpeg build with Leyden AOT cache
├── pom.xml
├── mvnw
├── .env.example                         # Template of environment variables mapped in application.yaml
├── config/
│   ├── owner-profile.example.md         # Template for optional gitignored Block 1 owner-profile.md
│   └── policies.yaml                    # Seeded defaults, primary profiles, modifiers, media & pacing rules
├── frontend/                            # Embedded React + TypeScript + Vite + Tailwind v4 Control Dashboard SPA
├── scripts/
│   ├── plot_pacing_trace.py             # Interactive HTML dashboard builder for simulator trace JSON
│   └── preview-dashboard.sh             # Local isolated Dashboard preview runner (/tmp/envoy-ui-preview.db + Vite)
├── src/
│   ├── main/
│   │   ├── java/com/impatient0/envoy/
│   │   │   ├── EnvoyApplication.java
│   │   │   ├── admin/                   # Fail-closed /admin/api/** REST controllers, live monitor, cookie/Bearer auth & SPA serving
│   │   │   ├── policy/                  # Multi-tag priority resolver, sparse SQLite overlay, toolpacks & media gate
│   │   │   ├── webhook/                 # tg-cadence raw V2 HMAC receiver, burst settler & Hermes webhook emitter
│   │   │   ├── runner/                  # Per-chat virtual-thread actors, CacheSession, style curator & turn loop
│   │   │   ├── llm/                     # Multi-provider router & OpenAI / Anthropic / Google Gemini wire adapters
│   │   │   ├── mcp/                     # Programmatic tg-cadence /mcp, /mcp/ro & /mcp/dialog clients
│   │   │   ├── honcho/                  # Typed Honcho v3.6.2 client, 3-peer mapper & passive sync
│   │   │   ├── state/                   # Flyway + Jdbi repositories over data/envoy.db (WAL)
│   │   │   ├── media/                   # Media download, STT, ffmpeg keyframes, vision summaries, PDF/POI/jailed docs & Tavily
│   │   │   ├── observability/           # Low-cardinality Micrometer meters & Bearer-guarded /actuator/metrics filter
│   │   │   ├── pacing/                  # Session-cleaned pacing ECDF math, macro mapping, Auto-Fit & workbench service
│   │   │   ├── scheduler/               # Persistent scheduled_wakes, probabilistic focus pacing & semantic classifiers
│   │   │   ├── simulator/               # Pure-Java offline pacing simulator & messages.db trace reader
│   │   │   ├── eval/                    # Standalone teacher-forced offline historical replay evaluator (ReplayEvalCli)
│   │   │   └── mission/                 # Stateless Hermes /mcp server, contact control, missions, directives & drafts
│   │   └── resources/
│   │       ├── application.yaml
│   │       ├── application-aot-train.yaml
│   │       ├── db/migration/            # Flyway SQLite migrations (V1–V11)
│   │       ├── prompts/                 # Classpath LLM system prompts (DM rules, style curator, classifiers, media)
│   │       └── tools/                   # Static classpath YAML LLM tool catalog (dialog-tools.yaml)
│   └── test/java/com/impatient0/envoy/  # JUnit 5, AssertJ, WireMock & loopback suites
├── data/                                # Git-ignored runtime state: envoy.db (SQLite WAL)
└── docs/
    ├── adr/                             # Architecture Decision Records (0001–0016)
    ├── backlog.md                       # Actionability-tiered slice-level engineering backlog
    ├── cadence-protocol.md              # Canonical Cadence Protocol v1.10 wire specification
    ├── deployment.md                    # Deployment-tool-agnostic production deployment guide
    ├── owner-control-protocol.md        # Canonical Owner Control Protocol v1.3 wire specification
    ├── replay-eval.md                   # Offline historical replay evaluation guide (ReplayEvalCli)
    └── roadmap.md                       # Directional post-MVP roadmap and multi-slice epics
```

---

## Configuration Overview

Envoy splits configuration across a declarative baseline, sparse runtime overrides, infrastructure logistics, and deployment secrets so nothing is defined solely in `.env` (canonical contracts in [ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md#1-configurable-yaml-policy-engine-configuration-separation--multi-tag-resolution) and [ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md)):

1. **`config/policies.yaml` + Sparse SQLite `policy_overrides` (Behavioral Layer):**
   `config/policies.yaml` defines the immutable stock/GitOps baseline (`defaults`, `toolpacks`, `primary_profiles`, composable `modifiers`, and `chat_overrides`)—hot-reloaded atomically on file modification, `/mcp` `reload_policies`, or `/admin/api/policies/reload` and recomposed with sparse leaf-path `policy_overrides` in `data/envoy.db` (`CompositePolicyCatalogProvider`, with single-field drift quarantine and effective YAML export).
2. **`src/main/resources/application.yaml` (Infrastructure & Provider Logistics):**
   Owns server ports, SQLite WAL / Flyway paths, HTTP and subprocess timeouts, scheduler poll intervals and token TTLs, Admin UI/session settings, LLM provider routes/presets, and `${...}` environment placeholders.
3. **`.env` (Deployment Overrides & Secrets, templated in `.env.example`):**
   Supplies deployment-specific secrets, endpoints, and feature flags strictly for placeholders declared in `src/main/resources/application.yaml`.

---

## Documentation & Roadmap

- [`AGENTS.md`](AGENTS.md) — Universal `agent-rig` engineering rules, Java 25 stack caveats, domain invariants, and verification gates.
- [`docs/adr/README.md`](docs/adr/README.md) — Architecture Decision Records covering the Java 25 stack, 4-block prompt caching, Honcho 3-peer/Scope isolation, policy engine, media pipeline, probabilistic focus pacing, Envoy-owned contact settings, sparse SQLite policy overrides, 3-tier Dashboard GUI, Pacing Workbench, Live Contact Monitor, behavioral takeover blackouts, LLM-curated style profiles, sticker, emoji, and reaction pragmatics, dialog representation A/B evaluation, ordered multi-tool write batching, and Hermes missions.
- [`docs/cadence-protocol.md`](docs/cadence-protocol.md) — Canonical Cadence Protocol `v1.10` wire specification between Envoy and messenger transport connectors.
- [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md) — Canonical Owner Control Protocol `v1.3` wire specification between Envoy and owner control-plane consumers.
- [`docs/deployment.md`](docs/deployment.md) — Deployment-tool-agnostic production guide covering companion services, configuration reference, secret pairing, connector and owner control-plane wiring, storage, and backups.
- [`docs/replay-eval.md`](docs/replay-eval.md) — Guide for running `ReplayEvalCli` offline historical replay benchmarks across models, reasoning levels, and prompt revisions.
- [`docs/backlog.md`](docs/backlog.md) — Actionability-tiered slice-level engineering backlog.
- [`docs/roadmap.md`](docs/roadmap.md) — Directional post-MVP roadmap and multi-slice epics.
