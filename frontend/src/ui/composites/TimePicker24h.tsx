import { useEffect, useId, useRef, useState, type KeyboardEvent } from 'react';
import { Clock } from 'lucide-react';

const HOURS_24 = Array.from({ length: 24 }, (_, i) => i);
const MINS_STEP_5 = Array.from({ length: 12 }, (_, i) => i * 5);

export function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

export function parseTime24h(raw: string): { hour: number; minute: number } {
  const match = /^([01]\d|2[0-3]):([0-5]\d)$/.exec(raw.trim());
  if (!match) return { hour: 0, minute: 0 };
  return {
    hour: Number.parseInt(match[1], 10),
    minute: Number.parseInt(match[2], 10),
  };
}

export interface TimePicker24hProps {
  value: string;
  onChange: (next: string) => void;
  disabled?: boolean;
  ariaLabel: string;
  className?: string;
}

/**
 * Custom Envoy-token-styled 24h `HH:MM` segmented input with keyboard stepping,
 * auto-advance on 2-digit hour entry, and a 2-column Hour/Min popover.
 */
export function TimePicker24h({
  value,
  onChange,
  disabled = false,
  ariaLabel,
  className = '',
}: TimePicker24hProps) {
  const { hour, minute } = parseTime24h(value);
  const [editingHh, setEditingHhState] = useState<string | null>(null);
  const [editingMm, setEditingMmState] = useState<string | null>(null);
  const editingHhRef = useRef<string | null>(null);
  const editingMmRef = useRef<string | null>(null);
  const [open, setOpen] = useState(false);

  const setEditingHh = (val: string | null) => {
    editingHhRef.current = val;
    setEditingHhState(val);
  };

  const setEditingMm = (val: string | null) => {
    editingMmRef.current = val;
    setEditingMmState(val);
  };

  const rootRef = useRef<HTMLDivElement>(null);
  const hhRef = useRef<HTMLInputElement>(null);
  const mmRef = useRef<HTMLInputElement>(null);
  const freshHhRef = useRef(false);
  const freshMmRef = useRef(false);
  const popoverId = useId();

  useEffect(() => {
    if (!open) return;
    const onMouseDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: globalThis.KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpen(false);
      }
    };
    window.addEventListener('mousedown', onMouseDown);
    window.addEventListener('keydown', onKeyDown);
    return () => {
      window.removeEventListener('mousedown', onMouseDown);
      window.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  const commitHour = (nextHour: number) => {
    const clamped = Math.max(0, Math.min(23, nextHour));
    onChange(`${pad2(clamped)}:${pad2(minute)}`);
  };

  const commitMinute = (nextMinute: number) => {
    const clamped = Math.max(0, Math.min(59, nextMinute));
    onChange(`${pad2(hour)}:${pad2(clamped)}`);
  };

  const flushEditingHh = () => {
    const pending = editingHhRef.current;
    if (pending !== null && pending.length > 0) {
      commitHour(Number.parseInt(pending, 10));
    }
    setEditingHh(null);
  };

  const flushEditingMm = () => {
    const pending = editingMmRef.current;
    if (pending !== null && pending.length > 0) {
      commitMinute(Number.parseInt(pending, 10));
    }
    setEditingMm(null);
  };

  const displayHh = editingHh !== null ? editingHh : pad2(hour);
  const displayMm = editingMm !== null ? editingMm : pad2(minute);

  const isSelectionAtEndOrAll = (el: HTMLInputElement, len: number) => {
    const start = el.selectionStart ?? 0;
    const end = el.selectionEnd ?? 0;
    return start >= len || (start === 0 && end === len);
  };

  const isSelectionAtStartOrAll = (el: HTMLInputElement, len: number) => {
    const start = el.selectionStart ?? 0;
    const end = el.selectionEnd ?? 0;
    return (start === 0 && end === 0) || (start === 0 && end === len);
  };

  const handleHhKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (disabled) return;
    if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
      e.preventDefault();
      setEditingHh(null);
      freshHhRef.current = true;
      commitHour((hour + (e.key === 'ArrowUp' ? 1 : 23)) % 24);
      return;
    }
    if (
      e.key === ':' ||
      (e.key === 'ArrowRight' &&
        (freshHhRef.current || isSelectionAtEndOrAll(e.currentTarget, displayHh.length)))
    ) {
      e.preventDefault();
      flushEditingHh();
      mmRef.current?.focus();
    }
  };

  const handleMmKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (disabled) return;
    if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
      e.preventDefault();
      setEditingMm(null);
      freshMmRef.current = true;
      const step = e.shiftKey ? 15 : 1;
      const delta = e.key === 'ArrowUp' ? step : -step;
      commitMinute(((minute + delta) % 60 + 60) % 60);
      return;
    }
    if (
      e.key === 'ArrowLeft' &&
      (freshMmRef.current || isSelectionAtStartOrAll(e.currentTarget, displayMm.length))
    ) {
      e.preventDefault();
      flushEditingMm();
      hhRef.current?.focus();
    }
  };

  return (
    <div ref={rootRef} className={['relative inline-flex items-center', className].join(' ')}>
      <div
        className={[
          'inline-flex items-center h-9 pl-1.5 pr-1 gap-0.5',
          'bg-[var(--surface-card)] text-[var(--ink-primary)] border rounded-[var(--radius-ctrl)] transition-colors',
          'focus-within:border-[var(--accent)] focus-within:ring-2 focus-within:ring-[var(--accent-soft)]',
          open
            ? 'border-[var(--accent)] ring-2 ring-[var(--accent-soft)]'
            : 'border-[var(--border-strong)]',
          disabled ? 'opacity-55 cursor-not-allowed' : '',
        ].join(' ')}
      >
        <input
          ref={hhRef}
          type="text"
          inputMode="numeric"
          aria-label={`${ariaLabel} hour`}
          disabled={disabled}
          value={displayHh}
          onFocus={(e) => {
            freshHhRef.current = true;
            setEditingHh(pad2(hour));
            e.currentTarget.select();
          }}
          onMouseUp={(e) => {
            if (freshHhRef.current) {
              e.preventDefault();
              e.currentTarget.select();
            }
          }}
          onBlur={flushEditingHh}
          onKeyDown={handleHhKeyDown}
          onChange={(e) => {
            let digits = e.target.value.replace(/\D/g, '');
            if (freshHhRef.current && digits.length > 2) {
              digits = digits.slice(-1);
            }
            freshHhRef.current = false;
            if (digits.length >= 2) {
              const two = digits.slice(0, 2);
              const parsed = Math.min(23, Number.parseInt(two, 10));
              setEditingHh(null);
              commitHour(parsed);
              mmRef.current?.focus();
            } else {
              setEditingHh(digits);
            }
          }}
          className="w-6 h-7 text-center font-mono text-xs bg-transparent text-[var(--ink-primary)] outline-none rounded-[6px] focus:bg-[var(--accent-soft)]/50 disabled:cursor-not-allowed"
        />

        <span className="font-mono text-xs text-[var(--ink-muted)] select-none">:</span>

        <input
          ref={mmRef}
          type="text"
          inputMode="numeric"
          aria-label={`${ariaLabel} minute`}
          disabled={disabled}
          value={displayMm}
          onFocus={(e) => {
            freshMmRef.current = true;
            setEditingMm(pad2(minute));
            e.currentTarget.select();
          }}
          onMouseUp={(e) => {
            if (freshMmRef.current) {
              e.preventDefault();
              e.currentTarget.select();
            }
          }}
          onBlur={flushEditingMm}
          onKeyDown={handleMmKeyDown}
          onChange={(e) => {
            let digits = e.target.value.replace(/\D/g, '');
            if (freshMmRef.current && digits.length > 2) {
              digits = digits.slice(-1);
            }
            freshMmRef.current = false;
            if (digits.length >= 2) {
              const two = digits.slice(0, 2);
              const parsed = Math.min(59, Number.parseInt(two, 10));
              setEditingMm(null);
              commitMinute(parsed);
            } else {
              setEditingMm(digits);
            }
          }}
          className="w-6 h-7 text-center font-mono text-xs bg-transparent text-[var(--ink-primary)] outline-none rounded-[6px] focus:bg-[var(--accent-soft)]/50 disabled:cursor-not-allowed"
        />

        <button
          type="button"
          disabled={disabled}
          aria-label={`${ariaLabel} picker`}
          aria-haspopup="dialog"
          aria-expanded={open}
          aria-controls={open ? popoverId : undefined}
          onClick={() => setOpen((prev) => !prev)}
          className={[
            'inline-flex items-center justify-center w-6 h-7 rounded-[6px] ml-0.5 transition-colors cursor-pointer',
            'text-[var(--ink-muted)] hover:text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
            'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent-soft)]',
            'disabled:pointer-events-none',
            open ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]' : '',
          ].join(' ')}
        >
          <Clock className="w-3.5 h-3.5" />
        </button>
      </div>

      {open ? (
        <div
          id={popoverId}
          role="dialog"
          aria-label={`${ariaLabel} time options`}
          className={[
            'envoy-menu-pop absolute left-0 top-[calc(100%+6px)] z-40',
            'p-2 bg-[var(--surface-card)] border border-[var(--border-strong)] rounded-[var(--radius-panel)] shadow-[var(--shadow-float)]',
            'grid grid-cols-2 gap-2 min-w-[144px]',
          ].join(' ')}
        >
          <div className="space-y-1">
            <div className="px-1.5 text-[10px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
              Hour
            </div>
            <div className="max-h-48 overflow-y-auto space-y-0.5 pr-0.5">
              {HOURS_24.map((h) => {
                const selected = h === hour;
                return (
                  <button
                    key={h}
                    type="button"
                    aria-label={`${ariaLabel} hour ${pad2(h)}`}
                    onClick={() => commitHour(h)}
                    className={[
                      'w-full px-2 py-1 rounded-[6px] font-mono text-xs text-center transition-colors cursor-pointer',
                      selected
                        ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] font-semibold'
                        : 'text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
                    ].join(' ')}
                  >
                    {pad2(h)}
                  </button>
                );
              })}
            </div>
          </div>

          <div className="space-y-1 border-l border-[var(--border-subtle)] pl-2">
            <div className="px-1.5 text-[10px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
              Min
            </div>
            <div className="max-h-48 overflow-y-auto space-y-0.5 pr-0.5">
              {MINS_STEP_5.map((m) => {
                const selected = m === minute;
                return (
                  <button
                    key={m}
                    type="button"
                    aria-label={`${ariaLabel} minute ${pad2(m)}`}
                    onClick={() => commitMinute(m)}
                    className={[
                      'w-full px-2 py-1 rounded-[6px] font-mono text-xs text-center transition-colors cursor-pointer',
                      selected
                        ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] font-semibold'
                        : 'text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
                    ].join(' ')}
                  >
                    {pad2(m)}
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      ) : null}
    </div>
  );
}
