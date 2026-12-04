import { useEffect, useRef, useState } from 'react';
import { Banner, Button } from '../primitives';

export interface StickySaveBarProps {
  changedCount: number;
  clearedCount?: number;
  saving: boolean;
  error?: string | null;
  onDiscard: () => void;
  onSave: () => void;
}

/**
 * Floating save bar that uses an IntersectionObserver sentinel below itself to apply
 * a subtle symmetric upward+downward shadow ONLY while overlapping content above,
 * and zero shadow when resting naturally at the bottom of the page.
 */
export function StickySaveBar({
  changedCount,
  clearedCount = 0,
  saving,
  error,
  onDiscard,
  onSave,
}: StickySaveBarProps) {
  const total = changedCount + clearedCount;
  const sentinelRef = useRef<HTMLDivElement>(null);
  const [stuck, setStuck] = useState(false);

  useEffect(() => {
    const sentinel = sentinelRef.current;
    if (!sentinel || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(
      (entries) => {
        const entry = entries[0];
        if (entry) {
          setStuck(!entry.isIntersecting);
        }
      },
      { threshold: 0.99 },
    );
    observer.observe(sentinel);
    return () => observer.disconnect();
  }, [total]);

  if (total === 0 && !error) return null;

  return (
    <>
      <div className="sticky bottom-4 z-30 mt-6 space-y-2">
        {error ? <Banner tone="danger">{error}</Banner> : null}
        {total > 0 ? (
          <div
            data-stuck={stuck}
            className={[
              'envoy-bar-pop flex flex-wrap items-center justify-between gap-3 px-4 py-3',
              'rounded-[var(--radius-card)] bg-[var(--surface-card)] border transition-[box-shadow,border-color] duration-200',
              stuck
                ? 'border-[var(--accent)]/60 shadow-[var(--shadow-stuck)]'
                : 'border-[var(--border-strong)] shadow-none',
            ].join(' ')}
          >
            <div className="text-xs text-[var(--ink-primary)]">
              <span className="font-semibold">
                {changedCount > 0 ? `${changedCount} unsaved change${changedCount === 1 ? '' : 's'}` : ''}
                {changedCount > 0 && clearedCount > 0 ? ' · ' : ''}
                {clearedCount > 0 ? `${clearedCount} field reset${clearedCount === 1 ? '' : 's'}` : ''}
              </span>
              <span className="text-[var(--ink-muted)]"> · validated atomically before commit</span>
            </div>
            <div className="flex items-center gap-2">
              <Button variant="ghost" size="sm" disabled={saving} onClick={onDiscard}>
                Discard
              </Button>
              <Button variant="primary" size="sm" loading={saving} onClick={onSave}>
                Save Changes
              </Button>
            </div>
          </div>
        ) : null}
      </div>
      <div ref={sentinelRef} aria-hidden="true" className="h-px w-full" />
    </>
  );
}
