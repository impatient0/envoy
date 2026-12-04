import type { ReactNode } from 'react';

export function EmptyState({
  title,
  description,
  action,
}: {
  title: ReactNode;
  description?: ReactNode;
  action?: ReactNode;
}) {
  return (
    <div className="flex flex-col items-center justify-center text-center py-12 px-6 rounded-[var(--radius-card)] border border-dashed border-[var(--border-strong)] bg-[var(--surface-subtle)]/40 space-y-2.5">
      <div className="text-sm font-semibold text-[var(--ink-primary)]">{title}</div>
      {description ? <p className="text-xs text-[var(--ink-muted)] max-w-md">{description}</p> : null}
      {action ? <div className="pt-1">{action}</div> : null}
    </div>
  );
}
