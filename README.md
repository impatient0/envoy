# Envoy

**Envoy** is an always-on, server-hosted, security-jailed AI communication layer for personal messaging accounts.
It sits between a trusted personal AI control plane (such as **Hermes Agent**) and a messenger transport connector implementing the [Cadence Protocol](docs/cadence-protocol.md) (such as `tg-cadence`, with multi-messenger support planned under Cadence Protocol `v2`), allowing an AI to handle incoming DMs, draft replies in your real voice, and coordinate multi-contact outreach — without exposing your private memory, other chats, or account credentials to untrusted peers.

---

## Why Envoy Exists & What It Is For

Standard messenger bots cannot initiate DMs to arbitrary people or service managers, desktop-tethered assistants stop working the moment a laptop goes to sleep, and letting external contacts talk directly to a general-purpose personal AI invites prompt injection and private data leaks.
Envoy is built to solve that boundary across three core use cases:

1. **Executive & Personal-Assistant Operations, plus Client/Consultant DMs:**
   Run 24/7 headless outreach and autonomous inbound DM handling for clients, concierge/service bookings, household staff or contractors (dispatching and following up on real-world tasks), and colleagues — backed by per-peer capability jails, relationship-scoped memory firewalls, business/quiet hours, multimodal media processing, and seamless live owner takeover whenever you step in from your phone.
2. **Voice-Faithful Shadow-Draft Copilot & Inbox Triage:**
   Read incoming bursts and transcribe voice or video notes without triggering premature read receipts, then queue draft replies written in your actual texting style (`shadow_draft`) so approving or tweaking a reply takes seconds instead of rewriting robotic prose.
3. **Covert Personal Social Proxy:**
   Maintain natural, low-stakes personal conversations — or handle picky external vendors who reject overt bots — with per-contact curated voice profiles, authentic sticker/emoji/reaction habits, and human-like probabilistic presence pacing.

Today, Envoy operates in owner-voice proxy mode (with per-contact `ignore`, `observe_only`, `shadow_draft`, and `autonomous` controls).
First-class **Disclosed Assistant Mode** (allowing per-relationship or dedicated-account transparent AI disclosure alongside owner-voice proxy), **Multi-Messenger Transport Decoupling**, and **Group-Chat Support** are tracked in [`docs/roadmap.md`](docs/roadmap.md).

---

## Key Capabilities

- **Per-Peer Security Isolation & Memory Firewalls:**
  Every conversation runs in an isolated virtual-thread actor with a single-chat, `chat_id`-free capability token minted on demand (`ro` for drafts, `rw` for autonomous replies).
  Optional **Honcho** memory sync uses a deduplicated 3-peer observer-scoped topology that separates human messages from Envoy replies (`envoy_peer`) so AI turns never poison your personal profile, while tag-gated shared Scopes keep work, household, and personal memories strictly partitioned ([ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0006](docs/adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0022](docs/adr/0022-honcho-observer-scoped-topology-and-shared-scope-recall.md)).
- **Relationship-Stratified Policies & Embedded Control Dashboard:**
  Combine declarative YAML profiles (`friend`, `colleague`, `client`, fail-closed `untagged`, and composable modifiers like `vip` and `shadow`) with sparse runtime SQLite overrides.
  Manage contacts, live SSE chat monitoring, shadow-draft approvals, manual takeover/composing holds, policy overrides, Block 1 Owner Profile guidelines, provider-backed model picking, pacing curves, and per-chat or reusable library style profiles from the embedded React Dashboard at `/admin` or via the Owner Control MCP surface ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0009](docs/adr/0009-live-contact-monitor-and-control-plane.md), [ADR 0010](docs/adr/0010-cadence-v1-5-sse-live-monitor-and-manual-takeover.md), [ADR 0017](docs/adr/0017-style-profile-library-and-three-tier-style-control.md), [ADR 0019](docs/adr/0019-owner-profile-editor-and-provider-model-picker.md)).
- **Authentic Voice, Pragmatics, & Cache-Efficient Prompting:**
  A 4-block session-pinned prompt layout maximizes prefix cache hits across OpenRouter, Anthropic, Google Gemini, Moonshot, and OpenAI-compatible gateways.
  Async LLM curators learn per-chat multi-turn writing excerpts plus sticker, emoji, and reaction pragmatics from your real chat history alongside a reusable 3-tier **Style Profile Library** (`curator` | `off` | `library:<slug>`, multi-chat de-identifying extraction, and portable `.envoy-style.json` export/import), paired with ordered multi-tool write batching for natural multi-bubble, reaction, and sticker flows ([ADR 0003](docs/adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0012](docs/adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](docs/adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0015](docs/adr/0015-per-chat-reaction-pragmatics.md), [ADR 0016](docs/adr/0016-ordered-multi-tool-write-batching-and-cadence-v1-10.md), [ADR 0017](docs/adr/0017-style-profile-library-and-three-tier-style-control.md)).
- **Human-Natural Presence, Takeover Safety, & Stealth Escalation:**
  Combines typing-aware burst settling, quiet-hour availability windows, probabilistic focus pickup/viewport-hold pacing (tunable via the 3-tier Pacing Workbench), content-aware text/media ingestion delays, and behavioral human-takeover blackouts so jumping into a chat on your phone never collides with the AI.
  When Envoy hits an uncertainty, injection attempt, or capability limit, it escalates cleanly — either silently leaving messages unread or delivering a natural stall before pausing ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0005](docs/adr/0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0008](docs/adr/0008-pacing-workbench-and-three-tier-focus.md), [ADR 0011](docs/adr/0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [ADR 0020](docs/adr/0020-universal-ingestion-delay-and-cadence-v1-11.md)).
- **Multimodal Media Pipeline:**
  Policy-gates media on metadata before downloading bytes, then runs speech-to-text on voice and video notes, native vision on images, `ffmpeg` keyframe extraction on short videos, thumbnail previews on oversized escalations, and sandboxed parsing for safe documents ([ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md)).
- **Bidirectional Owner Control & Multi-Contact Missions:**
  Exposes an authenticated MCP server (`/mcp`) and signed webhooks so a driving agent like **Hermes Agent** can dispatch single- or multi-contact missions (*"Check with Alice, Bob, and Charlie about tomorrow's schedule and report back"*), grant deadline-bounded temporary autonomy on `observe_only` or `shadow_draft` contacts (with read-only escalation tail watch), track multi-hour async replies into structured outcomes, and receive a single consolidated summary ([ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md), [ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md), [ADR 0018](docs/adr/0018-owner-control-protocol-v2-and-ops-hygiene.md), [ADR 0022](docs/adr/0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)).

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

1. **`tg-cadence` (Transport & Micro-Cadence Connector):**
   Owns MTProto transport, local message mirroring without implicit read receipts, static visibility/write fuses, human-takeover collision protection, and humanized typing/read/listen/reaction execution over the [Cadence Protocol (`v1.11`)](docs/cadence-protocol.md).
2. **Envoy (Per-Dialog Cognitive Runtime, Policy Engine, & Operator Dashboard — this repository):**
   Single-process **Java 25 LTS** (`Spring Boot` + Virtual Threads) runtime owning per-chat settings and sparse overrides in SQLite WAL (`data/envoy.db`), multi-provider LLM execution, multimodal media processing, focus pacing, style/pragmatics curation, missions, and the embedded `/admin` Dashboard.
3. **Hermes Agent + Self-Hosted Honcho (Owner Control Plane & Shared Memory):**
   Serves as the owner's conversational control plane over the [Owner Control Protocol (`v3.0`)](docs/owner-control-protocol.md), backed by an optional shared Honcho workspace partitioned by explicit Scopes.

Canonical topology, container deployment, and secret-pairing contracts live in [ADR 0002](docs/adr/0002-java25-stack-and-system-topology.md) and [`docs/deployment.md`](docs/deployment.md).

---

## Configuration Overview

Envoy separates behavioral rules, infrastructure defaults, and deployment secrets across three layers (see [`docs/deployment.md`](docs/deployment.md), [ADR 0004](docs/adr/0004-policy-engine-media-pacing-and-missions.md#1-configurable-yaml-policy-engine-configuration-separation--multi-tag-resolution), [ADR 0007](docs/adr/0007-policy-overrides-admin-api-and-dashboard.md), and [ADR 0019](docs/adr/0019-owner-profile-editor-and-provider-model-picker.md)):

1. **`config/policies.yaml` + SQLite `policy_overrides` & `config_overrides`:**
   Declarative baseline for defaults, toolpacks, primary profiles, modifiers, media/pacing rules, and optional `config/owner-profile.md`, hot-reloaded and layered at runtime with sparse leaf-path policy overrides and Block 1 Owner Profile overrides managed through `/admin` or `/mcp`.
2. **`src/main/resources/application.yaml`:**
   Server ports, SQLite WAL / Flyway paths, timeouts, scheduler intervals, Admin UI/session settings, and LLM provider routes/presets.
3. **`.env` (templated in `.env.example`):**
   Deployment-specific secrets, endpoints, and feature flags mapped to `${...}` placeholders declared in `src/main/resources/application.yaml`.

---

## Repository & Package Layout

```text
envoy/
├── .github/workflows/
│   ├── live-llm-contracts.yaml          # Decoupled live LLM provider wire-contract CI workflow
│   └── publish-ghcr.yaml                # CI Maven + frontend test gate + GHCR Docker image build & push
├── Dockerfile                           # Multi-stage Node 22 + Java 25 JRE + ffmpeg build with Leyden AOT cache
├── pom.xml
├── mvnw
├── .env.example                         # Template of environment variables mapped in application.yaml
├── config/
│   ├── owner-profile.example.md         # Template for optional gitignored Block 1 owner-profile.md
│   └── policies.yaml                    # Seeded defaults, primary profiles, modifiers, media & pacing rules
├── eval/
│   └── alignment/scenarios/             # Anonymized YAML closed-loop alignment evaluation scenarios
├── frontend/                            # Embedded React + TypeScript + Vite + Tailwind v4 Control Dashboard SPA
├── scripts/
│   ├── plot_pacing_trace.py             # Interactive HTML dashboard builder for simulator trace JSON
│   └── preview-dashboard.sh             # Local isolated Dashboard preview runner (/tmp/envoy-ui-preview.db + Vite)
├── skills/
│   └── envoy/SKILL.md                   # Canonical driving-agent skill for Envoy's Owner Control Protocol
├── src/
│   ├── main/
│   │   ├── java/com/impatient0/envoy/
│   │   │   ├── EnvoyApplication.java
│   │   │   ├── admin/                   # Fail-closed /admin/api/** REST controllers, cookie/Bearer auth & SPA serving
│   │   │   ├── policy/                  # Multi-tag priority resolver, sparse SQLite overlay, toolpacks & media gate
│   │   │   ├── webhook/                 # tg-cadence raw V2 HMAC receiver, burst settler & Hermes webhook emitter
│   │   │   ├── runner/                  # Per-chat virtual-thread actors, CacheSession, style/pragmatics curators & library & turn loop
│   │   │   ├── llm/                     # Multi-provider router & OpenAI / Anthropic / Google Gemini wire adapters
│   │   │   ├── mcp/                     # Programmatic tg-cadence /mcp, /mcp/ro & /mcp/dialog clients
│   │   │   ├── honcho/                  # Typed Honcho client, 3-peer mapper & passive sync
│   │   │   ├── state/                   # Flyway + Jdbi repositories over data/envoy.db (WAL)
│   │   │   ├── media/                   # Media download, STT, ffmpeg keyframes, vision summaries, PDF/POI/jailed docs & Tavily
│   │   │   ├── observability/           # Low-cardinality Micrometer meters & Bearer-guarded /actuator/metrics filter
│   │   │   ├── pacing/                  # Session-cleaned pacing ECDF math, macro mapping, Auto-Fit & workbench service
│   │   │   ├── scheduler/               # Persistent scheduled_wakes, probabilistic focus pacing & semantic classifiers
│   │   │   ├── simulator/               # Pure-Java offline pacing simulator & messages.db trace reader
│   │   │   ├── eval/                    # Standalone offline replay (ReplayEvalCli) & closed-loop alignment (AlignmentEvalCli) evaluators
│   │   │   └── mission/                 # Stateless Hermes /mcp server, contact control, missions, directives & drafts
│   │   └── resources/
│   │       ├── application.yaml
│   │       ├── application-aot-train.yaml
│   │       ├── db/migration/            # Flyway SQLite migrations
│   │       ├── eval/                    # Classpath HTML/CSS report templates for ReplayEvalCli & AlignmentEvalCli
│   │       ├── prompts/                 # Classpath LLM system prompts (DM rules, curators, classifiers, media)
│   │       └── tools/                   # Static classpath YAML LLM tool catalog (dialog-tools.yaml)
│   └── test/java/com/impatient0/envoy/  # JUnit 5, AssertJ, WireMock & loopback suites
├── data/                                # Git-ignored runtime state: envoy.db (SQLite WAL)
└── docs/
    ├── adr/                             # Architecture Decision Records
    ├── alignment-eval.md                # Closed-loop alignment evaluation guide (AlignmentEvalCli)
    ├── backlog.md                       # Actionability-tiered slice-level engineering backlog
    ├── cadence-protocol.md              # Canonical Cadence Protocol wire specification
    ├── deployment.md                    # Deployment-tool-agnostic production deployment guide
    ├── owner-control-protocol.md        # Canonical Owner Control Protocol wire specification
    ├── replay-eval.md                   # Offline historical replay evaluation guide (ReplayEvalCli)
    └── roadmap.md                       # Directional post-MVP roadmap and multi-slice epics
```

---

## Documentation & Roadmap

- [`AGENTS.md`](AGENTS.md) — Engineering rules, product priorities, Java 25 stack invariants, and verification gates.
- [`docs/adr/README.md`](docs/adr/README.md) — Architecture Decision Records covering all settled system contracts and design decisions.
- [`docs/cadence-protocol.md`](docs/cadence-protocol.md) — Canonical Cadence Protocol wire specification between Envoy and messenger transport connectors.
- [`docs/owner-control-protocol.md`](docs/owner-control-protocol.md) — Canonical Owner Control Protocol wire specification between Envoy and owner control-plane consumers.
- [`docs/deployment.md`](docs/deployment.md) — Production deployment guide covering companion services, configuration, secret pairing, wiring, storage, and upgrades.
- [`docs/replay-eval.md`](docs/replay-eval.md) — Guide for running `ReplayEvalCli` offline historical replay benchmarks.
- [`docs/alignment-eval.md`](docs/alignment-eval.md) — Guide for running `AlignmentEvalCli` multi-turn closed-loop behavioral alignment evaluations.
- [`docs/backlog.md`](docs/backlog.md) — Actionability-tiered slice-level engineering backlog.
- [`docs/roadmap.md`](docs/roadmap.md) — Directional post-MVP roadmap and multi-slice epics.
