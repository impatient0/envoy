import { useEffect, type ReactNode } from 'react';
import { X } from 'lucide-react';

export type BannerTone = 'info' | 'warn' | 'danger' | 'ok';

const DEFAULT_OK_AUTO_DISMISS_MS = 5000;

const TONE_CLASSES: Record<BannerTone, string> = {
  info: 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] border-[var(--border-subtle)]',
  warn: 'bg-[var(--warn-bg)] text-[var(--warn-ink)] border-[var(--warn-border)]',
  danger: 'bg-[var(--danger-bg)] text-[var(--danger-ink)] border-[var(--danger-border)]',
  ok: 'bg-[var(--ok-bg)] text-[var(--ok-ink)] border-[var(--ok-border)]',
};

export function Banner({
  tone = 'info',
  children,
  action,
  onDismiss,
  dismissLabel = 'Dismiss notification',
  autoDismissMs,
}: {
  tone?: BannerTone;
  children: ReactNode;
  action?: ReactNode;
  onDismiss?: () => void;
  dismissLabel?: string;
  /** Optional TTL in ms before calling onDismiss; defaults to 5000ms for dismissible 'ok' banners (pass 0 to disable). */
  autoDismissMs?: number;
}) {
  const effectiveTtl =
    autoDismissMs !== undefined ? autoDismissMs : tone === 'ok' && onDismiss ? DEFAULT_OK_AUTO_DISMISS_MS : 0;

  useEffect(() => {
    if (!onDismiss || effectiveTtl <= 0) return;
    const timer = window.setTimeout(() => {
      onDismiss();
    }, effectiveTtl);
    return () => window.clearTimeout(timer);
  }, [onDismiss, effectiveTtl, children]);

  return (
    <div
      role={tone === 'danger' || tone === 'warn' ? 'alert' : 'status'}
      className={[
        'flex flex-wrap items-center justify-between gap-3 px-4 py-3',
        'rounded-[var(--radius-panel)] border text-xs',
        TONE_CLASSES[tone],
      ].join(' ')}
    >
      <div className="min-w-0 flex-1 leading-relaxed">{children}</div>
      {action || onDismiss ? (
        <div className="shrink-0 flex items-center gap-2">
          {action}
          {onDismiss ? (
            <button
              type="button"
              onClick={onDismiss}
              aria-label={dismissLabel}
              className="p-1 -mr-1 rounded-[var(--radius-ctrl)] opacity-75 hover:opacity-100 hover:bg-black/5 dark:hover:bg-white/10 transition-opacity cursor-pointer"
            >
              <X className="w-3.5 h-3.5" />
            </button>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
