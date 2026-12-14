---
description: Promotes the 7 relationship-dependent behavioral focus.* fields to 3-tier inheritance, adds privacy-safe /mcp/ro get_pacing_history ingestion with session-level daemon exclusion, introduces human-concept macro sliders and preview-only Auto-Fit behind /admin/api/pacing/**, and defines the 3-Tier Dashboard Pacing Workbench UI.
---

# ADR 0008: 3-Tier Behavioral `focus.*` Inheritance, Session-Cleaned Pacing Auto-Fit, and 3-Tier Dashboard Pacing Workbench

## Status

Accepted (extends [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) and [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md); consumes Cadence Protocol `v1.4` `get_pacing_history` in [`docs/cadence-protocol.md`](../cadence-protocol.md); `ContactDetailPage` tab bar extended with `Live Monitor` in [ADR 0009](0009-live-contact-monitor-and-control-plane.md); `defaults.focus.read_beat_*` replaced by universal ingestion delay parameters and `v1.11` `get_pacing_history` media timing metadata in [ADR 0020](0020-universal-ingestion-delay-and-cadence-v1-11.md)).

## Context

With [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) (`FocusPacingEngine` and `OfflinePacingSimulator`), [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md) (3-Tier Dashboard + sparse SQLite `policy_overrides`), and Cadence Protocol `v1.4` (`get_pacing_history` on `tg-cadence` `/mcp/ro`) all landed, operators needed an interactive browser workbench to calibrate pacing curves against authentic human reply history across all three policy tiers without mounting `messages.db` in Envoy.
Grounding the workbench against live code surfaced three architectural needs:

1. **Relationship-dependent engagement & dwell:**
   `focus.*` lived exclusively under `defaults.focus`, forcing operators who wanted longer in-chat dwell or stickier focus for a close `friend` (or shorter dwell for a `client`) to mutate global defaults and shift every other chat's pacing.
2. **Daemon contamination in live history:**
   Once Envoy runs autonomously on a chat, `messages.db` mixes authentic `origin = 'human'` sessions with `origin = 'daemon'` sessions whose peer arrival cadence was causally shaped by Envoy's prior settings;
   replaying daemon-touched sessions into `OfflinePacingSimulator` biases simulated ECDFs (`F_sim`) against `F_hist`.
3. **Human-legible calibration without collinear overfitting:**
   Raw `focus.*` parameters (`half_life`, `high_focus_mean_hold`, `pickup_exponent`, `peer_message_boost`, `warm_*_delay`) are opaque to humans and exhibit flat collinear ridges during unconstrained 6D–8D optimization, while raw fields still need to remain transparent and directly editable in the `Policy` tab.

## Decision

### 1. 3-Tier Inheritance for the 7 Behavioral `focus.*` Fields

Envoy promotes the 7 relationship-dependent behavioral `focus.*` fields from `defaults`-only to optional sparse 3-tier overrides (`defaults` → `primary_profile` → `modifier` → `chat`), with zero Flyway migrations (`V6` `policy_overrides` already stores arbitrary canonical leaf paths) and full backward compatibility with existing `config/policies.yaml`:

- **Promoted 3-tier fields (registered on `PRIMARY_PROFILE`, `MODIFIER`, and `CHAT` in `PolicyOverrideSchema`):**
  `focus.half_life`, `focus.peer_message_boost`, `focus.pickup_exponent`, `focus.warm_min_delay`, `focus.warm_max_delay`, `focus.high_focus_mean_hold`, and `focus.low_focus_mean_hold`.
- **Retained Global-only (`defaults`) mechanical/account-wide fields:**
  `focus.ack_boost`, `focus.in_chat_reconcile_focus`, `focus.max_hold`, `focus.hold_shape`, `focus.low_focus_mean_offline`, `focus.high_focus_mean_offline`, `focus.min_offline`, `focus.max_offline`, `focus.early_read_headroom`, `focus.read_beat_min`, `focus.read_beat_max`, and `focus.read_beat_cps`.
  Offline teardown is account-wide on Telegram, reading speed is owner-wide, and safety caps remain global.
- **Resolution & runtime wiring:**
  `PolicyCatalog.PolicyPatch` gains an optional `FocusPatch` merged in priority order (`defaults.focus -> primary.focus -> modifiers.focus -> chat.focus`) into `ResolvedPolicy.focus()`.
  Cross-field bounds (`warm_min_delay <= warm_max_delay`, `low_focus_mean_hold <= high_focus_mean_hold`, `high_focus_mean_hold <= max_hold`, positive `half_life`, `peer_message_boost` in `[0, 1]`, `pickup_exponent > 0`) are validated on the merged catalog.
  `FocusPacingEngine` accepts `ResolvedPolicy` (or resolved `Focus`) on per-chat decay, boost, pickup, and hold methods while retaining backward-compatible overloads delegating to `defaults().focus()`;
  `ScheduledWakeService`, `DialogTurnRunner`, and `OfflinePacingSimulator` pass the chat's resolved `policy`.
- **Strangers default:**
  `primary_profiles.untagged` continues to own default stranger behavior (gated by `defaults.allow_untagged_active_mode`) rather than duplicating `pickup_curve` onto `defaults`.

### 2. Privacy-Safe `/mcp/ro` `get_pacing_history` Client & Session-Level Daemon Exclusion

- **`/mcp/ro` transport (`TG_CADENCE_RO_TOKEN`):**
  `TgCadenceReadOnlyOperations` and `TgCadenceReadOnlyClient` add `getPacingHistory(PacingHistoryQuery)` calling Cadence Protocol `v1.4` `/mcp/ro` `get_pacing_history` using `envoy.tg-cadence.ro-token` (`TG_CADENCE_RO_TOKEN`), never `TG_CADENCE_CONTROL_TOKEN`.
  Zero plaintext message bodies cross the wire or enter Envoy's admin API.
- **Metadata-only simulator support & non-autonomous calibration:**
  `MessagesDbTraceReader.TraceMessage` carries explicit `charLen` and `endsWithQuestion` alongside optional `text` (derived automatically when loaded from SQLite `messages.db`, populated directly from `get_pacing_history`).
  `OfflinePacingSimulator` runs identically on metadata-only traces (`endsWithQuestion` triggers `dwell = HIGH`; plaintext `CLOSING_TOKENS` matching runs only when `text != null`), and `SimulationConfig` adds `includeNonAutonomous` (default `false` for CLI backward compatibility; `true` in the Admin Pacing Workbench so contacts in `observe_only`, `shadow_draft`, or `ignore` can be calibrated prior to enabling autonomy).
- **Session-level `origin == "daemon"` exclusion:**
  Before extracting `F_hist` or running `F_sim` in the workbench, Envoy segments each chat's chronological messages into conversation sessions delimited by idle gaps `>= 1h` (matching [ADR 0005 §5](0005-focus-pacing-and-cross-repo-delay-boundary.md) `StyleProfile` stratification).
  Any session containing `>= 1` message with `origin == "daemon"` is excluded as a whole from **both** `F_hist` and `F_sim`:
  1. `F_hist` reply pairs are extracted strictly within each retained session (resetting `pendingPeerTurn = false` at every session boundary) so an unanswered peer turn before an excluded session can never pair with a subsequent owner-initiated turn.
  2. Removing whole `>= 1h`-bounded sessions introduces zero unnatural mid-conversation gaps (`focus` naturally decays to `~0.0` across `>= 1h` boundaries).
  3. The combined wall-clock span of excluded daemon sessions is subtracted from the `online_duty_cycle` denominator so displayed duty cycle remains unbiased.
  4. API responses surface `clean_human_sessions` and `excluded_daemon_sessions` counts so the UI can guide operators to widen the lookback window (`180d` / `All`) when recent sessions were predominantly daemon-handled.
- **Per-tier sampling & lookback:**
  Default lookback is `90d` (`since = now - 90d`) with selectable toolbar presets (`30d | 90d | 180d | All`).
  - **Contact (`chat:<chatId>`):**
    `chat_ids = [chatId]`, `max_messages_per_chat = 2000`.
  - **Primary Profile (`primary_profile:<name>`):**
    resolves `chat_id`s from `chat_settings` whose effective primary profile matches `<name>`, capped/sampled at `25` most recently active chats.
  - **Global Defaults (`defaults:global`):**
    prefers up to `25` configured non-`untagged` chats from `chat_settings` (simulating each under its own resolved `pickup_curve`);
    if fewer than `3` configured chats have clean history, falls back to connector-wide `get_pacing_history(chat_ids=null, max_chats=25)` using `friend`'s `pickup_curve` as the assumed baseline for untagged chats and surfaces an explicit fallback banner in the response.

### 3. Human-Concept Workbench Wrapper, Pooled Simulation, Auto-Fit, & Warning-Only Guardrails

- **Human-concept controls (`PacingMacroMapper`):**
  The `Policy` tab retains all raw canonical leaf fields, while the Pacing Workbench wraps the 7 promoted `focus.*` fields plus `pickup_curve.{min_delay, max_delay}` into three orthogonal human-legible controls:
  1. **Cold Pickup Range** (`pickup_curve.min_delay`, `pickup_curve.max_delay` — 1:1 on Profile and Contact tiers).
  2. **Chat Engagement / Stickiness** (`0–100%`, `50%` = stock defaults) — log-linearly maps onto `focus.half_life` (`40s..420s`, `50% -> 150s`), `focus.high_focus_mean_hold` (`15s..180s`, `50% -> 75s`), `focus.low_focus_mean_hold` (`4s..16s`, `50% -> 8s`), and `focus.peer_message_boost` (`0.06..0.25`, `50% -> 0.10`).
  3. **Warm-Up Eagerness** (`0–100%`, `50%` = stock defaults) — smoothly maps onto `focus.pickup_exponent` (`0.55..2.2`, `50% -> 1.0`), `focus.warm_min_delay` (`3s..0.5s`, `50% -> 1s`), and `focus.warm_max_delay` (`15s..2s`, `50% -> 4s`).
  - If a scope holds custom uncoupled raw `focus.*` overrides from the `Policy` tab, the workbench computes the nearest macro projection, flags it with a *"Custom raw mix"* badge, and never overwrites `focus.*` unless the user moves Engagement/Eagerness or explicitly runs Auto-Fit over them.
  - An expandable **Advanced / Raw Fields** drawer inside the workbench shows the live mapped raw leaf values and allows direct tweaking;
    the **Save Overrides** flow always previews the exact canonical leaf diff before committing via `PATCH /admin/api/policies/{scopeType}/{scopeKey}`.
- **Multi-seed ECDF pooling & single-seed trace:**
  Interactive simulation previews pool `K = 5` deterministic seeds (`seed..seed+4`) for smooth ECDF response and optionally return 1 single-seed `SimulationTrace` (`seed`) for timeline inspection;
  Auto-Fit pools `K = 8` deterministic seeds (`seed..seed+7`) to suppress Monte Carlo jitter.
- **Preview-only Auto-Fit objective & dimensionality:**
  `PacingAutoFitService` runs pure-Java deterministic Latin-hypercube / grid seeding followed by bounded Powell/coordinate refinement (`<= 80` evaluations in 2D, `<= 150` evaluations in 4D, hard `5s` wall-clock cap), minimizing:
  $$\text{loss} = \text{KS}(F_{\text{sim}}, F_{\text{hist}}) + 0.15 \cdot W_1^{\log_{10}}(F_{\text{sim}}, F_{\text{hist}}) + 0.01 \cdot \text{anchor}_{L2}$$ where $\text{KS}$ is the two-sample Kolmogorov–Smirnov distance, $W_1^{\log_{10}}$ is the integrated CDF area in $\log_{10}(\max(1, t))$ space to break flat KS plateaus across seconds/minutes/hours, and $\text{anchor}_{L2}$ gently regularizes toward baseline/inherited values.
  - **Global Defaults:**
    2D `(Engagement, Warm-Up Eagerness)`.
  - **Primary Profile:**
    4D `(Cold Min, Cold Max, Engagement, Warm-Up Eagerness)` anchored toward inherited Global `focus.*`.
  - **Contact:**
    2D `(Cold Min, Cold Max)` by default, with opt-in 4D (`fit_focus = true`, anchored toward inherited profile `focus.*`) for high-volume contacts.
    Auto-Fit is strictly **preview-only** and never writes to `policy_overrides`.
- **Two-level warning-only statistical sufficiency guardrails:**
  `PacingSufficiencyEvaluator` classifies every sample as `good`, `low_confidence` (*"Low confidence — fit quality may be low"*), or `insufficient` (*"Insufficient data — auto-fit not recommended"*), surfacing advisory warnings without hard-blocking Auto-Fit whenever `>= 1` clean human reply pair exists:
  - **Contact:**
    `insufficient` `< 15` reply pairs;
    `low_confidence` `15–39`;
    `good` `>= 40`.
  - **Primary Profile:**
    `insufficient` `< 2` chats or `< 30` pairs;
    `low_confidence` `2–3` chats or `30–79` pairs;
    `good` `>= 4` chats and `>= 80` pairs.
  - **Global Defaults:**
    `insufficient` `< 3` chats or `< 60` pairs;
    `low_confidence` `3–5` chats or `60–149` pairs;
    `good` `>= 6` chats and `>= 150` pairs.

### 4. Admin Pacing REST API (`/admin/api/pacing/**`) & 3-Tier Dashboard UI

- **Dedicated `AdminPacingController` (behind `EnvoyAdminAuthFilter` / `ENVOY_ADMIN_TOKEN`):**
  - `POST /admin/api/pacing/simulate` — runs pooled multi-seed simulation (plus optional single-seed `SimulationTrace`) over cached or freshly fetched `get_pacing_history` data with candidate unsaved overrides, returning sufficiency status, clean/excluded session counts, human vs. simulated quantiles, ECDF points, KS + log-W1 metrics, regime split (`in_chat` / `warm` / `cold` / `quiet_clamped`), online duty cycle, and optional trace.
  - `POST /admin/api/pacing/autofit` — runs preview-only Auto-Fit and returns proposed canonical leaf overrides, macro coordinates, convergence/evaluation stats, and before/after ECDF + metrics.
  - Bounded in-memory LRU cache (`5m` TTL, max `16` scope snapshots, never persisted to `envoy.db`, bypassed via `refresh_history: true`) keeps interactive slider drags purely in-memory (`~30–100ms`) without repeated `/mcp/ro` round-trips.
- **Consistent 3-tier `UnderlineTabs` navigation & zero-dependency SVG visualizations:**
  - Extract a shared `UnderlineTabs` (`role="tablist"`) primitive matching `ContactDetailPage`'s underline tab bar and apply it uniformly across:
    - **Global Defaults (`/defaults`):**
      `Policy` | `Pacing Workbench`
    - **Primary Profiles (`/profiles`):**
      Profile selector `SegmentedTabs` → `Policy` | `Pacing Workbench`
    - **Contact Detail (`/contacts/:chatId`):**
      `Policy & Identity` | `Prompt Inspector` | `Pacing Workbench` (extended with `Live Monitor` in [ADR 0009](0009-live-contact-monitor-and-control-plane.md))
  - Build bespoke, theme-token-aware React SVG visualizations (zero new npm charting dependencies, honoring all 4 APCA palettes × light/dark):
    1. Log-Scale Reply-Latency ECDF (Human vs. Simulated + pre-Auto-Fit ghost curve, `p50`/`p90` markers, hover crosshair, KS/log-W1 readout).
    2. Quantile & Regime Summary Strip (`p10/p25/p50/p75/p90`, online duty cycle, stacked regime bar).
    3. Single-Seed 3-Track Timeline Inspector (chat picker on Global/Profile, `>= 1h` auto-segmented session jump, quiet-hours shading, synced peer/human/simulated swimlane + continuous exponential `focus(t)` curve + `in_chat`/`online`/`LLM+typing` state strip).

## Rejected Alternatives

- **Keeping `focus.*` strictly Global-only:**
  Rejected because engagement and dwell vary meaningfully across peer relationships (for example, lingering in a best friend's chat vs. closing a client chat promptly), and `FocusPacingEngine` only has three callers that all already hold `ResolvedPolicy`.
- **Skipping whole calendar days with `>= 1` daemon message or adding a Flyway `V7` `autonomy_mode_log` table:**
  Whole-day skipping discards clean manual evening sessions on any day Envoy sent one morning reply, while an autonomy-toggle log cannot clean pre-migration history and misclassifies spontaneous manual `human_takeover` conversations while autonomy stays enabled;
  session-level `origin == "daemon"` exclusion (`>= 1h` idle boundaries) is ground-truth, retroactive, gap-free, and requires zero schema changes.
- **Exposing raw uncoupled 6D–8D `focus.*` sliders & optimization as the primary workbench UX:**
  Rejected because raw coefficients like `pickup_exponent` are unintuitive for operators and suffer flat collinear ridges (`half_life` vs. `high_focus_mean_hold`);
  wrapping them in orthogonal human concepts (`Cold Pickup Range`, `Chat Engagement`, `Warm-Up Eagerness`) solves both UX and identifiability while keeping raw fields accessible in the `Policy` tab and Advanced drawer.
- **Hard-blocking Auto-Fit below statistical sufficiency thresholds:**
  Rejected so operators on freshly onboarded instances can still preview fits while receiving clear two-level advisory warnings (`insufficient` vs. `low_confidence`).
- **Persisting `get_pacing_history` in `envoy.db` or adding third-party npm charting libraries:**
  Rejected to preserve [ADR 0002](0002-java25-stack-and-system-topology.md)'s zero-mirror-tables invariant (short-TTL in-memory cache suffices) and avoid React 19 peer-dependency churn and theme mismatches in `frontend/`.

## Consequences

Operators gain full 3-tier behavioral control over both cold pickup and in-chat focus/dwell, a privacy-safe and daemon-decontaminated calibration pipeline backed by `tg-cadence` `/mcp/ro` `get_pacing_history`, intuitive human-concept controls and Auto-Fit that write strictly standard canonical leaf overrides into `policy_overrides`, and a consistent 3-tier Dashboard Pacing Workbench with zero new database migrations or frontend charting dependencies.
