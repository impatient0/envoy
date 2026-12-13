import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import {
  buildSectionsForScope,
  LONG_DURATION_FIELDS,
  MULTILINE_STRING_FIELDS,
  STYLE_CURATOR_DEFAULTS_SECTION,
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
  reactions: [],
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
      disabled: false,
    },
  ],
  reactions: [
    {
      emoji: '🔥',
      owner_reaction_count: 12,
      when_to_use: 'genuine hype on food spots or weekend plans',
      disabled: false,
    },
    {
      emoji: '👍',
      owner_reaction_count: 8,
      when_to_use: 'brisk logistics acknowledgment when no reply bubble is needed',
      disabled: false,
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
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('groups style_curator.* (including v1.8/v1.9 pragmatics knobs) into its dedicated Defaults Style Profile section', () => {
    const sections = buildSectionsForScope('defaults', [
      'semantic_classifier.model',
      'style_profile',
      'style_curator.model',
      'style_curator.instructions',
      'style_curator.max_prompt_gap',
      'style_curator.refresh_interval',
      'style_curator.target_excerpts',
      'style_curator.max_exchange_turns',
      'style_curator.pragmatics_enabled',
      'style_curator.max_stickers_per_chat',
      'style_curator.max_emojis_per_chat',
      'style_curator.max_reactions_per_chat',
    ]);
    // Style Curator & style_profile live in Defaults -> Style Profile (never duplicated into Policy or Other)
    expect(sections.some((s) => s.id === 'style_curator')).toBe(false);
    expect(sections.some((s) => s.id === 'other')).toBe(false);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.label).toBe('Global Style Curator Settings');
    expect(STYLE_CURATOR_DEFAULTS_SECTION.description).toContain(
      'sticker, emoji & reaction pragmatics',
    );
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.model')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.instructions')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.max_exchange_turns')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.pragmatics_enabled')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.max_stickers_per_chat')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.max_emojis_per_chat')).toBe(true);
    expect(STYLE_CURATOR_DEFAULTS_SECTION.match('style_curator.max_reactions_per_chat')).toBe(true);
    expect(MULTILINE_STRING_FIELDS.has('style_curator.instructions')).toBe(true);
    expect(LONG_DURATION_FIELDS.has('style_curator.refresh_interval')).toBe(true);
  });

  it('surfaces the defaults.style_curator knobs (including max_reactions_per_chat) in Global Defaults (DefaultsPage)', async () => {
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
          {
            field_path: 'style_curator.max_reactions_per_chat',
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
            description: 'Enable async per-chat sticker, emoji, and reaction pragmatics curation.',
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
          {
            field_path: 'style_curator.max_reactions_per_chat',
            type: 'integer',
            description: 'Maximum curated reaction pragmatics entries rendered inline in Block 2 per chat (1..20).',
            mcp_writable: false,
          },
        ],
        primary_profile: [],
        modifier: [],
        chat: [],
      },
      quarantine_warnings: [],
    };

    vi.spyOn(adminApi, 'listStyleLibrary').mockResolvedValue({ profiles: [] });

    render(
      <ThemeProvider>
        <MemoryRouter>
          <DefaultsPage policies={policies} onRefresh={vi.fn(async () => {})} />
        </MemoryRouter>
      </ThemeProvider>,
    );

    await user.click(screen.getByRole('tab', { name: 'Style Profile' }));
    expect(screen.getByLabelText('style_curator.max_exchange_turns')).toHaveValue(6);
    expect(screen.getByLabelText('style_curator.pragmatics_enabled')).toHaveAttribute(
      'aria-checked',
      'true',
    );
    expect(screen.getByLabelText('style_curator.max_stickers_per_chat')).toHaveValue(12);
    expect(screen.getByLabelText('style_curator.max_emojis_per_chat')).toHaveValue(8);
    expect(screen.getByLabelText('style_curator.max_reactions_per_chat')).toHaveValue(8);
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
    await user.click(screen.getByRole('button', { name: /Pin & Customize/i }));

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

  it('renders reaction slot badge and protects last owner-chosen reaction bubble on pure reaction-only excerpts', async () => {
    const user = userEvent.setup();
    const profileWithReactionSlot: ContactStyleProfileResponse = {
      ...SAMPLE_PROFILE,
      curated: {
        ...SAMPLE_PROFILE.curated!,
        excerpts: [
          ...SAMPLE_PROFILE.curated!.excerpts,
          {
            snippet_id: 's3',
            slot: 'reaction',
            why: 'Pure reaction-only acknowledgment without a follow-up text bubble',
            messages: [
              {
                msg_id: 601,
                role: 'peer',
                timestamp: 1765282000,
                text: 'Just sent over the updated schedule',
                reactions: [],
              },
              {
                msg_id: 602,
                role: 'peer',
                timestamp: 1765282030,
                text: 'Let me know if Thursday works',
                reactions: [{ emoji: '👍', count: 1, chosen: true }],
              },
            ],
          },
        ],
      },
    };
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(profileWithReactionSlot);
    const updateSpy = vi
      .spyOn(adminApi, 'updateContactStyleProfile')
      .mockResolvedValue({ ...profileWithReactionSlot, pinned: true });

    renderTab();
    const s3Card = await screen.findByTestId('style-excerpt-s3');
    const slotBadge = within(s3Card).getByText('reaction');
    expect(slotBadge).toBeInTheDocument();
    expect(slotBadge.className).toContain('bg-[var(--accent-soft)]');

    await user.click(screen.getByRole('button', { name: /Pin & Customize/i }));

    // Msg #602 carries the only chosen reaction (no owner messages) -> its trim button is disabled,
    // while context msg #601 can be trimmed.
    expect(within(s3Card).getByLabelText('Trim bubble #602')).toBeDisabled();
    expect(within(s3Card).getByLabelText('Trim bubble #601')).toBeEnabled();

    await user.click(within(s3Card).getByLabelText('Trim bubble #601'));
    expect(within(s3Card).queryByTestId('style-bubble-601')).not.toBeInTheDocument();
    expect(within(s3Card).getByLabelText('Trim bubble #602')).toBeDisabled();

    await user.click(screen.getByRole('button', { name: 'Save Changes' }));
    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledWith(100042, {
        excerpts: [
          { snippet_id: 's1', msg_ids: [490, 491, 492] },
          { snippet_id: 's2', msg_ids: [494, 495] },
          { snippet_id: 's3', msg_ids: [602] },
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
    await user.click(await screen.findByRole('button', { name: /Pin & Customize/i }));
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

  it('renders Sticker, Emoji & Reaction Pragmatics and supports reaction/emoji/sticker edits, validation, buffered toggles, discard, save, pin, refresh, and reset', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    vi.spyOn(adminApi, 'getContactPragmatics').mockResolvedValue(SAMPLE_PRAGMATICS);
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
    expect(
      await within(section).findByText('Sticker, Emoji & Reaction Pragmatics'),
    ).toBeInTheDocument();
    expect(within(section).getByText('Sampled msgs:')).toBeInTheDocument();
    expect(within(section).getByText('18')).toBeInTheDocument();
    await user.click(within(section).getByRole('button', { name: /Pin & Customize pragmatics/i }));
    expect(within(section).getByLabelText('Emoji ✨ usage hint')).toHaveValue(
      'dry ironic emphasis rather than sincere sparkle',
    );
    expect(within(section).getByText('Reaction Pragmatics')).toBeInTheDocument();
    const fireReactionRow = within(section).getByTestId('pragmatics-reaction-🔥');
    expect(within(fireReactionRow).getByText('×12')).toBeInTheDocument();
    expect(within(section).getByLabelText('Reaction 🔥 usage hint')).toHaveValue(
      'genuine hype on food spots or weekend plans',
    );
    expect(
      within(section).getByText('Smiling shiba giving an enthusiastic thumbs up'),
    ).toBeInTheDocument();
    expect(within(section).getByLabelText('Sticker stk-shiba-1 usage hint')).toHaveValue(
      'agreeing enthusiastically to a plan',
    );
    expect(within(section).getByLabelText('Sticker stk-shiba-1 tone')).toHaveValue('playful');
    expect(within(section).getByText('1 / 1 enabled')).toBeInTheDocument();
    expect(within(section).getByText('2 / 2 enabled')).toBeInTheDocument();
    expect(within(section).getByText('1 / 2 enabled')).toBeInTheDocument();

    // 0a. Blank reaction usage hint fails client-side validation without calling PUT.
    const reactionFireInput = within(section).getByLabelText('Reaction 🔥 usage hint');
    await user.clear(reactionFireInput);
    await user.type(reactionFireInput, '   ');
    await user.click(within(section).getByRole('button', { name: 'Save Changes' }));
    expect(
      within(section).getByText('Usage hint for reaction 🔥 cannot be empty.'),
    ).toBeInTheDocument();
    expect(updatePragmaticsSpy).not.toHaveBeenCalled();

    // 0b. Edit reaction, emoji, and sticker hints, then Save Changes -> PUT includes reactions.
    await user.clear(reactionFireInput);
    await user.type(reactionFireInput, 'sincere excitement on food spots');
    const emojiInput = within(section).getByLabelText('Emoji ✨ usage hint');
    await user.clear(emojiInput);
    await user.type(emojiInput, 'deadpan sarcasm only');
    const stickerWhenInput = within(section).getByLabelText('Sticker stk-shiba-1 usage hint');
    await user.clear(stickerWhenInput);
    await user.type(stickerWhenInput, 'confirming dinner plans');
    const stickerToneInput = within(section).getByLabelText('Sticker stk-shiba-1 tone');
    await user.clear(stickerToneInput);
    await user.type(stickerToneInput, 'warm');

    await user.click(within(section).getByRole('button', { name: 'Save Changes' }));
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
        reactions: [
          {
            emoji: '🔥',
            when_to_use: 'sincere excitement on food spots',
          },
        ],
      });
    });

    // 1. Buffered toggles across sticker, emoji, and reaction preview disabled state, Discard reverts,
    // and Save Changes issues one atomic PUT.
    updatePragmaticsSpy.mockClear();
    await user.click(within(section).getByRole('button', { name: /Edit pinned pragmatics/i }));
    const emojiSwitch = within(section).getByLabelText('Enable emoji ✨');
    const reactionSwitch = within(section).getByLabelText('Enable reaction 🔥');
    const shibaSwitch = within(section).getByLabelText('Enable sticker stk-shiba-1');
    expect(emojiSwitch).toHaveAttribute('aria-checked', 'true');
    expect(reactionSwitch).toHaveAttribute('aria-checked', 'true');
    expect(shibaSwitch).toHaveAttribute('aria-checked', 'true');

    await user.click(emojiSwitch);
    await user.click(reactionSwitch);
    await user.click(shibaSwitch);

    // Buffered: no PUT yet, counts & row styling preview disabled state.
    expect(updatePragmaticsSpy).not.toHaveBeenCalled();
    expect(within(section).getByText('0 / 1 enabled')).toBeInTheDocument();
    expect(within(section).getByText('1 / 2 enabled')).toBeInTheDocument();
    expect(within(section).getByText('0 / 2 enabled')).toBeInTheDocument();
    expect(within(section).getByTestId('pragmatics-emoji-✨').className).toContain('opacity-60');
    expect(within(section).getByTestId('pragmatics-reaction-🔥').className).toContain('opacity-60');
    expect(within(section).getByTestId('pragmatics-sticker-stk-shiba-1').className).toContain(
      'opacity-60',
    );
    expect(within(section).getByText(/unsaved pragmatics changes/i)).toBeInTheDocument();

    // Discard reverts all buffered toggles cleanly without calling PUT.
    await user.click(within(section).getByRole('button', { name: 'Discard' }));
    expect(updatePragmaticsSpy).not.toHaveBeenCalled();
    expect(within(section).getByText('1 / 1 enabled')).toBeInTheDocument();
    expect(within(section).getByText('2 / 2 enabled')).toBeInTheDocument();
    expect(within(section).getByText('1 / 2 enabled')).toBeInTheDocument();
    expect(within(section).getByTestId('pragmatics-emoji-✨').className).not.toContain('opacity-60');
    expect(within(section).getByTestId('pragmatics-reaction-🔥').className).not.toContain(
      'opacity-60',
    );

    // Toggle all three again and Save Changes -> single atomic PUT call.
    updatePragmaticsSpy.mockResolvedValueOnce({
      ...SAMPLE_PRAGMATICS,
      emojis: [{ ...SAMPLE_PRAGMATICS.emojis[0], disabled: true }],
      reactions: [
        { ...SAMPLE_PRAGMATICS.reactions[0], disabled: true },
        SAMPLE_PRAGMATICS.reactions[1],
      ],
      stickers: [
        { ...SAMPLE_PRAGMATICS.stickers[0], disabled: true },
        SAMPLE_PRAGMATICS.stickers[1],
      ],
      pinned: false,
    });
    await user.click(within(section).getByLabelText('Enable emoji ✨'));
    await user.click(within(section).getByLabelText('Enable reaction 🔥'));
    await user.click(within(section).getByLabelText('Enable sticker stk-shiba-1'));
    await user.click(within(section).getByRole('button', { name: 'Save Changes' }));
    await waitFor(() => {
      expect(updatePragmaticsSpy).toHaveBeenCalledTimes(1);
      expect(updatePragmaticsSpy).toHaveBeenCalledWith(100042, {
        stickers: [{ sticker_id: 'stk-shiba-1', disabled: true }],
        emojis: [{ emoji: '✨', disabled: true }],
        reactions: [{ emoji: '🔥', disabled: true }],
      });
    });

    // 2. Pin pragmatics
    await user.click(within(section).getByLabelText('Pin pragmatics'));
    await waitFor(() => {
      expect(updatePragmaticsSpy).toHaveBeenCalledWith(100042, { pinned: true });
    });

    // 3. Refresh while pinned -> opens confirmation dialog first
    await user.click(within(section).getByLabelText('Refresh pragmatics'));
    expect(screen.getByText('Overwrite pinned pragmatics profile?')).toBeInTheDocument();
    expect(
      screen.getByText(/preserving sticker, emoji, and reaction disabled flags/i),
    ).toBeInTheDocument();
    expect(refreshPragmaticsSpy).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: 'Refresh & Overwrite' }));
    await waitFor(() => {
      expect(refreshPragmaticsSpy).toHaveBeenCalledWith(100042);
    });

    // 4. Reset -> confirms and calls DELETE
    await user.click(within(section).getByLabelText('Reset pragmatics'));
    expect(screen.getByText('Reset sticker, emoji & reaction pragmatics?')).toBeInTheDocument();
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

  it('continues StyleProfileTab polling with unchanged updated_at without restarting timer on draft edits until ready', async () => {
    vi.useFakeTimers();
    const refreshingProfile: ContactStyleProfileResponse = {
      ...SAMPLE_PROFILE,
      status: 'refreshing',
      updated_at: '2026-12-09T12:00:00Z',
    };
    const readyProfile: ContactStyleProfileResponse = {
      ...SAMPLE_PROFILE,
      status: 'ready',
      updated_at: '2026-12-09T12:00:10Z',
    };

    const getSpy = vi
      .spyOn(adminApi, 'getContactStyleProfile')
      .mockResolvedValueOnce(refreshingProfile)
      .mockResolvedValueOnce(refreshingProfile)
      .mockResolvedValueOnce(refreshingProfile)
      .mockResolvedValueOnce(refreshingProfile)
      .mockResolvedValueOnce(readyProfile);

    renderTab();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });

    expect(
      screen.getByText(/Style curation is running in the background for this contact\. This view polls automatically/i),
    ).toBeInTheDocument();
    expect(getSpy).toHaveBeenCalledTimes(1);

    // Unlock editing and edit a draft note halfway through the first 2000ms interval -> must NOT reset poll timer.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    fireEvent.click(screen.getByRole('button', { name: /Pin & Customize/i }));
    fireEvent.change(screen.getByLabelText('Pragmatic note 1'), {
      target: { value: 'Edited draft while polling' },
    });
    expect(getSpy).toHaveBeenCalledTimes(1);

    // Advancing the remaining 1000ms triggers poll #1 at the 2000ms mark and preserves the draft.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    expect(getSpy).toHaveBeenCalledTimes(2);
    expect(screen.getByLabelText('Pragmatic note 1')).toHaveValue('Edited draft while polling');

    // Polls #2 and #3 still return status='refreshing' with identical updated_at; polling must continue.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getSpy).toHaveBeenCalledTimes(3);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getSpy).toHaveBeenCalledTimes(4);

    // Poll #4 transitions to ready and stops polling while keeping unsaved draft.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getSpy).toHaveBeenCalledTimes(5);
    expect(
      screen.queryByText(/Style curation is running in the background/i),
    ).not.toBeInTheDocument();
    expect(screen.getByLabelText('Pragmatic note 1')).toHaveValue('Edited draft while polling');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(6000);
    });
    expect(getSpy).toHaveBeenCalledTimes(5);
  });

  it('continues PragmaticsSection polling with unchanged updated_at until ready and preserves hint drafts', async () => {
    vi.useFakeTimers();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);

    const refreshingPragmatics: ContactPragmaticsResponse = {
      ...SAMPLE_PRAGMATICS,
      status: 'refreshing',
      updated_at: '2026-12-09T12:15:00Z',
    };
    const readyPragmatics: ContactPragmaticsResponse = {
      ...SAMPLE_PRAGMATICS,
      status: 'ready',
      updated_at: '2026-12-09T12:15:10Z',
    };

    const getPragSpy = vi
      .spyOn(adminApi, 'getContactPragmatics')
      .mockResolvedValueOnce(refreshingPragmatics)
      .mockResolvedValueOnce(refreshingPragmatics)
      .mockResolvedValueOnce(refreshingPragmatics)
      .mockResolvedValueOnce(readyPragmatics);

    renderTab();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });

    const section = screen.getByTestId('pragmatics-section');
    expect(
      within(section).getByText(/Sticker, emoji & reaction pragmatics curation is running in the background\. This section polls automatically/i),
    ).toBeInTheDocument();
    expect(getPragSpy).toHaveBeenCalledTimes(1);

    // Unlock editing and edit an emoji draft at +1000ms -> timer must still fire at 2000ms.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    fireEvent.click(within(section).getByRole('button', { name: /Pin & Customize pragmatics/i }));
    fireEvent.change(within(section).getByLabelText('Emoji ✨ usage hint'), {
      target: { value: 'edited hint draft' },
    });
    expect(getPragSpy).toHaveBeenCalledTimes(1);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(2);
    expect(within(section).getByLabelText('Emoji ✨ usage hint')).toHaveValue('edited hint draft');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(3);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(4);
    expect(
      within(section).queryByText(/Sticker, emoji & reaction pragmatics curation is running in the background/i),
    ).not.toBeInTheDocument();
    expect(within(section).getByLabelText('Emoji ✨ usage hint')).toHaveValue('edited hint draft');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(6000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(4);
  });

  it('stops StyleProfileTab polling after 45 attempts (90s), updates banner in-place, and resets on manual refresh', async () => {
    vi.useFakeTimers();
    const refreshingProfile: ContactStyleProfileResponse = {
      ...SAMPLE_PROFILE,
      status: 'refreshing',
    };
    const getSpy = vi
      .spyOn(adminApi, 'getContactStyleProfile')
      .mockResolvedValue(refreshingProfile);
    const refreshSpy = vi
      .spyOn(adminApi, 'refreshContactStyleProfile')
      .mockResolvedValue(refreshingProfile);

    renderTab();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(getSpy).toHaveBeenCalledTimes(1);

    // 44 polls (88s): still actively polling.
    for (let i = 0; i < 44; i += 1) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2000);
      });
    }
    expect(getSpy).toHaveBeenCalledTimes(45);
    expect(screen.getByText(/polls automatically and updates when complete/i)).toBeInTheDocument();

    // 45th poll (90s): hits ceiling, stops polling, and updates banner copy in-place.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getSpy).toHaveBeenCalledTimes(46);
    expect(screen.queryByText(/polls automatically/i)).not.toBeInTheDocument();
    expect(
      screen.getByText(/Style curation is still running in the background for this contact\. Auto-polling stopped after 90s — click Refresh or reload later to check status\./i),
    ).toBeInTheDocument();

    // No further polling occurs after timeout.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(10000);
    });
    expect(getSpy).toHaveBeenCalledTimes(46);

    // Manual Refresh resets attempt counter and resumes polling.
    fireEvent.click(screen.getByRole('button', { name: /Refreshing/i }));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(refreshSpy).toHaveBeenCalledWith(100042);
    expect(screen.getByText(/polls automatically and updates when complete/i)).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getSpy).toHaveBeenCalledTimes(47);
  });

  it('stops PragmaticsSection polling after 90 attempts (180s) and updates banner in-place', async () => {
    vi.useFakeTimers();
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue(SAMPLE_PROFILE);
    const refreshingPragmatics: ContactPragmaticsResponse = {
      ...SAMPLE_PRAGMATICS,
      status: 'refreshing',
    };
    const getPragSpy = vi
      .spyOn(adminApi, 'getContactPragmatics')
      .mockResolvedValue(refreshingPragmatics);

    renderTab();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(1);

    const section = screen.getByTestId('pragmatics-section');
    for (let i = 0; i < 89; i += 1) {
      await act(async () => {
        await vi.advanceTimersByTimeAsync(2000);
      });
    }
    expect(getPragSpy).toHaveBeenCalledTimes(90);
    expect(
      within(section).getByText(/polls automatically and updates when complete/i),
    ).toBeInTheDocument();

    // 90th poll (180s): hits ceiling, stops polling, and updates banner copy in-place.
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(91);
    expect(within(section).queryByText(/polls automatically/i)).not.toBeInTheDocument();
    expect(
      within(section).getByText(/Sticker, emoji & reaction pragmatics curation is still running in the background\. Auto-polling stopped after 180s — click Refresh or reload later to check status\./i),
    ).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(10000);
    });
    expect(getPragSpy).toHaveBeenCalledTimes(91);
  });

  it('renders accurate failure banners without blaming pragmatics_enabled and omits ADR references from UI copy', async () => {
    vi.spyOn(adminApi, 'getContactStyleProfile').mockResolvedValue({
      chat_id: 100042,
      available: false,
      status: 'failed',
      source_sample_turns: 0,
      pinned: false,
    });
    vi.spyOn(adminApi, 'getContactPragmatics').mockResolvedValue({
      ...EMPTY_PRAGMATICS,
      status: 'failed',
    });

    const { container } = renderTab();

    expect(
      await screen.findByText(/Last style curation attempt failed\. Check Envoy logs, connector health\/version, and defaults\.style_curator\.model before retrying\./i),
    ).toBeInTheDocument();

    const section = screen.getByTestId('pragmatics-section');
    const failedPragBanner = await within(section).findByText(
      /Last pragmatics curation attempt failed\. Check Envoy logs and connector health\/version before retrying\./i,
    );
    expect(failedPragBanner).toBeInTheDocument();
    expect(failedPragBanner.textContent).not.toContain('pragmatics_enabled');
    expect(container.textContent).not.toMatch(/\bADR\s+\d+/);
  });
});
