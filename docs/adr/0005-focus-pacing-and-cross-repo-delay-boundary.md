---
description: Moves behavioral burst settling and presence timing from tg-cadence into Envoy via raw webhooks, survival-sampled viewport holds, a unified probabilistic focus engine, policy-gated early read receipts, a unified semantic classifier, and an offline pacing simulator.
---

# ADR 0005: Unified Probabilistic Focus Engine, Cross-Repo Delay Boundary, and Semantic Pacing Classification

## Status

Accepted (supersedes the split `tg-cadence` debounce + Envoy binary `active_window` / `BurstPressureTracker` pacing sections of [ADR 0004](0004-policy-engine-media-pacing-and-missions.md); tokenless `peer_message` webhooks, Envoy-owned `typing_patience` / pause latches, `cancel_outbound_jobs`, and simulator `--envoy-db` decoupling refined in [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md); 3-tier behavioral `focus.*` inheritance and session-cleaned `/mcp/ro` `get_pacing_history` calibration extended in [ADR 0008](0008-pacing-workbench-and-three-tier-focus.md); mechanical `StyleProfile.sample_turns` wire contract superseded by Cadence Protocol `v1.7` `candidates` + `metrics` in [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md); `early_read_before_llm` and `focus.read_beat_*` superseded by universal ingestion delay and Cadence Protocol `v1.11` in [ADR 0020](0020-universal-ingestion-delay-and-cadence-v1-11.md)).

## Context

Live M4.2 verification exposed structural UX and architectural flaws from splitting behavioral timing across two repositories:
1. **Stacked two-layer jitter:**
   `tg-cadence` buffered incoming peer messages for `8–15s` (up to `45s` on typing), then Envoy added pickup delay, LLM inference (`3–8s`), and `tg-cadence` added `1.5–4.0s` noticing delay plus `1.5–15.0s` reading pause (even `1.5–3.0s` when `unread_chars == 0`), making active conversations feel perpetually cold-started and emergency turns sluggish.
2. **Abrupt binary presence & no read/LLM overlap:**
   `tg-cadence` closed `in_chat` immediately after every outbound job and ran a hardcoded `15–40s` offline teardown, while Envoy used a binary `active_window` cutoff (`0s` vs. full cold-start delay) and separate `BurstPressureTracker`.
   Incoming replies during active chat sat unread (`✓`) across debounce + LLM inference instead of getting instant live-viewport `✓✓`, and LLM inference never overlapped human reading time.
3. **Standalone `tg-cadence` is a non-goal:**
   Envoy is the sole real consumer of `tg-cadence`'s webhook and presence surfaces, so maintaining dual debounced/raw webhook modes or dual implicit/explicit presence models adds dead complexity.
4. **Persona contamination risk & `StyleProfile` sampling skew:**
   Exposing raw `patience` or dwell knobs to the main chat LLM risks degrading conversational voice and producing flat defaults on chat-tuned models (such as Kimi), while index-spaced `StyleProfile` `sample_turns` in `tg-cadence` could collapse onto repetitive short acknowledgements or a single recent thread.

## Decision

### 1. Clean Cross-Repo Delay & Presence Boundary ([`docs/cadence-protocol.md`](../cadence-protocol.md))

Behavioral timing moves completely into Envoy while `tg-cadence` stays thin MTProto transport, deterministic safety firewall, and low-level motor executor:
- **Webhook-first raw inbound stream (replacing `incoming_burst`):**
  `tg-cadence` removes sliding-window debounce and emits three immediate V2-signed events to `POST /webhooks/tg-cadence`:
  1. `peer_message` (new peer message or gated on-screen edit; omits `style_profile` so Envoy fetches it once per cold-start session via `/mcp/ro` `get_style_profile(chat_id, max_samples=...)`).
  2. `peer_typing` (edge-triggered/throttled `typing: true|false`, `expires_in_sec`).
  3. `human_takeover` (per-chat coalesced push on manual owner send/read so Envoy immediately zeroes `focus` and cancels pending burst-settling or wake timers).
- **Envoy-owned typing-aware burst settling & pre-commit preemption:**
  Envoy buffers incoming `peer_message` events per `chat_id`, collapses edits to messages still in the unsettled buffer in-place (`edited: false`), adds a hot-reloadable `defaults.burst_settle.media_grace` (default `2500ms`, overridable via SQLite `policy_overrides` under [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md)) when the latest message is caption-prone media (`photo`, `video`, or `document`), and extends the short settle timer when `peer_typing` is active (bounded by hot-reloadable YAML limits in `config/policies.yaml`).
  When a non-dropped raw `peer_message` arrives while an in-flight turn has not yet entered terminal write execution, Envoy cancels that pre-commit turn immediately (never cancelling on `peer_typing` or committed writes / Soft-Stall drains) and enforces a pre-commit freshness check before `send_message` / `send_reaction` so newly buffered bubbles fold cleanly into one unified turn without leaving the viewport.
- **Survival-sampled viewport holds (no distributed leases) & `leave_chat`:**
  Instead of Envoy running distributed heartbeat leases against asynchronous typing jobs, Envoy's `send_message`, `send_reaction`, and `mark_as_read` calls pass runner-injected `hold_in_chat_sec` and `offline_delay_sec` parameters (never exposed to the LLM).
  `tg-cadence` starts `hold_in_chat_sec` at the exact instant the job finishes (keeping `in_chat` open with reactive `0.1–0.3s` live-viewport `✓✓`), pauses/extends while `is_typing(chat_id)` is true, preempts immediately on `human_takeover`, `pause_autonomy`, or another chat needing global viewport focus (`len(open_chats) <= 1`), and enforces a hard safety ceiling (`<= 300s`) so an Envoy crash never strands the account online.
  One tiny runner-internal `/mcp/dialog` tool `leave_chat(after_sec, offline_delay_sec)` (added to `ToolpackShaper.FORBIDDEN_LLM_TOOLS`) lets Envoy trim an active `mark_as_read` headroom hold immediately when `early_read_before_llm` finishes in `noop`.
- **Motor-only `tg-cadence` execution:**
  `tg-cadence` removes `NOTICING_DELAY` (`1.5–4.0s`) and gates `compute_reading_pause(unread_chars)` strictly on `unread_chars > 0` at `send_message` entry (skipping reading pause when `early_read_before_llm` or an already-open viewport already sent `✓✓`, while preserving realistic reading time on cold-start `in_chat_only` turns).

### 2. Unified Probabilistic `focus` (`[0.0, 1.0]`) Attention Engine

Envoy replaces binary `pickup_curve.active_window`, separate warm-return delays, and `BurstPressureTracker` with a continuous per-chat `focus` state variable in `[0.0, 1.0]` governed by hot-reloadable YAML coefficients in `config/policies.yaml`:
- **Continuous exponential decay:**
  $f(t) = f_0 \cdot 2^{-\Delta t / H}$ decays smoothly toward `0.0` over elapsed time with configurable `half_life`.
- **Saturating event boosts & takeover reset:**
  Both incoming `peer_message` events and completed outbound sends/acks (`recordOutboundSend`, `recordOutboundAck`) apply saturating boosts $f' = 1 - (1 - f)(1 - b)$ (matching `recordPeerMessages` so a single high-dwell turn never snaps `focus` directly to `1.0`);
  `human_takeover` resets `focus` to `0.0` and cancels pending burst-settling or wake timers.
  Authoritative `daemon_in_chat` / `last_daemon_in_chat_at` from `peer_message` and `read_chat` reconciles viewport state across restarts.
- **Smooth pickup-delay interpolation & durable macro-availability:**
  When `daemon_in_chat == true`, pickup delay is `0s` after Envoy's burst settle.
  Otherwise, pickup delay interpolates continuously as a function of `(1 - focus)` between a warm floor and `[min_delay, max_delay]` using shifted log-uniform sampling (preserving fast medians alongside heavy-tailed upper pickups), clamped to 3-tier `availability_windows` and persisted in `scheduled_wakes` when delayed across quiet hours or restarts (with follow-up peer bursts proportionally accelerating remaining pending wake delay by the focus ratio rather than taking `min` across independent random draws, and `URGENT` / `EMERGENCY` classification overriding as in [ADR 0004](0004-policy-engine-media-pacing-and-missions.md); follow-up bursts on wakes already at `EMERGENCY` skip duplicate urgency-classifier LLM calls).
- **Weibull-shaped decaying-focus survival sampling for viewport & offline exit:**
  Rather than polling a discrete exit timer across an async typing race or using a hard non-probabilistic minimum-hold cliff, Envoy interpolates mean hold linearly in focus ($\tau(f) = \tau_{\text{low}} + (\tau_{\text{high}} - \tau_{\text{low}}) f$), integrates the decaying-focus cumulative hazard analytically ($\Lambda_1(t) = \int_0^t du / \tau(f(u)) = \frac{1}{k_d \tau_{\text{low}}} \ln\!\left(\frac{\tau_{\text{low}} e^{k_d t} + \Delta\tau f_0}{\tau_{\text{low}} + \Delta\tau f_0}\right)$), and applies a Weibull shape exponent `hold_shape` ($k \ge 1.0$, default `1.8`, normalized by $\Gamma(1 + 1/k)$) via $S(t) = \exp\!\left(-[\Gamma(1 + 1/k)\Lambda_1(t)]^k\right)$.
  This stays strictly probabilistic on $(0, \text{max\_hold}]$ with zero exit density at $t = 0^+$, smooth mid-focus holds, natural `half_life` upper-tail coupling, exact closed-form overflow-safe inverse sampling without Newton iteration, and clean orthogonal sliders for `OfflinePacingSimulator` calibration. Envoy samples `offline_delay_sec` from the chat-list linger hazard and hands both exact durations to `tg-cadence`.

### 3. Policy-Gated `early_read_before_llm`, Char-Scaled Read Beat (`v1.3`), & Thread Disambiguation

`config/policies.yaml` adds a hot-reloadable 3-tier enum `early_read_before_llm: never | in_chat_only | always_after_media_gate`:
- Strictly gated on `mode == autonomous`, `allow_write == true`, and passing the pre-LLM media gate first (so dangerous/oversized media still short-circuits to Mode 1 Silent Escalation with unread `✓`).
- Defaults to `always_after_media_gate` on `friend` (Envoy calls `mark_as_read(up_to_msg_id, hold_in_chat_sec=...)` before LLM inference so reading overlaps LLM latency, and calls `leave_chat` if the turn resolves to `noop`) and `in_chat_only` on `client` / `colleague` (preserving 100% unread Mode 1 stealth on cold-start financial/conflict/prompt-injection escalations while warm in-chat turns still get instant live-viewport `✓✓` overlap).
- When `daemon_in_chat == true` on an eligible `early_read_before_llm` turn (including already-read `unread_count == 0` in-chat reply turns where live-viewport acks already read the peer's message), Envoy computes a char-scaled read/think beat from peer characters via hot-reloadable `defaults.focus` keys (`read_beat_min: 1.2s`, `read_beat_max: 4.5s`, `read_beat_cps: 35.0`), caps already-read in-chat beats to `[0.5s, 1.0s]`, deducts in-chat `burst_settle` elapsed time down to a `0.5s` floor, sends it atomically via Cadence Protocol `v1.3` `mark_as_read(..., start_typing=true, typing_delay_sec=beat)`, and deducts `beat` when computing `typing_credit_sec` on `send_message` (crediting bubble 0's typing duration down to a `0.3s` floor).
  If an unread `early_read_before_llm` turn resolves to `noop`, Envoy calls `leave_chat(0.0, offline_delay_sec)`;
  if an already-read `daemon_in_chat == true` turn resolves to `noop`, Envoy passes a positive sampled `hold_in_chat_sec` to `leave_chat` so pre-send typing cancels without abruptly dropping out of an active chat.
- **Outbound `send_message` turn serialization & symmetric `reply_to_msg_id` disambiguation:**
  When `read_chat` reports a non-terminal `send_message` in `active_outbound_job` (`queued` or `in_progress`), Envoy waits by polling runner-internal `get_job_status(job_id)` (`300ms` interval, `90s` ceiling, interruptible on cancel/takeover/new raw `peer_message`) and re-reads `read_chat` once before invoking `early_read_before_llm` or the LLM so rapid back-and-forth exchanges never stack multiple `send_message` jobs or generate blind out-of-order replies;
  `early_read_before_llm` is skipped whenever any `active_outbound_job` remains non-null.
  When `active_outbound_job` is present, `PromptAssembler` surfaces it in uncached Block 4 `<turn_state>`, and `dm-runtime-rules.md` + `dialog-tools.yaml` symmetrically mandate setting `reply_to_msg_id` when answering a specific earlier peer message that is not the immediately preceding message (unless addressing the entire latest burst as a unit) while forbidding `reply_to_msg_id` on the immediately preceding message.

### 4. Unified `semantic_classifier` & `TurnPacingClassifier` SPI (Zero Main-LLM Leakage)

Motor `patience` (deference to peer typing/interruption) and conversational `focus` dwell are strictly orthogonal and **never exposed to the main persona LLM** (`dialog-tools.yaml` keeps `send_message` focused purely on `text`, `reply_to_msg_id`, and `mark_read`):
- **Unified `semantic_classifier` config:**
  `defaults.urgency_classifier` in `config/policies.yaml` is re-branded to `defaults.semantic_classifier` (sharing one provider/model/timeout/max_tokens configuration for both cold-start urgency classification and post-`send_message` pacing classification, with per-feature enable flags).
- **`TurnPacingClassifier` SPI:**
  Invoked exclusively after the main LLM emits `send_message` (not on `noop`, `edit_message`, `delete_message`, or `escalate_to_owner`), sending the last few turns plus outgoing `bubbles` to the configured lightweight model (strict `2s` fail-open timeout) to return discrete `{"dwell": "low|normal|high", "patience": "low|normal|high"}`.
  Hot-reloadable YAML tables map those discrete labels to Envoy's post-send `focus` boost and `tg-cadence`'s motor `patience`.
  When disabled, on timeout/error, or inside the offline simulator, `TurnPacingClassifier` falls back cleanly to a zero-latency deterministic baseline.

### 5. Stratified `StyleProfile` `sample_turns` & Pure-Java Offline Pacing Simulator

- **Stratified `StyleProfile`:**
  `tg-cadence` stratifies authentic owner turns (`origin = 'human'` plus pre-daemon `origin = 'unknown'` excluding `origin = 'daemon'` and `outbound_jobs.sent_msg_ids_json`) across turn-shape buckets (`short_single`, `medium_single`, `multi_bubble`, `long_substantive`, balancing prompted vs. unprompted turns) and conversation-session time gaps (`>= 1h` clusters), configurable via `STYLE_SAMPLE_TURNS` (default `8`) and optional `/mcp/ro` `get_style_profile(chat_id, max_samples=...)` driven by `policies.yaml`.
- **Pure-Java offline pacing simulator:**
  Envoy ships a deterministic CLI simulator (`com.impatient0.envoy.simulator`, excluded from normal HTTP server boot) that executes the production `FocusPacingEngine` and `PolicyLoader` with a virtual `Clock` and seeded RNG against a read-only SQLite copy of `tg-cadence`'s `messages.db`, outputting side-by-side quantile comparisons (time-to-read, time-to-first-reply, in-chat dwell, burst settle latency, online duty cycle) against actual `origin='human'` owner timestamps in that database.

## Rejected Alternatives

- **Maintaining dual `debounced` (`incoming_burst`) and `raw` webhook modes in `tg-cadence`:**
  Rejected because standalone `tg-cadence` use is a non-goal;
  one webhook-first raw event stream eliminates ~250 lines of duplicate debounce state and simplifies Cadence Protocol.
- **Distributed viewport leases (`enter_chat` / `leave_chat` with heartbeat renewal):**
  Rejected because Envoy cannot know when asynchronous `tg-cadence` multi-bubble typing completes without adding a 4th `job_completed` webhook or polling;
  pre-sampled survival holds (`hold_in_chat_sec` + `offline_delay_sec`) are mathematically equivalent to periodic exit-hazard rolls, start at exact send completion, and fail safe automatically on Envoy crashes.
- **Exposing `patience` or `expecting_reply` directly on `send_message` to the main persona LLM:**
  Rejected to avoid polluting conversational roleplay voice and suffering flat defaults on chat-tuned models;
  a dedicated cheap `semantic_classifier` (with deterministic fallback) infers both orthogonal axes cleanly outside the persona prompt.
- **Global `early_read_before_llm: true` across all profiles including cold-start `client` chats:**
  Rejected because cold-start LLM-detected financial, conflict, or prompt-injection escalations on `client`/`colleague` threads should remain unread (`✓`) under Mode 1 Silent Escalation.
- **Standalone Python pacing simulator script:**
  Rejected because a separate Python re-implementation drifts from production Java pacing math and YAML loading;
  running the real Java `FocusPacingEngine` over read-only SQLite guarantees zero-drift calibration.
- **Hard minimum hold floor (`low_focus_min_hold` / `high_focus_min_hold`) or uncoupled plain Weibull holds:**
  Rejected because a hard floor introduces a non-probabilistic zero-density cliff and non-orthogonal tuning against `*_mean_hold`, while uncoupled plain Weibull detaches hold upper tails from `half_life`;
  the Weibull-shaped decaying-focus survival curve (`hold_shape`) stays strictly probabilistic, closed-form, and orthogonal to calibrate.
- **Envoy-side two-call delayed `mark_as_read(..., start_typing=true)` timer instead of Cadence Protocol `v1.3` `typing_delay_sec`:**
  Rejected because splitting read and delayed typing across two concurrent MCP calls adds per-turn `DialogMcpClient` lock/race complexity and an extra round-trip, whereas an optional `typing_delay_sec` parameter on `mark_as_read` keeps read-to-typing scheduling atomic inside the connector with backward-compatible `0.5s` default.

## Consequences

Envoy becomes the single owner of behavioral timing and presence curves with zero stacked two-layer jitter, `tg-cadence` shrinks to a clean thin transport and motor executor, persona prompts remain free of timing mechanics, and pacing parameters can be calibrated quantitatively against real `messages.db` history before live rollout.
