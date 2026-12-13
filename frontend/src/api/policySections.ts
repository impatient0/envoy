import type { ScopeType } from './types';

export interface SectionDef {
  id: string;
  label: string;
  description: string;
  match: (fieldPath: string) => boolean;
}

export const DEFAULTS_SECTIONS: readonly SectionDef[] = [
  {
    id: 'availability',
    label: 'Availability & Safety',
    description: 'Fail-closed untagged guard, quiet-hours windows, jitter, takeover blackout cooldowns, and default typing patience.',
    match: (p) =>
      p === 'allow_untagged_active_mode' ||
      p === 'typing_patience' ||
      p === 'availability_windows' ||
      p === 'allow_emergency_quiet_hours_bypass' ||
      p === 'availability_jitter' ||
      p.startsWith('takeover_cooldown.'),
  },
  {
    id: 'burst',
    label: 'Burst & Urgency',
    description: 'Incoming burst settling timers and urgency/emergency delay bounds.',
    match: (p) =>
      p.startsWith('burst_settle.') ||
      p.startsWith('urgent_') ||
      p.startsWith('emergency_') ||
      p === 'recent_in_chat_window',
  },
  {
    id: 'focus',
    label: 'Focus Engine',
    description: 'Probabilistic attention decay, warm pickup, viewport hold, offline gap, and read-beat timing.',
    match: (p) => p.startsWith('focus.'),
  },
  {
    id: 'classifier',
    label: 'Semantic Classifier',
    description: 'Shared urgency & turn-pacing classifier settings, dwell boosts, and patience levels.',
    match: (p) => p.startsWith('semantic_classifier.'),
  },
  {
    id: 'models',
    label: 'Models & Budgets',
    description: 'Default STT/vision models, style sampling turns, and context token budgets.',
    match: (p) =>
      p === 'style_sample_turns' ||
      p === 'stt_model' ||
      p === 'stt_extract_tone' ||
      p === 'vision_summary_model' ||
      p === 'initial_history_budget_tokens' ||
      p === 'dynamic_context_budget_tokens' ||
      p === 'cold_start_multiturn_owner_turns',
  },
];

export const STYLE_CURATOR_DEFAULTS_SECTION: SectionDef = {
  id: 'style_curator',
  label: 'Global Style Curator Settings',
  description:
    'Async LLM style curator model, multi-turn candidate depth, sticker, emoji & reaction pragmatics bounds, refresh cadence, and editable curation instructions. Used by scopes set to Curator and by Style Library extraction.',
  match: (p) => p.startsWith('style_curator.'),
};

export function isStyleTabOwnedField(scopeType: ScopeType, fieldPath: string): boolean {
  if (fieldPath === 'style_profile') return true;
  return scopeType === 'defaults' && fieldPath.startsWith('style_curator.');
}

export const TIER_POLICY_SECTIONS: readonly SectionDef[] = [
  {
    id: 'routing',
    label: 'Routing & Model',
    description: 'Access mode, toolpack permissions, LLM model/reasoning, cache TTL, and Honcho scopes.',
    match: (p) =>
      p === 'priority' ||
      p === 'mode' ||
      p === 'toolpack' ||
      p === 'model' ||
      p === 'reasoning_effort' ||
      p === 'cache_ttl' ||
      p === 'session_idle_ttl' ||
      p === 'honcho_sync' ||
      p === 'allowed_honcho_scopes' ||
      p === 'early_read_before_llm',
  },
  {
    id: 'persona',
    label: 'Instructions & Persona',
    description:
      'Additive system instructions (profile -> modifiers -> chat), cold-start voice notes, and mechanical style sample turns.',
    match: (p) =>
      p === 'instructions' ||
      p === 'cold_start_voice_notes' ||
      p === 'style_sample_turns',
  },
  {
    id: 'pickup',
    label: 'Pickup & Windows',
    description:
      'Reply delay curve, behavioral focus & dwell, urgency multiplier, quiet-hours availability windows, takeover blackout cooldowns, and typing patience.',
    match: (p) =>
      p === 'typing_patience' ||
      p.startsWith('pickup_curve.') ||
      p.startsWith('focus.') ||
      p.startsWith('takeover_cooldown.'),
  },
  {
    id: 'media',
    label: 'Media Rules',
    description: 'Per-media-type processing actions, duration/size caps, and allowed document extensions/MIME types.',
    match: (p) => p.startsWith('media_rules.'),
  },
  {
    id: 'budgets',
    label: 'STT & Budgets',
    description: 'Speech-to-text, vision summary model, and initial/dynamic context budgets.',
    match: (p) =>
      p === 'stt_model' ||
      p === 'stt_extract_tone' ||
      p === 'vision_summary_model' ||
      p === 'initial_history_budget_tokens' ||
      p === 'dynamic_context_budget_tokens',
  },
];

export function sectionsForScope(scopeType: ScopeType): readonly SectionDef[] {
  return scopeType === 'defaults' ? DEFAULTS_SECTIONS : TIER_POLICY_SECTIONS;
}

/**
 * Returns canonical sections for a scope plus an automatic catch-all "Other" section whenever
 * the backend schema exposes leaf paths that do not match any built-in section predicate.
 */
export function buildSectionsForScope(
  scopeType: ScopeType,
  schemaFieldPaths: readonly string[],
): SectionDef[] {
  const base = [...sectionsForScope(scopeType)];
  const unmatched = schemaFieldPaths.filter(
    (path) => !isStyleTabOwnedField(scopeType, path) && !base.some((sec) => sec.match(path)),
  );
  if (unmatched.length > 0) {
    const unmatchedSet = new Set(unmatched);
    base.push({
      id: 'other',
      label: 'Other',
      description: 'Additional policy fields advertised dynamically by the backend schema.',
      match: (p) => unmatchedSet.has(p),
    });
  }
  return base;
}

export function formatRemainingDuration(
  expiresAtIso?: string | null,
  referenceNowIso?: string | null,
): string | null {
  if (!expiresAtIso) return null;
  const expiresMs = Date.parse(expiresAtIso);
  if (Number.isNaN(expiresMs)) return null;
  const nowMs =
    referenceNowIso && !Number.isNaN(Date.parse(referenceNowIso))
      ? Date.parse(referenceNowIso)
      : Date.now();
  const diffSec = Math.round((expiresMs - nowMs) / 1000);
  if (diffSec <= 0) return 'Expired';
  const hours = Math.floor(diffSec / 3600);
  const mins = Math.floor((diffSec % 3600) / 60);
  if (hours >= 24) {
    const days = Math.floor(hours / 24);
    const remHours = hours % 24;
    return remHours > 0 ? `in ${days}d ${remHours}h` : `in ${days}d`;
  }
  if (hours > 0) {
    return mins > 0 ? `in ${hours}h ${mins}m` : `in ${hours}h`;
  }
  return `in ${Math.max(1, mins)}m`;
}

export const MULTILINE_STRING_LIST_FIELDS = new Set(['instructions', 'cold_start_voice_notes']);

export const MULTILINE_STRING_FIELDS = new Set(['style_curator.instructions']);

export const LONG_DURATION_FIELDS = new Set(['style_curator.refresh_interval']);

export function formatBytesHelper(bytes: unknown): string | null {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) return null;
  if (bytes === 0) return '0 B';
  if (bytes >= 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
  }
  if (bytes >= 1024) {
    return `${(bytes / 1024).toFixed(1)} KiB`;
  }
  return `${bytes} B`;
}

export function formatShortTimestamp(iso?: string | null): string {
  if (!iso) return '';
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return iso;
  return parsed.toLocaleString(undefined, {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  });
}

export function humanizeFieldPath(fieldPath: string): string {
  const leaf = fieldPath.includes('.') ? fieldPath.slice(fieldPath.lastIndexOf('.') + 1) : fieldPath;
  return leaf.replace(/_/g, ' ');
}

export const MEDIA_KINDS: readonly {
  key: string;
  label: string;
  hasDuration: boolean;
  isSticker?: boolean;
  isDocument?: boolean;
}[] = [
  { key: 'photo', label: 'Photo', hasDuration: true },
  { key: 'voice', label: 'Voice', hasDuration: true },
  { key: 'audio', label: 'Audio', hasDuration: true },
  { key: 'video_note', label: 'Video Note', hasDuration: true },
  { key: 'video', label: 'Video', hasDuration: true },
  { key: 'gif', label: 'GIF', hasDuration: true },
  { key: 'sticker', label: 'Sticker', hasDuration: false, isSticker: true },
  { key: 'document', label: 'Document', hasDuration: false, isDocument: true },
];
