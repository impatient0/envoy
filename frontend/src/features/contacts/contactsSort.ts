import type { ContactSummary } from '../../api/types';

export type ContactSortMode = 'recent' | 'name' | 'id';

export const CONTACTS_SORT_STORAGE_KEY = 'envoy.admin.contacts.sort';

export const CONTACT_SORT_OPTIONS: { value: ContactSortMode; label: string }[] = [
  { value: 'recent', label: 'Sort: Most recent' },
  { value: 'name', label: 'Sort: Name (A–Z)' },
  { value: 'id', label: 'Sort: Chat ID' },
];

export function loadStoredContactSort(): ContactSortMode {
  try {
    const raw = window.localStorage.getItem(CONTACTS_SORT_STORAGE_KEY);
    if (raw === 'recent' || raw === 'name' || raw === 'id') {
      return raw;
    }
  } catch {
    // Ignore storage unavailability in restricted browser contexts.
  }
  return 'recent';
}

export function saveStoredContactSort(mode: ContactSortMode): void {
  try {
    window.localStorage.setItem(CONTACTS_SORT_STORAGE_KEY, mode);
  } catch {
    // Ignore storage errors.
  }
}

function contactSortName(contact: ContactSummary): string {
  return (contact.display_name || contact.username || `Chat ${contact.chat_id}`).trim();
}

export function compareContacts(
  a: ContactSummary,
  b: ContactSummary,
  mode: ContactSortMode,
): number {
  if (mode === 'recent') {
    const aTime = a.last_message_at ?? null;
    const bTime = b.last_message_at ?? null;
    if (aTime !== null && bTime !== null && aTime !== bTime) {
      return bTime - aTime;
    }
    if (aTime !== null && bTime === null) return -1;
    if (aTime === null && bTime !== null) return 1;
    return a.chat_id - b.chat_id;
  }
  if (mode === 'name') {
    const cmp = contactSortName(a).localeCompare(contactSortName(b), undefined, {
      sensitivity: 'base',
    });
    if (cmp !== 0) return cmp;
    return a.chat_id - b.chat_id;
  }
  return a.chat_id - b.chat_id;
}

export function partitionAndSortContacts(
  contacts: ContactSummary[],
  favoriteChatIds: number[],
  sortMode: ContactSortMode,
): { pinned: ContactSummary[]; unpinned: ContactSummary[] } {
  const rankByChatId = new Map<number, number>();
  favoriteChatIds.forEach((chatId, idx) => {
    if (!rankByChatId.has(chatId)) {
      rankByChatId.set(chatId, idx);
    }
  });

  const pinned: ContactSummary[] = [];
  const unpinned: ContactSummary[] = [];
  for (const contact of contacts) {
    if (rankByChatId.has(contact.chat_id)) {
      pinned.push(contact);
    } else {
      unpinned.push(contact);
    }
  }

  pinned.sort((a, b) => (rankByChatId.get(a.chat_id) ?? 0) - (rankByChatId.get(b.chat_id) ?? 0));
  unpinned.sort((a, b) => compareContacts(a, b, sortMode));
  return { pinned, unpinned };
}

/**
 * Reorders a visible subset of pinned favorites without dropping hidden favorites
 * (for example when a search/tag filter is active).
 */
export function reorderVisibleFavorites(
  allFavoriteIds: number[],
  visibleFavoriteIds: number[],
  activeChatId: number,
  overChatId: number,
): number[] {
  const oldIndex = visibleFavoriteIds.indexOf(activeChatId);
  const newIndex = visibleFavoriteIds.indexOf(overChatId);
  if (oldIndex < 0 || newIndex < 0 || oldIndex === newIndex) {
    return allFavoriteIds;
  }
  const reorderedVisible = [...visibleFavoriteIds];
  const [moved] = reorderedVisible.splice(oldIndex, 1);
  reorderedVisible.splice(newIndex, 0, moved);

  const visibleSet = new Set(visibleFavoriteIds);
  let cursor = 0;
  return allFavoriteIds.map((id) => (visibleSet.has(id) ? reorderedVisible[cursor++] : id));
}

export function formatRelativeInteraction(
  unixSec: number | null | undefined,
  nowMs: number = Date.now(),
): string | null {
  if (unixSec === null || unixSec === undefined || !Number.isFinite(unixSec)) {
    return null;
  }
  const diffSec = Math.floor((nowMs - unixSec * 1000) / 1000);
  if (diffSec < 60) return 'just now';
  const mins = Math.floor(diffSec / 60);
  if (mins < 60) return `${mins}m ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `${hrs}h ago`;
  const days = Math.floor(hrs / 24);
  if (days < 30) return `${days}d ago`;
  const date = new Date(unixSec * 1000);
  if (Number.isNaN(date.getTime())) return null;
  return date.toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
}
