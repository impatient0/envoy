---
description: Consolidates text and media reading/listening pauses into one universal Envoy ingestion-delay calculator, retires early_read_before_llm in favor of uniform in-chat-only pre-LLM reads, defines Cadence Protocol v1.11 (reading_pause_sec, media_ingestion_speed, and tg-cadence-native async ReadMessageContents listen receipts), and adds quote-reply interruption nudges plus library-template runtime-rule alignment.
---

# ADR 0020: Universal Ingestion Delay, `early_read_before_llm` Retirement, Cadence Protocol `v1.11`, and Quote-Reply Interruption Nudges

## Status

Accepted (refines [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md) reading-pause and early-read rules, extends [`docs/cadence-protocol.md`](../cadence-protocol.md) to `v1.11`, and refines [ADR 0011](0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md) and [ADR 0017](0017-style-profile-library-and-three-tier-style-control.md) runtime prompt cues).

## Context

Live production testing surfaced three concrete behavioral and pacing defects in Envoy's message-ingestion and reply flow:

1. **Superhuman voice-note reply speed and missing Telegram listen receipts:**
   A `93`-second peer voice note received an accurate reply in `14` seconds (and an `83`-second voice note in `13` seconds), while `tg-cadence` never sent Telegram `messages.ReadMessageContents` so the voice bubbles stayed marked unlistened on the peer's client.
2. **Fragmented, saturated text-only reading pauses:**
   Three competing mechanisms overlapped awkwardly across repos (`tg-cadence`'s `maybe_reading_pause`, Envoy's `computeInChatReadBeatSec`, and `typing_credit_sec` deduction):
   under `friend`'s `early_read_before_llm: always_after_media_gate`, `unread_chars` dropped to `0` before `send_message` so `tg-cadence` skipped `maybe_reading_pause` entirely, while Envoy's `read_beat_max: 4.5s` cap saturated on both a `20`-word message and a `200`-word message, ignored all media duration/artifacts, and only delayed pre-send typing rather than holding reply delivery.
3. **Underuse of per-bubble `reply_to_msg_id` after mid-burst interruptions:**
   When a peer interrupted an active multi-bubble burst (`aborted_new_message`), `aborted_draft_recovery` surfaced `sent_bubbles` and `unsent_bubbles` without nudging `reply_to_msg_id`, while `dm-runtime-rules.md` gave equal defensive weight to omitting `reply_to_msg_id` and cited only the per-chat style header rather than library reference templates.

## Decision

### 1. Universal Envoy Ingestion-Delay Calculator (`defaults.focus`)

Envoy replaces the saturated `defaults.focus.read_beat_min`, `defaults.focus.read_beat_max`, and `defaults.focus.read_beat_cps` keys with one universal content-aware ingestion-delay model over the unread peer burst (`MessageRecord` plus any post-pipeline `MediaArtifact`):

- **Policy fields in `defaults.focus` (`config/policies.yaml` & `PolicyOverrideSchema`):**
  - `min_ingestion_delay` (Duration, default `1s`) — minimum read/glance floor.
  - `max_ingestion_delay` (Duration, default `180s`) — upper cap preventing multi-minute hangs on extreme inputs (strictly below `tg-cadence`'s `300s` viewport safety ceiling).
  - `reading_chars_per_sec` (Double, default `25.0`, roughly `250` wpm) — scales plain text and media captions proportionally across short and long messages with light random jitter.
  - `media_ingestion_speed` (Double, default `1.25`, must be positive) — effective playback/consumption speed multiplier for duration-bearing media (`voice`, `audio`, `video_note`, `video`);
    higher values speed up consumption (for example, `1.25` turns a `90s` voice note into `~72s`, while future Disclosed Assistant Mode profiles can set a high speed for semi-instant overt assistant responses).
- **Per-message universal summation:**
  Every active peer `MessageRecord` in the burst contributes the sum of its applicable components (a single message carrying both a photo/document and a caption sums both):
  - Text / caption characters:
    `text.length() / reading_chars_per_sec`.
  - Duration-bearing media (`voice`, `audio`, `video_note`, `video`):
    `durationSec / media_ingestion_speed` (using `MediaMetadata.durationSec` or `MediaArtifact.durationSec`).
  - Photos (`photo`):
    bounded per-photo glance time (default `~3s` per photo, capped per burst, scaled inversely by `media_ingestion_speed`).
  - Documents (`document`):
    bounded skim time from `MediaArtifact.extractedText` at `2x` `reading_chars_per_sec` (capped around `20–30s`, scaled by `media_ingestion_speed`), falling back to a modest fixed document-glance estimate (`~8s / media_ingestion_speed`) when `extractedText` is unavailable (such as in offline pacing traces).
  - Light multiplicative jitter (`±15%`) is applied, and the burst sum is clamped to `[min_ingestion_delay, max_ingestion_delay]`.

### 2. Retirement of `early_read_before_llm` (Uniform In-Chat-Only Semantics) & Early-LLM Execution

Envoy retires the `early_read_before_llm` (`EarlyReadMode`) 3-tier policy enum and removes it from `config/policies.yaml`, `PolicyCatalog`, `PolicyLoader`, `PolicyOverrideSchema`, `DialogTurnRunner`, `OfflinePacingSimulator`, `PacingAutoFitService`, `AdminPoliciesController`, and Dashboard policy metadata/types (`frontend/src/api/policySections.ts`, `frontend/src/api/types.ts`):

- **Uniform in-chat-only pre-LLM read:**
  Envoy sends pre-LLM `mark_as_read(..., start_typing=true, typing_delay_sec=ingestionSec)` strictly when `daemon_in_chat == true` (on autonomous turns with no active outbound job).
  On all cold wakes (`daemon_in_chat == false`), messages stay unread (`✓`) through media processing and LLM inference so Mode 1 Silent Escalation works cleanly across every profile (including `friend`) with zero seen-and-ghosted risk.
- **Call LLM early; enforce remaining ingestion floor in `tg-cadence`:**
  - Envoy always calls the LLM immediately after media processing (preserving exact timing precision, immediate `escalate_to_owner` alerts, and warmer 5-minute prompt caches).
  - On `daemon_in_chat == true` turns, Envoy dynamically expands `mark_as_read`'s `hold_in_chat_sec` to `max(early_read_headroom, ingestionSec + 30s)` (capped at `300s`) so `tg-cadence` never drops out of chat mid-listen, and sets `typing_delay_sec = ingestionSec` (after crediting elapsed burst-settle time).
  - When dispatching `send_message`, `send_reaction`, or `send_sticker`, Envoy passes `reading_pause_sec = max(0.0, ingestionSec - elapsedSinceRead)` (full `ingestionSec` on cold wakes where `mark_as_read` did not run yet; remaining unelapsed time on warm `in_chat` turns where `✓✓` already fired).
  - Because `PolicyLoader` enables `FAIL_ON_UNKNOWN_PROPERTIES`, deployed `policies.yaml` files perform a clean cutover dropping `early_read_before_llm` and `focus.read_beat_*` (any stale SQLite `policy_overrides` rows for retired paths are safely quarantined at boot by `CompositePolicyCatalogProvider`).

### 3. Cadence Protocol `v1.11` & `tg-cadence`-Native Async Listen Receipts (`ReadMessageContents`)

Cadence Protocol `v1.11` ([`docs/cadence-protocol.md`](../cadence-protocol.md)) extends `/mcp/dialog` write tools with two optional runner-injected parameters (never exposed to LLM toolpacks) and delegates Telegram listen receipts directly to `tg-cadence`:

- **Optional `reading_pause_sec` (`number >= 0`) on `send_message`, `send_reaction`, and `send_sticker`:**
  When supplied by Envoy, `tg-cadence` uses `reading_pause_sec` directly inside `ctx.in_chat(allow_peer_abort=True)` (reporting `motor_phase = "reading_pause"`, honoring `0.0` as an explicit skip, and superseding any `pre_send_typing` timer so delays never double-count).
  `tg-cadence`'s legacy `compute_reading_pause(unread_chars)` remains strictly as a fallback when `reading_pause_sec` is omitted.
- **Optional `media_ingestion_speed` (`number > 0`, default `1.25`) on `mark_as_read`, `send_message`, `send_reaction`, and `send_sticker`:**
  Propagates Envoy's policy-level media consumption rate into `tg-cadence` (also preparing cleanly for future Disclosed Assistant Mode profiles that may consume media semi-instantly).
- **`tg-cadence`-native async `ReadMessageContents` listen receipts:**
  Whenever `tg-cadence` executes `ReadHistory` (`mark_as_read`, outbound write `mark_read`, or live-viewport reactive ack), it inspects newly acknowledged peer messages for `media_type in ("voice", "video_note")`.
  For each such item, `tg-cadence` schedules an asynchronous per-chat listen-receipt task that waits a short tap-play jitter (scaled inversely by `media_ingestion_speed`), invokes Telethon `messages.ReadMessageContentsRequest(id=[msg_id])`, and enforces a per-chat cooldown of `duration_sec / media_ingestion_speed` (with light jitter) before marking the next queued voice/video note as played — mirroring real Telegram sequential auto-play.
  All pending listen-receipt tasks for a chat are cancelled immediately when `in_chat` closes (`leave_chat` / viewport expiry / offline teardown), on `human_takeover`, or on `pause_autonomy`.
- **Optional privacy-safe `media_type` and `media_duration_sec` on `/mcp/ro` `get_pacing_history` (`PacingMessage`):**
  Extends `get_pacing_history.chats[].messages[]` with optional nullable `media_type` (`string | null`) and `media_duration_sec` (`number | null`) metadata (zero plaintext) so Dashboard Pacing Workbench previews and `PacingAutoFitService` model voice/video/photo ingestion and `media_grace` faithfully rather than inflating `pickup_curve` / `focus` delays to compensate for missing media listening times.
- **Cross-repo deployment sequencing:**
  Because `tg-cadence` validates MCP tool arguments strictly, `tg-cadence` MUST implement and deploy Cadence Protocol `v1.11` (`reading_pause_sec`, `media_ingestion_speed`, async `ReadMessageContents`, and optional `get_pacing_history` `media_type` / `media_duration_sec`) before or alongside deploying Envoy's `IG1` slice.

### 4. Offline Pacing Simulator & Pacing Workbench Parity

- **Unified `TraceMessage` media metadata:**
  Extend `MessagesDbTraceReader.TraceMessage` with `mediaDurationSec` (populated from `messages.media_meta_json` in `MessagesDbTraceReader` and from `PacingHistoryResponse.PacingMessage` in `PacingWorkbenchService`, alongside `mediaType`).
- **Exact production timing parity in `OfflinePacingSimulator`:**
  Retire the simulator's `early_read_before_llm` branches, local `1.5–15s` `computeReadingPause`, and `read_beat_max`-capped in-chat overlap;
  instead invoke `FocusPacingEngine`'s universal ingestion calculator directly so cold wakes simulate `readAt = llmDoneAt` and `typingStartAt = llmDoneAt + ingestionSec`, warm `in_chat` turns simulate `readAt = turnStart`, `typingStartAt = turnStart + max(0, ingestionSec - settleElapsed)`, and `firstReplyAt = max(llmDoneAt, typingStartAt) + remainingTyping`, and documents without `extractedText` use the `~8s / media_ingestion_speed` fallback glance estimate.

### 5. Quote-Reply Interruption Nudge & Style-Header Alignment (`QR1`)

- In `PromptAssembler`, whenever `<turn_state>` includes `aborted_draft_recovery`, append a concise contextual hint nudging the model to consider setting `reply_to_msg_id` on the opening bubble when pivoting to an earlier peer message or resuming a split thread after an interruption (especially when `sent_bubbles` is non-empty).
- In `src/main/resources/prompts/dm-runtime-rules.md` and `src/main/resources/tools/dialog-tools.yaml`, soften the defensive quote-reply omission bias so natural mid-interruption / multi-thread quote-replies are encouraged, and align rule #4's authoritative style-section reference so it covers both `## Owner's Writing Style in This Chat` and `## Owner's Writing Style (Reference Template: ...)` library profiles ([ADR 0017 §3](0017-style-profile-library-and-three-tier-style-control.md)).

## Rejected Alternatives

- **Running the ingestion wait pre-LLM inside Envoy (subtracting an estimated LLM head-start):**
  Rejected because guessing LLM latency sacrifices timing precision, delays `escalate_to_owner` Hermes alerts on long voice notes, consumes 5-minute prompt-cache TTL before inference, and cannot simulate post-read waiting on cold wakes where `✓✓` has not yet fired.
- **Keeping `early_read_before_llm: always_after_media_gate` alongside `reading_pause_sec`:**
  Rejected because once `tg-cadence` marks read and executes Envoy-computed `reading_pause_sec` on cold wakes, `always_after_media_gate` adds zero visible realism while breaking Mode 1 Silent Escalation stealth on cold wakes and cluttering policy/Dashboard surfaces.
- **Adding a dedicated Envoy-driven `mark_contents_read` MCP tool or `read_contents_msg_ids` parameter:**
  Rejected because marking voice/video notes played after `ReadHistory` (with sequential auto-play cooldowns) is a Telegram client motor mechanic that `tg-cadence` already has full visibility to execute locally (including on live-viewport reactive acks) with zero extra MCP round-trips;
  passing `media_ingestion_speed` gives Envoy all behavioral control it needs.
- **Leaving `get_pacing_history` text-only or joining `envoy.db` `media_artifacts` lengths into `OfflinePacingSimulator` / `PacingWorkbenchService`:**
  Leaving `get_pacing_history` without `media_type` and `media_duration_sec` would cause Pacing Workbench Auto-Fit to distort `pickup_curve` / `focus` parameters on voice-heavy chats;
  conversely, joining `media_artifacts` extracted-document lengths into the simulator adds unnecessary DB coupling for rare PDF/DOCX messages when a fixed `~8s / media_ingestion_speed` fallback suffices.
- **Unconditionally rendering Block 2 library style excerpts as synthetic `ASSISTANT`/`TOOL_RESULT` turns in Block 3:**
  Deferred to a `Waiting on an external trigger` backlog item because injecting synthetic exchanges from other contacts directly into Block 3 risks cross-topic bleed ([ADR 0017 §3](0017-style-profile-library-and-three-tier-style-control.md));
  we test targeted `QR1` prompt/interruption nudges first.

## Consequences

- Envoy owns one universal, content-aware ingestion-delay calculation covering plain text, captions, voice/audio/video durations, photos, and documents, while `tg-cadence` executes one unified interruptible `reading_pause_sec` sleep and realistic sequential Telegram listen receipts (`ReadMessageContents`).
- Retiring `early_read_before_llm` simplifies policy resolution, restores Mode 1 Silent Escalation stealth on cold `friend` wakes, and eliminates competing `tg-cadence` vs. Envoy reading-delay heuristics.
- Exposing `media_ingestion_speed` across Envoy policy and Cadence Protocol `v1.11` creates a clean seam for future Disclosed Assistant Mode overt-bot responsiveness without revisiting the wire protocol.
