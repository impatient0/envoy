import type { ActiveTurnPhase, PendingWakeSummary } from '../../api/types';
import type { BadgeTone } from '../../ui/primitives';

export interface StateDisplay {
  label: string;
  tone: BadgeTone;
}

export interface ClampCause {
  reason: 'quiet_hours' | 'takeover_blackout' | 'both';
  label: string;
}

// ADR 0011 §5: Classify pending-wake clamping cause for Live Monitor & Overview badges.
export function resolveClampCause(wake: PendingWakeSummary): ClampCause | null {
  switch (wake.clamp_reason) {
    case 'quiet_hours':
      return { reason: 'quiet_hours', label: 'Quiet hours' };
    case 'takeover_blackout':
      return { reason: 'takeover_blackout', label: 'Takeover blackout' };
    case 'both':
      return { reason: 'both', label: 'Quiet hours + takeover' };
    default:
      return wake.quiet_hours_clamped
        ? { reason: 'quiet_hours', label: 'Quiet hours' }
        : null;
  }
}

export function formatTurnPhase(phase: ActiveTurnPhase | null | undefined): string | null {
  if (!phase) return null;
  switch (phase.phase) {
    case 'READING_CHAT':
      return 'Reading chat';
    case 'PROCESSING_MEDIA':
      return 'Processing media';
    case 'CALLING_LLM':
      return phase.round && phase.round > 0 ? `Thinking · Round ${phase.round}` : 'Thinking';
    case 'EXECUTING_TOOL':
      return phase.tool_name ? `Running ${phase.tool_name}` : 'Executing tool';
    case 'ESCALATING':
      return 'Escalating';
    default:
      return phase.phase;
  }
}

export function formatLiveState(
  state: string,
  activePhase?: ActiveTurnPhase | null,
  nextWakeAt?: string | null,
  nowMs: number = Date.now(),
): StateDisplay {
  switch (state) {
    case 'active_turn':
      return { label: formatTurnPhase(activePhase) ?? 'Thinking', tone: 'accent' };
    case 'composing_hold':
      return { label: 'Composing hold', tone: 'warn' };
    case 'sending_outbound':
      return { label: 'Sending', tone: 'ok' };
    case 'in_chat_hold':
      return { label: 'Viewport hold', tone: 'ok' };
    case 'settling_burst':
      return { label: 'Settling burst', tone: 'accent' };
    case 'waiting_wake': {
      const countdown = formatCountdown(nextWakeAt, nowMs);
      if (countdown === 'due now') {
        return { label: 'Wake due', tone: 'accent' };
      }
      return { label: countdown ? `Wake in ${countdown}` : 'Waiting wake', tone: 'accent' };
    }
    case 'quiet_hours_clamped': {
      const countdown = formatCountdown(nextWakeAt, nowMs);
      return {
        label:
          countdown && countdown !== 'due now'
            ? `Quiet hours · wakes in ${countdown}`
            : 'Quiet hours',
        tone: 'warn',
      };
    }
    case 'pending_draft':
      return { label: 'Pending draft', tone: 'override' };
    case 'human_active':
      return { label: 'Human active', tone: 'warn' };
    case 'paused':
      return { label: 'Paused', tone: 'warn' };
    case 'warm_session':
      return { label: 'Warm session', tone: 'ok' };
    case 'observe_only':
      return { label: 'Observe only', tone: 'neutral' };
    case 'ignored':
      return { label: 'Ignored', tone: 'neutral' };
    case 'idle':
    default:
      return { label: 'Idle', tone: 'neutral' };
  }
}

export function formatDurationCompact(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds)) {
    return '—';
  }
  const abs = Math.max(0, Math.round(seconds));
  if (abs < 60) return `${abs}s`;
  const mins = Math.floor(abs / 60);
  const remSec = abs % 60;
  if (mins < 60) {
    return remSec > 0 ? `${mins}m ${remSec}s` : `${mins}m`;
  }
  const hrs = Math.floor(mins / 60);
  const remMin = mins % 60;
  return remMin > 0 ? `${hrs}h ${remMin}m` : `${hrs}h`;
}

export function formatCountdown(
  iso: string | null | undefined,
  nowMs: number = Date.now(),
): string | null {
  if (!iso) return null;
  const targetMs = Date.parse(iso);
  if (!Number.isFinite(targetMs)) return null;
  const diffSec = Math.round((targetMs - nowMs) / 1000);
  if (diffSec <= 0) return 'due now';
  return formatDurationCompact(diffSec);
}

export function formatUnixTime(unixSec: number | null | undefined): string {
  if (unixSec === null || unixSec === undefined || !Number.isFinite(unixSec)) {
    return '—';
  }
  const d = new Date(unixSec * 1000);
  if (Number.isNaN(d.getTime())) return '—';
  return d.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
}

export function formatCacheHitPct(
  inputTokens: number,
  cacheCreate: number,
  cacheRead: number,
): string {
  const total = inputTokens + cacheCreate + cacheRead;
  if (total <= 0) return '0%';
  return `${Math.round((cacheRead / total) * 100)}%`;
}

const OK_TERMINAL_ACTIONS = new Set([
  'send_message',
  'send_sticker',
  'send_reaction',
  'edit_message',
  'delete_message',
  'mark_as_read',
  'write_batch',
  'sent',
]);

// ADR 0016 §4: Map ordered executed_actions / terminal_action names to consistent Dashboard badge tones.
export function resolveActionBadgeTone(action: string): BadgeTone {
  if (OK_TERMINAL_ACTIONS.has(action)) return 'ok';
  if (action === 'save_shadow_draft' || action === 'shadow_draft') return 'override';
  if (action === 'escalate_to_owner' || action === 'escalated') return 'warn';
  return 'neutral';
}

export function resolveExecutedActions(item: {
  terminal_action: string;
  executed_actions?: string[] | null;
}): string[] {
  return item.executed_actions && item.executed_actions.length > 0
    ? item.executed_actions
    : [item.terminal_action];
}
