---
description: Defines Envoy's allowlisted SQLite config_overrides table for Dashboard Owner Profile editing with opt-in Block 1 cache-session eviction, plus the protocol-dispatched SQLite-cached LLM Model Catalog and search-as-you-type Dashboard Model Picker across all five model policy fields.
---

# ADR 0019: Dashboard Owner Profile Editor (`config_overrides`) and Provider-Backed Model Picker

## Status

Accepted (extends [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md) Block 1 loading and [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md) Admin REST API and Dashboard GUI).

## Context

Two high-friction operator workflows remained file-bound or error-prone in the embedded 3-Tier Behavioral Control Dashboard ([ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md)):

1. **Read-only startup-bound Owner Profile (`config/owner-profile.md`):**
   `PromptResourceLoader` reads `config/owner-profile.md` once at startup from `/app/config:ro` ([`docs/deployment.md`](../deployment.md)) into prompt-cache Block 1 ([ADR 0003 §1](0003-memory-prompt-caching-and-honcho-isolation.md)).
   Editing public owner identity or global communication/escalation boundaries required SSHing into the host and restarting the container.
   Moreover, planned Disclosed Assistant Mode ([`docs/roadmap.md`](../roadmap.md#disclosed-assistant-mode-non-covert-persona-support)) will likely add companion global identity or profile documents alongside `config/owner-profile.md`.
2. **Unassisted free-text model slugs across five policy fields:**
   Operators had to remember and type exact provider-routed model identifiers (`<id>` for `default-provider`, `<provider>:<id>` for non-default providers, or `envoy.llm.model-routes` aliases) across five distinct policy fields (`model`, `stt_model`, `vision_summary_model`, `semantic_classifier.model`, and `style_curator.model`), each with different sentinel rules (`"none"`, `"same"`, blank `""`) and modality expectations.

## Decision

### 1. Allowlisted SQLite `config_overrides` Table (`Flyway V13`) & Live Owner Profile Resolution

Envoy adds a keyed global configuration override table in Flyway migration `V13__config_overrides.sql`:

```sql
CREATE TABLE config_overrides (
    config_key  TEXT PRIMARY KEY,
    value_text  TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    updated_by  TEXT NOT NULL
);
```

- **Strict Java key allowlist (`ConfigOverrideKey`) & config-layer boundary:**
  Writes and reads are gated by an explicit Java enum `ConfigOverrideKey` (initially containing only `OWNER_PROFILE("owner_profile")`).
  `config_overrides` owns exclusively global non-policy text documents and future global non-secret identity/runtime scalars (such as companion assistant profile text when Disclosed Assistant Mode lands).
  It MUST NEVER store secrets or network topology (which stay strictly in environment variables / `src/main/resources/application.yaml`), canonical `config/policies.yaml` leaf paths (owned by `policy_overrides` per [ADR 0007 §1](0007-policy-overrides-admin-api-and-dashboard.md)), or structured multi-column entities such as `toolpacks` or `model-routes` (which require dedicated typed tables if ever moved to SQLite).
- **File-baseline coexistence preserving `/app/config:ro`:**
  `config/owner-profile.md` remains read-only on disk as the stock/host baseline.
  `OwnerProfileService` resolves the effective Block 1 Owner Profile dynamically:
  - When a `config_overrides` row exists for `owner_profile`, its `value_text` (trimmed; empty string `""` is valid and intentionally suppresses a disk baseline) is the effective profile (`source = "sqlite"`).
  - When no SQLite row exists, Envoy serves the disk file at `envoy.runner.owner-profile-path`, cached by file `mtime` + size so host edits or `/admin/api/policies/reload` take effect without restarting the container (`source = "file"` when non-blank, `"empty"` when absent or blank).
  - Deleting the SQLite row (`DELETE /admin/api/owner-profile`) restores the disk baseline cleanly, matching `policy_overrides` reset semantics.
- **Prompt Inspector provenance & `ReplayEvalCli` parity:**
  `PromptResourceLoader` delegates `ownerProfile()` (and provenance metadata) to a live supplier/provider backed by `OwnerProfileService` in Spring runtime while keeping deterministic static constructors for offline tests and CLI runs.
  `PromptAssembler` emits `static:owner_profile` with label `envoy.db · owner_profile (override)` when `source == "sqlite"` and `file · config/owner-profile.md` otherwise.
  Offline `ReplayEvalCli` reads the `owner_profile` row from `config_overrides` when `--envoy-db` is supplied (ignoring gracefully if the table is absent in older SQLite snapshots) so replay runs match live runtime behavior.

### 2. Opt-In Block 1 `CacheSession` Eviction & `/admin/api/owner-profile` Contract

`CacheSessionStore` adds `evictAll()` returning the number of evicted active sessions.
Saving or resetting the Owner Profile defaults to **natural cold-wake expiry** (`evict_active_sessions = false`) so iterative edits do not unnecessarily burn prompt-cache writes across every warm dialog;
operators who need an urgent rule change reflected immediately can explicitly opt in to evict active sessions on save or reset.

Guarded by `EnvoyAdminAuthFilter` (`ENVOY_ADMIN_TOKEN`), `AdminOwnerProfileController` exposes:

- **`GET /admin/api/owner-profile`** → `200 OK`:
  ```json
  {
    "effective_content": "...",
    "baseline_content": "...",
    "baseline_exists": true,
    "overridden": true,
    "source": "sqlite",
    "updated_at": "2026-12-14T00:00:00Z",
    "updated_by": "admin",
    "estimated_tokens": 184,
    "active_cache_sessions": 3
  }
  ```
  (`source` is `"sqlite"`, `"file"`, or `"empty"`; `updated_at` and `updated_by` are omitted or `null` when not overridden.)
- **`PUT /admin/api/owner-profile`** with body `{ "content": "...", "evict_active_sessions": false }` → persists the `owner_profile` row (`updated_by = "admin"`), optionally calls `cacheSessionStore.evictAll()` when `evict_active_sessions == true`, and returns the updated profile view plus `"evicted_sessions": <int>`.
- **`DELETE /admin/api/owner-profile?evict_active_sessions=false`** → deletes the `owner_profile` SQLite override row (idempotent), optionally evicts active sessions when `evict_active_sessions == true`, and returns the restored baseline view plus `"evicted_sessions": <int>`.
- `AdminUiController` registers `/admin/owner-profile` (and `/admin/style-library`, `/admin/style-library/{slug}` for consistent SPA deep-link reloads).

### 3. Protocol-Dispatched Provider Model Catalog (`Flyway V14`) & Dynamic Provider Reconciliation

Envoy adds normalized model-catalog caching tables in Flyway migration `V14__model_catalog_cache.sql` with **no `CHECK` constraints** on `provider_name` or `preset` so adding, renaming, or removing providers in `src/main/resources/application.yaml` never requires a schema migration:

```sql
CREATE TABLE llm_model_catalog_providers (
    provider_name  TEXT PRIMARY KEY,
    preset         TEXT NOT NULL,
    status         TEXT NOT NULL,
    model_count    INTEGER NOT NULL DEFAULT 0,
    fetched_at     TEXT,
    error_message  TEXT
);

CREATE TABLE llm_model_catalog_entries (
    provider_name              TEXT NOT NULL,
    model_id                   TEXT NOT NULL,
    display_name               TEXT,
    context_length             INTEGER,
    input_modalities_json      TEXT,
    output_modalities_json     TEXT,
    prompt_price_per_million   REAL,
    completion_price_per_million REAL,
    updated_at                 TEXT NOT NULL,
    PRIMARY KEY (provider_name, model_id)
);

CREATE INDEX idx_llm_model_catalog_provider ON llm_model_catalog_entries (provider_name);
```

- **Protocol-based fetching (3 wire adapters, zero hardcoded provider-name branching):**
  `ModelCatalogService` iterates dynamically over `LlmProperties.getProviders()` and dispatches strictly by `LlmPreset.Protocol`:
  1. `OPENAI_COMPLETIONS` (`openrouter`, `moonshot`, `aitunnel`, or any future OpenAI-compatible provider):
     calls `GET {baseUrl}/models` (passing `Authorization: Bearer <apiKey>` when configured; skipping providers with blank `api-key` except `LlmPreset.OPENROUTER`, whose `/models` catalog is public), parses `data[].id`, and opportunistically extracts `name`, `context_length`, `architecture.input_modalities` / `output_modalities`, and `pricing.prompt` / `pricing.completion` (converting USD-per-token strings into USD-per-1M tokens, ignoring sentinel values like `-1`).
  2. `GOOGLE_GEMINI`:
     requires non-blank `api-key`;
     calls `GET {baseUrl}/models?pageSize=1000` with `x-goog-api-key` (following `nextPageToken`, stripping legacy trailing `/openai` on `baseUrl`), retains only models whose `supportedGenerationMethods` includes `"generateContent"`, strips the leading `"models/"` prefix from `name`, and maps `displayName` and `inputTokenLimit`.
  3. `ANTHROPIC_MESSAGES`:
     requires non-blank `api-key`;
     calls `GET {baseUrl}/v1/models?limit=1000` (appending `/v1/models` cleanly against either `https://api.anthropic.com` or `.../v1`) with `x-api-key` and `anthropic-version` (following `has_more` / `last_id` via `after_id`), maps `id` and `display_name`, and sets known native modalities `["text", "image"]` (native Anthropic does not support audio input per `AnthropicMessagesLlmClient`).
- **Dynamic provider lifecycle & local `model-routes`:**
  Providers added to `envoy.llm.providers` automatically appear in catalog queries and lazy refreshes;
  providers removed from `envoy.llm.providers` are excluded from query responses immediately and pruned from SQLite on refresh.
  Configured `envoy.llm.model-routes` entries are merged dynamically as synthetic route aliases (`is_route_alias = true`, `policy_value = <routeKey>`, honoring explicit `supports-vision: false` metadata when set).
- **Cross-provider non-pricing metadata enrichment:**
  Before applying `model-routes` and capability filtering, `ModelCatalogService` enriches cached entries missing any non-pricing metadata (`display_name`, `context_length`, `input_modalities`, `output_modalities`) from other providers' cached entries—matching exact `model_id` first, then strict `<vendor>/<leaf> <-> <leaf>` suffix match—requiring unanimous agreement across matching peer providers.
  Existing partial metadata supplied by a provider is never overwritten, and pricing (`prompt_price_per_million`, `completion_price_per_million`) remains strictly provider-specific and is never cross-referenced.
- **Exact `LlmRouter` `policy_value` formatting:**
  Server computes each entry's insertable `policy_value` using `LlmRouter`'s exact resolution rule:
  bare `model_id` when `provider.equals(defaultProvider)`, `<provider>:<model_id>` for non-default providers, and exact route key for `model-routes`.
- **Lazy TTL refresh & fault isolation (zero startup traffic):**
  Controlled via `envoy.llm.model-catalog.*` in `src/main/resources/application.yaml` (`refresh-ttl: 24h`, `fetch-timeout: 10s`, `max-pages: 10`), Envoy performs **zero** outbound model-catalog fetches on startup (preserving fast boot, headless `ENVOY_ADMIN_UI_ENABLED=false` silence, and offline `./mvnw test` determinism).
  When `GET /admin/api/models` sees an eligible provider with no cached row or `fetched_at` older than `refresh-ttl`, it launches a coalesced single-flight virtual-thread refresh (serving any existing cached entries immediately and setting `refreshing: true`; on a completely empty cold cache it waits up to a short bounded window such as `2s` before returning so first-time opens populate promptly without hanging).
  Per-provider failures are isolated into `llm_model_catalog_providers.status = "error"` and `error_message` while retaining the last known good rows for that provider.

### 4. `/admin/api/models` REST Contract & Soft Capability Filtering

Guarded by `EnvoyAdminAuthFilter`, `AdminModelsController` exposes:

- **`GET /admin/api/models?q=&capability=&provider=&limit=`** (`capability` optional in `vision | audio | text`; `limit` default `50`, max `200`) → `200 OK`:
  ```json
  {
    "default_provider": "openrouter",
    "refreshing": false,
    "providers": [
      {
        "provider": "openrouter",
        "preset": "openrouter",
        "configured": true,
        "status": "ok",
        "model_count": 312,
        "fetched_at": "2026-12-14T00:00:00Z",
        "error": null
      }
    ],
    "models": [
      {
        "policy_value": "google/gemini-3-flash-preview",
        "provider": "openrouter",
        "model_id": "google/gemini-3-flash-preview",
        "display_name": "Google: Gemini 3 Flash Preview",
        "is_route_alias": false,
        "context_length": 1048576,
        "input_modalities": ["text", "image", "audio"],
        "output_modalities": ["text"],
        "prompt_price_per_million": 0.15,
        "completion_price_per_million": 0.60,
        "capability_match": "supported"
      }
    ]
  }
  ```
  - `capability_match` is `"supported"` (confirmed by provider or cross-referenced metadata), `"unknown"` (no modality metadata available), or `"unsupported"` (explicitly lacks requested modality).
  - When `capability` is passed (`vision`, `audio`, or `text`), `ModelCatalogService` returns only `"supported"` entries by default (excluding both `"unsupported"` and unverified `"unknown"` models so metadata-sparse gateways never leak non-audio models into `stt_model`).
  - Omitting `capability` returns the full catalog unfiltered (used by the dropdown's *"Show all models"* toggle and general text model fields).
- **`POST /admin/api/models/refresh`** (optional JSON body `{ "provider": "<name>" }`) → executes a coalesced refresh across all eligible providers (or the single named provider) and returns `{ "providers": [...] }`.

### 5. Dashboard UX Decisions (`OP2` & `MP2`)

- **Owner Profile page (`OP2`):**
  Placed under the **`Global`** sidebar section as **`Owner Profile`** (`/owner-profile`) alongside `Defaults`, providing a full-width Markdown editor with live token count (`TokenEstimator`-compatible approximation), override vs. file-baseline provenance badge, baseline preview / Reset-to-file-baseline action, and an explicit *"Also evict N active cache sessions now"* toggle defaulting to `false` on save/reset.
  This page is intentionally positioned under `Global` so future Disclosed Assistant Mode identity settings can live in the same navigation area without refactoring routes.
- **Reusable `ModelCombobox` across all 5 model fields (`MP2`):**
  Wired into `PolicyFieldEditor.tsx` for `model`, `stt_model`, `vision_summary_model`, `semantic_classifier.model`, and `style_curator.model`.
  Supports keyboard-accessible search-as-you-type filtering, unrestricted free-text entry (never blocking uncataloged slugs), pinned per-field sentinel quick-picks (`"none"` on `model`; `"same"` on `vision_summary_model`; `""` [disabled] on `semantic_classifier.model`; `""` [disabled] & `"same"` on `style_curator.model`; none on `stt_model`), `supported`-only capability filtering (`audio` on `stt_model`, `vision` on `vision_summary_model`) with a 1-click *"Show all"* toggle, Option A uniform `20px` all-pills option cards (`route`, `provider`, `vision`/`audio`, context window, `$in / $out` pricing on a dedicated bottom pill rail with display name on a quiet subtitle line), query-only result count display (hiding the 50-item cutoff on empty search), 1s polling while a lazy background refresh is in flight (`refreshing: true`), and an inline catalog Refresh button with per-provider status tooltips.

## Rejected Alternatives

- **Single-row `owner_profile_override(id = 1)` table:**
  Rejected in favor of allowlisted keyed `config_overrides(config_key, value_text, updated_at, updated_by)` because it carries zero additional schema complexity while avoiding another single-row migration when Disclosed Assistant Mode adds companion global identity/profile settings.
- **Writing Dashboard Owner Profile edits directly to `config/owner-profile.md` on disk or storing them in `policy_overrides`:**
  Rejected because `/app/config` is mounted read-only (`/app/config:ro`) in production deployments ([`docs/deployment.md`](../deployment.md)) and `policy_overrides` strictly owns canonical `config/policies.yaml` leaf paths exported via `GET /admin/api/policies/export` ([ADR 0007 §1](0007-policy-overrides-admin-api-and-dashboard.md)).
- **Unconditionally evicting all active `CacheSession`s on every Owner Profile save:**
  Rejected as the default because iterative prose edits would trigger unnecessary full Block 1–3 cache rewrites across all warm chats;
  exposing an opt-in `evict_active_sessions` toggle gives operators immediate propagation when an urgent boundary changes while keeping default saves cache-friendly.
- **Hardcoding only `openrouter`, `google`, and `anthropic` fetchers or storing opaque per-provider JSON blobs:**
  Rejected in favor of protocol-dispatched fetchers (`LlmPreset.Protocol`) and normalized `V14` tables without `CHECK` constraints so all configured providers (including `moonshot`, `aitunnel`, and future providers) work automatically from `application.yaml` with SQL-indexed queries and clean per-provider status tracking.
- **Unconditional network fetch on container startup:**
  Rejected to preserve fast Java 25 startup, avoid unsolicited outbound HTTPS requests on headless (`ENVOY_ADMIN_UI_ENABLED=false`) nodes, and keep offline test suites deterministic without special-case network stubs.
- **Keeping unverified `unknown`-modality models visible under capability filters without cross-provider enrichment:**
  Rejected after live preview testing showed bare OpenAI-compatible gateways (such as AI Tunnel) leaking non-audio models like Claude Haiku into `stt_model` while OpenRouter hid them;
  cross-referencing non-pricing metadata across providers (exact `model_id` then strict `<vendor>/<leaf> <-> <leaf>`) paired with `supported`-only default capability filtering and the 1-click *"Show all"* escape hatch keeps valid Google/AI Tunnel multimodal models visible while filtering out incompatible or unverified entries cleanly.

## Consequences

- Operators can edit Block 1 Owner Profile guidelines from the Dashboard without container restarts or writable `/app/config` mounts, with transparent cache-invalidation control and `ReplayEvalCli` parity.
- Operators gain search-as-you-type discovery across all configured LLM providers and `model-routes` on all five model policy fields with automatic `<provider>:` prefixing, sentinel quick-picks, and zero provider lock-in when adding or removing providers in `src/main/resources/application.yaml`.
