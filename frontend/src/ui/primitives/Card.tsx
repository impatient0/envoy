import type { ReactNode } from 'react';

export function Card({
  children,
  className = '',
}: {
  children: ReactNode;
  className?: string;
}) {
  return (
    <section
      className={[
        'bg-[var(--surface-card)] border border-[var(--border-subtle)] rounded-[var(--radius-card)]',
        'shadow-[var(--shadow-card)]',
        className,
      ].join(' ')}
    >
      {children}
    </section>
  );
}

export function CardHeader({
  title,
  description,
  actions,
}: {
  title: ReactNode;
  description?: ReactNode;
  actions?: ReactNode;
}) {
  return (
    <div className="flex flex-wrap items-start justify-between gap-3 px-5 py-4 border-b border-[var(--border-subtle)]">
      <div className="space-y-1 min-w-0">
        <h2 className="text-sm font-semibold tracking-tight text-[var(--ink-primary)]">{title}</h2>
        {description ? <p className="text-xs text-[var(--ink-muted)]">{description}</p> : null}
      </div>
      {actions ? <div className="flex flex-wrap items-center gap-2">{actions}</div> : null}
    </div>
  );
}

export function CardBody({
  children,
  className = '',
}: {
  children: ReactNode;
  className?: string;
}) {
  return <div className={['p-5', className].join(' ')}>{children}</div>;
}

export function SubtlePanel({
  children,
  className = '',
}: {
  children: ReactNode;
  className?: string;
}) {
  return (
    <div
      className={[
        'bg-[var(--surface-subtle)] border border-[var(--border-subtle)] rounded-[var(--radius-panel)]',
        className,
      ].join(' ')}
    >
      {children}
    </div>
  );
}
