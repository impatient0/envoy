import { useEffect, useId, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { Check, ChevronDown } from 'lucide-react';

export interface SelectOption {
  value: string;
  label: string;
  count?: number;
}

export interface SelectProps {
  options: readonly SelectOption[];
  value: string;
  onChange: (nextValue: string) => void;
  placeholder?: string;
  disabled?: boolean;
  size?: 'sm' | 'md';
  id?: string;
  ariaLabel?: string;
  icon?: ReactNode;
  className?: string;
}

/**
 * Custom rounded listbox select primitive matching Envoy design tokens.
 * Uses 12px left padding and 8px right chevron padding per Gear 1 UI study.
 */
export function Select({
  options,
  value,
  onChange,
  placeholder = 'Select…',
  disabled = false,
  size = 'md',
  id,
  ariaLabel,
  icon,
  className = '',
}: SelectProps) {
  const [open, setOpen] = useState(false);
  const [highlightedIdx, setHighlightedIdx] = useState(-1);
  const rootRef = useRef<HTMLDivElement>(null);
  const listboxId = useId();

  const selectedIndex = options.findIndex((o) => o.value === value);
  const selectedOption = selectedIndex >= 0 ? options[selectedIndex] : undefined;

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    window.addEventListener('mousedown', onPointerDown);
    return () => window.removeEventListener('mousedown', onPointerDown);
  }, [open]);

  const openMenu = () => {
    if (disabled || options.length === 0) return;
    setHighlightedIdx(selectedIndex >= 0 ? selectedIndex : 0);
    setOpen(true);
  };

  const commitIndex = (idx: number) => {
    const opt = options[idx];
    if (!opt) return;
    onChange(opt.value);
    setOpen(false);
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLButtonElement>) => {
    if (disabled) return;
    if (!open) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp' || e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        openMenu();
      }
      return;
    }

    switch (e.key) {
      case 'Escape':
        e.preventDefault();
        setOpen(false);
        break;
      case 'ArrowDown':
        e.preventDefault();
        setHighlightedIdx((prev) => (prev + 1) % options.length);
        break;
      case 'ArrowUp':
        e.preventDefault();
        setHighlightedIdx((prev) => (prev <= 0 ? options.length - 1 : prev - 1));
        break;
      case 'Home':
        e.preventDefault();
        setHighlightedIdx(0);
        break;
      case 'End':
        e.preventDefault();
        setHighlightedIdx(options.length - 1);
        break;
      case 'Enter':
      case ' ':
        e.preventDefault();
        if (highlightedIdx >= 0) {
          commitIndex(highlightedIdx);
        }
        break;
    }
  };

  const heightClass = size === 'sm' ? 'h-8 text-xs' : 'h-9 text-sm';

  return (
    <div ref={rootRef} className={['relative inline-block', className].join(' ')}>
      <button
        id={id}
        type="button"
        disabled={disabled}
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        aria-controls={open ? listboxId : undefined}
        onClick={() => (open ? setOpen(false) : openMenu())}
        onKeyDown={handleKeyDown}
        className={[
          'w-full inline-flex items-center justify-between gap-2.5 pl-3 pr-2',
          'bg-[var(--surface-card)] text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
          'border rounded-[var(--radius-ctrl)] transition-colors cursor-pointer select-none',
          'focus-visible:outline-none focus-visible:border-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--accent-soft)]',
          'disabled:opacity-55 disabled:cursor-not-allowed',
          open
            ? 'border-[var(--accent)] ring-2 ring-[var(--accent-soft)]'
            : 'border-[var(--border-strong)]',
          heightClass,
        ].join(' ')}
      >
        <span className="inline-flex items-center gap-1.5 min-w-0">
          {icon ? (
            <span className="shrink-0 text-[var(--ink-muted)] inline-flex items-center">
              {icon}
            </span>
          ) : null}
          <span className="truncate">
            {selectedOption ? (
              selectedOption.label
            ) : (
              <span className="text-[var(--ink-muted)]">{placeholder}</span>
            )}
          </span>
        </span>
        <ChevronDown
          className={[
            'w-4 h-4 shrink-0 text-[var(--ink-muted)] transition-transform duration-200',
            open ? 'rotate-180' : '',
          ].join(' ')}
        />
      </button>

      {open ? (
        <div
          id={listboxId}
          role="listbox"
          aria-label={ariaLabel}
          className={[
            'envoy-menu-pop absolute left-0 top-[calc(100%+6px)] z-40 min-w-full w-max max-w-xs max-h-64 overflow-y-auto',
            'p-1 bg-[var(--surface-card)] border border-[var(--border-strong)] rounded-[var(--radius-panel)] shadow-[var(--shadow-float)]',
          ].join(' ')}
        >
          {options.map((opt, idx) => {
            const isSelected = opt.value === value;
            const isHighlighted = idx === highlightedIdx;
            return (
              <button
                key={`${idx}:${opt.value}`}
                type="button"
                role="option"
                aria-selected={isSelected}
                onMouseEnter={() => setHighlightedIdx(idx)}
                onClick={() => commitIndex(idx)}
                className={[
                  'w-full flex items-center justify-between gap-4 px-2.5 py-1.5 rounded-[8px]',
                  'text-xs text-left transition-colors cursor-pointer select-none',
                  isSelected
                    ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] font-medium'
                    : isHighlighted
                      ? 'bg-[var(--surface-subtle)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
                ].join(' ')}
              >
                <span className="truncate">{opt.label}</span>
                <span className="inline-flex items-center gap-1.5 shrink-0">
                  {opt.count !== undefined ? (
                    <span className="inline-flex items-center justify-center min-w-[20px] h-5 px-1.5 rounded-full text-[11px] font-mono leading-none bg-[var(--surface-subtle)] text-[var(--ink-muted)]">
                      {opt.count}
                    </span>
                  ) : null}
                  {isSelected ? <Check className="w-3.5 h-3.5" /> : null}
                </span>
              </button>
            );
          })}
        </div>
      ) : null}
    </div>
  );
}
