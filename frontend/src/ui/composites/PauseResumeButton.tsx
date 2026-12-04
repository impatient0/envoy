import { Pause, Play } from 'lucide-react';

export interface PauseResumeButtonProps {
  paused: boolean;
  loading?: boolean;
  verbose?: boolean;
  onClick: () => void;
}

/**
 * Constant-geometry Pause/Resume morph button (Option 1 without shape change):
 * smooth background/color transition + vertical cross-fade between Pause and Resume states
 * with fixed min-width so adjacent controls never shift.
 */
export function PauseResumeButton({
  paused,
  loading = false,
  verbose = false,
  onClick,
}: PauseResumeButtonProps) {
  const pauseLabel = verbose ? 'Pause Autonomy' : 'Pause';
  const resumeLabel = verbose ? 'Resume Autonomy' : 'Resume';
  const widthClass = verbose ? 'min-w-[154px]' : 'min-w-[96px]';

  return (
    <button
      type="button"
      disabled={loading}
      aria-label={paused ? resumeLabel : pauseLabel}
      onClick={onClick}
      className={[
        'relative inline-flex items-center justify-center h-8 px-3 overflow-hidden select-none cursor-pointer',
        'rounded-[var(--radius-ctrl)] text-xs font-semibold border',
        'transition-[background-color,color,border-color,transform] duration-[260ms] ease-[cubic-bezier(0.22,1,0.36,1)]',
        'active:scale-[0.97] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] focus-visible:ring-offset-1',
        'disabled:opacity-50 disabled:cursor-not-allowed',
        widthClass,
        paused
          ? 'bg-[var(--accent)] text-[var(--accent-ink)] border-transparent hover:bg-[var(--accent-hover)]'
          : 'bg-[var(--surface-card)] text-[var(--ink-primary)] border-[var(--border-strong)] hover:bg-[var(--surface-subtle)]',
      ].join(' ')}
    >
      {loading ? (
        <span className="leading-none">Working…</span>
      ) : (
        <>
          <span
            aria-hidden={paused}
            className={[
              'inline-flex items-center justify-center gap-1.5 leading-none',
              'transition-[opacity,transform] duration-200 ease-[cubic-bezier(0.22,1,0.36,1)]',
              paused
                ? 'absolute opacity-0 translate-y-1.5 scale-95 pointer-events-none'
                : 'opacity-100 translate-y-0 scale-100',
            ].join(' ')}
          >
            <Pause className="w-3.5 h-3.5 shrink-0" />
            <span>{pauseLabel}</span>
          </span>
          <span
            aria-hidden={!paused}
            className={[
              'inline-flex items-center justify-center gap-1.5 leading-none',
              'transition-[opacity,transform] duration-200 ease-[cubic-bezier(0.22,1,0.36,1)]',
              paused
                ? 'opacity-100 translate-y-0 scale-100'
                : 'absolute opacity-0 -translate-y-1.5 scale-95 pointer-events-none',
            ].join(' ')}
          >
            <Play className="w-3.5 h-3.5 shrink-0" />
            <span>{resumeLabel}</span>
          </span>
        </>
      )}
    </button>
  );
}
