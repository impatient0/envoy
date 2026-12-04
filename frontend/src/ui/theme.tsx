import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';

export type PaletteId = 'nordic' | 'stone' | 'mist' | 'plum';
export type AppearanceMode = 'system' | 'light' | 'dark';
export type ResolvedTheme = 'light' | 'dark';

export interface PaletteMeta {
  id: PaletteId;
  label: string;
  swatchLight: string;
  swatchDark: string;
}

export const PALETTES: readonly PaletteMeta[] = [
  { id: 'nordic', label: 'Nordic Slate', swatchLight: '#3652C9', swatchDark: '#7D99FF' },
  { id: 'stone', label: 'Warm Stone', swatchLight: '#276956', swatchDark: '#6CC2A5' },
  { id: 'mist', label: 'Mist Cobalt', swatchLight: '#1A5BC4', swatchDark: '#68A8FF' },
  { id: 'plum', label: 'Porcelain Plum', swatchLight: '#633BB8', swatchDark: '#B49AFF' },
] as const;

const PALETTE_STORAGE_KEY = 'envoy.admin.palette';
const APPEARANCE_STORAGE_KEY = 'envoy.admin.appearance';

function readStoredPalette(): PaletteId {
  try {
    const raw = window.localStorage.getItem(PALETTE_STORAGE_KEY);
    if (raw === 'nordic' || raw === 'stone' || raw === 'mist' || raw === 'plum') {
      return raw;
    }
  } catch {
    // Ignore storage access errors in restricted contexts.
  }
  return 'nordic';
}

function readStoredAppearance(): AppearanceMode {
  try {
    const raw = window.localStorage.getItem(APPEARANCE_STORAGE_KEY);
    if (raw === 'system' || raw === 'light' || raw === 'dark') {
      return raw;
    }
  } catch {
    // Ignore storage access errors in restricted contexts.
  }
  return 'system';
}

function detectSystemTheme(): ResolvedTheme {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return 'light';
  }
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

interface ThemeContextValue {
  palette: PaletteId;
  appearance: AppearanceMode;
  resolvedTheme: ResolvedTheme;
  setPalette: (palette: PaletteId) => void;
  setAppearance: (appearance: AppearanceMode) => void;
}

const ThemeContext = createContext<ThemeContextValue | null>(null);

export function ThemeProvider({ children }: { children: ReactNode }) {
  const [palette, setPaletteState] = useState<PaletteId>(readStoredPalette);
  const [appearance, setAppearanceState] = useState<AppearanceMode>(readStoredAppearance);
  const [systemTheme, setSystemTheme] = useState<ResolvedTheme>(detectSystemTheme);

  useEffect(() => {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
      return;
    }
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    const handler = (event: MediaQueryListEvent) => {
      setSystemTheme(event.matches ? 'dark' : 'light');
    };
    mq.addEventListener('change', handler);
    return () => mq.removeEventListener('change', handler);
  }, []);

  const resolvedTheme: ResolvedTheme = appearance === 'system' ? systemTheme : appearance;

  useEffect(() => {
    const root = document.documentElement;
    root.dataset.palette = palette;
    root.dataset.theme = resolvedTheme;
  }, [palette, resolvedTheme]);

  const setPalette = (next: PaletteId) => {
    setPaletteState(next);
    try {
      window.localStorage.setItem(PALETTE_STORAGE_KEY, next);
    } catch {
      // Ignore storage failures.
    }
  };

  const setAppearance = (next: AppearanceMode) => {
    setAppearanceState(next);
    try {
      window.localStorage.setItem(APPEARANCE_STORAGE_KEY, next);
    } catch {
      // Ignore storage failures.
    }
  };

  const value = useMemo<ThemeContextValue>(
    () => ({ palette, appearance, resolvedTheme, setPalette, setAppearance }),
    [palette, appearance, resolvedTheme],
  );

  return <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>;
}

export function useTheme(): ThemeContextValue {
  const ctx = useContext(ThemeContext);
  if (!ctx) {
    throw new Error('useTheme must be used within a ThemeProvider');
  }
  return ctx;
}
