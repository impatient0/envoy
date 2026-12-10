import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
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
import type {
  ContactPragmaticsResponse,
  ContactStyleProfileResponse,
  PoliciesOverviewResponse,
} from '../api/types';
import { StyleProfileTab } from '../features/contacts/StyleProfileTab';
import { DefaultsPage } from '../features/policies/TierPages';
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

const EMPTY_PRAGMATICS: ContactPragmaticsResponse = {
  chat_id: 100042,
  available: false,
  status: 'none',
  stickers: [],
  emojis: [],
  source_sample_msgs: 0,
  pinned: false,
};

const SAMPLE_PRAGMATICS: ContactPragmaticsResponse = {
  chat_id: 100042,
  available: true,
  status: 'ready',
  source_sample_msgs: 18,
  source_latest_msg_id: 512,
  curated_model: 'anthropic/claude-sonnet-5.5',
  curated_at: '2026-12-09T12:15:00Z',
  updated_at: '2026-12-09T12:15:00Z',
  pinned: false,
  emojis: [
    {
      emoji: '✨',
      owner_send_count: 11,
      meaning_and_register: 'dry ironic emphasis rather than sincere sparkle',
    },
  ],
  stickers: [
    {
      sticker_id: 'stk-shiba-1',
      sticker_set_name: 'ShibaPack',
      sticker_emoji: '🐶',
      animated: false,
      owner_send_count: 7,
      visual_summary: 'Smiling shiba giving an enthusiastic thumbs up',
      when_to_use: 'agreeing enthusiastically to a plan',
      tone: 'playful',
      disabled: false,
    },
    {
      sticker_id: 'stk-cat-2',
      sticker_set_name: 'CatPack',
      sticker_emoji: '😼',
      animated: true,
      owner_send_count: 3,
      visual_summary: 'Smug animated cat sipping tea',
      when_to_use: 'teasing after a dry joke',
      tone: 'ironic',
      disabled: true,
    },
  ],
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
    vi.spyOn(adminApi, 'getContactPragmatics').mockResolvedValue(EMPTY_PRAGMATICS);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('groups style_curator.* (including v1.8 pragmatics knobs) into its dedicated Defaults section', () => {
    const sections = buildSectionsForScope('defaults', [
      'semantic_classifier.model',
      'style_curator.model',
      'style_curator.instructions',
      'style_curator.max_prompt_gap',
      'style_curator.refresh_interval',
      'style_curator.target_excerpts',
      'style_curator.max_exchange_turns',
      'style_curator.pragmatics_enabled',
      'style_curator.max_stickers_per_chat',
      'style_curator.max_emojis_per_chat',
    ]);
    const styleSec = sections.find((s) => s.id === 'style_curator');
    expect(styleSec).toBeDefined();
    expect(styleSec?.label).toBe('Style Curator');
    expect(styleSec?.match('style_curator.model')).toBe(true);
    expect(styleSec?.match('style_curator.instructions')).toBe(true);
    expect(styleSec?.match('style_curator.max_exchange_turns')).toBe(true);
    expect(styleSec?.match('style_curator.pragmatics_enabled')).toBe(true);
    expect(styleSec?.match('style_curator.max_stickers_per_chat')).toBe(true);
    expect(styleSec?.match('style_curator.max_emojis_per_chat')).toBe(true);
    expect(sections.some((s) => s.id === 'other')).toBe(false);
    expect(MULTILINE_STRING_FIELDS.has('style_curator.instructions')).toBe(true);
    expect(LONG_DURATION_FIELDS.has('style_curator.refresh_interval')).toBe(true);
  });

  it('surfaces the 4 new defaults.style_curator knobs in Global Defaults (DefaultsPage)', async () => {
    const user = userEvent.setup();
    const policies: PoliciesOverviewResponse = {
      defaults: {
        scope_type: 'defaults',
        scope_key: 'global',
        fields: [
          {
            field_path: 'style_curator.max_exchange_turns',
            effective_value: 6,
            baseline_value: 6,
            source_tier: 'default',
            overridden: false,
            quarantined: false,
          },
          {
            field_path: 'style_curator.pragmatics_enabled',
            effective_value: true,
            baseline_value: true,
            source_tier: 'default',
            overridden: false,
            quarantined: false,
          },
          {
            field_path: 'style_curator.max_stickers_per_chat',
            effective_value: 12,
            baseline_value: 12,
            source_tier: 'default',
            overridden: false,
            quarantined: false,
          },
          {
            field_path: 'style_curator.max_emojis_per_chat',
            effective_value: 8,
            baseline_value: 8,
            source_tier: 'default',
            overridden: false,
            quarantined: false,
          },
        ],
      },
      primary_profiles: {},
      modifiers: {},
      chat_overrides: {},
      toolpacks: {},
      schema: {
        defaults: [
          {
            field_path: 'style_curator.max_exchange_turns',
            type: 'integer',
            description: 'Maximum alternating peer/owner turns requested per multi-turn style candidate (1..12).',
            mcp_writable: false,
          },
          {
            field_path: 'style_curator.pragmatics_enabled',
            type: 'boolean',
            description: 'Enable async per-chat sticker and emoji pragmatics curation.',
            mcp_writable: false,
          },
          {
            field_path: 'style_curator.max_stickers_per_chat',
            type: 'integer',
            description: 'Maximum enabled curated stickers rendered inline in Block 2 per chat (1..30).',
            mcp_writable: false,
          },
          {
            field_path: 'style_curator.max_emojis_per_chat',
            type: 'integer',
            description: 'Maximum curated emoji pragmatics notes rendered inline in Block 2 per chat (1..20).',
            mcp_writable: false,
          },
        ],
        primary_profile: [],
        modifier: [],
        chat: [],
      },
      quarantine_warnings: [],
    };

    render(
      <ThemeProvider>
        <MemoryRouter>
          <DefaultsPage policies={policies} onRefresh={vi.fn(async () => {})} />
        </MemoryRouter>
      </ThemeProvider>,
    );

    await user.click(screen.getByRole('tab', { name: /Style Curator/i }));
    expect(screen.getByLabelText('style_curator.max_exchange_turns')).toHaveValue(6);
    expect(screen.getByLabelText('style_curator.pragmatics_enabled')).toHaveAttribute(
      'aria-checked',
      'true',
    );
    expect(screen.getByLabelText('style_curator.max_stickers_per_chat')).toHaveValue(12);
    expect(screen.getByLabelText('style_curator.max_emojis_per_chat')).toHaveValue(8);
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

  it('renders Sticker & Emoji Pragmatics and supports sticker toggle, pin, refresh, and reset', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    vi.spyOn(adminApi, 'getContactPragmatics').mockResolvedValue(SAMPLE_PRAGMATICS);
    const toggleStickerSpy = vi
      .spyOn(adminApi, 'setContactPragmaticsStickerDisabled')
      .mockResolvedValue({
        ...SAMPLE_PRAGMATICS,
        stickers: [
          { ...SAMPLE_PRAGMATICS.stickers[0], disabled: true },
          SAMPLE_PRAGMATICS.stickers[1],
        ],
      });
    const updatePragmaticsSpy = vi
      .spyOn(adminApi, 'updateContactPragmatics')
      .mockResolvedValue({ ...SAMPLE_PRAGMATICS, pinned: true });
    const refreshPragmaticsSpy = vi.spyOn(adminApi, 'refreshContactPragmatics').mockResolvedValue({
      ...SAMPLE_PRAGMATICS,
      pinned: true,
      status: 'refreshing',
    });
    const deletePragmaticsSpy = vi
      .spyOn(adminApi, 'deleteContactPragmatics')
      .mockResolvedValue(EMPTY_PRAGMATICS);

    renderTab();

    const section = await screen.findByTestId('pragmatics-section');
    expect(await within(section).findByText('Sticker & Emoji Pragmatics')).toBeInTheDocument();
    expect(within(section).getByLabelText('Emoji ✨ usage hint')).toHaveValue(
      'dry ironic emphasis rather than sincere sparkle',
    );
    expect(
      within(section).getByText('Smiling shiba giving an enthusiastic thumbs up'),
    ).toBeInTheDocument();
    expect(within(section).getByLabelText('Sticker stk-shiba-1 usage hint')).toHaveValue(
      'agreeing enthusiastically to a plan',
    );
    expect(within(section).getByLabelText('Sticker stk-shiba-1 tone')).toHaveValue('playful');
    expect(within(section).getByText('1 / 2 enabled')).toBeInTheDocument();

    // 0. Edit emoji hint and sticker usage hint + tone, then Save Hints
    const emojiInput = within(section).getByLabelText('Emoji ✨ usage hint');
    await user.clear(emojiInput);
    await user.type(emojiInput, 'deadpan sarcasm only');
    const stickerWhenInput = within(section).getByLabelText('Sticker stk-shiba-1 usage hint');
    await user.clear(stickerWhenInput);
    await user.type(stickerWhenInput, 'confirming dinner plans');
    const stickerToneInput = within(section).getByLabelText('Sticker stk-shiba-1 tone');
    await user.clear(stickerToneInput);
    await user.type(stickerToneInput, 'warm');

    await user.click(within(section).getByRole('button', { name: 'Save Hints' }));
    await waitFor(() => {
      expect(updatePragmaticsSpy).toHaveBeenCalledWith(100042, {
        stickers: [
          {
            sticker_id: 'stk-shiba-1',
            when_to_use: 'confirming dinner plans',
            tone: 'warm',
          },
        ],
        emojis: [
          {
            emoji: '✨',
            meaning_and_register: 'deadpan sarcasm only',
          },
        ],
      });
    });

    // 1. Toggle sticker enabled -> disabled
    const shibaSwitch = within(section).getByLabelText('Enable sticker stk-shiba-1');
    expect(shibaSwitch).toHaveAttribute('aria-checked', 'true');
    await user.click(shibaSwitch);
    await waitFor(() => {
      expect(toggleStickerSpy).toHaveBeenCalledWith(100042, 'stk-shiba-1', true);
    });
    expect(within(section).getByText('0 / 2 enabled')).toBeInTheDocument();

    // 2. Pin pragmatics
    await user.click(within(section).getByLabelText('Pin pragmatics'));
    await waitFor(() => {
      expect(updatePragmaticsSpy).toHaveBeenCalledWith(100042, { pinned: true });
    });

    // 3. Refresh while pinned -> opens confirmation dialog first
    await user.click(within(section).getByLabelText('Refresh pragmatics'));
    expect(screen.getByText('Overwrite pinned pragmatics profile?')).toBeInTheDocument();
    expect(refreshPragmaticsSpy).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: 'Refresh & Overwrite' }));
    await waitFor(() => {
      expect(refreshPragmaticsSpy).toHaveBeenCalledWith(100042);
    });

    // 4. Reset -> confirms and calls DELETE
    await user.click(within(section).getByLabelText('Reset pragmatics'));
    expect(screen.getByText('Reset sticker & emoji pragmatics?')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Reset Pragmatics' }));
    await waitFor(() => {
      expect(deletePragmaticsSpy).toHaveBeenCalledWith(100042);
    });
  });

  it('renders sticker thumbnails from /admin/api/stickers/.../thumbnail and falls back cleanly on image error', async () => {
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    vi.spyOn(adminApi, 'getContactPragmatics').mockResolvedValue({
      ...SAMPLE_PRAGMATICS,
      stickers: [
        ...SAMPLE_PRAGMATICS.stickers,
        {
          sticker_id: 'stk-no-emoji-3',
          sticker_set_name: 'MinimalPack',
          sticker_emoji: null,
          animated: false,
          owner_send_count: 2,
          visual_summary: 'Minimalist waving hand',
          when_to_use: 'quick hello',
          tone: 'friendly',
          disabled: false,
        },
      ],
    });

    renderTab();

    const section = await screen.findByTestId('pragmatics-section');
    const shibaThumb = await within(section).findByTestId('sticker-thumbnail-stk-shiba-1');
    const shibaImg = within(shibaThumb).getByRole('img', { name: 'Sticker 🐶 (ShibaPack)' });
    expect(shibaImg).toHaveAttribute('src', '/admin/api/stickers/stk-shiba-1/thumbnail');
    expect(shibaImg).toHaveAttribute('loading', 'lazy');
    expect(shibaImg.className).toContain('opacity-0');

    fireEvent.load(shibaImg);
    expect(shibaImg.className).toContain('opacity-100');

    const catThumb = within(section).getByTestId('sticker-thumbnail-stk-cat-2');
    const catImg = within(catThumb).getByRole('img', { name: 'Sticker 😼 (CatPack)' });
    expect(catImg).toHaveAttribute('src', '/admin/api/stickers/stk-cat-2/thumbnail');

    fireEvent.error(catImg);
    expect(within(catThumb).queryByRole('img')).not.toBeInTheDocument();
    expect(within(catThumb).getByText('😼')).toBeInTheDocument();

    const noEmojiThumb = within(section).getByTestId('sticker-thumbnail-stk-no-emoji-3');
    const noEmojiImg = within(noEmojiThumb).getByRole('img', { name: 'Sticker stk-no-emoji-3' });
    fireEvent.error(noEmojiImg);
    expect(within(noEmojiThumb).queryByRole('img')).not.toBeInTheDocument();
    expect(within(noEmojiThumb).getByText('stk')).toBeInTheDocument();
  });
});
