import type { ReactNode } from 'react';

export type BadgeTone = 'neutral' | 'accent' | 'override' | 'ok' | 'warn' | 'danger';

export interface BadgeProps {
  tone?: BadgeTone;
  mono?: boolean;
  children: ReactNode;
  title?: string;
}

const TONE_CLASSES: Record<BadgeTone, string> = {
  neutral: 'bg-[var(--surface-subtle)] text-[var(--ink-muted)] border border-[var(--border-subtle)]',
  accent: 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] border border-transparent',
  override: 'bg-[var(--override-bg)] text-[var(--override-ink)] border border-[var(--override-border)]',
  ok: 'bg-[var(--ok-bg)] text-[var(--ok-ink)] border border-[var(--ok-border)]',
  warn: 'bg-[var(--warn-bg)] text-[var(--warn-ink)] border border-[var(--warn-border)]',
  danger: 'bg-[var(--danger-bg)] text-[var(--danger-ink)] border border-[var(--danger-border)]',
};

/**
 * Rounded pill badge using fixed height + leading-none flex centering so uppercase labels
 * (e.g. "MCP") and mixed-case text sit optically centered vertically.
 */
export function Badge({ tone = 'neutral', mono = false, children, title }: BadgeProps) {
  return (
    <span
      title={title}
      className={[
        'inline-flex items-center justify-center h-6 px-2.5 rounded-[var(--radius-pill)]',
        'text-[12px] font-medium leading-none whitespace-nowrap select-none tabular-nums',
        mono ? 'font-mono' : '',
        TONE_CLASSES[tone],
      ].join(' ')}
    >
      {children}
    </span>
  );
}
