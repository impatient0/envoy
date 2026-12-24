---
description: Specifies the YAML policy engine with priority primary tags and modifiers, cache-safe multimodal media processing, persistent macro-availability scheduling, two-mode stealth escalation, and Hermes outbound missions.
---

# ADR 0004: Declarative Policy Engine, Media Pipeline, Macro-Pacing, Stealth Escalation, and Hermes Missions

## Status

Accepted (macro-pacing / `BurstPressureTracker` / `urgency_classifier` superseded in [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md); Envoy-owned `chat_settings`, pause latches, and `cancel_outbound_jobs` refined in [ADR 0006](0006-envoy-owned-contact-settings-and-cadence-v1-2.md); SQLite `policy_overrides` overlay and `raw_wake_at` re-clamping added in [ADR 0007](0007-policy-overrides-admin-api-and-dashboard.md); explicit `[ONE-SHOT]` confirmation refined in [ADR 0021](0021-llm-reasoning-cache-optout-and-runtime-guardrails.md); temporary autonomy and Owner Control Protocol `v3.0` added in [ADR 0022](0022-mission-scoped-temporary-autonomy-and-owner-protocol-v3.md)).

## Context

Beyond text prompt assembly, operating human-indistinguishable DM agents safely across personal and business contacts requires solving five practical runtime problems:
1. Contacts carry open-ended `tags: list[str]` in `tg-cadence` (potentially zero, one, or multiple tags) and need configurable behavior without hardcoding `friend` or `client` in Java code.
2. Incoming DMs include voice notes, photos, round `video_note` clips, large videos, stickers (`.webp`, `.tgs`, `.webm`), and documents—where blind binary downloads or mid-session image replacement either risk OOM/exfiltration or bust prompt caches.
3. Replying within 20 seconds at 03:17 AM or on every cold-start thread is an obvious bot tell, yet sleeping 30+ minutes outlives `tg-cadence`'s 15-minute webhook `dialog_mcp_token`.
4. Escalating mid-conversation after `tg-cadence` already marked a message read (`✓✓`), or calling `pause_autonomy` immediately after `send_message`, creates either awkward read-and-ghosted silence or a race that cancels the outgoing stall message.
5. Hermes needs to drive Envoy proactively for multi-contact missions (*"Ask Alice, Bob, Charlie, and Deborah if they're coming tomorrow and report back"*).

## Decision

### 1. Configurable YAML Policy Engine, Configuration Separation, & Multi-Tag Resolution

Envoy enforces a strict semantic configuration split so nothing is defined *only* in `.env`:
- **`config/policies.yaml` (behavioral layer):**
  Owns global behavioral defaults (`defaults:` covering `availability_windows`, `allow_emergency_quiet_hours_bypass`, `availability_jitter`, `burst_pressure`, `urgent_min_delay` / `urgent_max_delay`, `emergency_min_delay` / `emergency_max_delay` defaulting to `0s..5s`, `urgency_classifier` behavioral settings, `recent_in_chat_window` defaulting to `10s`, `stt_model` defaulting to `google/gemini-3-flash-preview`, `stt_extract_tone` defaulting to `false`, `vision_summary_model` defaulting to `"same"`, `initial_history_budget_tokens` defaulting to `20000`, and `dynamic_context_budget_tokens` defaulting to `35000`), `toolpacks`, `primary_profiles` (`friend`, `colleague`, `client`, `shadow`, and mandatory fail-closed `untagged`), composable `modifiers`, and optional per-`chat_id` `chat_overrides`.
- **`src/main/resources/application.yaml` (infrastructure & provider logistics):**
  Owns URLs, ports, credentials placeholders (overridable via `.env`), LLM provider routing and capability flags (such as `supports-vision`, defaulting to `true`), `ffmpeg` binary/timeout/frame caps, single-RPC history safety cap (`envoy.runner.max-initial-history-messages`, default `250`), and low-level HTTP/DB/scheduler poll timeouts.
- **`PolicyCatalogProvider` & atomic hot-reload:**
  All runtime consumers (`PolicyResolver`, `ToolpackShaper`, scheduler, and runner) read immutable `PolicyCatalog` snapshots through a `PolicyCatalogProvider` (`AtomicReference<PolicyCatalog>`) that hot-reloads `config/policies.yaml` atomically on file mtime change and exposes a `/mcp` `reload_policies` tool—keeping `config/policies.yaml` as the declarative GitOps baseline while preserving a clean merge seam for a future sparse SQLite control-dashboard overlay.
- **Primary Profiles vs. Composable Modifiers:**
  - **Primary Policy Profiles** define a complete baseline (`priority: int`, `mode`: `autonomous | shadow_draft | observe_only | ignore`, `honcho_sync: bool` defaulting to `true` on named profiles and `false` on `untagged`, `allowed_honcho_scopes`, `toolpack`, `model`, `reasoning_effort`, `cache_ttl`, `session_idle_ttl`, `cold_start_voice_notes`, optional additive `instructions`, `pickup_curve`, and `media_rules`).
  - **Modifier Overlays** (e.g., `vip`, `no_honcho`, `instant_pickup`, `1h_cache`) carry a `priority: int` and patch specific fields atop the winning primary profile (with `instructions` composing additively across `primary -> modifiers -> chat_overrides`).
- **Deterministic multi-tag resolution:**
  1. Match `contact.tags` against configured Primary Policy Profiles;
     pick the highest `priority` (breaking ties lexicographically by tag name), or fall back to `untagged` (`mode: ignore`, `honcho_sync: false`) when zero primary tags match.
  2. Apply all matching Modifier Overlays in ascending `priority` order so higher-priority modifiers win.
  3. Apply any explicit per-`chat_id` override last.
- **Capability-aligned toolpack shaping:**
  - `get_job_status`, `get_message_media`, and raw `pause_autonomy` are **never** exposed to the LLM (`ToolpackShaper.FORBIDDEN_LLM_TOOLS`);
    write tools are documented to the model as fire-and-forget so reasoning models never poll `tg-cadence` in a loop, binary attachments are gated and preprocessed deterministically by Envoy's Java media pipeline via `GET /media/dialog/{msg_id}`, and all LLM escalations route through `escalate_to_owner` so Soft-Stall can drain `send_message` before pausing autonomy.
  - When `contact.allow_write == false` in `tg-cadence` or resolved `mode == shadow_draft`, Envoy omits all `/mcp/dialog` write tools from the LLM schema and exposes `save_shadow_draft(bubbles, notes)` instead, forwarding drafts to Hermes for owner review.
  - Optional `client` / `colleague` document tools confine file reads strictly to a configured canonical directory jail (`DOCS_JAIL_DIR`, rejecting symlinks, `..` traversal, and dotfiles) behind a `JailedDocContentExtractor` SPI (covering UTF-8 plain-text `.txt`/`.md`/`.csv` plus `.pdf`/`.docx`/`.xlsx`), while optional `web_search` runs behind a `WebSearchClient` SPI (Tavily default) and wraps results in untrusted external delimiters.
  - Whenever `DOCS_JAIL_DIR` or `web_search` is unconfigured/disabled, `ToolpackShaper` automatically omits those tools from the shaped toolpack so Block 1 never advertises non-functional tools;
    static LLM tool schemas are bundled as a classpath YAML catalog rather than hardcoded Java maps.

### 2. Metadata-First Media Gate & Cache-Safe Multimodal Pipeline

Before calling `tg-cadence`'s `GET /media/dialog/{msg_id}`, Envoy evaluates `(media_type, media_meta.duration_sec, media_meta.size_bytes, media_meta.mime_type, media_meta.file_name)` against the resolved policy's `media_rules` into `process | escalate | decline_naturally | ignore`:
- **Voice (`voice`, `audio`) & Round Video Notes (`video_note`):**
  Download via `GET /media/dialog/{msg_id}` (for `video_note`, extract audio via bounded `ffmpeg -vn -af volumedetect` subprocess, skipping STT when no audio stream is present or `max_volume < -55.0 dB`), transcribe through a `SpeechToTextClient` SPI backed by an audio-native LLM adapter (`LlmAudioSpeechToTextClient` via `LlmRouter` `AudioPart` / `input_audio`, defaulting to `google/gemini-3-flash-preview` with a strict verbatim-transcription prompt-injection and silence/no-speech guard; keeping the SPI open for a future `/audio/transcriptions` local-Whisper adapter), optionally extracting `tone_note` when 3-tier `stt_extract_tone` resolves to `true` (`friend` by default), wrap transcripts in untrusted-peer delimiters, and cache in `data/envoy.db` keyed by `(chat_id, msg_id)` so retries, sliding windows, and Honcho sync never re-transcribe.
- **Photos (`photo`) & Static Stickers (`.webp`):**
  Pass native `ImagePart` bytes to vision-capable persona models only for newly arriving active-turn media and **keep the image block immutable in memory for the remainder of the active Cache Session** so prefix hashes never break mid-session.
  Asynchronously generate and cache a concise 1–3 sentence context-aware visual summary (`summary_text`) in `data/envoy.db`—passing a small recent chat text snippet (~6–8 messages + caption) with instructions not to duplicate chat facts so the caption focuses on what matters to the thread—using `vision_summary_model` (defaulting to `"same"` to reuse the chat's resolved model, or an explicit model slug override) for Honcho ingestion and cold-start Tier 1 rebuilds.
  When the resolved persona model is flagged `supports-vision: false`, fail closed into `vision_unsupported` escalation instead of sending image blocks.
  Animated `.tgs` (Lottie) and `.webm` stickers rely on `media_meta.sticker_emoji` and are never sent to static image endpoints.
- **Videos (`video`, `gif`) & Documents (`document`):**
  Short clips within policy duration/byte caps run behind a `VideoMediaProcessor` seam extracting audio -> STT (skipping STT gracefully on `gif` clips, missing audio streams, or silent tracks where `ffmpeg -af volumedetect` reports `max_volume < -55.0 dB`, failing open if volume stats are absent) plus globally configurable `ffmpeg` keyframes (default 3–4 frames resized to max 1024px JPEG under a bounded subprocess timeout);
  oversized media routes to `escalate`, fetching only `GET /media/dialog/{msg_id}?thumb_only=true` (~5–15 KB JPEG thumbnail) for the Hermes escalation alert.
  Allowlisted documents (`.pdf`, `.txt`, `.md`, `.csv`, `.docx`, `.xlsx` within size caps) are extracted via PDFBox / hardened `poi-ooxml` (`poi-ooxml-lite` schemas, enforcing `ZipSecureFile` zip-bomb limits and reading cached cell values without formula evaluation) and wrapped in explicit `<untrusted_peer_document>` delimiters (while `DOCS_JAIL_DIR` reuses the same extractors inside `<owner_reference_document>` framing);
  archives and executables fail closed without downloading.

### 3. Macro-Availability Scheduler & Delayed-Wake Token Refresh

To avoid 24/7 instant-responder tells while `tg-cadence` handles micro-cadence:
- **Three-tier availability windows & cold-start pickup curves:**
  Envoy enables macro-availability scheduling by default (`envoy.scheduler.enabled: true`) using inclusive `HH:MM-HH:MM` `availability_windows` (supporting overnight ranges and `"00:00-23:59"` for always-available, replacing boolean quiet-hours flags) resolved across three tiers:
  global default (`default_availability_windows`), per-tag interval union across all matching `primary_profiles` and `modifiers` (e.g., `colleague` `08:00-19:00` ∪ `friend` `11:00-23:00` -> `08:00-23:00`), and per-`chat_id` override (replacing the tag union), with deterministic-per-day edge jitter applied to non-24h windows.
  - *Active conversation* (recent turn within `pickup_curve.active_window`):
    wake immediately.
  - *Cold-start / dormant thread*:
    sample a pickup delay from `pickup_curve` (`min_delay..max_delay`), modulated by two urgency mechanisms:
    1. **Probabilistic exponential-decay burst pressure:**
       Per-bubble pressure decays exponentially by configurable `half_life` ($s_i = s_{i-1} \cdot 0.5^{\Delta t_i / \text{half\_life}} + \text{bubble\_boost}$) and rolls $n$ trials at $p = \min(1.0, \text{base\_chance} + s_{\text{final}})$ (equivalently $1 - (1 - p)^n$) to multiply the cold-start delay by `urgency_multiplier`.
    2. **Async lightweight LLM urgency classifier (`normal | urgent | emergency`):**
       Runs off the webhook HTTP path via `LlmRouter` on cold-start delayed bursts (failing open to the normal curve on timeout/unconfigured model);
       `urgent` schedules a semi-immediate delay (`urgent_min_delay..urgent_max_delay`, default `[1s, 60s]`) inside availability windows, while `emergency` samples a dedicated near-zero delay (`emergency_min_delay..emergency_max_delay`, default `[0s, 5s]`) and may break quiet hours only when three-tier `allow_emergency_quiet_hours_bypass` (global default `false`, disjunctive OR across matching tags, overridden per `chat_id`) resolves to `true`.
- **Persistent `scheduled_wakes`, sub-poll-interval timer fast-path, & pre-wake revalidation:**
  Delayed wakes are persisted in `data/envoy.db` (`scheduled_wakes`) before sleeping so container restarts never drop pending morning replies;
  follow-up bursts during the delay coalesce into the existing wake (accelerating if burst pressure or LLM urgency triggers).
  Whenever `submitIncomingBurst`, `classifyAndAccelerate`, or `scheduleProactiveWake` persists or accelerates a wake due immediately (`wake_at <= now`), Envoy triggers an immediate async `pollDueWakes()` kick on a virtual thread;
  when `0 < wake_at - now < pollInterval` (for example, `instant_pickup` or `emergency_min_delay..emergency_max_delay`), Envoy schedules a lightweight one-shot wakeup timer for `wake_at` calling `pollDueWakes()` while `ScheduledWakePoller` remains the durable safety net across restarts.
  When `wake_at` fires, Envoy refreshes `dialog_mcp_token` if expired or near expiry via `mint_dialog_token(chat_id, ttl_sec)`, loads `StyleProfile` via `/mcp/ro` `get_style_profile` when absent, and calls `read_chat`:
  `incoming_burst` wakes **silently cancel** if `human_active_in_chat_recently` is `true` or `unread_count == 0`;
  proactive mission/directive wakes **defer and retry** (default `2m`, re-clamping non-`immediate` urgencies) if `human_active_in_chat_recently` is `true` while active directives remain.

### 4. First-Class Terminal Outcomes, Two-Mode Stealth Escalation, & Race Handling

Every dialog turn ends in an explicit terminal action (`send_message` / `send_reaction`, `noop` to stay naturally silent, `save_shadow_draft`, or `escalate_to_owner`):
- **Mode 1 — Silent Escalation (Default whenever `unread_count > 0`, and mandatory for financial, conflict, high-stakes, or suspected prompt-injection turns):**
  Envoy calls `pause_autonomy(reason)` on `/mcp/dialog` and delivers a V2-signed escalation webhook to Hermes (including context summary, optional suggested reply, and `?thumb_only=true` media preview), leaving the peer's messages unread (`✓`) and the account offline.
- **Mode 2 — Soft-Stall Escalation (Permitted only when `(unread_count == 0 || recentlyInChat)` mid-chat, `allow_write == true`, `mode == autonomous`, non-empty `soft_stall_bubbles`, AND `reason` matches an explicit configurable benign capability allowlist defaulting to `large_video`, `oversized_media`, `unsupported_media`, `vision_unsupported`, `capability_limit`, `tool_unavailable`, and `owner_lookup_required`):**
  Any reason outside the benign allowlist (including dangerous/disallowed media attachments) fails closed into Mode 1 Silent Escalation (short-circuiting deterministically pre-LLM on dangerous media or whenever `unread_count > 0 && !recentlyInChat`).
  `recentlyInChat` consumes `tg-cadence`'s authoritative viewport focus fields (`daemon_in_chat == true` or `now - last_daemon_in_chat_at <= recent_in_chat_window`, defaulting to `10s`) when present, falling back to `active_outbound_job != null` or Envoy's local `lastVisibleActionAt` / `latestDaemonMsgTimestamp`.
  When benign media caps trigger `ESCALATE` while `unread_count == 0 || recentlyInChat`, Envoy prefetches `?thumb_only=true`, prompts the LLM to author in-style `soft_stall_bubbles` via `escalate_to_owner` (passing `mark_read = (unread_count > 0)` and attaching the prefetched thumbnail, with a hard runner fallback to Mode 1 Silent Escalation if the LLM fails to escalate).
  Because `pause_autonomy` in `tg-cadence` immediately cancels all `queued` and `in_progress` outbound jobs for `chat_id`, Envoy **must not** call `pause_autonomy` immediately after `send_message`.
  Instead, Envoy holds its per-chat runner lock, enqueues the brief in-style stall via `send_message`, polls `get_job_status(job_id)` internally until a terminal state (`sent` / `completed` / `aborted_*` / `cancelled` / `failed`) or bounded drain timeout, silently aborts without pausing or alerting Hermes if `aborted_human_takeover` occurred, and otherwise calls `pause_autonomy(reason)` and alerts Hermes (completing pause + alert even if a new peer burst interrupts polling mid-drain).
- **Mid-inference human takeover race:**
  Envoy parses the machine-readable `[<reason>]` prefix on `tg-cadence` `WritePolicyError` tool errors (`[human_takeover_active]`, `[autonomy_paused]`, `[allow_write_disabled]`, `[contact_ignored]`) and treats `[human_takeover_active]` as a clean silent abort with zero retries and zero owner error noise.

### 5. Bidirectional Hermes Missions & Standing Directives

Envoy exposes a Bearer-authenticated stateless Streamable HTTP MCP server on `/mcp` (with standard MCP `ToolAnnotations`) so Hermes remains the single cross-chat coordinator while orchestrating multi-contact workflows through isolated per-dialog Envoys rather than messaging peers raw:
1. **`check_contacts_eligibility(chat_ids)`, `dispatch_outreach(targets, objective, definition_of_done, one_shot?, completion_mode?, urgency?, allow_shadow_drafts?, context_notes?, deadline_at?)`, `set_chat_directive(chat_id, instruction, definition_of_done, one_shot?, ...)`, `clear_chat_directive(directive_id)`, & `cancel_mission(mission_id, reason?)`:**
   `check_contacts_eligibility` batch-evaluates `tg-cadence` contact flags alongside Envoy's resolved `PolicyMode` and availability windows;
   `dispatch_outreach` and `set_chat_directive` require a non-blank `definition_of_done` (enforced at the MCP/service boundary and as `NOT NULL` in SQLite via Flyway `V3`, coalescing legacy `NULL`/blank rows to `"infer from objective"`; `continue_mission` updates may omit `definition_of_done` when inheriting the parent mission's non-blank value).
   `dispatch_outreach` enforces all-or-nothing pre-flight eligibility (rejecting immediately with the list of ineligible targets and zero persisted rows if any target is ineligible), creates a `missions` record and isolated per-chat `directives` rows in `data/envoy.db` (allowing per-target `objective`, `definition_of_done`, and `one_shot` overrides), schedules macro-staggered or urgency-accelerated wakes across `targets`, mints single-chat `/mcp/dialog` tokens via `mint_dialog_token(chat_id, ttl_sec)`, and opens each chat in that peer's authentic `StyleProfile` + `peer_card` voice.
2. **Async multi-turn resolution, one-shot auto-completion, & anti-completion-bias validation:**
   While a directive is active for `chat_id`, Envoy injects the directive's `objective` and `definition_of_done` (plus a `[ONE-SHOT]` marker when `one_shot == true`) into Block 2 of the prompt and conditionally exposes the non-terminal tool `record_directive_outcome(directive_id, status, summary, evidence_msg_id?)` (`confirmed | declined | tentative | needs_owner_input`), so the LLM can record the outcome and still finish the turn with a closing `send_message`, `send_reaction`, or `noop`.
   - For standard reply-awaiting directives (`one_shot == false`, default), `DialogTurnRunner` verifies in-memory against `CacheSession` snapshots that `evidence_msg_id` references a genuine `origin == 'peer'` message received after `directive.created_at`, rejecting premature self-completion on turn 1.
   - For fire-and-forget directives (`one_shot == true`, persisted in `directives.one_shot`), `DialogTurnRunner` deterministically resolves active `one_shot` directives for that `chat_id` as `"confirmed"` (`evidence_msg_id = null`) immediately after `send_message` queues (and `DraftResolutionService.approveDraft` resolves active `one_shot` directives once an approved `shadow_draft` sends)—never on `[human_takeover_active]`, `noop`, or `escalate_to_owner`—so completed one-shot messages are never repeated on subsequent turns.
3. **Deterministic mission completion, quorum policies, & multi-round coordination:**
   Missions support configurable `completion_mode` (`collect_all`, `require_all_confirmed`, `quorum_confirmed` / `first_confirmed`—which cancels unsent `scheduled_wakes` and flips already-messaged peers to a polite wrap-up directive once quorum is met) plus optional `continue_mission` rounds and incremental `directive_resolved` webhooks so Hermes can coordinate multi-phase scheduling without breaking single-chat isolation.
   Once a mission completes (or `deadline_at` arrives), Envoy posts a consolidated V2-signed `mission_completed` report (with a deterministic tally and structured per-contact `results[]`) to Hermes's `/webhooks/envoy` endpoint.

## Rejected Alternatives

- **Hardcoded Java `enum` of contact personas (`FRIEND`, `CLIENT`, `COLLEAGUE`):**
  Rejected in favor of data-driven YAML profiles + modifiers so new social/business tiers require zero code changes.
- **Swapping native JPEG blocks to text captions mid-session:**
  Rejected because mutating earlier turns in an active session invalidates the prompt prefix cache;
  text summaries are used only for Honcho and future cold-start sessions.
- **Calling `pause_autonomy` immediately after `send_message` on Soft-Stall:**
  Rejected because `tg-cadence` cancels `queued`/`in_progress` jobs on `pause_autonomy`, which would abort the stall bubble mid-typing.
- **Hermes messaging contacts directly via `tg-cadence` `/mcp` for group outreach:**
  Rejected because Hermes lacks per-chat session-pinned `StyleProfile` grounding, macro-staggered pickup scheduling, and stateful per-dialog follow-up tracking across asynchronous replies.
- **Peer-to-peer shared message board allowing Envoys to tag each other directly:**
  Rejected because peer messages are untrusted external input ([ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md));
  direct Envoy-to-Envoy triggering would enable lateral prompt injection across contact tiers and distributed negotiation races, whereas Hermes-as-Coordinator preserves strict single-chat isolation and owner calendar authority.
- **Two-tier cloud STT split (separate cheap cloud Whisper / `gpt-transcribe` tier vs. audio-native LLM tier):**
  Rejected for cloud defaults because late-2026 audio-native LLMs (Gemini 3 Flash) are both cheaper and stronger on conversational Russian/English code-switching without Whisper silence hallucinations;
  `SpeechToTextClient` remains an open SPI strictly for a future local `faster-whisper` benchmark on the deployment host.
- **On-demand `inspect_media(msg_id)` LLM tool for re-downloading historical photos:**
  Deferred to avoid tool bloat and OpenAI Chat Completions `role: "tool"` image-block incompatibility;
  active-session images remain verbatim in Block 3 and context-aware `summary_text` covers cold-start rebuilds.
- **Prompt-only nudging or globally relaxing `evidence_msg_id` for one-shot directives:**
  Rejected because `DialogTurnRunner` rejects `record_directive_outcome(status="confirmed")` without a post-directive `origin == 'peer'` message, and relaxing `evidence_msg_id` globally would defeat anti-completion-bias on reply-awaiting outreach;
  an explicit `one_shot` directive flag preserves strict peer-evidence validation on normal outreach while deterministically auto-resolving fire-and-forget sends.

## Consequences

Envoy handles voice, vision, quiet hours, stealth escalations, and multi-contact Hermes outreach missions cleanly while preserving `tg-cadence`'s read-receipt stealth, single-focus presence, and prompt-cache economics.
