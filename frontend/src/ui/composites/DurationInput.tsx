import { useEffect, useRef, useState, type ClipboardEvent, type KeyboardEvent } from 'react';

export type DurationUnit = 'ms' | 's' | 'm' | 'h' | 'd' | 'w';
export type DurationScale = 'short' | 'long';

export const DURATION_UNITS: readonly DurationUnit[] = ['ms', 's', 'm', 'h'];
export const LONG_DURATION_UNITS: readonly DurationUnit[] = ['h', 'd', 'w'];

const COMPACT_DURATION_RE = /^\s*(\d+)\s*(ms|s|m|h|d|w)?\s*$/i;
const ISO_DURATION_RE =
  /^PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?$/i;
const MS_CHORD_WINDOW_MS = 350;

export interface ParsedDuration {
  numStr: string;
  unit: DurationUnit;
}

/**
 * Parses canonical compact durations (`1200ms`, `150s`, `20m`, `2h`, `14d`, `2w`) and simple
 * ISO-8601 `PT...` strings into numeric text and the cleanest UI unit for the requested scale.
 */
export function parseDurationValue(raw: string, scale: DurationScale = 'short'): ParsedDuration {
  const defaultUnit: DurationUnit = scale === 'long' ? 'd' : 's';
  const trimmed = raw.trim();
  if (!trimmed) {
    return { numStr: '', unit: defaultUnit };
  }

  const compact = COMPACT_DURATION_RE.exec(trimmed);
  if (compact) {
    const amount = compact[1];
    const unitRaw = (compact[2] ?? defaultUnit).toLowerCase();
    if (scale === 'long') {
      if (unitRaw === 'h' || unitRaw === 'd' || unitRaw === 'w') {
        return { numStr: amount, unit: unitRaw };
      }
      const n = Number.parseInt(amount, 10);
      const totalHours =
        unitRaw === 'm'
          ? Math.max(0, Math.round(n / 60))
          : unitRaw === 's'
            ? Math.max(0, Math.round(n / 3600))
            : Math.max(0, Math.round(n / 3_600_000));
      return { numStr: String(totalHours), unit: 'h' };
    }
    if (unitRaw === 'w') {
      const hours = Number.parseInt(amount, 10) * 168;
      return { numStr: String(hours), unit: 'h' };
    }
    if (unitRaw === 'd') {
      const hours = Number.parseInt(amount, 10) * 24;
      return { numStr: String(hours), unit: 'h' };
    }
    return {
      numStr: amount,
      unit: unitRaw as DurationUnit,
    };
  }

  const iso = ISO_DURATION_RE.exec(trimmed);
  if (iso && (iso[1] !== undefined || iso[2] !== undefined || iso[3] !== undefined)) {
    const h = iso[1] ? Number.parseFloat(iso[1]) : 0;
    const m = iso[2] ? Number.parseFloat(iso[2]) : 0;
    const s = iso[3] ? Number.parseFloat(iso[3]) : 0;
    const totalMs = Math.round(((h * 60 + m) * 60 + s) * 1000);
    if (scale === 'long') {
      if (totalMs > 0 && totalMs % (7 * 86_400_000) === 0) {
        return { numStr: String(totalMs / (7 * 86_400_000)), unit: 'w' };
      }
      if (totalMs > 0 && totalMs % 86_400_000 === 0) {
        return { numStr: String(totalMs / 86_400_000), unit: 'd' };
      }
      return { numStr: String(Math.max(0, Math.round(totalMs / 3_600_000))), unit: 'h' };
    }
    if (totalMs > 0 && totalMs % 3_600_000 === 0) {
      return { numStr: String(totalMs / 3_600_000), unit: 'h' };
    }
    if (totalMs > 0 && totalMs % 60_000 === 0) {
      return { numStr: String(totalMs / 60_000), unit: 'm' };
    }
    if (totalMs > 0 && totalMs % 1000 === 0) {
      return { numStr: String(totalMs / 1000), unit: 's' };
    }
    return { numStr: String(totalMs), unit: 'ms' };
  }

  const digitsOnly = trimmed.replace(/\D/g, '');
  return { numStr: digitsOnly, unit: defaultUnit };
}

export interface DurationInputProps {
  value: string;
  onChange: (next: string) => void;
  ariaLabel: string;
  scale?: DurationScale;
  disabled?: boolean;
  placeholder?: string;
  className?: string;
}

/**
 * Structured duration editor pairing an integer numeric input with a scale-aware unit pill strip
 * (`short`: `ms`, `s`, `m`, `h`; `long`: `h`, `d`, `w`), keyboard unit hotkeys, and paste parsing.
 */
export function DurationInput({
  value,
  onChange,
  ariaLabel,
  scale = 'short',
  disabled = false,
  placeholder = 'unset',
  className = '',
}: DurationInputProps) {
  const units = scale === 'long' ? LONG_DURATION_UNITS : DURATION_UNITS;
  const initial = parseDurationValue(value, scale);
  const [numStr, setNumStr] = useState(initial.numStr);
  const [unit, setUnit] = useState<DurationUnit>(initial.unit);
  const lastEmitRef = useRef<string>(value);
  const lastMKeyTimeRef = useRef<number>(0);

  useEffect(() => {
    if (value === lastEmitRef.current) return;
    lastEmitRef.current = value;
    const parsed = parseDurationValue(value, scale);
    setNumStr(parsed.numStr);
    if (value.trim() !== '') {
      setUnit(parsed.unit);
    }
  }, [value, scale]);

  const commit = (nextNumStr: string, nextUnit: DurationUnit) => {
    setNumStr(nextNumStr);
    setUnit(nextUnit);
    if (nextNumStr === '') return;
    const serialized = `${nextNumStr}${nextUnit}`;
    lastEmitRef.current = serialized;
    onChange(serialized);
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (disabled || e.ctrlKey || e.metaKey || e.altKey) return;

    const key = e.key.toLowerCase();
    if (key === 'h') {
      e.preventDefault();
      lastMKeyTimeRef.current = 0;
      commit(numStr, 'h');
      return;
    }
    if (scale === 'long') {
      if (key === 'd') {
        e.preventDefault();
        commit(numStr, 'd');
        return;
      }
      if (key === 'w') {
        e.preventDefault();
        commit(numStr, 'w');
        return;
      }
    } else {
      if (key === 'm') {
        e.preventDefault();
        lastMKeyTimeRef.current = Date.now();
        commit(numStr, 'm');
        return;
      }
      if (key === 's') {
        e.preventDefault();
        const now = Date.now();
        const isMsChord =
          unit === 'm' &&
          lastMKeyTimeRef.current > 0 &&
          now - lastMKeyTimeRef.current <= MS_CHORD_WINDOW_MS;
        lastMKeyTimeRef.current = 0;
        commit(numStr, isMsChord ? 'ms' : 's');
        return;
      }
    }
    if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
      e.preventDefault();
      const base = numStr === '' ? 0 : Number.parseInt(numStr, 10);
      if (!Number.isFinite(base)) return;
      const step = e.shiftKey ? 10 : 1;
      const next = Math.max(0, base + (e.key === 'ArrowUp' ? step : -step));
      commit(String(next), unit);
    }
  };

  const handlePaste = (e: ClipboardEvent<HTMLInputElement>) => {
    if (disabled) return;
    const pasted = e.clipboardData.getData('text');
    if (!pasted) return;
    const parsed = parseDurationValue(pasted, scale);
    if (parsed.numStr !== '') {
      e.preventDefault();
      const hasExplicitUnit =
        COMPACT_DURATION_RE.exec(pasted.trim())?.[2] !== undefined ||
        ISO_DURATION_RE.test(pasted.trim());
      commit(parsed.numStr, hasExplicitUnit ? parsed.unit : unit);
    }
  };

  return (
    <div className={['inline-flex items-center gap-1.5', className].join(' ')}>
      <div
        className={[
          'inline-flex items-center h-9 overflow-hidden',
          'bg-[var(--surface-card)] text-[var(--ink-primary)] border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
          'focus-within:border-[var(--accent)] focus-within:ring-2 focus-within:ring-[var(--accent-soft)]',
          'transition-colors',
          disabled ? 'opacity-55 cursor-not-allowed' : '',
        ].join(' ')}
      >
        <input
          type="text"
          inputMode="numeric"
          aria-label={ariaLabel}
          disabled={disabled}
          value={numStr}
          placeholder={placeholder}
          onKeyDown={handleKeyDown}
          onPaste={handlePaste}
          onChange={(e) => {
            const digits = e.target.value.replace(/\D/g, '');
            commit(digits, unit);
          }}
          className="w-20 min-w-0 h-full bg-transparent px-3 font-mono text-xs text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]/70 outline-none disabled:cursor-not-allowed"
        />
      </div>

      <div
        role="group"
        aria-label={`${ariaLabel} unit`}
        className={[
          'inline-flex items-center h-9 p-0.5 gap-0.5',
          'bg-[var(--surface-subtle)] border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
          disabled ? 'opacity-55' : '',
        ].join(' ')}
      >
        {units.map((u) => {
          const active = unit === u;
          return (
            <button
              key={u}
              type="button"
              disabled={disabled}
              aria-pressed={active}
              onClick={() => commit(numStr, u)}
              className={[
                'h-full px-2 rounded-[8px] font-mono text-xs transition-colors cursor-pointer select-none',
                'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-soft)]',
                'disabled:cursor-not-allowed',
                active
                  ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] font-semibold'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)] hover:bg-[var(--surface-hover)]',
              ].join(' ')}
            >
              {u}
            </button>
          );
        })}
      </div>
    </div>
  );
}
