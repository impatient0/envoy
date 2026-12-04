export interface TabOption<T extends string> {
  id: T;
  label: string;
  count?: number;
}

export interface SegmentedTabsProps<T extends string> {
  options: readonly TabOption<T>[];
  value: T;
  onChange: (next: T) => void;
  ariaLabel?: string;
}

export function SegmentedTabs<T extends string>({
  options,
  value,
  onChange,
  ariaLabel,
}: SegmentedTabsProps<T>) {
  return (
    <div
      role="tablist"
      aria-label={ariaLabel}
      className="inline-flex items-center gap-1 p-1 rounded-[var(--radius-pill)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] max-w-full overflow-x-auto"
    >
      {options.map((opt) => {
        const active = opt.id === value;
        return (
          <button
            key={opt.id}
            type="button"
            role="tab"
            aria-selected={active}
            onClick={() => onChange(opt.id)}
            className={[
              'inline-flex items-center justify-center gap-1.5 h-7 px-3 rounded-[var(--radius-pill)]',
              'text-xs font-medium leading-none whitespace-nowrap transition-all cursor-pointer select-none',
              active
                ? 'bg-[var(--surface-card)] text-[var(--ink-primary)] shadow-xs'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]',
            ].join(' ')}
          >
            <span>{opt.label}</span>
            {opt.count !== undefined && opt.count > 0 ? (
              <span
                className={[
                  'inline-flex items-center justify-center min-w-[18px] h-[18px] px-1 rounded-full text-[11px] font-mono leading-none',
                  active
                    ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
                    : 'bg-[var(--surface-hover)] text-[var(--ink-muted)]',
                ].join(' ')}
              >
                {opt.count}
              </span>
            ) : null}
          </button>
        );
      })}
    </div>
  );
}
