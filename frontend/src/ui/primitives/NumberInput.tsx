import { ChevronDown, ChevronUp } from 'lucide-react';

export interface NumberInputProps {
  value: string;
  onChangeNumber: (next: number) => void;
  step?: number;
  isFloat?: boolean;
  disabled?: boolean;
  placeholder?: string;
  ariaLabel: string;
  className?: string;
}

/**
 * Token-styled numeric input hiding native browser spin buttons and providing subtle
 * right-edge micro-chevrons (Option C in Gear 1 visual polish study).
 */
export function NumberInput({
  value,
  onChangeNumber,
  step = 1,
  isFloat = false,
  disabled = false,
  placeholder = 'unset',
  ariaLabel,
  className = '',
}: NumberInputProps) {
  const applyDelta = (direction: 1 | -1) => {
    if (disabled) return;
    const base = value.trim() === '' ? 0 : Number(value);
    if (!Number.isFinite(base)) return;
    const raw = base + direction * step;
    const rounded = isFloat ? Number(raw.toFixed(6)) : Math.round(raw);
    onChangeNumber(rounded);
  };

  return (
    <div
      className={[
        'inline-flex items-center h-9 overflow-hidden pr-1',
        'bg-[var(--surface-card)] text-[var(--ink-primary)] border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
        'focus-within:border-[var(--accent)] focus-within:ring-2 focus-within:ring-[var(--accent-soft)]',
        'transition-colors',
        disabled ? 'opacity-55 cursor-not-allowed' : '',
        className,
      ].join(' ')}
    >
      <input
        type="number"
        step={step}
        aria-label={ariaLabel}
        disabled={disabled}
        value={value}
        placeholder={placeholder}
        onChange={(e) => {
          const raw = e.target.value;
          if (raw === '') return;
          const num = isFloat ? Number.parseFloat(raw) : Number.parseInt(raw, 10);
          if (Number.isFinite(num)) {
            onChangeNumber(num);
          }
        }}
        className="envoy-no-spin flex-1 min-w-0 h-full bg-transparent pl-3 pr-1 font-mono text-xs text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)]/70 outline-none disabled:cursor-not-allowed"
      />
      <div className="flex flex-col justify-center gap-0.5 pr-1 shrink-0">
        <button
          type="button"
          tabIndex={-1}
          disabled={disabled}
          aria-label={`Increase ${ariaLabel}`}
          onClick={() => applyDelta(1)}
          className="inline-flex items-center justify-center rounded px-1 py-0.5 text-[var(--ink-muted)] hover:bg-[var(--surface-subtle)] hover:text-[var(--ink-primary)] transition-colors cursor-pointer disabled:pointer-events-none"
        >
          <ChevronUp className="w-2.5 h-2.5" strokeWidth={2.5} />
        </button>
        <button
          type="button"
          tabIndex={-1}
          disabled={disabled}
          aria-label={`Decrease ${ariaLabel}`}
          onClick={() => applyDelta(-1)}
          className="inline-flex items-center justify-center rounded px-1 py-0.5 text-[var(--ink-muted)] hover:bg-[var(--surface-subtle)] hover:text-[var(--ink-primary)] transition-colors cursor-pointer disabled:pointer-events-none"
        >
          <ChevronDown className="w-2.5 h-2.5" strokeWidth={2.5} />
        </button>
      </div>
    </div>
  );
}
