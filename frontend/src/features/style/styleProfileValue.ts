export type StyleProfileMode = 'curator' | 'library' | 'off';

export interface ParsedStyleProfileValue {
  mode: StyleProfileMode;
  slug: string | null;
  raw: string;
}

export const STYLE_LIBRARY_PREFIX = 'library:';
export const STYLE_SLUG_REGEX = /^[a-z0-9][a-z0-9_-]{0,63}$/;

/**
 * Parses a canonical `style_profile` policy leaf value (`"curator"` | `"off"` | `"library:<slug>"`).
 * Unrecognized/blank values default safely to `"curator"`.
 */
export function parseStyleProfileValue(raw: unknown): ParsedStyleProfileValue {
  if (typeof raw !== 'string') {
    return { mode: 'curator', slug: null, raw: 'curator' };
  }
  const trimmed = raw.trim();
  if (trimmed === 'off') {
    return { mode: 'off', slug: null, raw: 'off' };
  }
  if (trimmed.startsWith(STYLE_LIBRARY_PREFIX)) {
    const slug = trimmed.slice(STYLE_LIBRARY_PREFIX.length).trim();
    return { mode: 'library', slug: slug || null, raw: trimmed };
  }
  return { mode: 'curator', slug: null, raw: 'curator' };
}

export function formatStyleProfileValue(mode: StyleProfileMode, slug?: string | null): string {
  if (mode === 'off') return 'off';
  if (mode === 'library') {
    const cleaned = (slug ?? '').trim();
    return cleaned ? `${STYLE_LIBRARY_PREFIX}${cleaned}` : STYLE_LIBRARY_PREFIX;
  }
  return 'curator';
}

export function isValidStyleSlug(slug: string): boolean {
  return STYLE_SLUG_REGEX.test(slug.trim());
}

/**
 * Derives a valid lowercase slug matching `^[a-z0-9][a-z0-9_-]{0,63}$` from a display name.
 */
export function slugifyStyleName(name: string, fallback = 'custom-style'): string {
  const normalized = name
    .toLowerCase()
    .trim()
    .replace(/[^a-z0-9_-]+/g, '-')
    .replace(/^[-_]+|[-_]+$/g, '')
    .slice(0, 64);
  if (normalized && STYLE_SLUG_REGEX.test(normalized)) {
    return normalized;
  }
  return fallback;
}
