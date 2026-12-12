---
description: Adopts Ordered Multi-Tool Write Batching across Envoy's turn runner, prompt representation, offline replay evaluator, and Admin Dashboard alongside Cadence Protocol v1.10 batch-wide interruption and sticker/reaction motor cadence, Flyway V11 turn_telemetry.executed_actions_json, and Block 4 time_since_last_message signaling.
---

# ADR 0016: Ordered Multi-Tool Write Batching and Cadence Protocol `v1.10`

## Status

Accepted (extends [ADR 0003](0003-memory-prompt-caching-and-honcho-isolation.md), [ADR 0005](0005-focus-pacing-and-cross-repo-delay-boundary.md), [ADR 0011](0011-cadence-v1-6-behavioral-takeover-blackouts-and-per-bubble-replies.md), [ADR 0013](0013-cadence-v1-8-multi-turn-excerpts-and-sticker-emoji-pragmatics.md), [ADR 0014](0014-dialog-representation-eval-and-ab-framework.md), [ADR 0015](0015-per-chat-reaction-pragmatics.md), and [`docs/cadence-protocol.md`](../cadence-protocol.md) under Cadence Protocol `v1.10`).

## Context

Empirical evaluation in [ADR 0014 §6](0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict) showed that `88%` (`30/34`) of prior grounded stickers and `100%` (`4/4`) of evaluated historical sticker turns occurred inside mixed `text + sticker` owner bursts, and authentic conversations routinely combine `send_reaction` + `send_message` or `send_message` + `send_sticker` in a single reply.
Because Envoy currently treats `send_message`, `send_sticker`, and `send_reaction` as mutually exclusive single-call terminal actions, the persona LLM cannot compose natural multi-modal replies without dropping either the sticker/reaction or the text.

A live-code audit across Envoy and sibling `tg-cadence` surfaced four structural requirements that must be solved coherently rather than patched ad hoc:

1. **Runner commit & error-recovery semantics (`DialogTurnRunner`):**
   Checking `hasPendingBurst(chatId)` on every write call inside a single `ASSISTANT` response causes a second write to return `preemptedOutcome()` and exit `executeTurnLoop` early after the first write is already queued on `tg-cadence`, dropping Block 3 appends and `turn_telemetry`.
   Conversely, failing the entire turn immediately on a trailing local validation error (for example, a typo'd `sticker_id` or future `send_media` failure after an opening text bubble) leaves the peer in an awkward half-completed state without letting the model recover cleanly.
2. **Cross-repo queue interruption & motor cadence (`tg-cadence` `v1.10`):**
   `tg-cadence`'s per-chat worker already executes FIFO and runs viewport holds asynchronously without blocking queued jobs, but its stale-queue `aborted_new_message` guard is hardcoded strictly to `send_message` (allowing trailing queued `send_sticker` or `send_reaction` jobs to fire even after an active `send_message` aborts on a new peer message), and `send_sticker` / `send_reaction` lack reading pauses, sticker-choosing presence (`SendMessageChooseStickerAction`), peer-typing yields, and inter-job beats.
3. **Telemetry cardinality & Dashboard visibility (`turn_telemetry`, `EnvoyMetrics`, `LiveMonitorTab`):**
   `EnvoyMetrics` attaches `terminal_action` as a Micrometer tag across 9 meters (requiring a bounded low-cardinality value), while operators inspecting `turn_telemetry`, `LiveMonitorTab`, and `PromptInspectorTab` need the exact ordered list of executed writes.
4. **Prompt representation & eval parity (`PromptAssembler`, `HistoricalReplayEvaluator`, `StyleTellAnalyzer`):**
   `PromptAssembler.renderColdStartHistory` currently drops grounded stickers from mixed owner bursts back into `USER` chunks, skips `chosen: true` reactions whenever an owner text reply follows, and merges consecutive authentic owner messages across multi-hour gaps into one `send_message`;
   `renderExcerptToolCalls` hoists all text before all stickers;
   and `HistoricalReplayEvaluator` / `StyleTellAnalyzer` overwrite or mutually exclude multi-write actions.

## Decision

### 1. Cadence Protocol `v1.10` Wire & Motor Contract (`tg-cadence` + Envoy)

Envoy upgrades [`docs/cadence-protocol.md`](../cadence-protocol.md) to `v1.10` (zero breaking RPC parameter changes; Envoy's existing `/mcp/dialog` signatures remain compatible while production multi-tool rollout requires `tg-cadence` `v1.10`):

1. **Per-chat FIFO execution, queued-job viewport continuity, & bridge-hold preemption:**
   - Queued jobs for a given `chat_id` execute strictly FIFO.
   - While another job is queued for `chat_id`, the connector keeps `in_chat` open without starting an idle post-job hold or offline teardown, and cancels any active post-job hold from an earlier completed job immediately when the next job begins.
2. **Batch-wide peer-message interruption & trailing-queue abort:**
   - Connectors MUST record enqueue-time peer sequence and apply stale-queue / pre-start `aborted_new_message` checks across **all** interruptible outbound write job types (`send_message`, `send_sticker`, `send_reaction`, `edit_message`, `delete_message` — excluding `mark_as_read`).
   - Whenever an active outbound write job exits with `aborted_new_message`, the connector MUST drain all trailing `queued` interruptible write jobs for that `chat_id` as `aborted_new_message` so orphaned stickers, reactions, or edits never fire after an aborted draft.
3. **Humanized `send_sticker`, `send_reaction`, & inter-job motor cadence:**
   - Add `"choosing_sticker"` to `MotorPhase` (`ReadChatResponse.motor_phase` and `daemon_activity.motor_phase`).
   - `send_sticker` applies a length-scaled `reading_pause` when `unread_chars > 0`, `yield_for_peer_typing()`, and a short interruptible sticker-choosing delay (e.g., `1.0–3.0s` with a `0.5–1.0s` motor-commit window) emitting native sticker-choosing status (`SendMessageChooseStickerAction`, reporting `motor_phase = "choosing_sticker"`, and best-effort `SendMessageCancelAction` on abort).
   - `send_reaction` applies a brief interruptible pause (reading pause when `unread_chars > 0` plus a short natural tap beat), and consecutive back-to-back queued jobs for the same `chat_id` apply a brief interruptible inter-job beat before executing the next job.

### 2. Composable Write Batching, Hybrid Prefix Execution, & Strict-Prefix Deduplication (`DialogTurnRunner`)

1. **Composable tool set & per-turn cap:**
   - Keep narrow flat-schema outbound tools (`send_message`, `send_sticker`, `send_reaction`, `edit_message`, `delete_message`, `mark_as_read`, and future `send_media` / `send_voice_note`) instead of a polymorphic wrapper tool.
   - Any ordered batch of tools from `ToolpackShaper.DIALOG_WRITE_TOOLS` may appear in a single `ASSISTANT` response (optionally preceded by non-terminal tools such as `record_directive_outcome`, `read_chat`, `recall_memory`, or `web_search`), executing sequentially in emitted order up to a hard per-turn runner safety cap of **`10`** executed write tool calls across all rounds in a turn (`MAX_WRITES_PER_TURN = 10`).
   - Non-write control terminals (`escalate_to_owner`, `noop`, `save_shadow_draft`) remain strictly exclusive within a single round:
     - Mixing writes with `escalate_to_owner` in the same round is rejected before committing any write (preserving Rule 6's atomic escalation boundary);
       however, if an earlier round already committed a partial write prefix and hit a tail error, a subsequent retry round MAY invoke `escalate_to_owner` so the model can hand off cleanly.
     - A trailing `noop` emitted after valid writes in the same round is ignored cleanly without cancelling or replacing the committed writes.
2. **Hybrid prefix pre-validation & retry on failed tail (Sub-option 1b):**
   - Before committing the first write in a round, scan the round's write calls `0..M-1` locally (validating required args, `bubbles` structure, `sticker_id ∈ session.groundedStickerIds()`, exclusive-terminal mixing, and remaining per-turn write cap `10`) to identify the longest valid contiguous prefix `0..P-1`.
   - **If `P == 0`:**
     commit nothing, return error `ToolResultPart`s for `0..M-1`, and continue to round `r+1` for a full retry.
   - **If `P == M`:**
     check pre-commit freshness (`context.isCancelled() || hasPendingBurst(chatId)`) and acquire `context.markCommitted()` once (if not already committed in an earlier retry round), execute `0..M-1` sequentially, and end the turn.
   - **If `1 <= P < M` (valid prefix + trailing local mistake):**
     commit and execute the valid prefix `0..P-1` sequentially with the intermediate `5.0s` bridge hold on `P-1`, return real `queued` results for `0..P-1`, return an error `ToolResultPart` for `P` with `"earlier_calls_already_queued": true` explicitly instructing the model not to repeat already-queued writes, mark `P+1..M-1` as skipped errors (preserving 1:1 `ToolUsePart` / `ToolResultPart` parity across all LLM providers), and allow round `r+1` so the model can fix the failed tail, call `escalate_to_owner`, or call `noop`.
   - **Once `context.markCommitted()` succeeds:**
     subsequent writes in the same turn MUST NOT abort with `preemptedOutcome()` on `hasPendingBurst(chatId)` (eliminating partial-commit dropped telemetry);
     mid-batch execution halts only on `context.isCancelled()` (`HUMAN_TAKEOVER`, `OPERATOR_CANCELLED`, `SHUTDOWN`) or a connector write-policy refusal (`[human_takeover_active]`, etc.).
3. **Strict-prefix deduplication across retry rounds:**
   - Maintain `committedWritesInTurn` as canonicalized `(toolName, normalizedArgs, jobId)` entries (normalizing default `mark_read: true`, trimmed strings, and canonical key order).
   - If a retry round `r+1` begins with an exact prefix matching `committedWritesInTurn`, do NOT re-send those calls to `tg-cadence`;
     return synthetic non-error `ToolResultPart`s `{"status": "already_queued", "deduplicated": true, "job_id": "<original_job_id>"}` for the matched prefix and execute only the net-new tail.
   - If a retry round yields zero net-new writes (all deduplicated or `noop`) after earlier writes already committed, end the turn cleanly recording the committed writes (never recording `noop` and never calling `trimEarlyReadHoldSafely`).
4. **Prompt rules & tool descriptions (`dm-runtime-rules.md`, `dialog-tools.yaml`):**
   - Update `src/main/resources/prompts/dm-runtime-rules.md` and `src/main/resources/tools/dialog-tools.yaml` to document ordered write batching cleanly (noting that outbound write tools may be emitted together in order in a single response, e.g. `send_reaction` + `send_message` or `send_message` + `send_sticker`, while remaining fire-and-forget and never mixed with `escalate_to_owner`).
   - Because `dialog-tools.yaml` changes, the main `architect` session MUST run `LlmLiveProviderContractTest` (`-Dgroups=live -DexcludedGroups=none`) before `/wrap-up` per [`AGENTS.md`](../../AGENTS.md).

### 3. Single Turn-Level Cumulative Pacing, Bridge Holds, & Full-Batch Drain

- **Cumulative saturating focus boost (once per turn):**
  - Compute focus and patience once per write batch rather than once per individual write call.
  - When any `send_message` is present, call `TurnPacingClassifier.classify(...)` once across all concatenated outbound text bubbles plus lightweight turn-context markers for batched stickers/reactions (e.g., `[sticker: <visual_summary>]`, `[reaction: <emoji>]`) so the classifier sees the full turn intent.
  - Compose focus boosts using `FocusPacingEngine`'s existing saturating formula `f' = 1 - (1 - f) * ∏(1 - b_i)`:
    one classifier-resolved `dwellBoost` if any `send_message` is present, a constant `sticker_boost` (derived from `ack_boost`, bounded to `[0, 1]`) per `send_sticker`, and `ack_boost` per `send_reaction` / `mark_as_read`.
- **Uniform turn patience & typing credit:**
  - Inject the single turn-level `effectivePatience` on every write job in the batch so `tg-cadence`'s patience-driven interruptions apply consistently across the entire batch.
  - Inject `typing_credit_sec` **only** when `send_message` is write index `0` in the batch (since `tg-cadence` cancels `early_read` pre-send typing when a non-`send_message` job starts first);
    pass the requested `mark_read` on write index `0` and `false` on subsequent writes `1..K-1`.
- **Bridge hold on intermediate writes & final-write survival hold:**
  - Pass a `5.0s` bridge hold (`hold_in_chat_sec = 5.0`, `offline_delay_sec = null`) on intermediate writes `0..P-2` (and on `P-1` when entering a retry round `1 <= P < M`), preventing viewport flicker if a fast earlier write finishes before the next HTTP `/mcp/dialog` request arrives while adding zero delay once the next job is queued.
  - Pass the single survival-sampled `(holdInChatSec, offlineDelaySec)` exclusively on the final write of a complete batch (`M-1`).
- **Full-batch outbound drain on subsequent turns:**
  - Widen `DialogTurnRunner.isActiveOutboundSendJob` to cover all active outbound write job types (`send_message`, `send_sticker`, `send_reaction`, `edit_message`, `delete_message`) and loop `awaitActiveOutboundSendAndRefreshRead` until no active write job remains (bounded by the existing `outboundSendWaitTimeout` budget).

### 4. Flyway `V11` Telemetry Schema, Bounded Metrics, & Dashboard Badges (Design B1)

- **SQLite migration (`V11__turn_telemetry_actions.sql`):**
  - `ALTER TABLE turn_telemetry ADD COLUMN executed_actions_json TEXT;` (nullable; existing `V1`–`V10` rows remain lossless and fall back on read to `List.of(terminalAction)`).
  - Ungrounded backlog items that previously referenced `V11` (the provider-backed model picker) shift to `V12`.
- **Honest low-cardinality `terminal_action` + ordered `executed_actions`:**
  - Single-action turns keep exact `terminal_action` values (`"send_message"`, `"send_sticker"`, `"send_reaction"`, `"edit_message"`, `"delete_message"`, `"mark_as_read"`, `"save_shadow_draft"`, `"escalate_to_owner"`, `"noop"`, `"aborted_*"`) and store `[terminalAction]` in `executed_actions_json`.
  - Any turn executing `>= 2` write tools records `terminal_action = "write_batch"` (preserving strict low cardinality across all 9 `EnvoyMetrics` Prometheus meters) and stores the exact ordered list of executed write names in `executed_actions_json` (for example, `["send_reaction", "send_message", "send_sticker"]`).
- **Admin REST API & Dashboard UI (human-authorized):**
  - Add additive `@JsonProperty("executed_actions") List<String> executedActions` to `TurnDecisionSummary` (`com.impatient0.envoy.admin.livemonitor.dto.TurnDecisionSummary`) and `LastPromptSnapshotStore.LastPromptSnapshot` (mirrored in `frontend/src/api/types.ts`).
  - Update `frontend/src/features/contacts/LiveMonitorTab.tsx` (Recent Turn Events) and `frontend/src/features/contacts/PromptInspectorTab.tsx` to render inline badges for each entry in `executed_actions` (falling back to `[terminal_action]`), and fix the pre-existing `LiveMonitorTab.tsx` badge tone mapping so outbound write tools (`send_message`, `send_sticker`, `send_reaction`, `edit_message`, `delete_message`, `mark_as_read`, `write_batch`) use `'ok'`, `save_shadow_draft` uses `'override'`, and `escalate_to_owner` uses `'warn'`.

### 5. Chronological Multi-Tool Prompt Representation, Block 4 `time_since_last_message`, & `ReplayEvalCli` Parity

1. **Block 3 `v4` bounded-tail cold-start history (`PromptAssembler.renderColdStartHistory`):**
   - Break consecutive authentic `owner (human)` runs whenever `(ts[k] - ts[k-1]) >= GAP_ANNOTATION_THRESHOLD_SEC` (`300s`), emitting a synthetic `USER` `<new_messages>\n[time gap: ...]\n</new_messages>` turn between distinct owner bursts so messages separated by long silences (for example, `23:17 good night` and `09:04 good morning`) never merge into one burst.
   - Within each uninterrupted authentic owner burst (no intervening peer message and intra-burst gaps `< 300s`), emit **one single `ASSISTANT` message containing ordered synthetic `ToolUsePart`s (`synthetic = true`)** paired with **one `TOOL_RESULT` message containing matching `ToolResultPart`s**:
     - When the preceding peer burst carries authentic owner-chosen reactions (`chosen == true`) and `send_reaction` is active, strip `chosen` from those peer lines and prepend synthetic `send_reaction` calls to that owner turn's `ASSISTANT` batch.
     - Preserve chronological order across contiguous text runs (`send_message`) and grounded stickers (`send_sticker`) inside the owner burst (for example, `[send_reaction, send_message, send_sticker]` or `[send_message, send_sticker, send_message]`), leaving non-grounded media in `USER` chunks.
   - Keep pure reaction-only turns and standalone sticker turns as their own distinct `ASSISTANT` + `TOOL_RESULT` turns, and keep prior `origin = "daemon"` messages inside `USER` chunks per [ADR 0012](0012-prompt-overhaul-and-llm-curated-style-profiles.md) and [ADR 0014 §6](0014-dialog-representation-eval-and-ab-framework.md#6-empirical-e2c-sweep-results--locked-e2d-promotion-verdict).
   - Verify multi-tool synthetic `ASSISTANT` serialization across native Gemini, OpenAI-compatible Gemini, Anthropic, and OpenRouter via a dedicated multi-tool test case in `src/test/java/com/impatient0/envoy/llm/LlmLiveProviderContractTest.java`.
2. **Block 2 `v2` tool-call excerpts (`PromptAssembler.renderExcerptToolCalls`):**
   - Preserve exact chronological order across contiguous text runs (`send_message`) and grounded stickers (`send_sticker`) inside each owner group instead of hoisting all text bubbles before all stickers.
3. **Block 4 idle silence signaling (`PromptAssembler.buildBlock4VolatileSuffix`):**
   - Emit `time_since_last_message: <duration>` inside uncached Block 4 `<turn_state>` whenever `(now - lastMessageTimestamp) >= GAP_ANNOTATION_THRESHOLD_SEC` (`5 min`) and either no new messages arrived on this wake (proactive/mission wake or operator Force Wake into an idle chat) or Block 3 ends on a synthetic `v4` `ASSISTANT` turn whose timestamp is not printed on the `ToolUsePart`.
   - Keeping silence signaling in ephemeral Block 4 avoids Breakpoint 3 cache invalidation and avoids polluting `CacheSession.appendOnlyHistory()` with stale clock-tick entries.
4. **`ReplayEvalCli`, `StyleTellAnalyzer`, & `ReplayDiffHtmlRenderer` parity:**
   - Accumulate all executed writes in a turn inside `HistoricalReplayEvaluator` (supporting hybrid prefix execution and strict-prefix dedup parity), emit multi-tool teacher-forced batches in `advanceTeacherForcedBlock3`, add additive backward-compatible batch fields (`envoy_executed_actions`, `envoy_reactions`, `envoy_sticker_ids`) alongside existing scalar fields on `ReplayReport.TurnResult`, score text/reaction/sticker actions independently in `StyleTellAnalyzer` (removing `if / else if` mutual exclusion), and render multi-action turns cleanly in Markdown and interactive HTML comparison artifacts.

### 6. `shadow_draft` Scope Boundary

- Keep `shadow_draft` mode strictly text-only (`save_shadow_draft(bubbles: string[], notes?)`), leaving `shadow_drafts`, `DraftResolutionService`, [`docs/owner-control-protocol.md`](../owner-control-protocol.md), [`skills/envoy/SKILL.md`](../../skills/envoy/SKILL.md), and `LiveMonitorTab` shadow draft cards untouched.
- This avoids low-ROI draft schema churn and prevents contract collision with the queued Owner Control Protocol `v2` tool-surface consolidation (`resolve_draft`).

## Rejected Alternatives

- **Replacing `send_message`, `send_sticker`, and `send_reaction` with a single polymorphic `send_content` tool:**
  Rejected because nested discriminated union schemas degrade tool-call reliability across OpenRouter, Anthropic, and Gemini constrained decoders, whereas narrow flat-schema tools compose naturally via standard multi-tool responses and stay extensible for future `send_media` / `send_voice_note` tools.
- **Full-batch upfront rejection (discarding valid prefix `0..P-1` when call `P` fails local validation) or terminating immediately on `1 <= P < M` (Sub-option 1a):**
  Rejected because discarding an entire valid turn on one trailing mistake wastes latency/tokens, while terminating immediately after a partial prefix strands the peer in awkward half-completed turns (e.g., announcing an attachment before a failed follow-up call);
  hybrid prefix execution with round `r+1` retry plus strict-prefix deduplication recovers cleanly without risking duplicate sends.
- **Overloading `turn_telemetry.terminal_action` with `+`-joined composite strings or arbitrary primary-action precedence:**
  Rejected because `+`-joined strings complicate SQL filtering and risk high-cardinality metric tags, while primary-action precedence hides batching frequency from `EnvoyMetrics`;
  `terminal_action = "write_batch"` plus Flyway `V11` `executed_actions_json` is honest, bounded in Prometheus, and backwards-compatible for all single-action turns.
- **Injecting synthetic `USER` `[time gap]` messages into cached Block 3 on idle proactive or Force Wakes:**
  Rejected because mutating Block 3 for ephemeral clock ticks invalidates Breakpoint 3 caching and leaves stale gap entries in `CacheSession` if the wake resolves to `noop`;
  emitting `time_since_last_message` in uncached Block 4 `<turn_state>` solves both idle wakes and trailing `v4` synthetic turns cleanly.
- **Expanding `shadow_draft` to preview and execute batched stickers/reactions in this milestone:**
  Rejected as low ROI and a direct contract collision with the queued Owner Control Protocol `v2` consolidation (`resolve_draft`).

## Consequences

- Envoy unlocks authentic multi-modal replies (`reaction + text`, `text + sticker`, `text + sticker + text`, etc.) in a single LLM turn under one commit lock, one cumulative pacing calculation, and seamless `5.0s` bridge holds.
- Sibling `tg-cadence` `v1.10` closes the cross-repo interruption and motor-cadence gaps (batch-wide `aborted_new_message` queue draining, `SendMessageChooseStickerAction` choosing delay, and inter-job beats);
  Envoy Wave 1–2 slices (`B1`–`B3`) can be implemented and unit/WireMock-tested immediately against existing `DialogClient` contracts, while production rollout waits for `tg-cadence` `v1.10`.
- `V11__turn_telemetry_actions.sql` cleanly records full ordered action lists for `LiveMonitorTab` and `PromptInspectorTab` while keeping `EnvoyMetrics` low-cardinality;
  future ungrounded migrations (such as the provider-backed model picker) start at `V12`.
