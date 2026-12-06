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
    | 'early_read_mode'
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
  autonomy_paused: boolean;
  display_name?: string | null;
  username?: string | null;
  mode_override?: string | null;
  external_peer_id?: string | null;
  autonomy_paused_reason?: string | null;
  paused_at?: string | null;
  unread_count?: number | null;
  availability_windows: string[];
  allow_emergency_quiet_hours_bypass: boolean;
  instructions_override?: string[] | null;
  overridden_fields?: string[] | null;
}

export interface ContactListResponse {
  contacts: ContactSummary[];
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
  early_read_before_llm: string;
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
