import { useEffect, useRef, useState } from 'react';
import { Monitor, Moon, Palette, Sun, Check } from 'lucide-react';
import { PALETTES, useTheme, type AppearanceMode } from '../theme';
import { Button } from '../primitives';

const APPEARANCE_OPTIONS: { id: AppearanceMode; label: string; icon: typeof Sun }[] = [
  { id: 'system', label: 'System', icon: Monitor },
  { id: 'light', label: 'Light', icon: Sun },
  { id: 'dark', label: 'Dark', icon: Moon },
];

export function ThemePicker() {
  const { palette, appearance, resolvedTheme, setPalette, setAppearance } = useTheme();
  const [open, setOpen] = useState(false);
  const containerRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false);
    };
    window.addEventListener('mousedown', onPointerDown);
    window.addEventListener('keydown', onKeyDown);
    return () => {
      window.removeEventListener('mousedown', onPointerDown);
      window.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  return (
    <div ref={containerRef} className="relative">
      <Button
        variant="ghost"
        size="sm"
        aria-expanded={open}
        aria-haspopup="dialog"
        aria-label="Theme settings"
        onClick={() => setOpen((v) => !v)}
        icon={<Palette className="w-3.5 h-3.5" />}
      >
        Theme
      </Button>

      {open ? (
        <div
          role="dialog"
          aria-label="Theme picker"
          className="envoy-menu-pop absolute right-0 mt-2 w-64 p-3.5 z-40 rounded-[var(--radius-card)] bg-[var(--surface-card)] border border-[var(--border-strong)] shadow-[var(--shadow-float)] space-y-3.5"
        >
          <div className="space-y-1.5">
            <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
              Appearance
            </div>
            <div className="grid grid-cols-3 gap-1 p-1 rounded-[var(--radius-pill)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)]">
              {APPEARANCE_OPTIONS.map(({ id, label, icon: Icon }) => {
                const active = appearance === id;
                return (
                  <button
                    key={id}
                    type="button"
                    onClick={() => setAppearance(id)}
                    aria-pressed={active}
                    className={[
                      'inline-flex items-center justify-center gap-1 h-7 rounded-[var(--radius-pill)] text-xs font-medium leading-none cursor-pointer transition-colors',
                      active
                        ? 'bg-[var(--surface-card)] text-[var(--ink-primary)] shadow-xs'
                        : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]',
                    ].join(' ')}
                  >
                    <Icon className="w-3 h-3" />
                    <span>{label}</span>
                  </button>
                );
              })}
            </div>
          </div>

          <div className="space-y-1.5">
            <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
              Palette
            </div>
            <div className="space-y-1">
              {PALETTES.map((item) => {
                const active = palette === item.id;
                const swatch = resolvedTheme === 'dark' ? item.swatchDark : item.swatchLight;
                return (
                  <button
                    key={item.id}
                    type="button"
                    onClick={() => setPalette(item.id)}
                    aria-pressed={active}
                    className={[
                      'w-full flex items-center justify-between px-2.5 py-2 rounded-[var(--radius-ctrl)] text-xs font-medium transition-colors cursor-pointer',
                      active
                        ? 'bg-[var(--accent-soft)] text-[var(--accent-soft-ink)]'
                        : 'text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)]',
                    ].join(' ')}
                  >
                    <span className="flex items-center gap-2.5">
                      <span
                        className="w-3.5 h-3.5 rounded-full border border-black/15 shrink-0"
                        style={{ backgroundColor: swatch }}
                      />
                      <span>{item.label}</span>
                    </span>
                    {active ? <Check className="w-3.5 h-3.5" /> : null}
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      ) : null}
    </div>
  );
}
