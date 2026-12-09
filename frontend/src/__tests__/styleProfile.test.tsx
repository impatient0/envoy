import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import {
  buildSectionsForScope,
  LONG_DURATION_FIELDS,
  MULTILINE_STRING_FIELDS,
} from '../api/policySections';
import { DurationInput } from '../ui/composites/DurationInput';
import type { ContactStyleProfileResponse } from '../api/types';
import { StyleProfileTab } from '../features/contacts/StyleProfileTab';
import { ThemeProvider } from '../ui/theme';

const SAMPLE_PROFILE: ContactStyleProfileResponse = {
  chat_id: 100042,
  available: true,
  status: 'ready',
  source_sample_turns: 48,
  source_latest_msg_id: 503,
  curated_model: 'anthropic/claude-sonnet-5.5',
  curated_at: '2026-12-09T12:00:00Z',
  updated_at: '2026-12-09T12:00:00Z',
  pinned: false,
  metrics: {
    mean_bubbles: 2.15,
    median_bubble_chars: 38,
    lowercase_frac: 0.84,
    trailing_period_frac: 0.12,
    emoji_rate: 0.22,
    sticker_share: 0.04,
    reaction_rate: 0.19,
  },
  curated: {
    pragmatic_notes: [
      'Splits playful banter into 2–3 lowercase bubbles',
      'Uses quote-replies when circling back to an earlier question',
    ],
    top_emojis: ['🔥', '😂'],
    top_reactions: ['🔥', '👍'],
    excerpts: [
      {
        snippet_id: 's1',
        slot: 'multi_bubble_reply',
        why: 'Shows natural 2-bubble rhythm',
        messages: [
          {
            msg_id: 490,
            role: 'peer',
            timestamp: 1765280000,
            text: 'Did you check out that coffee roaster?',
            reactions: [],
          },
          {
            msg_id: 491,
            role: 'owner',
            timestamp: 1765280060,
            text: 'not yet, walked past it yesterday',
            reactions: [],
          },
          {
            msg_id: 492,
            role: 'owner',
            timestamp: 1765280075,
            text: 'smelled dangerously good tbh',
            reactions: [{ emoji: '🔥', count: 1, chosen: false }],
          },
        ],
      },
      {
        snippet_id: 's2',
        slot: 'quote_reply',
        why: 'Native quote-reply to a reminder',
        messages: [
          {
            msg_id: 494,
            role: 'peer',
            timestamp: 1765281000,
            text: 'Send me that synth playlist!',
            reactions: [],
          },
          {
            msg_id: 495,
            role: 'owner',
            timestamp: 1765281100,
            text: 'haha fair, dropping it tonight',
            reply_to_msg_id: 494,
            reactions: [],
          },
        ],
      },
    ],
  },
};

function renderTab(chatId = 100042) {
  return render(
    <ThemeProvider>
      <MemoryRouter>
        <StyleProfileTab chatId={chatId} />
      </MemoryRouter>
    </ThemeProvider>,
  );
}

describe('Style Curator policy sections & StyleProfileTab', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('groups style_curator.* into its dedicated Defaults section and marks instructions multiline & refresh_interval long-duration', () => {
    const sections = buildSectionsForScope('defaults', [
      'semantic_classifier.model',
      'style_curator.model',
      'style_curator.instructions',
      'style_curator.max_prompt_gap',
      'style_curator.refresh_interval',
      'style_curator.target_excerpts',
    ]);
    const styleSec = sections.find((s) => s.id === 'style_curator');
    expect(styleSec).toBeDefined();
    expect(styleSec?.label).toBe('Style Curator');
    expect(styleSec?.match('style_curator.model')).toBe(true);
    expect(styleSec?.match('style_curator.instructions')).toBe(true);
    expect(sections.some((s) => s.id === 'other')).toBe(false);
    expect(MULTILINE_STRING_FIELDS.has('style_curator.instructions')).toBe(true);
    expect(LONG_DURATION_FIELDS.has('style_curator.refresh_interval')).toBe(true);
  });

  it('renders lengthy h/d/w unit pills on DurationInput when scale is long', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    render(
      <ThemeProvider>
        <DurationInput
          ariaLabel="style_curator.refresh_interval"
          scale="long"
          value="14d"
          onChange={onChange}
        />
      </ThemeProvider>,
    );
    expect(screen.getByLabelText('style_curator.refresh_interval')).toHaveValue('14');
    expect(screen.getByRole('button', { name: 'h' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'd' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('button', { name: 'w' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'ms' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'w' }));
    expect(onChange).toHaveBeenCalledWith('14w');
  });

  it('renders metrics, read-only curator rationale, and verbatim excerpts with quote-reply & reactions', async () => {
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);

    renderTab();

    expect(await screen.findByText('Curated Style Profile')).toBeInTheDocument();
    expect(screen.getByText('anthropic/claude-sonnet-5.5')).toBeInTheDocument();
    expect(screen.getByText('2.15')).toBeInTheDocument();
    expect(screen.getByText('84%')).toBeInTheDocument();
    expect(screen.getByText('Shows natural 2-bubble rhythm')).toBeInTheDocument();
    expect(screen.getByText('reply to #494')).toBeInTheDocument();
    expect(screen.getByText('smelled dangerously good tbh')).toBeInTheDocument();
  });

  it('supports bubble-level trimming, protects last owner bubble, and saves trimmed msg_ids via PUT', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    const updateSpy = vi
      .spyOn(adminApi, 'updateContactStyleProfile')
      .mockResolvedValue({ ...SAMPLE_PROFILE, pinned: true });

    renderTab();
    await screen.findByTestId('style-excerpt-s2');

    // In s2, msg #495 is the only owner bubble -> its trim button must be disabled.
    const s2Card = screen.getByTestId('style-excerpt-s2');
    expect(within(s2Card).getByLabelText('Trim bubble #495')).toBeDisabled();

    // Trim peer bubble #494 from s2.
    await user.click(within(s2Card).getByLabelText('Trim bubble #494'));
    expect(within(s2Card).queryByTestId('style-bubble-494')).not.toBeInTheDocument();
    expect(within(s2Card).getByRole('button', { name: /Restore 1 trimmed/i })).toBeInTheDocument();

    // Save changes via StickySaveBar.
    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith(100042, {
        excerpts: [
          { snippet_id: 's1', msg_ids: [490, 491, 492] },
          { snippet_id: 's2', msg_ids: [495] },
        ],
      });
    });
  });

  it('edits pragmatic notes and reorders excerpts on save', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    const updateSpy = vi
      .spyOn(adminApi, 'updateContactStyleProfile')
      .mockResolvedValue({ ...SAMPLE_PROFILE, pinned: true });

    renderTab();
    await screen.findByLabelText('New pragmatic note');

    await user.type(screen.getByLabelText('New pragmatic note'), 'Prefers short English slang');
    await user.click(screen.getByRole('button', { name: 'Add note' }));
    await user.click(screen.getByLabelText('Move excerpt s2 up'));

    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith(100042, {
        pragmatic_notes: [
          'Splits playful banter into 2–3 lowercase bubbles',
          'Uses quote-replies when circling back to an earlier question',
          'Prefers short English slang',
        ],
        excerpts: [
          { snippet_id: 's2', msg_ids: [494, 495] },
          { snippet_id: 's1', msg_ids: [490, 491, 492] },
        ],
      });
    });
  });

  it('toggles pin, confirms refresh when pinned, and confirms reset via DELETE', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    const updateSpy = vi
      .spyOn(adminApi, 'updateContactStyleProfile')
      .mockResolvedValue({ ...SAMPLE_PROFILE, pinned: true });
    const refreshSpy = vi.spyOn(adminApi, 'refreshContactStyleProfile').mockResolvedValue({
      ...SAMPLE_PROFILE,
      pinned: true,
      status: 'refreshing',
    });
    const deleteSpy = vi.spyOn(adminApi, 'deleteContactStyleProfile').mockResolvedValue({
      chat_id: 100042,
      available: false,
      status: 'none',
      source_sample_turns: 0,
      pinned: false,
    });

    renderTab();
    await screen.findByRole('button', { name: /^Pin$/i });

    // 1. Toggle Pin -> PUT { pinned: true }
    await user.click(screen.getByRole('button', { name: /^Pin$/i }));
    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith(100042, { pinned: true });
    });

    // 2. Refresh while pinned -> opens confirmation dialog first
    await user.click(screen.getByRole('button', { name: /^Refresh$/i }));
    expect(screen.getByText('Overwrite pinned style profile?')).toBeInTheDocument();
    expect(refreshSpy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: 'Refresh & Overwrite' }));
    await waitFor(() => {
      expect(refreshSpy).toHaveBeenCalledWith(100042);
    });

    // 3. Reset -> opens confirmation dialog and calls DELETE
    await user.click(screen.getByRole('button', { name: /^Reset$/i }));
    expect(screen.getByText('Reset curated style profile?')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Reset Profile' }));

    await waitFor(() => {
      expect(deleteSpy).toHaveBeenCalledWith(100042);
    });
    expect(await screen.findByText('No curated style profile yet')).toBeInTheDocument();
  });
});
