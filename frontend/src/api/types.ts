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
