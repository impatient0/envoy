import type { JsonValue } from '../../api/types';

/**
 * Exact TypeScript mirror of backend {@code PacingMacroMapper} (ADR 0008 §3) so interactive
 * slider drags immediately reflect canonical {@code focus.*} leaf values before simulation returns.
 */

const HALF_LIFE_0 = 40.0;
const HALF_LIFE_50 = 150.0;
const HALF_LIFE_100 = 420.0;

const HIGH_HOLD_0 = 15.0;
const HIGH_HOLD_50 = 75.0;
const HIGH_HOLD_100 = 180.0;

const LOW_HOLD_0 = 4.0;
const LOW_HOLD_50 = 8.0;
const LOW_HOLD_100 = 16.0;

const PEER_BOOST_0 = 0.06;
const PEER_BOOST_50 = 0.1;
const PEER_BOOST_100 = 0.25;

const PICKUP_EXP_0 = 0.55;
const PICKUP_EXP_50 = 1.0;
const PICKUP_EXP_100 = 2.2;

const WARM_MIN_0 = 3.0;
const WARM_MIN_50 = 1.0;
const WARM_MIN_100 = 0.5;

const WARM_MAX_0 = 15.0;
const WARM_MAX_50 = 4.0;
const WARM_MAX_100 = 2.0;

export const ENGAGEMENT_FIELDS = [
  'focus.half_life',
  'focus.high_focus_mean_hold',
  'focus.low_focus_mean_hold',
  'focus.peer_message_boost',
] as const;

export const EAGERNESS_FIELDS = [
  'focus.pickup_exponent',
  'focus.warm_min_delay',
  'focus.warm_max_delay',
] as const;

export const ALL_PROMOTED_FOCUS_FIELDS = [
  ...ENGAGEMENT_FIELDS,
  ...EAGERNESS_FIELDS,
] as const;

function clampMacro(u: number): number {
  if (!Number.isFinite(u)) return 50;
  return Math.max(0, Math.min(100, u));
}

function evalLogLinear(u: number, v0: number, v50: number, v100: number): number {
  const c = clampMacro(u);
  if (c <= 50) {
    const t = c / 50;
    return Math.exp((1 - t) * Math.log(v0) + t * Math.log(v50));
  }
  const t = (c - 50) / 50;
  return Math.exp((1 - t) * Math.log(v50) + t * Math.log(v100));
}

function roundDouble(val: number, decimals: number): number {
  const scale = Math.pow(10, decimals);
  return Math.round(val * scale) / scale;
}

function roundDurationStepMs(seconds: number, stepMs: number, minMs: number): number {
  const rawMs = Math.round((seconds * 1000) / stepMs) * stepMs;
  return Math.max(minMs, rawMs);
}

export function formatDurationMs(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '0s';
  const rounded = Math.round(ms);
  if (rounded % 1000 !== 0) {
    return `${rounded}ms`;
  }
  return `${Math.round(rounded / 1000)}s`;
}

export function formatDurationSec(sec: number): string {
  if (!Number.isFinite(sec) || sec <= 0) return '0s';
  const rounded = Math.round(sec);
  if (rounded >= 3600 && rounded % 3600 === 0) {
    return `${rounded / 3600}h`;
  }
  if (rounded >= 60 && rounded % 60 === 0) {
    return `${rounded / 60}m`;
  }
  return `${rounded}s`;
}

export function formatHumanLatency(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || !Number.isFinite(sec)) return '—';
  if (sec < 1) return `${Math.round(sec * 1000)}ms`;
  if (sec < 60) return `${sec < 10 ? sec.toFixed(1) : Math.round(sec)}s`;
  if (sec < 3600) {
    const mins = Math.floor(sec / 60);
    const remSec = Math.round(sec % 60);
    return remSec > 0 && mins < 10 ? `${mins}m ${remSec}s` : `${mins}m`;
  }
  const hrs = Math.floor(sec / 3600);
  const remMin = Math.round((sec % 3600) / 60);
  return remMin > 0 ? `${hrs}h ${remMin}m` : `${hrs}h`;
}

export function parseDurationToSec(raw: JsonValue | undefined, fallbackSec: number): number {
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    return Math.max(0, raw);
  }
  if (typeof raw !== 'string') return fallbackSec;
  const trimmed = raw.trim().toLowerCase();
  const match = trimmed.match(/^(\d+(?:\.\d+)?)\s*(ms|s|m|h)$/);
  if (!match) return fallbackSec;
  const num = Number(match[1]);
  if (!Number.isFinite(num)) return fallbackSec;
  switch (match[2]) {
    case 'ms':
      return num / 1000;
    case 's':
      return num;
    case 'm':
      return num * 60;
    case 'h':
      return num * 3600;
    default:
      return fallbackSec;
  }
}

export function engagementToOverrides(
  engagement: number,
  maxHoldSec = 240,
): Record<string, JsonValue> {
  const eng = clampMacro(engagement);
  const maxHoldMs = Math.max(1000, Math.round(maxHoldSec * 1000));
  const halfLifeSec = Math.max(1, Math.round(evalLogLinear(eng, HALF_LIFE_0, HALF_LIFE_50, HALF_LIFE_100)));
  const peerBoost = roundDouble(evalLogLinear(eng, PEER_BOOST_0, PEER_BOOST_50, PEER_BOOST_100), 3);
  let lowHoldMs = roundDurationStepMs(evalLogLinear(eng, LOW_HOLD_0, LOW_HOLD_50, LOW_HOLD_100), 100, 1000);
  if (lowHoldMs > maxHoldMs) lowHoldMs = maxHoldMs;
  const rawHighSec = Math.max(1, Math.round(evalLogLinear(eng, HIGH_HOLD_0, HIGH_HOLD_50, HIGH_HOLD_100)));
  const highHoldMs = Math.min(maxHoldMs, Math.max(lowHoldMs, rawHighSec * 1000));

  return {
    'focus.half_life': `${halfLifeSec}s`,
    'focus.high_focus_mean_hold': formatDurationMs(highHoldMs),
    'focus.low_focus_mean_hold': formatDurationMs(lowHoldMs),
    'focus.peer_message_boost': peerBoost,
  };
}

export function eagernessToOverrides(eagerness: number): Record<string, JsonValue> {
  const eag = clampMacro(eagerness);
  const pickupExp = roundDouble(evalLogLinear(eag, PICKUP_EXP_0, PICKUP_EXP_50, PICKUP_EXP_100), 3);
  const warmMinMs = roundDurationStepMs(evalLogLinear(eag, WARM_MIN_0, WARM_MIN_50, WARM_MIN_100), 50, 50);
  const warmMaxMs = roundDurationStepMs(evalLogLinear(eag, WARM_MAX_0, WARM_MAX_50, WARM_MAX_100), 100, warmMinMs);

  return {
    'focus.pickup_exponent': pickupExp,
    'focus.warm_min_delay': formatDurationMs(warmMinMs),
    'focus.warm_max_delay': formatDurationMs(warmMaxMs),
  };
}

/** Log-slider helpers for smooth Cold Pickup delay controls (0..1000 slider ticks). */
export function delaySecToSlider(sec: number, maxSec: number): number {
  const clamped = Math.max(0, Math.min(maxSec, sec));
  return Math.round((Math.log1p(clamped) / Math.log1p(maxSec)) * 1000);
}

export function sliderToDelaySec(tick: number, maxSec: number): number {
  const u = Math.max(0, Math.min(1, tick / 1000));
  const raw = Math.expm1(u * Math.log1p(maxSec));
  if (raw < 10) return Math.round(raw);
  if (raw < 120) return Math.round(raw / 5) * 5;
  if (raw < 1800) return Math.round(raw / 15) * 15;
  return Math.round(raw / 60) * 60;
}
