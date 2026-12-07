import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContactSummary } from '../api/types';
import { ContactsPage } from '../features/contacts/ContactsPage';
import {
  CONTACTS_SORT_STORAGE_KEY,
  formatRelativeInteraction,
  partitionAndSortContacts,
  reorderVisibleFavorites,
} from '../features/contacts/contactsSort';

const SAMPLE_CONTACTS: ContactSummary[] = [
  {
    chat_id: 1001,
    configured: true,
    tags: ['friend'],
    policy_profile: 'friend',
    policy_mode: 'autonomous',
    autonomy_paused: false,
    display_name: 'Zara',
    username: 'zara',
    last_message_at: 1795970000,
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
  {
    chat_id: 1002,
    configured: true,
    tags: ['friend'],
    policy_profile: 'friend',
    policy_mode: 'autonomous',
    autonomy_paused: false,
    display_name: 'Alice',
    username: 'alice',
    last_message_at: 1795979000,
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
  {
    chat_id: 1003,
    configured: true,
    tags: ['work'],
    policy_profile: 'work',
    policy_mode: 'shadow_draft',
    autonomy_paused: false,
    display_name: 'Bob',
    username: 'bob',
    last_message_at: null,
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
];

function getRenderedRowChatIds(): number[] {
  return screen
    .getAllByTestId(/^contact-row-\d+$/)
    .map((el) => Number(el.getAttribute('data-testid')?.replace('contact-row-', '')));
}

describe('contactsSort helpers', () => {
  it('partitions pinned contacts in explicit rank order and sorts unpinned by mode', () => {
    const byRecent = partitionAndSortContacts(SAMPLE_CONTACTS, [1003], 'recent');
    expect(byRecent.pinned.map((c) => c.chat_id)).toEqual([1003]);
    expect(byRecent.unpinned.map((c) => c.chat_id)).toEqual([1002, 1001]);

    const byName = partitionAndSortContacts(SAMPLE_CONTACTS, [], 'name');
    expect(byName.unpinned.map((c) => c.chat_id)).toEqual([1002, 1003, 1001]);

    const byId = partitionAndSortContacts(SAMPLE_CONTACTS, [], 'id');
    expect(byId.unpinned.map((c) => c.chat_id)).toEqual([1001, 1002, 1003]);
  });

  it('reorders visible favorites without dropping hidden favorites', () => {
    const all = [1001, 1002, 1003, 1004];
    const visible = [1001, 1003, 1004];
    expect(reorderVisibleFavorites(all, visible, 1004, 1001)).toEqual([1004, 1002, 1001, 1003]);
  });

  it('formats relative last-interaction timestamps cleanly', () => {
    const nowMs = 1_800_000_000_000;
    expect(formatRelativeInteraction(1_800_000_000 - 30, nowMs)).toBe('just now');
    expect(formatRelativeInteraction(1_800_000_000 - 180, nowMs)).toBe('3m ago');
    expect(formatRelativeInteraction(1_800_000_000 - 7200, nowMs)).toBe('2h ago');
    expect(formatRelativeInteraction(1_800_000_000 - 86400 * 4, nowMs)).toBe('4d ago');
    expect(formatRelativeInteraction(null, nowMs)).toBeNull();
  });
});

describe('ContactsPage sorting and favorites', () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('defaults to most recent interaction, supports switching sort modes, and pins/unpins favorites', async () => {
    const user = userEvent.setup();
    let storedFavorites: number[] = [1003];

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = init?.method ?? 'GET';
      if (url.startsWith('/admin/api/contacts/favorites') && method === 'PUT') {
        const parsed = JSON.parse(String(init?.body ?? '{}')) as { chat_ids: number[] };
        storedFavorites = parsed.chat_ids;
        return new Response(JSON.stringify({ chat_ids: storedFavorites }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (url.startsWith('/admin/api/contacts')) {
        return new Response(
          JSON.stringify({ contacts: SAMPLE_CONTACTS, favorite_chat_ids: storedFavorites }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url.startsWith('/admin/api/live/summary')) {
        return new Response(
          JSON.stringify({
            timestamp: '2026-12-07T00:00:00Z',
            active_chats: [],
            pending_wakes: [],
            pending_drafts: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response('{}', { status: 404 });
    });

    render(
      <MemoryRouter>
        <ContactsPage policies={null} onPoliciesRefresh={async () => {}} />
      </MemoryRouter>,
    );

    // Pinned (1003) at top, followed by most recent (1002 > 1001).
    await waitFor(() => {
      expect(getRenderedRowChatIds()).toEqual([1003, 1002, 1001]);
    });
    expect(screen.getByText('Pinned · 1')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Reorder Bob' })).toBeInTheDocument();

    // Switch sort to Chat ID -> 1003 stays pinned, unpinned become 1001, 1002.
    await user.click(screen.getByRole('button', { name: 'Sort contacts' }));
    await user.click(screen.getByRole('option', { name: 'Chat ID' }));
    expect(getRenderedRowChatIds()).toEqual([1003, 1001, 1002]);
    expect(window.localStorage.getItem(CONTACTS_SORT_STORAGE_KEY)).toBe('id');

    // Pin Zara (1001) -> appended after Bob (1003).
    await user.click(screen.getByRole('button', { name: 'Pin Zara' }));
    await waitFor(() => {
      expect(getRenderedRowChatIds()).toEqual([1003, 1001, 1002]);
      expect(storedFavorites).toEqual([1003, 1001]);
    });

    // Unpin Bob (1003) -> only Zara stays pinned; Bob returns to unpinned sorted by Chat ID.
    await user.click(screen.getByRole('button', { name: 'Unpin Bob' }));
    await waitFor(() => {
      expect(getRenderedRowChatIds()).toEqual([1001, 1002, 1003]);
      expect(storedFavorites).toEqual([1001]);
    });

    expect(fetchMock).toHaveBeenCalledWith(
      '/admin/api/contacts/favorites',
      expect.objectContaining({
        method: 'PUT',
        headers: expect.objectContaining({ 'X-Envoy-Admin-Request': '1' }),
      }),
    );
  });

  it('defaults to Non-ignored mode and surfaces ignored search matches with a one-click Show ignored action', async () => {
    const user = userEvent.setup();
    const contactsWithIgnored: ContactSummary[] = [
      ...SAMPLE_CONTACTS,
      {
        chat_id: 1004,
        configured: false,
        tags: [],
        policy_profile: 'default',
        policy_mode: 'ignore',
        autonomy_paused: false,
        display_name: 'Alexey (Gym)',
        username: 'alexey_fit',
        last_message_at: 1795980000,
        availability_windows: [],
        allow_emergency_quiet_hours_bypass: false,
      },
      {
        chat_id: 1005,
        configured: false,
        tags: [],
        policy_profile: 'default',
        policy_mode: 'ignore',
        autonomy_paused: false,
        display_name: 'Dmitry (Courier)',
        username: 'dmitry_delivery',
        last_message_at: 1795975000,
        availability_windows: [],
        allow_emergency_quiet_hours_bypass: false,
      },
    ];

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.startsWith('/admin/api/contacts')) {
        return new Response(
          JSON.stringify({ contacts: contactsWithIgnored, favorite_chat_ids: [] }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url.startsWith('/admin/api/live/summary')) {
        return new Response(
          JSON.stringify({
            timestamp: '2026-12-07T00:00:00Z',
            active_chats: [],
            pending_wakes: [],
            pending_drafts: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response('{}', { status: 404 });
    });

    render(
      <MemoryRouter>
        <ContactsPage policies={null} onPoliciesRefresh={async () => {}} />
      </MemoryRouter>,
    );

    // Ignored contacts (1004, 1005) are hidden by default under Non-ignored mode.
    await waitFor(() => {
      expect(getRenderedRowChatIds()).toEqual([1002, 1001, 1003]);
    });
    expect(screen.queryByText('Alexey (Gym)')).not.toBeInTheDocument();

    // Searching "al" matches Alice (visible) plus 1 hidden ignored contact (Alexey).
    const searchInput = screen.getByRole('textbox', { name: 'Search contacts' });
    await user.type(searchInput, 'al');
    expect(getRenderedRowChatIds()).toEqual([1002]);
    expect(screen.getByText(/1 ignored contact also matches/i)).toBeInTheDocument();

    // Clicking Show ignored switches to All modes and reveals Alexey (1004) alongside Alice (1002).
    await user.click(screen.getByRole('button', { name: 'Show ignored' }));
    expect(getRenderedRowChatIds()).toEqual([1004, 1002]);
    expect(screen.queryByText(/ignored contact/i)).not.toBeInTheDocument();
  });
});
