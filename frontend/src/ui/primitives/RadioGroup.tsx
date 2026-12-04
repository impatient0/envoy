import { useRef, type KeyboardEvent } from 'react';

export interface RadioOption<T extends string> {
  id: T;
  label: string;
}

export interface RadioGroupProps<T extends string> {
  options: readonly RadioOption<T>[];
  value: T;
  onChange: (next: T) => void;
  ariaLabel: string;
  className?: string;
}

/**
 * Compact control-radius segmented radio group (Option 1A in Gear 1 UI study, ADR 0007 §6).
 * Matches control height while remaining visually distinct from full-pill SegmentedTabs.
 */
export function RadioGroup<T extends string>({
  options,
  value,
  onChange,
  ariaLabel,
  className = '',
}: RadioGroupProps<T>) {
  const buttonRefs = useRef<(HTMLButtonElement | null)[]>([]);
  const activeIndex = options.findIndex((opt) => opt.id === value);

  const handleKeyDown = (index: number, event: KeyboardEvent<HTMLButtonElement>) => {
    if (options.length === 0) return;
    let nextIndex: number | null = null;
    if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
      nextIndex = (index + 1) % options.length;
    } else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
      nextIndex = (index - 1 + options.length) % options.length;
    }
    if (nextIndex === null) return;

    event.preventDefault();
    const nextOption = options[nextIndex];
    onChange(nextOption.id);
    buttonRefs.current[nextIndex]?.focus();
  };

  return (
    <div
      role="radiogroup"
      aria-label={ariaLabel}
      className={[
        'inline-flex items-center p-0.5 gap-0.5 bg-[var(--surface-card)] border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
    >
      {options.map((opt, index) => {
        const active = opt.id === value;
        const tabIndex = active || (activeIndex === -1 && index === 0) ? 0 : -1;
        return (
          <button
            key={opt.id}
            ref={(el) => {
              buttonRefs.current[index] = el;
            }}
            type="button"
            role="radio"
            aria-checked={active}
            tabIndex={tabIndex}
            onClick={() => onChange(opt.id)}
            onKeyDown={(e) => handleKeyDown(index, e)}
            className={[
              'inline-flex items-center justify-center h-7 px-2.5 text-xs font-medium rounded-[7px]',
              'leading-none whitespace-nowrap transition-colors cursor-pointer select-none',
              'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]',
              active
                ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]',
            ].join(' ')}
          >
            {opt.label}
          </button>
        );
      })}
    </div>
  );
}
