import { useLayoutEffect, useRef, useState, type KeyboardEvent } from 'react';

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
 * Compact control-radius segmented radio group (Option 1A in Gear 1 UI study, ADR 0007 §6)
 * with smooth R2 sliding soft-pill indicator (210ms ease-out, zero overshoot).
 */
export function RadioGroup<T extends string>({
  options,
  value,
  onChange,
  ariaLabel,
  className = '',
}: RadioGroupProps<T>) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const buttonRefs = useRef<(HTMLButtonElement | null)[]>([]);
  const activeIndex = options.findIndex((opt) => opt.id === value);

  const [indicator, setIndicator] = useState<{ left: number; width: number; animated: boolean }>({
    left: 0,
    width: 0,
    animated: false,
  });
  const hasMeasuredRef = useRef(false);

  useLayoutEffect(() => {
    const updatePosition = (animate: boolean) => {
      const btn = activeIndex >= 0 ? buttonRefs.current[activeIndex] : null;
      if (!btn || btn.offsetWidth <= 0) {
        setIndicator((prev) => (prev.width === 0 ? prev : { left: 0, width: 0, animated: false }));
        return;
      }
      const nextLeft = btn.offsetLeft;
      const nextWidth = btn.offsetWidth;
      setIndicator({
        left: nextLeft,
        width: nextWidth,
        animated: animate && hasMeasuredRef.current,
      });
      hasMeasuredRef.current = true;
    };

    updatePosition(true);

    if (typeof ResizeObserver === 'undefined' || !containerRef.current) {
      return;
    }
    const observer = new ResizeObserver(() => {
      updatePosition(false);
    });
    observer.observe(containerRef.current);
    return () => observer.disconnect();
  }, [activeIndex, options]);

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

  const hasIndicator = indicator.width > 0;

  return (
    <div
      ref={containerRef}
      role="radiogroup"
      aria-label={ariaLabel}
      className={[
        'relative inline-flex items-center p-0.5 gap-0.5 bg-[var(--surface-card)] border border-[var(--border-strong)] rounded-[var(--radius-ctrl)]',
        className,
      ]
        .filter(Boolean)
        .join(' ')}
    >
      {hasIndicator ? (
        <span
          aria-hidden="true"
          className={[
            'envoy-radio-indicator pointer-events-none absolute top-0.5 left-0 h-7 rounded-[7px] bg-[var(--accent-soft)] z-0',
            indicator.animated ? 'envoy-radio-indicator-animated' : '',
          ].join(' ')}
          style={{
            width: `${indicator.width}px`,
            transform: `translateX(${indicator.left}px)`,
          }}
        />
      ) : null}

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
              'relative z-[1] inline-flex items-center justify-center h-7 px-2.5 text-xs font-medium rounded-[7px]',
              'leading-none whitespace-nowrap transition-colors duration-150 cursor-pointer select-none',
              'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)]',
              active
                ? hasIndicator
                  ? 'text-[var(--accent-soft-ink)]'
                  : 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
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
