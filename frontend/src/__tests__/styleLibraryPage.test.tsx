import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi, AdminApiError } from '../api/client';
import type {
  ContactSummary,
  StyleLibraryDetail,
  StyleLibraryExtractionPreview,
  StyleLibraryImportResult,
  StyleLibrarySummary,
} from '../api/types';
import { StyleLibraryPage } from '../features/style/StyleLibraryPage';
import { ThemeProvider } from '../ui/theme';

const CLIENT_SUMMARY: StyleLibrarySummary = {
  slug: 'client-concise',
  name: 'Client Concise',
  description: 'Clear business voice for external clients.',
  curated_model: 'anthropic/claude-sonnet-5.5',
  note_count: 2,
  excerpt_count: 1,
  sticker_count: 1,
  emoji_count: 1,
  reaction_count: 1,
  referencing_scopes: [
    { scope_type: 'primary_profile', scope_key: 'client', source: 'sqlite_override' },
  ],
  created_at: '2026-12-12T10:00:00Z',
  updated_at: '2026-12-13T10:00:00Z',
};

const COLLEAGUE_SUMMARY: StyleLibrarySummary = {
  slug: 'colleague-warm',
  name: 'Colleague Warm',
  description: 'Direct collaborative team voice.',
  curated_model: 'anthropic/claude-sonnet-5.5',
  note_count: 1,
  excerpt_count: 1,
  sticker_count: 0,
  emoji_count: 1,
  reaction_count: 1,
  referencing_scopes: [],
  created_at: '2026-12-12T10:00:00Z',
  updated_at: '2026-12-13T11:00:00Z',
};

const CLIENT_DETAIL: StyleLibraryDetail = {
  slug: 'client-concise',
  name: 'Client Concise',
  description: 'Clear business voice for external clients.',
  curated: {
    pragmatic_notes: [
      'Opens with a courteous acknowledgment before next steps',
      'Keeps replies to 1–2 crisp sentences',
    ],
    excerpts: [
      {
        snippet_id: 'lib_c1',
        slot: 'multi_bubble_reply',
        why: 'Shows concise confirmation',
        messages: [
          { msg_id: 1, role: 'peer', timestamp: 0, text: 'Can we move to 3pm?', reactions: [] },
          { msg_id: 2, role: 'owner', timestamp: 0, text: 'Hi [Name], 3pm works.', reactions: [] },
        ],
      },
    ],
    top_emojis: ['👍'],
    top_reactions: ['👍'],
  },
  metrics: {
    mean_bubbles: 1.4,
    median_bubble_chars: 64,
    lowercase_frac: 0.05,
    trailing_period_frac: 0.88,
    emoji_rate: 0.06,
    sticker_share: 0.0,
    reaction_rate: 0.14,
  },
  pragmatics: {
    stickers: [
      {
        sticker_id: 'stk-preview-shiba',
        sticker_emoji: '🐶',
        animated: false,
        owner_send_count: 3,
        when_to_use: 'friendly celebration',
        tone: 'warm',
        disabled: false,
      },
    ],
    emojis: [
      {
        emoji: '👍',
        owner_send_count: 6,
        meaning_and_register: 'polite confirmation',
        disabled: false,
      },
    ],
    reactions: [
      {
        emoji: '👍',
        owner_reaction_count: 9,
        when_to_use: 'confirming received file',
        disabled: false,
      },
    ],
  },
  source_meta: { source_chat_count: 3 },
  curated_model: 'anthropic/claude-sonnet-5.5',
  referencing_scopes: [
    { scope_type: 'primary_profile', scope_key: 'client', source: 'sqlite_override' },
  ],
  created_at: '2026-12-12T10:00:00Z',
  updated_at: '2026-12-13T10:00:00Z',
};

const COLLEAGUE_DETAIL: StyleLibraryDetail = {
  ...CLIENT_DETAIL,
  slug: 'colleague-warm',
  name: 'Colleague Warm',
  description: 'Direct collaborative team voice.',
  referencing_scopes: [],
  pragmatics: {
    stickers: [],
    emojis: [{ emoji: '👀', owner_send_count: 4, meaning_and_register: 'reviewing PR', disabled: false }],
    reactions: [{ emoji: '🔥', owner_reaction_count: 5, when_to_use: 'celebrating launch', disabled: false }],
  },
};

const SAMPLE_CONTACTS: ContactSummary[] = [
  {
    chat_id: 100042,
    configured: true,
    tags: ['friend'],
    policy_profile: 'friend',
    policy_mode: 'autonomous',
    effective_mode: 'autonomous',
    temporary_autonomy_active: false,
    autonomy_paused: false,
    display_name: 'Alex K',
    username: 'alex_k',
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
  {
    chat_id: 100512,
    configured: true,
    tags: ['client'],
    policy_profile: 'client',
    policy_mode: 'observe_only',
    effective_mode: 'observe_only',
    temporary_autonomy_active: false,
    autonomy_paused: false,
    display_name: 'Sarah (Acme)',
    username: 'sarah_ops',
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
  {
    chat_id: 100618,
    configured: false,
    tags: [],
    policy_profile: 'default',
    policy_mode: 'ignore',
    effective_mode: 'ignore',
    temporary_autonomy_active: false,
    autonomy_paused: false,
    display_name: 'Dmitry (Historical)',
    username: 'dmitry_h',
    availability_windows: [],
    allow_emergency_quiet_hours_bypass: false,
  },
];

function renderPage(initialEntry = '/style-library', onPoliciesRefresh = vi.fn().mockResolvedValue(undefined)) {
  return render(
    <ThemeProvider>
      <MemoryRouter initialEntries={[initialEntry]}>
        <Routes>
          <Route
            path="/style-library"
            element={<StyleLibraryPage onPoliciesRefresh={onPoliciesRefresh} />}
          />
          <Route
            path="/style-library/:slug"
            element={<StyleLibraryPage onPoliciesRefresh={onPoliciesRefresh} />}
          />
          <Route path="/profiles" element={<div>Profiles Destination</div>} />
        </Routes>
      </MemoryRouter>
    </ThemeProvider>,
  );
}

describe('StyleLibraryPage (SL4)', () => {
  beforeEach(() => {
    vi.spyOn(adminApi, 'listStyleLibrary').mockResolvedValue({
      profiles: [CLIENT_SUMMARY, COLLEAGUE_SUMMARY],
    });
    vi.spyOn(adminApi, 'getStyleLibraryProfile').mockImplementation(async (slug) => {
      if (slug === 'colleague-warm') return COLLEAGUE_DETAIL;
      return CLIENT_DETAIL;
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('lists profiles with counts and scope badges on index, and honors ?slug= deep links', async () => {
    const { unmount } = renderPage('/style-library');

    const list = await screen.findByRole('list', { name: 'Style Library profiles' });
    expect(within(list).getByText('Client Concise')).toBeInTheDocument();
    expect(within(list).getByText('profile:client')).toBeInTheDocument();
    expect(within(list).getByText('2 notes')).toBeInTheDocument();
    unmount();

    renderPage('/style-library?slug=colleague-warm');
    await waitFor(() => {
      expect(screen.getAllByText('library:colleague-warm').length).toBeGreaterThan(0);
    });
    expect(screen.getByRole('button', { name: /Back to Style Library/i })).toBeInTheDocument();
  });

  it('opens read-only by default, unlocks on Edit, and saves notes/excerpts/pragmatics via PUT', async () => {
    const user = userEvent.setup();
    const updateSpy = vi
      .spyOn(adminApi, 'updateStyleLibraryProfile')
      .mockImplementation(async (_slug, payload) => ({
        ...CLIENT_DETAIL,
        name: payload.name,
        description: payload.description ?? '',
        curated: payload.curated,
        pragmatics: payload.pragmatics ?? null,
        updated_at: '2026-12-13T12:00:00Z',
      }));

    renderPage('/style-library?slug=client-concise');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    expect(screen.getByText('Read-Only')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Save Changes/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /^Edit$/i }));

    const nameInput = screen.getByLabelText('Profile Name');
    await user.clear(nameInput);
    await user.type(nameInput, 'Client Concise v2');

    // Add a pragmatic note
    await user.type(screen.getByLabelText('New pragmatic note'), 'Avoids exclamation marks');
    await user.click(screen.getByRole('button', { name: /Add note/i }));

    // Edit an excerpt bubble
    const bubbleInput = screen.getByLabelText('Excerpt 1 bubble 2');
    await user.clear(bubbleInput);
    await user.click(bubbleInput);
    await user.paste('Hi [Name], 3pm works great.');

    // Toggle emoji disabled switch
    await user.click(screen.getByRole('switch', { name: 'Enable emoji 👍' }));

    await user.click(screen.getByRole('button', { name: /Save Changes/i }));

    await waitFor(() => {
      expect(updateSpy).toHaveBeenCalledTimes(1);
    });
    const [slugArg, payloadArg] = updateSpy.mock.calls[0];
    expect(slugArg).toBe('client-concise');
    expect(payloadArg.name).toBe('Client Concise v2');
    expect(payloadArg.curated.pragmatic_notes).toContain('Avoids exclamation marks');
    expect(payloadArg.curated.excerpts[0].messages[1].text).toBe('Hi [Name], 3pm works great.');
    expect(payloadArg.pragmatics?.emojis[0].disabled).toBe(true);
  });

  it('creates a new blank profile and clones an existing profile', async () => {
    const user = userEvent.setup();
    const createdBlank: StyleLibraryDetail = {
      ...COLLEAGUE_DETAIL,
      slug: 'exec-brief',
      name: 'Exec Brief',
      description: 'Short executive tone',
      curated: { pragmatic_notes: [], excerpts: [], top_emojis: [], top_reactions: [] },
      metrics: null,
      pragmatics: null,
    };
    const createSpy = vi
      .spyOn(adminApi, 'createStyleLibraryProfile')
      .mockResolvedValue(createdBlank);
    const cloneSpy = vi.spyOn(adminApi, 'cloneStyleLibraryProfile').mockResolvedValue({
      ...CLIENT_DETAIL,
      slug: 'client-concise-copy',
      name: 'Client Concise Copy',
    });

    renderPage('/style-library?slug=client-concise');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    // Clone flow
    await user.click(screen.getByRole('button', { name: /^Clone$/i }));
    const cloneDialog = screen.getByRole('dialog');
    await user.click(within(cloneDialog).getByRole('button', { name: /Clone Profile/i }));
    await waitFor(() => {
      expect(cloneSpy).toHaveBeenCalledWith('client-concise', {
        slug: 'client-concise-copy',
        name: 'Client Concise Copy',
      });
    });

    // New Blank Profile flow (from index)
    await user.click(screen.getByRole('button', { name: /Back to Style Library/i }));
    await user.click(await screen.findByRole('button', { name: /New Blank Profile/i }));
    const createDialog = screen.getByRole('dialog');
    await user.type(within(createDialog).getByLabelText('Profile Name'), 'Exec Brief');
    await user.click(within(createDialog).getByRole('button', { name: /Create Profile/i }));

    await waitFor(() => {
      expect(createSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          slug: 'exec-brief',
          name: 'Exec Brief',
        }),
      );
    });
  });

  it('handles reference-safe Delete 409 Conflict with referencing scopes and confirmed force delete', async () => {
    const user = userEvent.setup();
    const deleteSpy = vi
      .spyOn(adminApi, 'deleteStyleLibraryProfile')
      .mockRejectedValueOnce(
        new AdminApiError(
          409,
          'Profile is referenced by 1 scope',
          'style_library_referenced',
          [{ scope_type: 'primary_profile', scope_key: 'client', source: 'sqlite_override' }],
        ),
      )
      .mockResolvedValueOnce({
        slug: 'client-concise',
        cleared_override_count: 1,
        remaining_yaml_references: [],
      });

    renderPage('/style-library?slug=client-concise');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    await user.click(screen.getByRole('button', { name: /^Delete$/i }));
    const dialog = screen.getByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: /Delete Profile/i }));

    await waitFor(() => {
      expect(within(dialog).getByText(/Profile Is Currently Referenced/i)).toBeInTheDocument();
      expect(within(dialog).getByText(/profile:client \(SQLite\)/i)).toBeInTheDocument();
    });

    await user.click(
      within(dialog).getByRole('button', { name: /Force Delete & Clear Overrides/i }),
    );

    await waitFor(() => {
      expect(deleteSpy).toHaveBeenNthCalledWith(1, 'client-concise', false);
      expect(deleteSpy).toHaveBeenNthCalledWith(2, 'client-concise', true);
    });

    // Returns cleanly to index with zero 404 error banner
    await waitFor(() => {
      expect(screen.getByText(/Deleted library:client-concise\./i)).toBeInTheDocument();
    });
    expect(screen.queryByText(/was not found/i)).not.toBeInTheDocument();
  });

  it('exports .envoy-style.json with stickers omitted by default and opt-in checkbox supported', async () => {
    const user = userEvent.setup();
    const exportSpy = vi.spyOn(adminApi, 'exportStyleLibraryProfile').mockResolvedValue({
      schema_version: 1,
      exported_at: '2026-12-13T12:00:00Z',
      style_profile: {
        slug: 'client-concise',
        name: 'Client Concise',
        description: CLIENT_DETAIL.description,
        metrics: CLIENT_DETAIL.metrics,
        curated: CLIENT_DETAIL.curated,
        pragmatics: CLIENT_DETAIL.pragmatics,
      },
    });
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    });

    renderPage('/style-library?slug=client-concise');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    await user.click(screen.getByRole('button', { name: /Export JSON/i }));
    const dialog = screen.getByRole('dialog');
    const checkbox = within(dialog).getByRole('checkbox');
    expect(checkbox).not.toBeChecked();

    await user.click(within(dialog).getByRole('button', { name: /Copy JSON/i }));
    await waitFor(() => {
      expect(exportSpy).toHaveBeenCalledWith('client-concise', false);
    });

    await user.click(checkbox);
    expect(checkbox).toBeChecked();
    await user.click(within(dialog).getByRole('button', { name: /Copy JSON/i }));
    await waitFor(() => {
      expect(exportSpy).toHaveBeenCalledWith('client-concise', true);
    });
  });

  it('runs Multi-Chat Extraction Wizard, highlights RedactionHighlight spans, and saves reviewed profile', async () => {
    const user = userEvent.setup();
    vi.spyOn(adminApi, 'listContacts').mockResolvedValue({ contacts: SAMPLE_CONTACTS });
    const preview: StyleLibraryExtractionPreview = {
      curated: {
        pragmatic_notes: ['Direct scheduling tone without filler'],
        excerpts: [
          {
            snippet_id: 'c1_s1',
            slot: 'multi_bubble_reply',
            why: 'Clean scheduling confirmation',
            messages: [
              {
                msg_id: 1,
                role: 'peer',
                timestamp: 0,
                text: 'Can we meet at [Company] tomorrow?',
                reactions: [],
              },
              {
                msg_id: 2,
                role: 'owner',
                timestamp: 0,
                text: 'Sure [Name], 2pm works.',
                reactions: [],
              },
            ],
          },
        ],
        top_emojis: ['👍'],
        top_reactions: [],
      },
      metrics: CLIENT_DETAIL.metrics,
      pragmatics: {
        stickers: [],
        emojis: [{ emoji: '👍', owner_send_count: 5, meaning_and_register: 'quick confirm', disabled: false }],
        reactions: [],
      },
      source_meta: { source_chat_count: 2 },
      curated_model: 'anthropic/claude-sonnet-5.5',
      redactions: [
        {
          snippet_id: 'c1_s1',
          msg_id: 1,
          start: 15,
          end: 24,
          original_start: 15,
          original_end: 19,
          original_text: 'Acme',
          replacement: '[Company]',
        },
        {
          snippet_id: 'c1_s1',
          msg_id: 2,
          start: 5,
          end: 11,
          original_start: 5,
          original_end: 10,
          original_text: 'Sarah',
          replacement: '[Name]',
        },
      ],
      warnings: ['1 chat had fewer than 5 owner turns.'],
    };
    const extractSpy = vi.spyOn(adminApi, 'extractStyleLibraryPreview').mockResolvedValue(preview);
    const createSpy = vi.spyOn(adminApi, 'createStyleLibraryProfile').mockResolvedValue({
      ...COLLEAGUE_DETAIL,
      slug: 'ops-scheduling',
      name: 'Ops Scheduling',
      curated: preview.curated,
    });

    renderPage('/style-library');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    await user.click(screen.getByRole('button', { name: /Extract from Chats/i }));
    const dialog = screen.getByRole('dialog');

    await waitFor(() => {
      expect(within(dialog).getByText('Sarah (Acme)')).toBeInTheDocument();
      expect(within(dialog).getByText('Dmitry (Historical)')).toBeInTheDocument();
    });

    // Select an observe_only chat and an ignore chat
    await user.click(within(dialog).getByLabelText('Select chat Sarah (Acme)'));
    await user.click(within(dialog).getByLabelText('Select chat Dmitry (Historical)'));
    await user.type(
      within(dialog).getByLabelText('Optional operator guidance'),
      'Keep replies brief and neutral',
    );

    await user.click(within(dialog).getByRole('button', { name: /Extract Preview \(2\)/i }));

    await waitFor(() => {
      expect(extractSpy).toHaveBeenCalledWith({
        source_chat_ids: [100512, 100618],
        lookback_days: 180,
        include_excerpts: true,
        include_pragmatics: true,
        include_stickers: false,
        instructions: 'Keep replies brief and neutral',
      });
    });

    // Verify redaction highlights rendered (original -> replacement)
    expect(within(dialog).getByText('Acme')).toBeInTheDocument();
    expect(within(dialog).getByText('[Company]')).toBeInTheDocument();
    expect(within(dialog).getByText('Sarah')).toBeInTheDocument();
    expect(within(dialog).getByText('[Name]')).toBeInTheDocument();
    expect(within(dialog).getByText('1 chat had fewer than 5 owner turns.')).toBeInTheDocument();

    // Name profile & save
    const nameInput = within(dialog).getByLabelText('Profile Name');
    await user.clear(nameInput);
    await user.type(nameInput, 'Ops Scheduling');
    await user.click(within(dialog).getByRole('button', { name: /Save to Style Library/i }));

    await waitFor(() => {
      expect(createSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          slug: 'ops-scheduling',
          name: 'Ops Scheduling',
        }),
      );
    });
  });

  it('runs two-step .envoy-style.json dry-run Import with sticker warnings and slug collision resolution', async () => {
    const user = userEvent.setup();
    const dryRunResult: StyleLibraryImportResult = {
      dry_run: true,
      persisted: false,
      schema_version: 1,
      original_slug: 'client-concise',
      resolved_slug: 'client-concise',
      collision: true,
      overwrite: false,
      warnings: ['Sticker stk-missing-99 not found on local connector; auto-disabled.'],
      profile: CLIENT_DETAIL,
    };
    const commitResult: StyleLibraryImportResult = {
      ...dryRunResult,
      dry_run: false,
      persisted: true,
      resolved_slug: 'client-concise-v2',
      profile: {
        ...CLIENT_DETAIL,
        slug: 'client-concise-v2',
      },
    };
    const importSpy = vi
      .spyOn(adminApi, 'importStyleLibraryProfile')
      .mockResolvedValueOnce(dryRunResult)
      .mockResolvedValueOnce(commitResult);

    renderPage('/style-library');
    await waitFor(() => {
      expect(screen.getAllByText('library:client-concise').length).toBeGreaterThan(0);
    });

    await user.click(screen.getByRole('button', { name: /Import JSON/i }));
    const dialog = screen.getByRole('dialog');

    const bundleText = JSON.stringify({
      schema_version: 1,
      style_profile: { slug: 'client-concise', name: 'Client Concise', curated: { pragmatic_notes: [], excerpts: [] } },
    });
    const jsonArea = within(dialog).getByLabelText('Bundle JSON');
    await user.click(jsonArea);
    await user.paste(bundleText);

    await user.click(within(dialog).getByRole('button', { name: /Preview Import/i }));

    await waitFor(() => {
      expect(importSpy).toHaveBeenNthCalledWith(1, expect.objectContaining({ schema_version: 1 }), {
        dryRun: true,
      });
    });

    // Warning and collision controls visible
    expect(
      within(dialog).getByText(/Sticker stk-missing-99 not found on local connector/i),
    ).toBeInTheDocument();
    const slugInput = within(dialog).getByLabelText('New Library Slug');
    await user.clear(slugInput);
    await user.type(slugInput, 'client-concise-v2');

    await user.click(within(dialog).getByRole('button', { name: /Confirm Import/i }));

    await waitFor(() => {
      expect(importSpy).toHaveBeenNthCalledWith(2, expect.objectContaining({ schema_version: 1 }), {
        dryRun: false,
        targetSlug: 'client-concise-v2',
        overwrite: false,
      });
    });
  });
});
