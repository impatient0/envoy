export type AuthMethod = 'cookie' | 'bearer';

export interface SessionResponse {
  authenticated: boolean;
  auth_method?: AuthMethod | null;
  expires_at?: string | null;
}

export interface Telemetry24h {
  turn_count: number;
  input_tokens: number;
  output_tokens: number;
  reasoning_tokens: number;
  cache_creation_input_tokens: number;
  cache_read_input_tokens: number;
  cache_hit_ratio: number;
  cost_rub: number;
  cost_usd: number;
}

export interface AdminStatusResponse {
  timestamp: string;
  active_cache_sessions: number;
  active_dialog_actors: number;
  pending_wakes: number;
  pending_shadow_drafts: number;
  active_missions: number;
  telemetry_24h: Telemetry24h;
  policy_overrides_count: number;
  quarantined_overrides_count: number;
  ui_enabled: boolean;
}

export type ScopeType = 'defaults' | 'primary_profile' | 'modifier' | 'chat';

export type SourceTier =
  | 'default'
  | 'profile'
  | 'modifier'
  | 'yaml_chat_override'
  | 'sqlite_override';

export type JsonValue = string | number | boolean | null | JsonValue[] | { [key: string]: JsonValue };

export interface FieldMetadata {
  field_path: string;
  type:
    | 'boolean'
    | 'integer'
    | 'long'
    | 'double'
    | 'string'
    | 'string_allow_blank'
    | 'duration'
    | 'string_list'
    | 'availability_windows'
    | 'policy_mode'
    | 'reasoning_effort'
    | 'cache_ttl'
    | 'media_action';
  enum_values?: string[] | null;
  mcp_writable: boolean;
  description?: string | null;
}

export interface FieldProvenance {
  field_path: string;
  effective_value?: JsonValue;
  baseline_value?: JsonValue;
  source_tier?: SourceTier | null;
  overridden: boolean;
  updated_at?: string | null;
  updated_by?: string | null;
  quarantined: boolean;
  quarantine_reason?: string | null;
}

export interface ScopeProvenance {
  scope_type: ScopeType;
  scope_key: string;
  fields: FieldProvenance[];
  description?: string | null;
}

export interface ResolvedChatProvenance {
  chat_id: number;
  tags: string[];
  primary_profile: string;
  applied_modifiers: string[];
  fields: FieldProvenance[];
}

export interface QuarantineWarning {
  scope_type: ScopeType | string;
  scope_key: string;
  field_path: string;
  value_json: string;
  reason: string;
  updated_at: string;
  updated_by: string;
}

export interface PoliciesOverviewResponse {
  quarantine_warnings: QuarantineWarning[];
  defaults: ScopeProvenance;
  primary_profiles: Record<string, ScopeProvenance>;
  modifiers: Record<string, ScopeProvenance>;
  chat_overrides: Record<string, ScopeProvenance>;
  toolpacks: Record<string, string[]>;
  schema: Record<ScopeType, FieldMetadata[]>;
}

export interface PolicyReloadResponse {
  reloaded: boolean;
  changed: boolean;
  primary_profiles: number;
  modifiers: number;
  chat_overrides: number;
  reloaded_at?: string | null;
  error?: string | null;
  quarantine_warnings: QuarantineWarning[];
}

export interface ContactSummary {
  chat_id: number;
  configured: boolean;
  tags: string[];
  policy_profile: string;
  policy_mode: string;
  effective_mode: string;
  temporary_autonomy_active: boolean;
  autonomy_paused: boolean;
  display_name?: string | null;
  username?: string | null;
  mode_override?: string | null;
  external_peer_id?: string | null;
  autonomy_paused_reason?: string | null;
  paused_at?: string | null;
  unread_count?: number | null;
  last_message_at?: number | null;
  availability_windows: string[];
  allow_emergency_quiet_hours_bypass: boolean;
  instructions_override?: string[] | null;
  overridden_fields?: string[] | null;
  volume_7d_chars?: number | null;
  volume_7d_text_chars?: number | null;
  volume_7d_transcript_chars?: number | null;
}

export interface ContactListResponse {
  contacts: ContactSummary[];
  favorite_chat_ids?: number[];
}

export interface FavoriteContactsResponse {
  chat_ids: number[];
}

export interface ContactDetailResponse {
  contact: ContactSummary;
  provenance: ResolvedChatProvenance;
  effective_honcho_peer_id?: string | null;
  default_honcho_peer_id?: string | null;
}

export interface ContactPatchRequest {
  tags?: string[];
  external_peer_id?: string;
  clear_external_peer_id?: boolean;
  mode_override?: string;
  clear_mode_override?: boolean;
}

export interface PromptUsageSummary {
  input_tokens: number;
  output_tokens: number;
  cache_creation_input_tokens: number;
  cache_read_input_tokens: number;
  reasoning_tokens: number;
  cost_usd?: number | null;
}

export interface PromptOriginSource {
  source_id: string;
  label: string;
  kind: 'static' | 'yaml' | 'db' | 'runtime' | string;
}

export interface PromptTextSpan {
  text: string;
  source_id?: string | null;
}

export interface PromptTextBlock {
  text: string;
  estimated_tokens: number;
  cached: boolean;
  spans?: PromptTextSpan[] | null;
}

export interface PromptSanitizedPart {
  type: 'text' | 'image' | 'audio' | 'tool_use' | 'tool_result';
  text?: string | null;
  mime_type?: string | null;
  approx_bytes?: number | null;
  tool_name?: string | null;
  tool_use_id?: string | null;
  arguments_json?: string | null;
  is_error?: boolean | null;
}

export interface PromptSanitizedMessage {
  role: 'user' | 'assistant' | 'tool_result' | string;
  parts: PromptSanitizedPart[];
  reasoning_content?: string | null;
}

export interface PromptHistoryBlock {
  messages: PromptSanitizedMessage[];
  message_count: number;
  estimated_tokens: number;
  cached: boolean;
  has_binary_media_placeholders: boolean;
}

export interface LastPromptSnapshot {
  chat_id: number;
  assembled_at: string;
  session_key?: string | null;
  policy_profile: string;
  mode: string;
  model: string;
  cache_ttl: string;
  reasoning_effort: string;
  tool_names: string[];
  tool_rounds: number;
  terminal_action: string;
  executed_actions?: string[] | null;
  usage: PromptUsageSummary;
  block1: PromptTextBlock;
  block2: PromptTextBlock;
  block3: PromptHistoryBlock;
  block4: PromptTextBlock;
  total_estimated_tokens: number;
  sources?: PromptOriginSource[] | null;
  field_origins?: Record<string, string> | null;
}

export interface ContactPromptResponse {
  chat_id: number;
  available: boolean;
  snapshot?: LastPromptSnapshot | null;
}

/* ---------- Pacing Curve Fitting & Auto-Fit Workbench (ADR 0008 §3–§4) ---------- */

export type PacingScopeType = 'defaults' | 'primary_profile' | 'chat';

export type SufficiencyLevel = 'good' | 'low_confidence' | 'insufficient';

export interface PacingSufficiencyReport {
  level: SufficiencyLevel;
  auto_fit_recommended: boolean;
  warning_message?: string | null;
  chats: number;
  clean_reply_pairs: number;
}

export interface PacingSampleSummary {
  sampled_chats: number;
  chats_with_clean_history: number;
  chats_with_clean_pairs: number;
  raw_messages: number;
  retained_messages: number;
  clean_human_sessions: number;
  excluded_daemon_sessions: number;
  excluded_span_ms: number;
  clean_reply_pairs: number;
  used_untagged_fallback: boolean;
  fallback_message?: string | null;
  truncated: boolean;
  fetched_at: string;
}

export interface PacingMacroState {
  engagement: number;
  eagerness: number;
  custom_raw_mix: boolean;
  cold_min_delay_sec?: number | null;
  cold_max_delay_sec?: number | null;
}

export interface PacingQuantileSummary {
  count: number;
  p10?: number | null;
  p25?: number | null;
  p50?: number | null;
  p75?: number | null;
  p90?: number | null;
}

export interface PacingRegimeBreakdown {
  in_chat: number;
  warm: number;
  cold: number;
  quiet_clamped: number;
}

export interface PacingEcdfPoint {
  t_sec: number;
  cdf: number;
}

export interface PacingEcdfSeries {
  human: PacingEcdfPoint[];
  simulated: PacingEcdfPoint[];
}

export interface PacingMetricsSummary {
  simulated_turns: number;
  simulated_quantiles: PacingQuantileSummary;
  ks_distance: number;
  log10_wasserstein1: number;
  loss: number;
  online_duty_cycle: number;
  regime_breakdown: PacingRegimeBreakdown;
}

export interface SimulationPeerMessagePoint {
  msg_id: number;
  ts_ms: number;
  char_len: number;
}

export interface SimulationHumanReplyPoint {
  peer_ts_ms: number;
  reply_ts_ms: number;
  delay_sec: number;
  origin: string;
}

export interface SimulationContactInfo {
  chat_id: number;
  display_name: string;
  profile: string;
  tags: string[];
  availability_windows: string[];
  peer_messages: SimulationPeerMessagePoint[];
  human_replies: SimulationHumanReplyPoint[];
}

export interface SimulationTurnTrace {
  turn_index: number;
  burst_msg_count: number;
  unread_chars: number;
  outgoing_bubble_count: number;
  first_arrival_ms: number;
  last_arrival_ms: number;
  burst_settled_ms: number;
  wake_planned_ms: number;
  turn_start_ms: number;
  pickup_delay_sec: number;
  quiet_hours_clamped: boolean;
  daemon_in_chat_at_settle: boolean;
  daemon_in_chat_at_turn_start: boolean;
  early_read: boolean;
  read_at_ms: number;
  llm_done_at_ms: number;
  typing_start_at_ms: number;
  first_reply_at_ms: number;
  send_complete_at_ms: number;
  focus_before_settle: number;
  focus_at_settle: number;
  focus_at_turn_start: number;
  focus_after_send: number;
  dwell_level: string;
  dwell_boost: number;
  patience_level: string;
  patience_value: number;
  hold_in_chat_sec: number;
  viewport_open_until_ms: number;
  offline_delay_sec: number;
  online_start_ms: number;
  online_end_ms: number;
  time_to_read_sec: number;
  time_to_first_reply_sec: number;
  regime: 'in_chat' | 'warm' | 'cold' | 'quiet_clamped' | string;
}

export interface SimulationFocusKnot {
  ts_ms: number;
  focus_before: number;
  focus_after: number;
  event: string;
}

export interface SimulationTimeInterval {
  start_ms: number;
  end_ms: number;
}

export interface SimulationChatTrace {
  chat_id: number;
  profile: string;
  turns: SimulationTurnTrace[];
  focus_knots: SimulationFocusKnot[];
  in_chat_intervals: SimulationTimeInterval[];
  online_intervals: SimulationTimeInterval[];
}

export interface SimulationScenarioTrace {
  label: string;
  simulated_turns: number;
  online_duty_cycle: number;
  chats: SimulationChatTrace[];
}

export interface SimulationTrace {
  db_path: string;
  policies_path: string;
  timezone: string;
  seed: number;
  llm_latency_sec: number;
  focus_half_life_sec: number;
  default_patience: number;
  observation_start_ms: number;
  observation_end_ms: number;
  contacts: SimulationContactInfo[];
  scenarios: SimulationScenarioTrace[];
}

export interface PacingSimulateRequest {
  scope_type: PacingScopeType;
  scope_key: string;
  lookback_days?: number | null;
  seed?: number;
  pool_seeds?: number;
  llm_latency_sec?: number;
  candidate_overrides?: Record<string, JsonValue>;
  include_trace?: boolean;
  trace_chat_id?: number | null;
  refresh_history?: boolean;
}

export interface PacingSimulateResponse {
  scope_type: PacingScopeType;
  scope_key: string;
  lookback_days?: number | null;
  seed: number;
  pool_seeds: number;
  sufficiency: PacingSufficiencyReport;
  sample_summary: PacingSampleSummary;
  current_macros: PacingMacroState;
  human_quantiles: PacingQuantileSummary;
  simulated_quantiles: PacingQuantileSummary;
  ks_distance: number;
  log10_wasserstein1: number;
  loss: number;
  simulated_turns: number;
  online_duty_cycle: number;
  regime_breakdown: PacingRegimeBreakdown;
  ecdf: PacingEcdfSeries;
  trace?: SimulationTrace | null;
}

export interface PacingAutoFitRequest {
  scope_type: PacingScopeType;
  scope_key: string;
  lookback_days?: number | null;
  seed?: number;
  pool_seeds?: number;
  llm_latency_sec?: number;
  candidate_overrides?: Record<string, JsonValue>;
  fit_focus?: boolean;
  refresh_history?: boolean;
}

export interface PacingAutoFitResponse {
  scope_type: PacingScopeType;
  scope_key: string;
  lookback_days?: number | null;
  seed: number;
  pool_seeds: number;
  fit_focus: boolean;
  sufficiency: PacingSufficiencyReport;
  sample_summary: PacingSampleSummary;
  current_macros: PacingMacroState;
  proposed_overrides: Record<string, JsonValue>;
  proposed_macros: PacingMacroState;
  baseline_loss: number;
  fitted_loss: number;
  evaluations: number;
  duration_ms: number;
  converged: boolean;
  before_metrics: PacingMetricsSummary;
  after_metrics: PacingMetricsSummary;
  ecdf_before: PacingEcdfSeries;
  ecdf_after: PacingEcdfPoint[];
}

// ---------------------------------------------------------------------------
// Live Contact Monitor & Control Plane (ADR 0009 §2–§3)
// ---------------------------------------------------------------------------

export type TurnPhaseKind =
  | 'READING_CHAT'
  | 'PROCESSING_MEDIA'
  | 'CALLING_LLM'
  | 'EXECUTING_TOOL'
  | 'ESCALATING';

export interface ActiveTurnPhase {
  phase: TurnPhaseKind | string;
  round?: number | null;
  tool_name?: string | null;
  started_at?: string | null;
}

export interface PendingBurstSnapshot {
  chat_id: number;
  message_count: number;
  earliest_at?: string | null;
  latest_at?: string | null;
  scheduled_settle_at?: string | null;
  typing_expires_at?: string | null;
  extended_by_typing: boolean;
}

export interface FocusSnapshot {
  focus: number;
  min_pickup_sec: number;
  max_pickup_sec: number;
  expected_hold_sec: number;
}

export interface PendingWakeSummary {
  id?: number | null;
  chat_id: number;
  reason: string;
  urgency: string;
  wake_at: string;
  raw_wake_at?: string | null;
  quiet_hours_clamped: boolean;
  clamp_reason?: 'quiet_hours' | 'takeover_blackout' | 'both' | null;
  created_at?: string | null;
}

export interface WarmSessionSummary {
  session_key: string;
  last_active_at?: string | null;
  expires_at?: string | null;
  turn_count: number;
  wake_baseline_tokens: number;
  estimated_tokens: number;
  last_reconciled_msg_id: number;
  expired: boolean;
}

export interface PendingDraftSummary {
  draft_id: string;
  chat_id: number;
  bubbles: string[];
  notes?: string | null;
  trigger_msg_id?: number | null;
  created_at?: string | null;
}

export interface ActiveDirectiveSummary {
  directive_id: string;
  mission_id?: string | null;
  instruction: string;
  definition_of_done?: string | null;
  one_shot: boolean;
  wrap_up_only: boolean;
  temporary_autonomy: boolean;
  deadline_at?: string | null;
  created_at?: string | null;
}

export interface TurnDecisionSummary {
  id?: number | null;
  session_key?: string | null;
  policy_profile?: string | null;
  model?: string | null;
  cache_ttl?: string | null;
  terminal_action: string;
  executed_actions?: string[] | null;
  input_tokens: number;
  output_tokens: number;
  cache_creation_input_tokens: number;
  cache_read_input_tokens: number;
  reasoning_tokens: number;
  tool_rounds: number;
  cost_usd?: number | null;
  cost_rub?: number | null;
  latency_ms: number;
  focus_after?: number | null;
  hold_in_chat_sec?: number | null;
  pacing_dwell?: string | null;
  pacing_patience?: number | null;
  pacing_llm_classified?: boolean | null;
  created_at?: string | null;
}

export type TurnEventKind = 'interruption' | 'error';

export interface TurnEvent {
  kind: TurnEventKind;
  code: string;
  message: string;
  at: string;
}

export interface OutboundBubble {
  text: string;
  reply_to_msg_id?: number | null;
}

export interface OutboundJobRecord {
  job_id: string;
  chat_id: number;
  job_type?: string | null;
  bubbles?: OutboundBubble[] | null;
  status: string;
  sent_msg_ids?: number[] | null;
  error?: string | null;
  created_at?: number | null;
  updated_at?: number | null;
}

export interface AbortedDraftSummary {
  job_id?: string | null;
  status?: string | null;
  sent_bubbles?: string[] | null;
  unsent_bubbles?: string[] | null;
}

export interface ConnectorLiveState {
  reachable: boolean;
  error?: string | null;
  display_name?: string | null;
  username?: string | null;
  online_status?: string | null;
  last_seen?: number | null;
  is_typing: boolean;
  unread_count: number;
  daemon_in_chat: boolean;
  last_daemon_in_chat_at?: number | null;
  human_active_in_chat_recently: boolean;
  human_takeover_until?: number | null;
  last_human_message_at?: number | null;
  active_outbound_job?: OutboundJobRecord | null;
  last_aborted_draft?: AbortedDraftSummary | null;
  daemon_typing?: boolean;
  motor_phase?: string | null;
  viewport_hold_remaining_sec?: number | null;
}

export interface ActiveChatSummary {
  chat_id: number;
  tags: string[];
  policy_profile: string;
  policy_mode: string;
  effective_mode: string;
  temporary_autonomy_active: boolean;
  autonomy_paused: boolean;
  autonomy_paused_reason?: string | null;
  state: string;
  active_turn: boolean;
  pending_coordinator_count: number;
  active_phase?: ActiveTurnPhase | null;
  pending_burst?: PendingBurstSnapshot | null;
  next_pending_wake_at?: string | null;
  next_wake_quiet_hours_clamped: boolean;
  pending_wake_count: number;
  pending_draft_count: number;
  active_directive_count: number;
  warm_session: boolean;
  focus: number;
  last_noop_reason?: string | null;
  last_noop_at?: string | null;
  last_error?: string | null;
  last_error_at?: string | null;
  last_interruption?: string | null;
  last_interruption_at?: string | null;
  daemon_in_chat?: boolean;
  daemon_typing?: boolean;
  motor_phase?: string | null;
  sending_outbound?: boolean;
  viewport_hold_remaining_sec?: number | null;
  composing_hold_active?: boolean;
  takeover_blackout_until?: string | null;
  takeover_blackout_reason?: string | null;
}

export interface GlobalLiveSummaryResponse {
  timestamp: string;
  active_chats: ActiveChatSummary[];
  pending_wakes: PendingWakeSummary[];
  pending_drafts: PendingDraftSummary[];
}

export interface ContactLiveSnapshot {
  chat_id: number;
  timestamp: string;
  configured: boolean;
  tags: string[];
  policy_profile: string;
  policy_mode: string;
  effective_mode: string;
  temporary_autonomy_active: boolean;
  mode_override?: string | null;
  external_peer_id?: string | null;
  autonomy_paused: boolean;
  autonomy_paused_reason?: string | null;
  paused_at?: string | null;
  typing_patience_baseline: number;
  state: string;
  active_turn: boolean;
  pending_coordinator_count: number;
  active_phase?: ActiveTurnPhase | null;
  focus: FocusSnapshot;
  pending_burst?: PendingBurstSnapshot | null;
  peer_typing?: boolean;
  peer_typing_expires_at?: string | null;
  composing_hold_active?: boolean;
  composing_hold_expires_at?: string | null;
  pending_wakes: PendingWakeSummary[];
  warm_session?: WarmSessionSummary | null;
  pending_drafts: PendingDraftSummary[];
  active_directives: ActiveDirectiveSummary[];
  recent_decisions: TurnDecisionSummary[];
  recent_events?: TurnEvent[];
  prompt_snapshot_available: boolean;
  last_noop_reason?: string | null;
  last_noop_at?: string | null;
  last_error?: string | null;
  last_error_at?: string | null;
  last_interruption?: string | null;
  last_interruption_at?: string | null;
  connector: ConnectorLiveState;
  takeover_blackout_until?: string | null;
  takeover_blackout_reason?: string | null;
}

export interface MediaMetadata {
  mime_type?: string | null;
  file_name?: string | null;
  size_bytes?: number | null;
  duration_sec?: number | null;
  width?: number | null;
  height?: number | null;
}

export interface MessageReaction {
  emoticon?: string | null;
  count?: number | null;
}

export interface MediaEnrichment {
  media_type?: string | null;
  mime_type?: string | null;
  duration_sec?: number | null;
  transcript?: string | null;
  tone_note?: string | null;
  summary_text?: string | null;
  extracted_text?: string | null;
}

export interface LiveChatMessage {
  msg_id: number;
  sender_id?: number | null;
  is_outgoing: boolean;
  origin: 'peer' | 'human' | 'daemon' | string;
  text?: string | null;
  media_type?: string | null;
  media_meta?: MediaMetadata | null;
  reply_to_msg_id?: number | null;
  timestamp: number;
  edited_at?: number | null;
  deleted_at?: number | null;
  reactions?: MessageReaction[] | null;
  ingested_at?: number | null;
  media_enrichment?: MediaEnrichment | null;
}

export interface ContactMessagesPage {
  chat_id: number;
  display_name?: string | null;
  username?: string | null;
  unread_count: number;
  daemon_in_chat: boolean;
  last_daemon_in_chat_at?: number | null;
  human_active_in_chat_recently: boolean;
  human_takeover_until?: number | null;
  last_human_message_at?: number | null;
  has_more: boolean;
  next_before_msg_id?: number | null;
  next_after_msg_id?: number | null;
  active_outbound_job?: OutboundJobRecord | null;
  last_aborted_draft?: AbortedDraftSummary | null;
  messages: LiveChatMessage[];
}

export interface ForceWakeResult {
  chat_id: number;
  dispatched: boolean;
  source: string;
  wake_id?: number | null;
  steering_hint_applied: boolean;
}

export interface CancelTurnResult {
  chat_id: number;
  cancelled_burst: boolean;
  cancelled_wakes: number;
  cancelled_in_flight_turn: boolean;
  cancelled_outbound_job: boolean;
  outbound_cancel_error?: string | null;
}

export interface SessionEvictResult {
  chat_id: number;
  evicted: boolean;
}

export interface ComposeHoldResult {
  chat_id: number;
  active: boolean;
  expires_at?: string | null;
  ttl_sec: number;
  cancelled_in_flight_turn: boolean;
}

export interface SendHumanMessageResult {
  chat_id: number;
  msg_id: number;
  timestamp: number;
  origin: string;
  cancelled_jobs: number;
  cancelled_burst: boolean;
  cancelled_wakes: number;
  auto_unpaused: boolean;
}

export interface ApproveDraftResult {
  draft_id: string;
  chat_id: number;
  status: string;
  job_id: string;
  job_status: string;
  queue_position: number;
  bubbles_count: number;
  bubbles: string[];
}

export interface DiscardDraftResult {
  draft_id: string;
  chat_id: number;
  status: string;
}

export interface ClearTakeoverBlackoutResult {
  chat_id: number;
  cleared: boolean;
  reclamped_wakes: number;
}

/* ---------- Curated Style Profile Inspector & Editor (ADR 0012 §3 / Slice S4) ---------- */

export interface StyleMetrics {
  mean_bubbles: number;
  median_bubble_chars: number;
  lowercase_frac: number;
  trailing_period_frac: number;
  emoji_rate: number;
  sticker_share: number;
  reaction_rate: number;
}

export interface StyleMessageReaction {
  emoji: string;
  count: number;
  chosen?: boolean;
}

export interface StyleCandidateMessage {
  msg_id: number;
  role: 'owner' | 'peer' | string;
  timestamp: number;
  text?: string | null;
  reply_to_msg_id?: number | null;
  media_type?: string | null;
  sticker_emoji?: string | null;
  reactions?: StyleMessageReaction[];
}

export interface CuratedStyleExcerpt {
  snippet_id: string;
  slot: string;
  why?: string | null;
  messages: StyleCandidateMessage[];
}

export interface CuratedStyleProfile {
  pragmatic_notes: string[];
  excerpts: CuratedStyleExcerpt[];
  top_emojis: string[];
  top_reactions: string[];
}

export type StyleProfileStatus = 'ready' | 'refreshing' | 'failed' | 'none' | string;

export interface ContactStyleProfileResponse {
  chat_id: number;
  available: boolean;
  status: StyleProfileStatus;
  curated?: CuratedStyleProfile | null;
  metrics?: StyleMetrics | null;
  source_sample_turns: number;
  source_latest_msg_id?: number | null;
  curated_model?: string | null;
  curated_at?: string | null;
  pinned: boolean;
  updated_at?: string | null;
}

export interface StyleProfileExcerptSelection {
  snippet_id: string;
  msg_ids: number[];
}

export interface StyleProfileUpdateRequest {
  pragmatic_notes?: string[];
  excerpts?: StyleProfileExcerptSelection[];
  pinned?: boolean;
}

/* ---------- Per-Chat Sticker, Emoji & Reaction Pragmatics (ADR 0013 §3.4, ADR 0015 §3.4) ---------- */

export interface PragmaticsStickerEntry {
  sticker_id: string;
  sticker_set_name?: string | null;
  sticker_emoji?: string | null;
  animated: boolean;
  owner_send_count: number;
  visual_summary?: string | null;
  when_to_use?: string | null;
  tone?: string | null;
  disabled: boolean;
}

export interface PragmaticsEmojiEntry {
  emoji: string;
  owner_send_count: number;
  meaning_and_register: string;
  disabled?: boolean;
}

export interface PragmaticsReactionEntry {
  emoji: string;
  owner_reaction_count: number;
  when_to_use: string;
  disabled?: boolean;
}

export interface ContactPragmaticsResponse {
  chat_id: number;
  available: boolean;
  status: StyleProfileStatus;
  stickers: PragmaticsStickerEntry[];
  emojis: PragmaticsEmojiEntry[];
  reactions: PragmaticsReactionEntry[];
  source_sample_msgs: number;
  source_latest_msg_id?: number | null;
  curated_model?: string | null;
  curated_at?: string | null;
  pinned: boolean;
  updated_at?: string | null;
}

export interface PragmaticsStickerHintUpdate {
  sticker_id: string;
  when_to_use?: string;
  tone?: string;
  disabled?: boolean;
}

export interface PragmaticsEmojiHintUpdate {
  emoji: string;
  meaning_and_register?: string;
  disabled?: boolean;
}

export interface PragmaticsReactionHintUpdate {
  emoji: string;
  when_to_use?: string;
  disabled?: boolean;
}

export interface PragmaticsUpdateRequest {
  stickers?: PragmaticsStickerHintUpdate[];
  emojis?: PragmaticsEmojiHintUpdate[];
  reactions?: PragmaticsReactionHintUpdate[];
  pinned?: boolean;
}

/* ---------- Reusable Style Profile Library & 3-Tier Control (ADR 0017) ---------- */

export interface StyleLibraryScopeReference {
  scope_type: ScopeType;
  scope_key: string;
  source: 'sqlite_override' | 'policies_yaml' | string;
}

export interface StyleLibrarySummary {
  slug: string;
  name: string;
  description: string;
  curated_model?: string | null;
  note_count: number;
  excerpt_count: number;
  sticker_count: number;
  emoji_count: number;
  reaction_count: number;
  referencing_scopes: StyleLibraryScopeReference[];
  created_at: string;
  updated_at: string;
}

export interface StyleLibraryListResponse {
  profiles: StyleLibrarySummary[];
}

export interface CuratedPragmaticsProfile {
  stickers: PragmaticsStickerEntry[];
  emojis: PragmaticsEmojiEntry[];
  reactions: PragmaticsReactionEntry[];
}

export interface StyleLibraryDetail {
  slug: string;
  name: string;
  description: string;
  curated: CuratedStyleProfile;
  metrics?: StyleMetrics | null;
  pragmatics?: CuratedPragmaticsProfile | null;
  source_meta?: JsonValue | null;
  curated_model?: string | null;
  referencing_scopes: StyleLibraryScopeReference[];
  created_at: string;
  updated_at: string;
}

export interface StyleLibrarySaveRequest {
  name: string;
  description?: string;
  curated: CuratedStyleProfile;
  metrics?: StyleMetrics | null;
  pragmatics?: CuratedPragmaticsProfile | null;
  source_meta?: JsonValue | null;
  curated_model?: string | null;
}

export interface StyleLibraryCreateRequest extends StyleLibrarySaveRequest {
  slug: string;
}

export interface StyleLibraryCloneRequest {
  slug: string;
  name: string;
}

export interface StyleLibraryDeleteResult {
  slug: string;
  cleared_override_count: number;
  remaining_yaml_references: StyleLibraryScopeReference[];
}

export interface StyleLibraryExtractRequest {
  source_chat_ids: number[];
  lookback_days?: number;
  include_excerpts?: boolean;
  include_pragmatics?: boolean;
  include_stickers?: boolean;
  instructions?: string;
}

export interface StyleLibraryRedactionHighlight {
  snippet_id: string;
  msg_id: number;
  start: number;
  end: number;
  original_start: number;
  original_end: number;
  original_text: string;
  replacement: string;
}

export interface StyleLibraryExtractionPreview {
  curated: CuratedStyleProfile;
  metrics?: StyleMetrics | null;
  pragmatics?: CuratedPragmaticsProfile | null;
  source_meta?: JsonValue | null;
  curated_model?: string | null;
  redactions: StyleLibraryRedactionHighlight[];
  warnings: string[];
}

export interface StyleLibraryExportBundle {
  schema_version: number;
  exported_at: string;
  style_profile: {
    slug: string;
    name: string;
    description?: string;
    metrics?: StyleMetrics | null;
    curated: CuratedStyleProfile;
    pragmatics?: {
      stickers?: PragmaticsStickerEntry[] | null;
      emojis?: PragmaticsEmojiEntry[] | null;
      reactions?: PragmaticsReactionEntry[] | null;
    } | null;
  };
}

export interface StyleLibraryImportResult {
  dry_run: boolean;
  persisted: boolean;
  schema_version: number;
  original_slug: string;
  resolved_slug: string;
  collision: boolean;
  overwrite: boolean;
  warnings: string[];
  profile: StyleLibraryDetail;
}

/* ---------- Owner Profile Editor (ADR 0019 §2, §5) ---------- */

export type OwnerProfileSource = 'sqlite' | 'file' | 'empty';

export interface OwnerProfileResponse {
  effective_content: string;
  baseline_content: string;
  baseline_exists: boolean;
  overridden: boolean;
  source: OwnerProfileSource | string;
  updated_at?: string | null;
  updated_by?: string | null;
  estimated_tokens: number;
  active_cache_sessions: number;
}

export interface OwnerProfileMutationResponse extends OwnerProfileResponse {
  evicted_sessions: number;
}

export interface UpdateOwnerProfileRequest {
  content: string;
  evict_active_sessions?: boolean;
}

/* ---------- Provider-Backed Model Catalog & Picker (ADR 0019 §4–§5) ---------- */

export type ModelCatalogCapability = 'vision' | 'audio' | 'text';
export type ModelCapabilityMatch = 'supported' | 'unknown' | 'unsupported';

export interface ModelCatalogProviderStatus {
  provider: string;
  preset: string;
  configured: boolean;
  status: string;
  model_count: number;
  fetched_at?: string | null;
  error?: string | null;
}

export interface ModelCatalogEntry {
  policy_value: string;
  provider: string;
  model_id: string;
  display_name?: string | null;
  is_route_alias: boolean;
  context_length?: number | null;
  input_modalities?: string[] | null;
  output_modalities?: string[] | null;
  prompt_price_per_million?: number | null;
  completion_price_per_million?: number | null;
  capability_match: ModelCapabilityMatch | string;
}

export interface ModelCatalogResponse {
  default_provider: string;
  refreshing: boolean;
  providers: ModelCatalogProviderStatus[];
  models: ModelCatalogEntry[];
}

export interface RefreshModelsResponse {
  providers: ModelCatalogProviderStatus[];
}
