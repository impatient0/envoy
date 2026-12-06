export interface UnderlineTabOption<T extends string = string> {
  id: T;
  label: string;
  count?: number;
}

export interface UnderlineTabsProps<T extends string = string> {
  options: readonly UnderlineTabOption<T>[];
  value: T;
  onChange: (next: T) => void;
  ariaLabel: string;
}

/**
 * Page-level underline tab bar (ADR 0007 §7, ADR 0008 §4) — visually distinct from inner
 * pill-style {@link SegmentedTabs} used for profile switching and policy section navigation.
 */
export function UnderlineTabs<T extends string = string>({
  options,
  value,
  onChange,
  ariaLabel,
}: UnderlineTabsProps<T>) {
  return (
    <div
      role="tablist"
      aria-label={ariaLabel}
      className="flex items-center gap-6 border-b border-[var(--border-subtle)]"
    >
      {options.map((tab) => {
        const selected = value === tab.id;
        return (
          <button
            key={tab.id}
            type="button"
            role="tab"
            aria-selected={selected}
            onClick={() => onChange(tab.id)}
            className={[
              'inline-flex items-center gap-1.5 pb-2.5 text-xs font-semibold transition-colors border-b-2 -mb-px cursor-pointer',
              selected
                ? 'border-[var(--accent)] text-[var(--ink-primary)]'
                : 'border-transparent text-[var(--ink-muted)] hover:text-[var(--ink-primary)]',
            ].join(' ')}
          >
            <span>{tab.label}</span>
            {tab.count !== undefined && tab.count > 0 ? (
              <span className="px-1.5 py-0.5 rounded-full text-[10px] font-mono bg-[var(--surface-subtle)] text-[var(--ink-muted)]">
                {tab.count}
              </span>
            ) : null}
          </button>
        );
      })}
    </div>
  );
}
