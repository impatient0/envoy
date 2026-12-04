import { X } from 'lucide-react';
import type { ReactNode } from 'react';

export interface ChipProps {
  children: ReactNode;
  selected?: boolean;
  tone?: 'neutral' | 'accent';
  onClick?: () => void;
  onRemove?: () => void;
  mono?: boolean;
}

export function Chip({
  children,
  selected = false,
  tone = 'neutral',
  onClick,
  onRemove,
  mono = false,
}: ChipProps) {
  const baseClass = [
    'inline-flex items-center justify-center gap-1.5 h-7 px-3 rounded-[var(--radius-pill)]',
    'text-xs font-medium leading-none border transition-colors select-none',
    mono ? 'font-mono' : '',
    selected || tone === 'accent'
      ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] border-[var(--accent)]/35'
      : 'bg-[var(--surface-subtle)] text-[var(--ink-primary)] border-[var(--border-subtle)] hover:border-[var(--border-strong)]',
  ].join(' ');

  if (onClick && !onRemove) {
    return (
      <button type="button" onClick={onClick} aria-pressed={selected} className={`${baseClass} cursor-pointer`}>
        {children}
      </button>
    );
  }

  return (
    <span className={baseClass}>
      <span>{children}</span>
      {onRemove ? (
        <button
          type="button"
          onClick={onRemove}
          aria-label="Remove item"
          className="inline-flex items-center justify-center rounded-full p-0.5 hover:bg-black/10 cursor-pointer"
        >
          <X className="w-3 h-3" />
        </button>
      ) : null}
    </span>
  );
}
