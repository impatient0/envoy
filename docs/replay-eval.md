---
description: Guide for running Envoy's standalone offline historical replay evaluator (ReplayEvalCli) to benchmark models, reasoning levels, and prompt changes.
---

# Offline Historical Replay Evaluation Guide

[`ReplayEvalCli`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java) is a standalone CLI (excluded from normal Spring Boot boot) that replays contiguous multi-turn conversation windows from a read-only `tg-cadence` `messages.db` snapshot through Envoy's production `PolicyResolver`, `ToolpackShaper`, `PromptAssembler`, and `LlmRouter` with zero live MTProto writes and zero future message leakage ([ADR 0003](adr/0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0006](adr/0006-envoy-owned-contact-settings-and-cadence-v1-2.md), [ADR 0007](adr/0007-policy-overrides-admin-api-and-dashboard.md), [ADR 0012](adr/0012-prompt-overhaul-and-llm-curated-style-profiles.md), [ADR 0013](adr/0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md), [ADR 0015](adr/0015-per-chat-reaction-pragmatics.md)).

---

## How Replay Sampling & Teacher Forcing Work

1. **Session splitting:**
   Each contact's message history is split into sessions whenever the gap between consecutive messages is at least `--session-gap-min` minutes (default `60`).
2. **Human turn pairing:**
   Within each session, consecutive peer messages are grouped into a peer burst paired with the subsequent authentic human owner reply (`origin != 'daemon'`);
   outgoing daemon replies reset pairing so only genuine human turns are evaluated.
3. **Window slicing & deterministic sampling:**
   Every session with at least `--turns-per-window` paired turns (default `6`) is sliced into non-overlapping contiguous windows, shuffled deterministically with `--seed` (default `42`), and capped to `--windows` (default `3`).
4. **Zero-leakage context & teacher forcing:**
   Each window initializes Block 3 with up to `max-initial-history-messages` (`250`) prior messages trimmed to `initial_history_budget_tokens` (`20,000`), clamping in-memory `read_chat` and `search_chat_history` strictly to `<=` the current turn's `msg_id`.
   After each turn, the model's reply is recorded and scored against the real historical owner reply, and the **real historical owner reply** plus the next peer burst are appended to Block 3 so prompt-cache prefixes stay warm across the window (media-only owner turns are rendered into `<new_messages>` rather than synthetic `send_message` tool calls).

---

## Prerequisites & Inputs

1. **Read-only `messages.db` (`--db <path>`, required):**
   Copy `tg-cadence`'s `messages.db` into a gitignored local directory such as `data/messages.db`.
   Because `tg-cadence` runs SQLite in WAL mode, create a consistent single-file snapshot (for example via SQLite's online `.backup()` API) rather than copying only the base `.db` file without its `-wal` journal.
2. **Active policy resolution (`--envoy-db <path>` or `--tag <profile>`):**
   `HistoricalReplayEvaluator` skips contacts whose resolved policy mode is not `autonomous` or `shadow_draft`, and `untagged` defaults to `mode: ignore` in `config/policies.yaml`.
   Pass either `--envoy-db <path>` (a read-only snapshot of Envoy's `envoy.db` supplying `chat_settings` tags, sparse `policy_overrides` composed via `CompositePolicyCatalogProvider.composeOffline`, cached `media_artifacts`, and curated `chat_style_profiles`) or omit `--envoy-db` and pass `--tag friend` (or `colleague` / `client`) to apply that profile explicitly during evaluation.
3. **Optional Cadence `v1.7`–`v1.9` `StyleProfile` export (`--style-profile-json <path>`):**
   Accepts either a single `v1.7`–`v1.9` `StyleProfile` JSON object (or `{ "style_profile": { ... } }`) or a per-chat map `{ "<chat_id>": { ... } }` exported from `tg-cadence`'s `get_style_profile` for mechanical fallback benchmarking when no curated `chat_style_profiles` row is present in `--envoy-db`.
   When neither a curated profile nor `--style-profile-json` is available for a chat, Block 2 falls back to `cold_start_voice_notes` from `config/policies.yaml`.
4. **Optional Owner Identity Card (`config/owner-profile.md`):**
   Populate gitignored `config/owner-profile.md` (templated in `config/owner-profile.example.md`) or set `ENVOY_OWNER_PROFILE_PATH=/path/to/owner-profile.md` so Block 1 matches your production persona.
5. **LLM provider API keys (live runs only):**
   `AppConfigLoader` reads `src/main/resources/application.yaml` (or `--app-config <path>`) and interpolates environment variables (`OPENROUTER_API_KEY` for the default `openrouter` provider, or `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `MOONSHOT_API_KEY`, and `AITUNNEL_API_KEY` when targeting direct providers).
   No API keys or network access are required for `--dry-run-prompts`.

---

## Build & Run

Package the executable jar once (or re-run after editing `src/main/resources/prompts/dm-runtime-rules.md` or Java code):

```bash
./mvnw -q package -DskipTests
```

Start with a zero-cost `--dry-run-prompts` check to verify contact filtering, window sampling, and Block 1–4 prompt budgets:

```bash
ENVOY_OWNER_PROFILE_PATH=config/owner-profile.md \
java --enable-native-access=ALL-UNNAMED \
  -cp target/envoy-0.1.0-SNAPSHOT.jar \
  -Dloader.main=com.impatient0.envoy.eval.ReplayEvalCli \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db data/messages.db \
  --tag friend \
  --style-profile-json data/style-profile.json \
  --windows 5 \
  --turns-per-window 6 \
  --seed 42 \
  --dry-run-prompts
```

Run a live benchmark against a specific model and reasoning level (exporting Markdown or machine-readable JSON via `--format` and `--out`):

```bash
OPENROUTER_API_KEY=... \
ENVOY_OWNER_PROFILE_PATH=config/owner-profile.md \
java --enable-native-access=ALL-UNNAMED \
  -cp target/envoy-0.1.0-SNAPSHOT.jar \
  -Dloader.main=com.impatient0.envoy.eval.ReplayEvalCli \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db data/messages.db \
  --tag friend \
  --style-profile-json data/style-profile.json \
  --windows 5 \
  --turns-per-window 6 \
  --seed 42 \
  --model moonshotai/kimi-k3.1-pro \
  --reasoning-effort low \
  --format markdown \
  --out data/eval/kimi-low.md
```

Run a multi-variant A/B comparison on identical sampled windows or diff previously saved JSON reports offline (writing self-contained `index.html` plus `window-N.html` viewers into `--out <dir>`):

```bash
java --enable-native-access=ALL-UNNAMED \
  -cp target/envoy-0.1.0-SNAPSHOT.jar \
  -Dloader.main=com.impatient0.envoy.eval.ReplayEvalCli \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --diff data/eval/baseline.json \
  --diff data/eval/v1_clean.json \
  --format html \
  --out data/eval/html-diff
```

---

## Prompt-Format Variants (`--prompt-variant`)

All non-baseline prompt variants stay isolated inside [`ReplayEvalCli`](../src/main/java/com/impatient0/envoy/eval/ReplayEvalCli.java) without changing production [`PromptAssembler`](../src/main/java/com/impatient0/envoy/runner/PromptAssembler.java) defaults ([ADR 0014](adr/0014-dialog-representation-eval-and-ab-framework.md)):

- `baseline`:
  Exact production Block 1–4 assembly.
- `v1_clean`:
  Strips em-dashes (`—`) from eval-assembled Block 1 runtime rules and Block 2 `Sticker library:` lines, surfaces `MessageReaction.chosen` attribution (`owner` / `peer` / `owner+peer`) in Block 2 excerpts and Block 3 history, enriches grounded Block 2 excerpt stickers with `sticker_id` and cached `visual_summary`, and renders mid-turn `read_chat` responses in Block 3's compact enriched line format.
- `v2_b2_tool_excerpts`:
  Applies `v1_clean` and renders owner turns inside Block 2 `Verbatim style excerpts:` in structured tool-call shapes (`send_message`, `send_sticker`, `send_reaction`) while keeping peer lines in Block 3's `[#id] peer:` format.
- `v3_b3_compact_echo`:
  Applies `v1_clean` and collapses Turn `k`'s re-echoed `envoy (proxy):` body inside Turn `k+1`'s `<new_messages>` into compact `[delivered #id]` ID-binding markers.
- `v4_b3_multiturn_tools`:
  Applies `v1_clean` and splits cold-start `<conversation_history>` into alternating `USER` chunks (peer turns, time gaps, and `origin = "daemon"` lines) and synthetic `ASSISTANT` (`send_message` / `send_sticker`, `synthetic = true`) plus `TOOL_RESULT` turns for authentic owner turns.

---

## CLI Flag Reference

| Flag | Default | Description |
| --- | --- | --- |
| `--db <path>` | *(required unless `--diff`)* | Read-only `tg-cadence` `messages.db` snapshot. |
| `--envoy-db <path>` | *(none)* | Optional read-only Envoy `envoy.db` (`chat_settings` + `policy_overrides` + `media_artifacts` + `chat_style_profiles`). |
| `--style-profile-json <path>` | *(none)* | Optional exported Cadence `v1.7`–`v1.9` `StyleProfile` JSON (single object or `{ "<chat_id>": ... }` map). |
| `--policies <path>` | `config/policies.yaml` | Policy YAML file to evaluate. |
| `--app-config <path>` | classpath `application.yaml` | Optional override for LLM provider and runner configuration. |
| `--timezone <zone>` | `+03:00` | IANA zone or UTC offset for prompt timestamps. |
| `--chat-id <long>` | *(all active)* | Restrict evaluation to specific chat IDs (repeatable). |
| `--tag <string>` | *(none)* | With `--envoy-db`, filters contacts by tag; without `--envoy-db`, applies as the eval profile tag. |
| `--model <string>` | *(from policy)* | Override model slug (supports `<provider>:<model>` prefixes such as `google:gemini-4-hydrogen`). |
| `--reasoning-effort <level>` | *(from policy)* | Override reasoning effort (`none`, `low`, `medium`, or `high`). |
| `--windows <int>` | `3` | Maximum number of contiguous windows to sample. |
| `--turns-per-window <int>` | `6` | Paired human turns per sampled window. |
| `--session-gap-min <int>` | `60` | Minimum silence gap in minutes that starts a new session. |
| `--seed <long>` | `42` | Deterministic RNG seed for reproducible window sampling. |
| `--prompt-variant <id>` | `baseline` | Isolated prompt-format variant (`baseline`, `v1_clean`, `v2_b2_tool_excerpts`, `v3_b3_compact_echo`, or `v4_b3_multiturn_tools`). |
| `--compare <v1,v2,...>` | *(none)* | Comma-separated list of 2+ prompt variants to run on identical sampled windows and diff deterministically. |
| `--diff <report.json>` | *(none)* | Compare 2+ previously saved `ReplayReport` JSON files offline without LLM calls (repeatable or comma-separated). |
| `--format <markdown\|json\|html>` | `markdown` | Output format (`markdown`/`md`, `json`, or `html`; `html` writes `index.html` and `window-N.html` into `--out <dir>`). |
| `--out <path>` | stdout | Output file path (or required output directory for `--format html`). |
| `--dry-run-prompts` | `false` | Assemble Block 1–4 prompts and window plan without calling any LLM provider. |

---

## Comparing Models, Reasoning Levels, & Prompt Changes

- **Hold sampling constant:**
  Keep `--seed`, `--windows`, `--turns-per-window`, `--session-gap-min`, and `--chat-id` fixed across runs (or use `--compare`) so every `(model, reasoning_effort, prompt_variant)` arm is evaluated on the exact same windows and peer turns.
- **Route across multiple providers:**
  Use bare slugs for `default-provider` / `model-routes` (for example `moonshotai/kimi-k3.1-pro` or `anthropic/claude-sonnet-5.5` via OpenRouter) or explicit `<provider>:<model>` prefixes (for example `google:gemini-4-hydrogen`) to compare direct and aggregator endpoints in one sweep.
- **Offline diffing & interactive HTML inspection:**
  Use `--diff` to compare saved JSON reports across variants or models with zero LLM calls, and pass `--format html --out <dir>` to generate `index.html` plus per-window `window-N.html` interactive viewers with `1..N` arm tabs, `c` compare-all mode, and AI-tell highlighting.
- **Provider caveats:**
  Some endpoints require reasoning and reject `--reasoning-effort none` with HTTP `400`, and rate-limited accounts may hit HTTP `429` on large `--windows` sweeps unless paced.
- **Interpreting reports:**
  Each report compares Envoy's output against the historical owner baseline across token/cache/cost/latency quantiles (`p50`/`p90`/`max`), typography/style tells (em-dashes, guillemets, markdown, trailing periods/questions, bubble length, `noop` rate, and `reply_to_msg_id` counts), and turn-by-turn transcript entries.
