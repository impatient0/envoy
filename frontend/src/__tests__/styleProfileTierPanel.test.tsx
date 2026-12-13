import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../api/client';
import type {
  FieldProvenance,
  PoliciesOverviewResponse,
  ScopeProvenance,
  StyleLibraryDetail,
  StyleLibrarySummary,
} from '../api/types';
import { DefaultsPage, ModifiersPage, ProfilesPage } from '../features/policies/TierPages';
import { StyleProfileTierPanel } from '../features/style/StyleProfileTierPanel';
import {
  formatStyleProfileValue,
  isValidStyleSlug,
  parseStyleProfileValue,
  slugifyStyleName,
} from '../features/style/styleProfileValue';
import { ThemeProvider } from '../ui/theme';

const CLIENT_SUMMARY: StyleLibrarySummary = {
  slug: 'client-concise',
  name: 'Client Concise',
  description: 'Clear business voice for external clients.',
  curated_model: 'anthropic/claude-sonnet-5.5',
  note_count: 2,
  excerpt_count: 1,
  sticker_count: 0,
  emoji_count: 1,
  reaction_count: 1,
  referencing_scopes: [{ scope_type: 'primary_profile', scope_key: 'client', source: 'sqlite_override' }],
  created_at: '2026-12-12T10:00:00Z',
  updated_at: '2026-12-13T10:00:00Z',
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
    stickers: [],
    emojis: [
      { emoji: '👍', owner_send_count: 6, meaning_and_register: 'polite confirmation', disabled: false },
    ],
    reactions: [
      { emoji: '👍', owner_reaction_count: 9, when_to_use: 'confirming received file', disabled: false },
    ],
  },
  source_meta: { source_chat_count: 3 },
  curated_model: 'anthropic/claude-sonnet-5.5',
  referencing_scopes: [{ scope_type: 'primary_profile', scope_key: 'client', source: 'sqlite_override' }],
  created_at: '2026-12-12T10:00:00Z',
  updated_at: '2026-12-13T10:00:00Z',
};

function makeField(
  fieldPath: string,
  effectiveValue: unknown,
  overrides: Partial<FieldProvenance> = {},
): FieldProvenance {
  return {
    field_path: fieldPath,
    baseline_value: effectiveValue as FieldProvenance['baseline_value'],
    effective_value: effectiveValue as FieldProvenance['effective_value'],
    overridden: false,
    quarantined: false,
    source_tier: 'default',
    ...overrides,
  };
}

function makePoliciesOverview(): PoliciesOverviewResponse {
  const defaults: ScopeProvenance = {
    scope_type: 'defaults',
    scope_key: 'global',
    fields: [
      makeField('style_profile', 'curator'),
      makeField('style_curator.model', 'anthropic/claude-sonnet-5.5'),
    ],
  };
  const client: ScopeProvenance = {
    scope_type: 'primary_profile',
    scope_key: 'client',
    fields: [
      makeField('style_profile', 'library:client-concise', {
        overridden: true,
        source_tier: 'sqlite_override',
        updated_by: 'admin',
      }),
      makeField('cold_start_voice_notes', ['Clear, courteous business communication.']),
    ],
  };
  const vip: ScopeProvenance = {
    scope_type: 'modifier',
    scope_key: 'vip',
    fields: [makeField('style_profile', 'curator', { source_tier: 'default' })],
  };
  return {
    quarantine_warnings: [],
    defaults,
    primary_profiles: { client },
    modifiers: { vip },
    chat_overrides: {},
    toolpacks: { client: ['send_message', 'send_reaction'] },
    schema: {
      defaults: [
        { field_path: 'style_profile', type: 'string', mcp_writable: false, description: 'Style profile mode' },
        { field_path: 'style_curator.model', type: 'string_allow_blank', mcp_writable: false, description: 'Curator model' },
      ],
      primary_profile: [
        { field_path: 'style_profile', type: 'string', mcp_writable: false, description: 'Style profile mode' },
      ],
      modifier: [
        { field_path: 'style_profile', type: 'string', mcp_writable: false, description: 'Style profile mode' },
      ],
      chat: [
        { field_path: 'style_profile', type: 'string', mcp_writable: false, description: 'Style profile mode' },
      ],
    },
  };
}

describe('styleProfileValue helpers', () => {
  it('parses, formats, and slugifies style_profile values', () => {
    expect(parseStyleProfileValue('curator')).toEqual({ mode: 'curator', slug: null, raw: 'curator' });
    expect(parseStyleProfileValue('off')).toEqual({ mode: 'off', slug: null, raw: 'off' });
    expect(parseStyleProfileValue('library:client-concise')).toEqual({
      mode: 'library',
      slug: 'client-concise',
      raw: 'library:client-concise',
    });
    expect(formatStyleProfileValue('library', 'client-concise')).toBe('library:client-concise');
    expect(formatStyleProfileValue('off')).toBe('off');
    expect(slugifyStyleName('Client Concise (VIP)')).toBe('client-concise-vip');
    expect(isValidStyleSlug('client-concise_2')).toBe(true);
    expect(isValidStyleSlug('Invalid Slug!')).toBe(false);
  });
});

describe('StyleProfileTierPanel & TierPages Style Profile tabs', () => {
  beforeEach(() => {
    vi.spyOn(adminApi, 'listStyleLibrary').mockResolvedValue({ profiles: [CLIENT_SUMMARY] });
    vi.spyOn(adminApi, 'getStyleLibraryProfile').mockResolvedValue(CLIENT_DETAIL);
    vi.spyOn(adminApi, 'patchPolicyScope').mockResolvedValue({
      scope_type: 'primary_profile',
      scope_key: 'client',
      fields: [],
    });
    vi.spyOn(adminApi, 'resetPolicyField').mockResolvedValue({
      scope_type: 'primary_profile',
      scope_key: 'client',
      fields: [],
    });
    vi.spyOn(adminApi, 'createStyleLibraryProfile').mockResolvedValue({
      ...CLIENT_DETAIL,
      slug: 'client-concise-vip',
      name: 'Client Concise (VIP)',
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('shows per-contact curator info notice on non-contact tiers when curator is active', async () => {
    render(
      <MemoryRouter>
        <ThemeProvider>
          <StyleProfileTierPanel
            scopeType="defaults"
            scopeKey="global"
            scopeLabel="Global Defaults"
            fields={[
              makeField('style_profile', 'curator'),
              makeField('style_curator.model', 'anthropic/claude-sonnet-5.5'),
            ]}
            onSaved={vi.fn(async () => {})}
          />
        </ThemeProvider>
      </MemoryRouter>,
    );

    expect(screen.getByText('Dynamic Per-Contact Style Curator')).toBeInTheDocument();
    expect(screen.getByText('anthropic/claude-sonnet-5.5')).toBeInTheDocument();
    expect(screen.queryByRole('radio', { name: 'Inherit' })).not.toBeInTheDocument();
  });

  it('renders in-place library preview, saves mode changes, resets overrides, and supports Clone & Customize', async () => {
    const user = userEvent.setup();
    const onSaved = vi.fn(async () => {});

    render(
      <MemoryRouter>
        <ThemeProvider>
          <StyleProfileTierPanel
            scopeType="primary_profile"
            scopeKey="client"
            scopeLabel='Profile "client"'
            fields={[
              makeField('style_profile', 'library:client-concise', {
                overridden: true,
                source_tier: 'sqlite_override',
                updated_by: 'admin',
              }),
              makeField('cold_start_voice_notes', ['Clear, courteous business communication.']),
            ]}
            onSaved={onSaved}
          />
        </ThemeProvider>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: /Client Concise/i })).toBeInTheDocument();
    });
    expect(screen.getByText('Opens with a courteous acknowledgment before next steps')).toBeInTheDocument();
    expect(screen.getByText('Hi [Name], 3pm works.')).toBeInTheDocument();

    // Clone & Customize unlocks inline editing (no modal) and saves + binds atomically via StickySaveBar
    await user.click(screen.getByRole('button', { name: /Clone & Customize/i }));
    const nameInput = await screen.findByLabelText('New Profile Name');
    await user.clear(nameInput);
    await user.type(nameInput, 'Client Concise (VIP)');
    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      expect(adminApi.createStyleLibraryProfile).toHaveBeenCalledWith(
        expect.objectContaining({
          slug: 'client-concise-vip',
          name: 'Client Concise (VIP)',
        }),
      );
      expect(adminApi.patchPolicyScope).toHaveBeenCalledWith('primary_profile', 'client', {
        fields: { style_profile: 'library:client-concise-vip' },
      });
    });

    // Switch to Off and save via unified StickySaveBar (renders dedicated Active Cold-Start Voice Notes card)
    await user.click(screen.getByRole('radio', { name: 'Off' }));
    expect(screen.getByText('Active Cold-Start Voice Notes')).toBeInTheDocument();
    expect(screen.getByText('Clear, courteous business communication.')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Save Changes' }));
    await waitFor(() => {
      expect(adminApi.patchPolicyScope).toHaveBeenCalledWith('primary_profile', 'client', {
        fields: { style_profile: 'off' },
      });
    });

    // Reset to inherited
    await user.click(screen.getByRole('button', { name: /Reset to inherited/i }));
    await waitFor(() => {
      expect(adminApi.resetPolicyField).toHaveBeenCalledWith(
        'primary_profile',
        'client',
        'style_profile',
      );
    });
  });

  it('exposes the Style Profile tab on Defaults, Profiles, and Modifiers pages', async () => {
    const user = userEvent.setup();
    const policies = makePoliciesOverview();
    const onRefresh = vi.fn(async () => {});

    const { unmount } = render(
      <MemoryRouter>
        <ThemeProvider>
          <DefaultsPage policies={policies} onRefresh={onRefresh} />
        </ThemeProvider>
      </MemoryRouter>,
    );
    await user.click(screen.getByRole('tab', { name: 'Style Profile' }));
    expect(screen.getByText('Dynamic Per-Contact Style Curator')).toBeInTheDocument();
    unmount();

    const { unmount: unmountProfiles } = render(
      <MemoryRouter>
        <ThemeProvider>
          <ProfilesPage policies={policies} onRefresh={onRefresh} />
        </ThemeProvider>
      </MemoryRouter>,
    );
    await user.click(screen.getByRole('tab', { name: 'Style Profile' }));
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: /Client Concise/i })).toBeInTheDocument();
    });
    unmountProfiles();

    render(
      <MemoryRouter>
        <ThemeProvider>
          <ModifiersPage policies={policies} onRefresh={onRefresh} />
        </ThemeProvider>
      </MemoryRouter>,
    );
    await user.click(screen.getByRole('tab', { name: 'Style Profile' }));
    expect(screen.getByText('Dynamic Per-Contact Style Curator')).toBeInTheDocument();
  });
});
