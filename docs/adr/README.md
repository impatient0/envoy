---
collection: true
description: Architecture Decision Records governing Envoy's Java 25 runtime stack, three-tier memory and prompt caching, Honcho isolation, policy engine, media pipeline, probabilistic focus pacing, Envoy-owned contact settings, sparse SQLite policy overrides, 3-tier admin dashboard and pacing workbench, and bidirectional Hermes orchestration.
---

# Architecture Decision Records (`docs/adr/`)

Significant architectural decisions and rejected alternatives for **Envoy** are recorded in this collection.

<!-- AGENT-RIG:DOCS:START -->
<!-- Managed by `rig update` / `rig check-docs`. Do not edit between AGENT-RIG:DOCS:START and AGENT-RIG:DOCS:END. -->
## Documentation Index

- [`0001-record-architecture-decisions.md`](0001-record-architecture-decisions.md) — ADR 0001: Record Architecture Decisions — Establishes Architecture Decision Records under docs/adr/ as the canonical record for architectural choices and rejected alternatives.
- [`0002-java25-stack-and-system-topology.md`](0002-java25-stack-and-system-topology.md) — ADR 0002: Java 25 Runtime Stack, System Topology, and Thin-Adapter Boundaries — Selects Java 25 LTS and Spring Boot with Virtual Threads, defines thin wire boundaries around LLMs, MCP, and Honcho, and establishes the bidirectional topology between tg-cadence, Envoy, Honcho, and Hermes.
- [`0003-memory-prompt-caching-and-honcho-isolation.md`](0003-memory-prompt-caching-and-honcho-isolation.md) — ADR 0003: Three-Tier Memory, Session-Pinned Prompt Caching, and Honcho Scope Isolation — Defines the 4-block session-pinned prompt layout for multi-provider prefix caching, rejects per-turn auto-RAG in favor of wake-up Tier 2 plus on-demand tools, and enforces Honcho 3-peer and Scope isolation.
- [`0004-policy-engine-media-pacing-and-missions.md`](0004-policy-engine-media-pacing-and-missions.md) — ADR 0004: Declarative Policy Engine, Media Pipeline, Macro-Pacing, Stealth Escalation, and Hermes Missions — Specifies the YAML policy engine with priority primary tags and modifiers, cache-safe multimodal media processing, persistent macro-availability scheduling, two-mode stealth escalation, and Hermes outbound missions.
- [`0005-focus-pacing-and-cross-repo-delay-boundary.md`](0005-focus-pacing-and-cross-repo-delay-boundary.md) — ADR 0005: Unified Probabilistic Focus Engine, Cross-Repo Delay Boundary, and Semantic Pacing Classification — Moves behavioral burst settling and presence timing from tg-cadence into Envoy via raw webhooks, survival-sampled viewport holds, a unified probabilistic focus engine, policy-gated early read receipts, a unified semantic classifier, and an offline pacing simulator.
- [`0006-envoy-owned-contact-settings-and-cadence-v1-2.md`](0006-envoy-owned-contact-settings-and-cadence-v1-2.md) — ADR 0006: Envoy-Owned Contact Settings, 3-Tier Access Mode, and Cadence Protocol `v1.2` — Moves all mutable per-chat settings, tags, identity links, typing patience, and pause latches from tg-cadence into Envoy, adopts Cadence Protocol v1.2 and Owner Control Protocol v1.1, and separates transport visibility fuses from Envoy 3-tier mode.
- [`0007-policy-overrides-admin-api-and-dashboard.md`](0007-policy-overrides-admin-api-and-dashboard.md) — ADR 0007: Sparse SQLite `policy_overrides`, Unified Per-Chat Mode, Admin REST API, and 3-Tier Dashboard GUI — Defines the sparse leaf-path SQLite policy_overrides overlay (CompositePolicyCatalogProvider), unified per-chat mode authority, raw_wake_at pending-wake re-clamping, Owner Control Protocol v1.3 selective /mcp overrides, authenticated Admin REST API, and React + TypeScript + Vite Dashboard GUI architecture.
- [`0008-pacing-workbench-and-three-tier-focus.md`](0008-pacing-workbench-and-three-tier-focus.md) — ADR 0008: 3-Tier Behavioral `focus.*` Inheritance, Session-Cleaned Pacing Auto-Fit, and 3-Tier Dashboard Pacing Workbench — Promotes the 7 relationship-dependent behavioral focus.* fields to 3-tier inheritance, adds privacy-safe /mcp/ro get_pacing_history ingestion with session-level daemon exclusion, introduces human-concept macro sliders and preview-only Auto-Fit behind /admin/api/pacing/**, and defines the 3-Tier Dashboard Pacing Workbench UI.
<!-- AGENT-RIG:DOCS:END -->
