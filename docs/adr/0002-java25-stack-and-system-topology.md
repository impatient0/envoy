---
description: Selects Java 25 LTS and Spring Boot with Virtual Threads, defines thin wire boundaries around LLMs, MCP, and Honcho, and establishes the bidirectional topology between tg-cadence, Envoy, Honcho, and Hermes.
---

# ADR 0002: Java 25 Runtime Stack, System Topology, and Thin-Adapter Boundaries

## Status

Accepted (inbound webhook event taxonomy, `"control"` token mode, scoped `mint_dialog_token(chat_id, mode, ttl_sec)`, and `/admin/api/**` + embedded Dashboard SPA refined in [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md), and [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md)).

## Context

Envoy sits between two existing systems on a shared private container network:
1. **`tg-cadence`** — a single-process Python MTProto daemon that mirrors 1-to-1 Telegram DMs into SQLite, enforces deterministic write and OTP/system denylist firewalls, paces humanized outbound actions, exposes `/mcp`, `/mcp/ro`, `chat_id`-free `/mcp/dialog`, and authenticated `/media/...` HTTP routes, and emits dual-signed `incoming_burst` webhooks.
2. **Hermes Agent + Self-Hosted Honcho** — the owner's primary AI assistant, Telegram Control Bot, cron scheduler, and shared peer-memory/reasoning infrastructure.

Running per-dialog DM personas directly as native Hermes subagents is a poor fit:
general-purpose assistant harnesses carry heavy system prompts and agentic tool loops that fight casual Telegram voice, bust cross-turn prefix caches, and rely on static MCP configurations rather than per-dialog ephemeral capability tokens.
Conversely, Envoy itself has zero dependency on Python-only `telethon` internals;
its core complexity is concurrent per-chat state machines, turn superseding/cancellation, persistent macro-availability timers, multi-tag and media policy evaluation, and asynchronous multi-contact missions driven by Hermes.

## Decision

### 1. Java 25 LTS + Spring Boot Single-JVM Runtime

Envoy is built as a single-process **Java 25 LTS** service managed with Maven Wrapper (`./mvnw`) and **Spring Boot**:
- **Virtual Threads without carrier pinning (JEP 491):**
  Enable `spring.threads.virtual.enabled=true` and run each active `chat_id` worker, scheduled pickup wake, Honcho sync batch, `ffmpeg` subprocess, and document parser on virtual threads without worrying about `synchronized` monitor pinning inside JDBC drivers, HTTP libraries, or PDF/DOCX parsers.
- **Compact Object Headers (JEP 519) & Bounded Heap:**
  Run production containers with `-XX:+UseCompactObjectHeaders` and a tight heap ceiling (e.g., `-Xmx384m` on an 8 GB / 4 vCPU NVMe VPS) to minimize footprint across JSON DTOs, cached session prefixes, and Spring metadata.
- **Ahead-of-Time Cache (`-XX:AOTCache`):**
  Build multi-stage container images (`Dockerfile` using Eclipse Temurin 25 JDK -> `-Djarmode=tools extract` -> Eclipse Temurin 25 JRE Noble + `ffmpeg` + non-root `envoy` UID `10001`) with a training pass (`-XX:AOTCacheOutput=/app/envoy.aot` under the isolated `aot-train` profile + `-Dspring.context.exit=onRefresh`) and launch with `-XX:AOTCache=/app/envoy.aot` for fast startup during rolling deploys on any host.
- **Operational SQLite State (`data/envoy.db`) — Zero Duplicate Message Mirror:**
  Envoy maintains a lightweight local SQLite database (`WAL` mode, migrated via Flyway and queried via Jdbi 3) exclusively for **Envoy-owned operational state**:
  Honcho ingestion watermarks, cached voice transcripts and image summaries, surfaced `aborted_draft.job_id` deduplication, persistent `scheduled_wakes`, `shadow_drafts`, active Hermes `missions` / `directives`, and per-turn cache/cost telemetry.
  `tg-cadence` remains the single source of truth for mirrored Telegram conversation history.
- **Offline Sandbox Compatibility (`agent-rig`):**
  Configure `./mvnw` so isolated git worktrees (`.worktrees/<slug>`) can resolve dependencies from a pre-warmed workspace-local Maven repository (`.m2/repository`, gitignored) during offline verification runs.

### 2. Strict "Spring Boot Skeleton, Thin Wire Adapters" Rule (Java Caveats)

To prevent framework magic from corrupting prompt caches, stripping router fields, or fighting dynamic capability tokens, Envoy enforces four hard architectural boundaries on JVM libraries:
1. **No Spring AI `ChatClient` / `ChatMemory` / `Advisor` pipeline on the DM turn loop:**
   High-level LLM advisors re-serialize message arrays, reorder or merge content blocks, drop custom router extensions (`session_id`, `prompt_cache_key`, `provider`, `reasoning_effort`, `usage.cost_rub`), and silently invalidate prefix-cache hashes.
   Envoy uses Spring Boot strictly for DI, typed `@ConfigurationProperties` YAML loading, HTTP routing, persistence, scheduling, observability, and Envoy's MCP server, while driving LLM completions through three explicit JDK 25 `HttpClient` + Jackson 3 wire adapters (`OpenAiCompletionsLlmClient` across `openrouter` [default], `moonshot`, and `aitunnel`; `AnthropicMessagesLlmClient` for native `/v1/messages`; and `GoogleGeminiLlmClient` for native `/v1beta/models/{model}:generateContent`), keeping provider routing logistics in `src/main/resources/application.yaml` rather than `config/policies.yaml` ([ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md)).
2. **Programmatic per-token MCP client connections for `/mcp/dialog`:**
   Declarative `spring.ai.mcp.client` YAML beans assume static startup connections and tokens.
   For per-dialog isolation, Envoy instantiates `io.modelcontextprotocol.sdk:mcp` `HttpClientStreamableHttpTransport` programmatically with `Authorization: Bearer <dialog_mcp_token>` scoped to that single `chat_id`, paired with one static `/mcp` (`admin`) client reserved strictly for `mint_dialog_token` and one static `/mcp/ro` client for passive Honcho sync, mission eligibility checks, and cold-start `StyleProfile` lookup (both static clients automatically reset and re-initialize stale/terminated Streamable HTTP sessions and retry idempotent calls once).
3. **Explicit typed Honcho REST adapter (`v3.6.2`):**
   Plastic Labs publishes official first-party SDKs only for Python and TypeScript (generated from Honcho's FastAPI OpenAPI schema).
   Rather than pulling brittle unmaintained wrappers, Envoy owns a compact, strongly typed Java `HttpClient` + Jackson 3 adapter (`HttpHonchoClient`) covering the exact Honcho `/v3` endpoints Envoy uses (`workspaces`, `peers`, `sessions`, `scopes`, `sessions/{id}/messages`, `peers/{id}/card`, `peers/{id}/representation`, `peers/{id}/context`, and dialectic `peers/{id}/chat`), pinning cleartext `http://` calls to `HTTP_1_1` (avoiding `h2c` `Upgrade` headers that cause Python Uvicorn/`h11` to drop `POST` bodies) with split timeouts (`connect: 3s`, `request: 10s`, dialectic `chat: 45s`).
4. **Zero `MCP_SECRET` knowledge inside Envoy:**
   Envoy never shares `tg-cadence`'s `MCP_SECRET`.
   Whenever Envoy wakes a chat from an incoming webhook within TTL, it uses the payload's `dialog_mcp_token`.
   Whenever Envoy initiates a proactive Hermes mission or resumes a chat after a long macro-availability delay ([ADR 0004](0004-policy-engine-media-pacing-and-missions.md)) where the webhook token expired, Envoy's orchestrator requests a fresh single-chat token from `tg-cadence` via `mint_dialog_token(chat_id, ttl_sec)` on `/mcp` and hands only that single-chat `/mcp/dialog` token to the isolated dialog runner.

### 3. End-to-End System Topology & Bidirectional Control Plane

```text
Telegram MTProto <──> tg-cadence (:8765 /mcp, /mcp/ro, /mcp/dialog, /media/*)
                         │   ▲
         incoming_burst  │   │ /mcp/dialog + /media/dialog/* (ephemeral per-chat token)
         (V2 HMAC POST)  ▼   │ /mcp (mint_dialog_token) & /mcp/ro (passive Honcho sync)
                       Envoy (:8770 /webhooks/tg-cadence, /mcp) <──> Honcho (shared workspace, Scopes)
                         │   ▲
         escalations,    │   │ /mcp (dispatch_outreach, set_chat_directive,
         shadow drafts,  │   │       approve_draft, get_mission_status, ...)
         mission reports ▼   │
                       Hermes (:8644 /webhooks/envoy) <──> Owner Telegram Bot
```

- **Canonical Cadence & Owner Control Protocol ownership (`v1`):**
  Envoy is the canonical authority for both the messenger-transport wire specification in [`docs/cadence-protocol.md`](../cadence-protocol.md) (covering `/mcp`, `/mcp/ro`, `chat_id`-free `/mcp/dialog`, `/media/dialog/{msg_id}`, and V2-signed `incoming_burst` webhooks; `tg-cadence` serves as the `v1` reference connector and vendors a synced copy) and the owner control-plane wire specification in [`docs/owner-control-protocol.md`](../owner-control-protocol.md) (covering V2-signed outbound owner webhooks and Envoy's inbound `/mcp` server; Hermes Agent serves as the `v1` reference consumer).
- **Inbound `tg-cadence` Webhook (`POST /webhooks/tg-cadence`):**
  Verifies `X-Webhook-Timestamp` (replay window) and `X-Webhook-Signature-V2` (`HMAC-SHA256` over `<timestamp>.<raw_body>`) in constant time, returns `202 Accepted` immediately within `tg-cadence`'s 10-second delivery timeout, and dispatches to a keyed per-`chat_id` virtual-thread mailbox that cancels any superseded in-flight LLM call before starting the new turn.
- **Inbound Hermes Control Surface (`POST /mcp` on Envoy):**
  Authenticated Streamable HTTP MCP server mounted for Hermes on the shared private network using a dedicated Bearer secret (`ENVOY_MCP_TOKEN`), allowing Hermes to dispatch multi-contact outreach missions, set or clear standing per-chat directives, approve or discard shadow drafts, and inspect active sessions and token-cost metrics.
- **Outbound Hermes Event Channel (`POST http://hermes:8644/webhooks/envoy`):**
  Signs escalation alerts, shadow-draft notifications, and completed multi-contact mission summaries using Hermes Generic V2 HMAC headers (`X-Webhook-Timestamp` + `X-Webhook-Signature-V2`) so the owner interacts exclusively through the existing Hermes Telegram Bot.

## Rejected Alternatives

- **Native Hermes subagents for per-chat DM execution:**
  Rejected due to heavy general-purpose system prompts, poor casual voice fidelity, lack of per-request ephemeral `/mcp/dialog` token binding, and prefix-cache churn.
- **Python runtime for Envoy:**
  Considered seriously for official `honcho-ai` SDK parity and single-language alignment with `tg-cadence`;
  rejected in favor of Java 25 LTS because Envoy's primary complexity is concurrent multi-actor orchestration, typed policy/mission state machines, and maintainer velocity in Java.
- **Spring AI `ChatClient` / `ChatMemory` high-level abstractions:**
  Rejected for the DM turn loop because implicit prompt mutation risks silent prefix-cache misses and drops AI Tunnel / Kimi vendor parameters.
- **Sharing `MCP_SECRET` with Envoy to mint `/mcp/dialog` tokens locally:**
  Rejected in favor of `mint_dialog_token(chat_id, ttl_sec)` on `tg-cadence` `/mcp` so cryptographic signing authority stays strictly inside `tg-cadence`.
- **Unauthenticated internal-network mode for Envoy `/mcp`, webhooks, or `tg-cadence` `/mcp` & `/mcp/ro`:**
  Rejected to maintain defense-in-depth against lateral SSRF once browser-capable roles or agents are introduced on the host or adjacent networks;
  fail-closed Bearer tokens and V2 HMAC signatures remain mandatory across all inter-service seams, with secret provisioning automated by the deployment's own tooling.

## Consequences

Envoy gains non-pinning virtual-thread concurrency, fast AOT startup, compile-time domain safety, and native bidirectional MCP/webhook integration with both `tg-cadence` and Hermes, at the cost of maintaining a thin ~340-line typed Java Honcho REST client and explicit LLM wire DTOs.
