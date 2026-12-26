---
description: Deployment-tool-agnostic guide for running Envoy in production, covering companion services, network topology, configuration reference, secret pairing, connector and owner control-plane wiring, storage, backups, and upgrades.
---

# Deployment Guide

Envoy ships as a single container image and does not assume any particular host, orchestrator, or provisioning pipeline;
Docker Compose, Ansible, Kubernetes, or Podman under systemd all work as long as the topology, configuration, secrets, and storage contracts below are honored.
The variable defaults in [`src/main/resources/application.yaml`](../src/main/resources/application.yaml) and [`.env.example`](../.env.example) target local development;
the production values in [§3](#3-production-configuration-reference) override them.

---

## 1. Container Image

Continuous integration ([`.github/workflows/publish-ghcr.yaml`](../.github/workflows/publish-ghcr.yaml)) runs `./mvnw -B test` alongside the `frontend-test` suite (`npm --prefix frontend ci && npm --prefix frontend test && npm --prefix frontend run build`) on pushes to `main` and publishes `linux/amd64` images to:
- `ghcr.io/impatient0/envoy:latest`
- `ghcr.io/impatient0/envoy:sha-<short>` (prefer pinning this tag so rollbacks are reproducible)

Live upstream LLM wire-contract checks run separately in [`.github/workflows/live-llm-contracts.yaml`](../.github/workflows/live-llm-contracts.yaml) ([ADR 0018](adr/0018-owner-control-protocol-v2-and-ops-hygiene.md)) so transient provider outages never block image builds.

Image runtime facts ([`Dockerfile`](../Dockerfile), [ADR 0002](adr/0002-java25-stack-and-system-topology.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md)):
- Runs as non-root UID/GID `10001:10001` with working directory `/app`, listening on port `8770`.
- Bundles `ffmpeg`, the embedded `/admin` Dashboard SPA (`ENVOY_ADMIN_UI_ENABLED=true` by default, gated behind `ENVOY_ADMIN_TOKEN` on `/admin/api/**`), and a pre-trained Java 25 Leyden AOT cache (`-XX:AOTCache=/app/envoy.aot`) used automatically by the entrypoint.
- Sets the heap via `ENVOY_JVM_HEAP` (default `-Xmx384m`) and accepts extra JVM flags via `JAVA_OPTS`;
  size the container memory limit well above the heap to leave room for off-heap memory and `ffmpeg` subprocesses.
- Declares a `HEALTHCHECK` against `GET /actuator/health`.

Minimal Docker Compose service definition (paths and network name are examples):

```yaml
services:
  envoy:
    image: ghcr.io/impatient0/envoy:sha-<short>
    container_name: envoy
    restart: unless-stopped
    env_file: ./envoy.env   # rendered from your secret store, mode 0600
    volumes:
      - /srv/envoy/data:/app/data
      - /srv/envoy/config:/app/config:ro
    networks: [agents]
networks:
  agents:
    external: true
```

---

## 2. Companion Services & Network Topology

| Service | Role | Required | Envoy → service | Service → Envoy |
| :--- | :--- | :--- | :--- | :--- |
| **Cadence connector** (reference implementation: `tg-cadence`) | Messenger transport, conversation mirror, micro-cadence, and capability tokens per [`docs/cadence-protocol.md`](cadence-protocol.md) | Yes | `TG_CADENCE_BASE_URL` (`/mcp`, `/mcp/ro`, `/mcp/dialog`, `/media/dialog`, `/media/sticker`) | `POST /webhooks/tg-cadence` (V2 HMAC) |
| **LLM provider** (default: OpenRouter) | Persona turns, STT, and vision summaries | Yes | HTTPS egress | — |
| **Owner control plane** (reference implementation: Hermes Agent) | Receives escalations, shadow drafts, and mission reports; dispatches missions and directives per [`docs/owner-control-protocol.md`](owner-control-protocol.md) | Strongly recommended | `HERMES_WEBHOOK_URL` (V2 HMAC) | `POST /mcp` (Bearer `ENVOY_MCP_TOKEN`) |
| **Honcho** (`v3.6.2`) | Long-term contact memory and recall | Recommended | `ENVOY_HONCHO_BASE_URL` | — |
| **Tavily** | `web_search` tool | No | HTTPS egress | — |

- **Private network, zero published ports:**
  Attach Envoy and its companions to one private container network and publish no host ports, because every inbound caller (connector and control plane) is a peer on that network.
  Envoy must be resolvable under the hostname used in the connector's webhook URL (for example `envoy`).
- **Fail-closed auth even on a private network:**
  Bearer tokens and V2 HMAC signatures stay mandatory on every seam to defend against lateral SSRF from browser-capable neighbours ([ADR 0002](adr/0002-java25-stack-and-system-topology.md#rejected-alternatives)).
- **Running without an owner control plane:**
  With `HERMES_WEBHOOK_URL` blank, Envoy logs a warning and drops outbound escalation, shadow-draft, and mission notifications, and with `ENVOY_MCP_TOKEN` blank its `/mcp` server answers `503`;
  autonomous replies still work, but nobody is told when Envoy pauses a dialog, so this mode suits only testing.

---

## 3. Production Configuration Reference

Every variable below maps to a `${...}` placeholder in [`src/main/resources/application.yaml`](../src/main/resources/application.yaml) (except `ENVOY_JVM_HEAP`, which is consumed directly by the [`Dockerfile`](../Dockerfile) entrypoint);
unlisted variables (`*_BASE_URL`, `ENVOY_MCP_ENDPOINT`, `ENVOY_ADMIN_SESSION_TTL`, `ENVOY_ADMIN_LIVE_STREAM_HEARTBEAT_INTERVAL`, `ENVOY_ADMIN_COMPOSING_HOLD_TTL`, `ENVOY_LLM_DEFAULT_PROVIDER`, `ENVOY_STYLE_CURATOR_*`, `ENVOY_SCHEDULER_ENABLED`, `ENVOY_MISSION_DEADLINE_SWEEP_ENABLED`, `ENVOY_OWNER_PROFILE_PATH`, `ENVOY_WEB_SEARCH_PROVIDER`, and CLI-only `ENVOY_EVAL_*`) normally keep their defaults.
Hostnames in the table are examples for a shared container network.

| Variable | Required | Production value / source | Secret |
| :--- | :--- | :--- | :--- |
| `TG_CADENCE_BASE_URL` | Yes | Connector base URL, e.g. `http://tg-cadence:8765`. | No |
| `TG_CADENCE_WEBHOOK_SECRET` | Yes | Same value as the connector's webhook signing secret (`tg-cadence` `WEBHOOK_SECRET`). | Yes |
| `TG_CADENCE_CONTROL_TOKEN` | Yes | Minted once by the connector ([§5](#5-cadence-connector-wiring)). | Yes |
| `TG_CADENCE_RO_TOKEN` | Yes | Minted once by the connector ([§5](#5-cadence-connector-wiring)). | Yes |
| `OPENROUTER_API_KEY` | Yes | OpenRouter key (a dedicated key allows separate spend limits). | Yes |
| `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `MOONSHOT_API_KEY`, `AITUNNEL_API_KEY` | No | Blank unless a policy uses an explicit `<provider>:<model>` override. | Yes |
| `ENVOY_TIMEZONE` | Yes | The owner's local zone (e.g. `Europe/Moscow` or `+03:00`), **never** the server's zone. | No |
| `HERMES_WEBHOOK_URL` | Recommended | Control-plane webhook route, e.g. `http://hermes:8644/webhooks/envoy`. | No |
| `HERMES_WEBHOOK_SECRET` | With webhook URL | Random value shared with the control-plane route ([§4](#4-secret-pairing--lifecycle)); startup fails if the URL is set without it. | Yes |
| `ENVOY_MCP_TOKEN` | Recommended | Random value registered as the Bearer token in the control plane's MCP client. | Yes |
| `ENVOY_ADMIN_TOKEN` | No (for Admin API/UI) | Random value strictly independent of `ENVOY_MCP_TOKEN`; blank fails closed (`503`) on `/admin/api/**`. | Yes |
| `ENVOY_ADMIN_UI_ENABLED` | No | `true` (default); set `false` to disable `/admin` UI routes (`404`) while keeping `/admin/api/**` active. | No |
| `ENVOY_ADMIN_COOKIE_SECURE` | No | `auto` (default; sets `Secure` on HTTPS or `X-Forwarded-Proto: https`), `true`, or `false`. | No |
| `ENVOY_HONCHO_ENABLED` | Recommended | `true` | No |
| `ENVOY_HONCHO_BASE_URL` | With Honcho | Honcho API URL, e.g. `http://honcho-api:8000`. | No |
| `ENVOY_HONCHO_API_KEY` | No | Blank when Honcho runs without internal auth. | Yes |
| `ENVOY_HONCHO_WORKSPACE_ID` | With Honcho | The control plane's Honcho workspace when it uses Honcho (Hermes reads it from `honcho.json`), otherwise a dedicated workspace. | No |
| `ENVOY_HONCHO_OWNER_PEER_ID` | With Honcho | The control plane's owner peer when it uses Honcho (Hermes: `peerName`), otherwise any stable owner ID. | No |
| `ENVOY_HONCHO_ENVOY_PEER_ID` | With Honcho | `envoy_proxy` (must differ from the owner peer and from the control plane's own AI peer). | No |
| `ENVOY_JVM_HEAP` | No | `-Xmx384m` (image default). | No |
| `DOCS_JAIL_DIR` | No | Blank, or a read-only mounted directory (e.g. `/app/docs`) when `client` / `colleague` document tools are wanted. | No |
| `ENVOY_WEB_SEARCH_ENABLED`, `TAVILY_API_KEY` | No | `false` and blank unless `web_search` is wanted. | Key only |

- **Why only OpenRouter is required:**
  Every model in the shipped [`config/policies.yaml`](../config/policies.yaml) is a bare slug (e.g. `anthropic/claude-sonnet-5.5`, `google/gemini-3-flash-preview`), which `LlmRouter` sends to the default `openrouter` provider;
  direct provider keys matter only for explicit `<provider>:<model>` overrides ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md#2-multi-provider-routing--prefix-cache-mechanics)).
- **Why the timezone must be the owner's:**
  `ENVOY_TIMEZONE` drives policy `availability_windows` (macro-pacing quiet hours) and the local timestamps rendered into prompts;
  servers commonly run in UTC, and inheriting that zone would shift quiet hours and every rendered time by the owner's UTC offset.
- **Why Envoy shares the control plane's Honcho workspace:**
  [ADR 0003 §4](adr/0003-memory-prompt-caching-and-honcho-isolation.md#4-honcho-3-peer-session-topology--scope-firewall) and [ADR 0022](adr/0022-honcho-observer-scoped-topology-and-shared-scope-recall.md) share one workspace and one owner peer so manual phone replies update the owner's canonical `(owner -> owner)` self-vault, contact messages update shared `(contact -> contact)` self-vaults without duplicate derivations, and owner-authorized shared Scopes (`work`, `personal_shareable`) resolve across both agents while private control-plane sessions remain isolated.
  The `envoy` / `owner` defaults suit isolated local development or a deployment whose control plane does not use Honcho.
  Read the live workspace and peer values from the control plane's configuration rather than assuming its seeded defaults.
- **Why enabling Honcho is safe by default:**
  Only contacts whose resolved tag profile sets `honcho_sync: true` and `mode != ignore` are ingested (including `observe_only` and `shadow_draft` contacts);
  `untagged` contacts set `mode: ignore` and `honcho_sync: false` by default, so enabling Honcho does not mirror the whole account.

---

## 4. Secret Pairing & Lifecycle

Each shared secret must hold the identical value on both sides of its seam;
generate each value once, keep it in your secret store, and render both sides from that single stored value so deployments stay idempotent and never re-mint credentials on every run.

| Envoy variable | Counterpart that must match | Created by | Rotation |
| :--- | :--- | :--- | :--- |
| `TG_CADENCE_WEBHOOK_SECRET` | Connector webhook signing secret (`tg-cadence` `WEBHOOK_SECRET`) | Random generation (e.g. `openssl rand -hex 32`) | Update the stored value and redeploy the connector and Envoy together. |
| `TG_CADENCE_CONTROL_TOKEN`, `TG_CADENCE_RO_TOKEN` | None (issued by the connector from its own `MCP_SECRET`) | Connector token minting ([§5](#5-cadence-connector-wiring)) | Mint new tokens, update the stored values, and redeploy Envoy. |
| `HERMES_WEBHOOK_SECRET` | Secret of the control plane's Envoy webhook route | Random generation | Update the stored value, redeploy Envoy, and update the control-plane route. |
| `ENVOY_MCP_TOKEN` | Bearer token of the control plane's Envoy MCP registration | Random generation | Update the stored value, redeploy Envoy, and re-register Envoy in the control plane. |
| `ENVOY_ADMIN_TOKEN` | None (entered by the operator at `/admin` login or passed as a Bearer token) | Random generation (independent of `ENVOY_MCP_TOKEN`) | Update the stored value and redeploy Envoy (invalidates all active `envoy_admin_session` cookies). |

---

## 5. Cadence Connector Wiring

Steps for the reference `tg-cadence` connector (other Cadence Protocol `v1.11` connectors expose equivalent settings):
1. **Inbound webhooks & optional static safety fuses:**
   Set `WEBHOOK_URL=http://envoy:8770/webhooks/tg-cadence` and `WEBHOOK_SECRET` equal to Envoy's `TG_CADENCE_WEBHOOK_SECRET`.
   Optionally set `DENYLISTED_CHAT_IDS` (non-ingested privacy blocklist), `ALLOWED_CHAT_IDS` (strict visibility whitelist), or `READ_ONLY_MODE=true` (global write kill switch) in the connector's environment.
2. **Service tokens:**
   Mint `TG_CADENCE_CONTROL_TOKEN` and `TG_CADENCE_RO_TOKEN` from the running connector so Envoy never holds its `MCP_SECRET`:
   `docker exec tg-cadence tg-cadence token mint --chats '*' --mode control` and `--mode ro`.
   Omit `--ttl-sec` so both are permanent service tokens and store them as secrets ([§4](#4-secret-pairing--lifecycle));
   Envoy mints its own short-lived single-chat `"ro"` or `"rw"` tokens at runtime via `mint_dialog_token`, so these two are the only connector tokens to provision.
3. **Contact opt-in:**
   Configure contact tags, optional `mode_override` (`ignore | observe_only | shadow_draft | autonomous`), and `external_peer_id` directly in Envoy via its `/mcp` `update_contact_settings` tool (discovering unconfigured dialogs via `list_contacts(include_unconfigured=true)`) or through the `/admin` Dashboard when `ENVOY_ADMIN_TOKEN` is configured.

---

## 6. Owner Control-Plane Wiring

Any control plane that implements the wire contract in [`docs/owner-control-protocol.md`](owner-control-protocol.md) can drive Envoy;
Hermes Agent is the tested reference implementation, wired as follows:
1. **Enable Hermes's webhook platform:**
   During M4.2 (Hermes `v0.23.4`), `hermes webhook subscribe` refused to register routes until `platforms.webhook.enabled: true` (with `extra.port: 8644`) was present in Hermes's `config.yaml` and the gateway was restarted, even though the `:8644` listener was already up.
   Hermes edits that file at runtime, so change it through the Hermes CLI or Dashboard rather than templating it from deployment tooling.
2. **Subscribe Envoy's route** with five recommended flags:
   - `--secret <HERMES_WEBHOOK_SECRET>` (pass the stored value explicitly so the route verifies with exactly the secret Envoy signs with, rather than a Hermes-generated or global secret).
   - `--signature generic` (matches Envoy's V2 HMAC headers).
   - `--deliver telegram --deliver-chat-id <owner_telegram_chat_id>` (omitting `--deliver-chat-id` on a fresh Hermes instance causes `HTTP 503` with `AuthorityRefusal: not_found` inside `webhook_delivery.py`).
   - `--mirror-to-session` (writes every delivered escalation, shadow draft, and mission report into the owner's main Hermes chat session so replying *"approve that draft"* or *"what happened?"* has full conversational context).
     Envoy's `media_thumbnail` base64 payload is not rendered as a photo by Hermes's generic webhook handler (tracked in [`docs/backlog.md`](backlog.md)).
   - `--prompt "<route prompt>"` (and `--skills` if an Envoy skill is installed):
     because each webhook event runs in an isolated session and `--mirror-to-session` appends the delivered alert as a `user`-role message that Hermes merges with the owner's next Telegram reply, give the route an explicit prompt defining the three actors (contact → owner, Envoy → separate DM proxy acting on the owner's behalf, driving agent → relay) and instructing every delivered alert to end with a clear closing delimiter (for example `--- [End of Envoy webhook] ---`) so the owner's follow-up reply is never mistaken for webhook content.
3. **Register Envoy's MCP server** only after Envoy's `/actuator/health` reports `UP`, because `hermes mcp add envoy --url http://envoy:8770/mcp --auth header` (authenticated with `ENVOY_MCP_TOKEN`) performs discovery on registration.
   Restart the Hermes gateway afterwards so live sessions load all 9 Envoy MCP tools.

Keep these steps out of every-deploy automation unless they check for an existing registration first:
they mutate the control plane's own runtime state, restart its gateway (interrupting live owner sessions), and must be ordered after Envoy is healthy.

---

## 7. Storage, Configuration Mount & Backups

| Container path | Mode | Contents & reload semantics |
| :--- | :--- | :--- |
| `/app/data` | Read-write, owned by `10001:10001` | `envoy.db` SQLite WAL operational state (including `chat_settings`, sparse `policy_overrides`, `config_overrides`, `chat_style_profiles`, `chat_pragmatics_profiles`, `style_library_profiles`, `sticker_visual_cache`, `llm_model_catalog_providers`, `llm_model_catalog_entries`, and `admin_contact_favorites`, plus `-wal` / `-shm` sidecars); Flyway applies schema migrations automatically on startup. |
| `/app/config` | Read-only is sufficient; files readable by `10001` | `policies.yaml` (hot-reloaded atomically on file mtime change or `/admin/api/policies/reload` and recomposed with `policy_overrides`, retaining the last valid catalog on parse errors) and optional `owner-profile.md` (checked by file `mtime` + size on read as the disk baseline under SQLite `config_overrides` `owner_profile` edits from `/admin`, propagating to new cold wakes naturally or immediately when active sessions are evicted per [ADR 0019](adr/0019-owner-profile-editor-and-provider-model-picker.md)). |

- **Seed `policies.yaml` when absent:**
  Mounting a host directory over `/app/config` hides the `policies.yaml` baked into the image, so copy a baseline (from [`config/policies.yaml`](../config/policies.yaml) or the image's `/app/config/policies.yaml`) only when the host file is missing, then leave it untouched so on-host edits, private `chat_overrides`, and `owner-profile.md` persist across deployments.
  After seeding, image updates no longer change the live `policies.yaml`;
  diff new upstream defaults against the host copy manually when upgrading.
  Skipping the `/app/config` mount keeps the image-baked policies, at the cost of rebuilding the image for every policy change.
- **Owner profile:**
  Create `owner-profile.md` from [`config/owner-profile.example.md`](../config/owner-profile.example.md) directly on the host as the read-only disk baseline (it holds personal data and stays out of git and images), or edit the live override in SQLite `config_overrides` via the `/admin` Dashboard's **Owner Profile** page ([ADR 0019](adr/0019-owner-profile-editor-and-provider-model-picker.md)).
- **Backups:**
  Snapshot `envoy.db` with SQLite's online backup (`sqlite3 envoy.db ".backup '<dest>'"`) because copying a live WAL database file-by-file can capture an inconsistent state, and back up the config directory as plain files.
  Restore `envoy.db` from the online-backup snapshot rather than from raw `-wal` / `-shm` copies.

---

## 8. Deployment Order & Upgrades

| Phase | When | Steps |
| :--- | :--- | :--- |
| **Prerequisites** | Once, before the first deployment | Generate the random secrets and mint the connector tokens ([§4](#4-secret-pairing--lifecycle), [§5](#5-cadence-connector-wiring)); read the control plane's Honcho workspace and owner peer; create `owner-profile.md` if wanted. |
| **Deploy** | Every rollout | Create the data and config directories with `10001:10001` ownership, seed `policies.yaml` when absent, render the `0600` environment file, start the container on the private network, and wait for `/actuator/health` `UP`. |
| **Control-plane wiring** | Once, after Envoy first reports healthy | Subscribe the webhook route and register the MCP server ([§6](#6-owner-control-plane-wiring)). |
| **Contact opt-in** | Ongoing | Configure tags, `mode_override`, and `external_peer_id` in Envoy via `/mcp` `update_contact_settings` ([§5](#5-cadence-connector-wiring)). |

- **Upgrades & rollbacks:**
  Flyway migrations are forward-only, so rolling back to an older image across a schema change requires restoring `envoy.db` from the pre-upgrade backup.

---

## 9. Local Dashboard Preview

To preview the embedded 3-Tier Behavioral Control Dashboard locally against a live Envoy backend without touching real data or connecting `tg-cadence` / Honcho, run:

```bash
npm --prefix frontend run preview:local
```

This invokes `scripts/preview-dashboard.sh`, which packages the Envoy JAR if needed (`--rebuild` forces a rebuild), starts a disposable local mock `tg-cadence` `/mcp/ro` stub (`127.0.0.1:8771`), boots Envoy on `127.0.0.1:8770` against `/tmp/envoy-ui-preview.db` seeded with sample contacts, policy and `owner_profile` overrides, cached provider model catalog entries, style library profiles, a quarantine warning, pending wakes/drafts/directives, media artifacts, and 24-hour telemetry (`ENVOY_ADMIN_TOKEN=preview-token` by default), and launches the Vite dev server at `http://127.0.0.1:5173/admin/`.
Pressing `Ctrl+C` stops Vite, Envoy, and the mock `/mcp/ro` stub cleanly.
