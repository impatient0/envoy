import { useState } from 'react';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { buildSectionsForScope } from '../api/policySections';
import { PolicyScopeEditor } from '../features/policies/PolicyScopeEditor';
import { DashboardApp } from '../App';
import type { AdminStatusResponse, PoliciesOverviewResponse } from '../api/types';
import {
  AvailabilityTimeline,
  AvailabilityWindowsEditor,
  applyWindowDrag,
  computePaintRange,
  splitRangeToSegments,
} from '../ui/composites/AvailabilityBar';
import { DurationInput } from '../ui/composites/DurationInput';
import { ThemeProvider } from '../ui/theme';

const MOCK_STATUS: AdminStatusResponse = {
  timestamp: '2026-12-03T12:00:00Z',
  active_cache_sessions: 2,
  active_dialog_actors: 3,
  pending_wakes: 4,
  pending_shadow_drafts: 1,
  active_missions: 1,
  telemetry_24h: {
    turn_count: 18,
    input_tokens: 12000,
    output_tokens: 3400,
    reasoning_tokens: 900,
    cache_creation_input_tokens: 4000,
    cache_read_input_tokens: 48000,
    cache_hit_ratio: 0.75,
    cost_rub: 0,
    cost_usd: 0.215,
  },
  policy_overrides_count: 1,
  quarantined_overrides_count: 0,
  ui_enabled: true,
};

const MOCK_POLICIES: PoliciesOverviewResponse = {
  quarantine_warnings: [],
  defaults: {
    scope_type: 'defaults',
    scope_key: 'global',
    fields: [
      {
        field_path: 'allow_untagged_active_mode',
        effective_value: false,
        baseline_value: false,
        source_tier: 'default',
        overridden: false,
        quarantined: false,
      },
      {
        field_path: 'focus.half_life',
        effective_value: '180s',
        baseline_value: '150s',
        source_tier: 'sqlite_override',
        overridden: true,
        updated_at: '2026-12-03T10:00:00Z',
        updated_by: 'admin',
        quarantined: false,
      },
      {
        field_path: 'future_experimental_knob',
        effective_value: 'auto',
        baseline_value: 'auto',
        source_tier: 'default',
        overridden: false,
        quarantined: false,
      },
    ],
  },
  primary_profiles: {
    friend: {
      scope_type: 'primary_profile',
      scope_key: 'friend',
      description: 'Casual personal chats with relaxed evening windows.',
      fields: [
        {
          field_path: 'mode',
          effective_value: 'autonomous',
          baseline_value: 'autonomous',
          source_tier: 'profile',
          overridden: false,
          quarantined: false,
        },
        {
          field_path: 'instructions',
          effective_value: ['Stay casual and brief.'],
          baseline_value: ['Stay casual and brief.'],
          source_tier: 'profile',
          overridden: false,
          quarantined: false,
        },
      ],
    },
  },
  modifiers: {
    vip: {
      scope_type: 'modifier',
      scope_key: 'vip',
      fields: [
        {
          field_path: 'priority',
          effective_value: 10,
          baseline_value: 10,
          source_tier: 'modifier',
          overridden: false,
          quarantined: false,
        },
      ],
    },
  },
  chat_overrides: {},
  toolpacks: {
    personal: ['read_chat', 'send_message'],
  },
  schema: {
    defaults: [
      {
        field_path: 'allow_untagged_active_mode',
        type: 'boolean',
        mcp_writable: false,
        description: 'Allow untagged chats to run in an active mode.',
      },
      {
        field_path: 'focus.half_life',
        type: 'duration',
        mcp_writable: false,
        description: 'Half-life for focus decay.',
      },
      {
        field_path: 'future_experimental_knob',
        type: 'string',
        mcp_writable: false,
        description: 'Dynamically added backend schema parameter.',
      },
    ],
    primary_profile: [
      {
        field_path: 'mode',
        type: 'policy_mode',
        enum_values: ['autonomous', 'shadow_draft', 'observe_only', 'ignore'],
        mcp_writable: false,
      },
      { field_path: 'instructions', type: 'string_list', mcp_writable: false },
    ],
    modifier: [{ field_path: 'priority', type: 'integer', mcp_writable: false }],
    chat: [
      {
        field_path: 'mode',
        type: 'policy_mode',
        enum_values: ['autonomous', 'shadow_draft', 'observe_only', 'ignore'],
        mcp_writable: true,
      },
      { field_path: 'instructions', type: 'string_list', mcp_writable: true },
    ],
  },
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function renderApp(initialEntries = ['/']) {
  return render(
    <ThemeProvider>
      <MemoryRouter initialEntries={initialEntries}>
        <DashboardApp />
      </MemoryRouter>
    </ThemeProvider>,
  );
}

describe('DashboardApp', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('shows 503 diagnostic banner when admin token is unconfigured', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      jsonResponse({ error: 'Envoy admin token is not configured' }, 503),
    );

    renderApp();

    expect(await screen.findByText(/Admin API unavailable \(503\)/i)).toBeInTheDocument();
  });

  it('authenticates via login form, renders overview, and sends CSRF header on policy patch', async () => {
    const user = userEvent.setup();
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();

      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: false });
      }
      if (url === '/admin/api/auth/login' && method === 'POST') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies' && method === 'GET') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/policies/defaults/global' && method === 'PATCH') {
        return jsonResponse(MOCK_POLICIES.defaults);
      }
      if (url === '/admin/api/policies/export') {
        return new Response('defaults:\n  allow_untagged_active_mode: false\n', {
          status: 200,
          headers: { 'Content-Type': 'application/yaml' },
        });
      }
      return jsonResponse({ error: `Unhandled ${method} ${url}` }, 404);
    });

    renderApp();

    // Sign in
    const tokenInput = await screen.findByLabelText('Admin Token');
    await user.type(tokenInput, 'super-secret-token');
    await user.click(screen.getByRole('button', { name: 'Sign In' }));

    // Overview renders
    expect(await screen.findByText('Operational Overview')).toBeInTheDocument();
    expect(screen.getByText('75% cache hit')).toBeInTheDocument();

    // Navigate to Defaults and verify canonical description + automatic "Other" catch-all tab
    await user.click(screen.getByRole('link', { name: /Defaults/i }));
    expect(await screen.findByText('Global Defaults')).toBeInTheDocument();
    expect(
      screen.getByText('Allow untagged chats to run in an active mode.'),
    ).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: /Other/i })).toBeInTheDocument();

    await user.click(screen.getByRole('switch', { name: 'allow_untagged_active_mode' }));
    expect(screen.getByText(/1 unsaved change/i)).toBeInTheDocument();

    // Toggling back to original value auto-dismisses the StickySaveBar
    await user.click(screen.getByRole('switch', { name: 'allow_untagged_active_mode' }));
    expect(screen.queryByText(/unsaved change/i)).not.toBeInTheDocument();

    // Toggle on again and save
    await user.click(screen.getByRole('switch', { name: 'allow_untagged_active_mode' }));
    expect(screen.getByText(/1 unsaved change/i)).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      const patchCall = fetchMock.mock.calls.find(
        ([u, i]) => u === '/admin/api/policies/defaults/global' && i?.method === 'PATCH',
      );
      expect(patchCall).toBeDefined();
      const headers = patchCall?.[1]?.headers as Record<string, string>;
      expect(headers['X-Envoy-Admin-Request']).toBe('1');
      expect(JSON.parse(String(patchCall?.[1]?.body))).toEqual({
        fields: { allow_untagged_active_mode: true },
      });
    });

    // Open read-only Effective YAML modal
    await user.click(screen.getByRole('button', { name: /Effective YAML/i }));
    expect(await screen.findByText(/allow_untagged_active_mode: false/i)).toBeInTheDocument();
  });

  it('supports editing per-chat instructions and atomic identity settings on Contact Detail', async () => {
    const user = userEvent.setup();
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();

      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies' && method === 'GET') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/contacts/42' && method === 'GET') {
        return jsonResponse({
          contact: {
            chat_id: 42,
            configured: true,
            tags: ['friend'],
            policy_profile: 'friend',
            policy_mode: 'autonomous',
            effective_mode: 'autonomous',
            temporary_autonomy_active: false,
            autonomy_paused: false,
            display_name: 'Alex K.',
            username: 'alex',
            availability_windows: ['10:00-23:30'],
            allow_emergency_quiet_hours_bypass: true,
          },
          provenance: {
            chat_id: 42,
            tags: ['friend'],
            primary_profile: 'friend',
            applied_modifiers: [],
            fields: [
              {
                field_path: 'mode',
                effective_value: 'autonomous',
                baseline_value: 'autonomous',
                source_tier: 'profile',
                overridden: false,
                quarantined: false,
              },
              {
                field_path: 'instructions',
                effective_value: ['Stay casual and brief.'],
                baseline_value: ['Stay casual and brief.'],
                source_tier: 'profile',
                overridden: false,
                quarantined: false,
              },
            ],
          },
          effective_honcho_peer_id: 'tg_42',
          default_honcho_peer_id: 'tg_42',
        });
      }
      if (url === '/admin/api/policies/chat/42' && method === 'PATCH') {
        return jsonResponse({ scope_type: 'chat', scope_key: '42', fields: [] });
      }
      return jsonResponse({ error: `Unhandled ${method} ${url}` }, 404);
    });

    renderApp(['/contacts/42']);

    expect(await screen.findByText('Alex K.')).toBeInTheDocument();
    expect(screen.getByPlaceholderText('Default: tg_42')).toBeInTheDocument();
    expect(screen.getByText('tg_42')).toBeInTheDocument();

    // Switch to Instructions & Persona tab and verify inherited instructions preview
    await user.click(screen.getByRole('tab', { name: /Instructions & Persona/i }));
    expect(screen.getByText(/Inherited instructions/i)).toBeInTheDocument();
    expect(screen.getByText('profile: friend')).toBeInTheDocument();

    // Add a new per-chat instruction and save
    const newInstruction = screen.getByLabelText('New instructions');
    await user.type(newInstruction, 'Always reply in English.');
    await user.click(screen.getByRole('button', { name: 'Add note' }));
    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      const patchCall = fetchMock.mock.calls.find(
        ([u, i]) => u === '/admin/api/policies/chat/42' && i?.method === 'PATCH',
      );
      expect(patchCall).toBeDefined();
      expect(JSON.parse(String(patchCall?.[1]?.body))).toEqual({
        fields: {
          instructions: ['Always reply in English.'],
        },
      });
    });
  });

  it('filters Contacts with custom Select showing only non-empty tags and modes with counts', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/contacts' || url === '/admin/api/contacts?include_unconfigured=true') {
        return jsonResponse({
          contacts: [
            {
              chat_id: 101,
              configured: true,
              tags: ['friend'],
              policy_profile: 'friend',
              policy_mode: 'autonomous',
              effective_mode: 'autonomous',
              temporary_autonomy_active: false,
              autonomy_paused: false,
              display_name: 'Alice',
              availability_windows: ['10:00-23:30'],
              allow_emergency_quiet_hours_bypass: true,
            },
            {
              chat_id: 102,
              configured: true,
              tags: ['colleague'],
              policy_profile: 'colleague',
              policy_mode: 'shadow_draft',
              effective_mode: 'shadow_draft',
              temporary_autonomy_active: false,
              autonomy_paused: true,
              display_name: 'Bob',
              availability_windows: ['08:30-19:30'],
              allow_emergency_quiet_hours_bypass: false,
            },
          ],
        });
      }
      if (url === '/admin/api/contacts/101/pause') {
        return jsonResponse({
          chat_id: 101,
          configured: true,
          tags: ['friend'],
          policy_profile: 'friend',
          policy_mode: 'autonomous',
          effective_mode: 'autonomous',
          temporary_autonomy_active: false,
          autonomy_paused: true,
          autonomy_paused_reason: 'Paused by admin',
          display_name: 'Alice',
          availability_windows: ['10:00-23:30'],
          allow_emergency_quiet_hours_bypass: true,
        });
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp(['/contacts']);

    expect(await screen.findByText('Alice')).toBeInTheDocument();
    expect(screen.getByText('Bob')).toBeInTheDocument();

    // Open custom Tag select; only non-empty tags appear (no 'vip' or '1h_cache')
    await user.click(screen.getByRole('button', { name: 'Filter by tag' }));
    expect(screen.getByRole('option', { name: /friend/i })).toBeInTheDocument();
    expect(screen.getByRole('option', { name: /colleague/i })).toBeInTheDocument();
    expect(screen.queryByRole('option', { name: /vip/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole('option', { name: /friend/i }));
    expect(screen.getByText('Alice')).toBeInTheDocument();
    expect(screen.queryByText('Bob')).not.toBeInTheDocument();

    // Pause with blank reason auto-sends "Paused by admin"
    await user.click(screen.getByRole('button', { name: 'Pause' }));
    await user.click(screen.getByRole('button', { name: 'Pause Autonomy' }));
    expect(await screen.findByText('Paused')).toBeInTheDocument();
  });

  it('filters standard scope fields with mutually exclusive All / Overridden radiogroup and arrow keys', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(MOCK_POLICIES);
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp(['/defaults']);

    expect(await screen.findByText('Global Defaults')).toBeInTheDocument();

    const radioGroup = screen.getByRole('radiogroup', { name: 'Field visibility' });
    const radios = within(radioGroup).getAllByRole('radio');
    expect(radios.map((r) => r.textContent)).toEqual(['All', 'Overridden']);

    const allRadio = within(radioGroup).getByRole('radio', { name: 'All' });
    const overriddenRadio = within(radioGroup).getByRole('radio', { name: 'Overridden' });
    expect(allRadio).toHaveAttribute('aria-checked', 'true');
    expect(overriddenRadio).toHaveAttribute('aria-checked', 'false');
    expect(screen.getByText('allow_untagged_active_mode')).toBeInTheDocument();

    // ArrowRight navigates focus & checks Overridden
    allRadio.focus();
    await user.keyboard('{ArrowRight}');
    expect(overriddenRadio).toHaveFocus();
    expect(overriddenRadio).toHaveAttribute('aria-checked', 'true');
    expect(allRadio).toHaveAttribute('aria-checked', 'false');
    expect(screen.queryByText('allow_untagged_active_mode')).not.toBeInTheDocument();
    expect(screen.getByText(/No fields are overridden in this group\. Select "All" to add one\./i)).toBeInTheDocument();

    // Overridden field in another section appears when that section is selected
    await user.click(screen.getByRole('tab', { name: /Focus Engine/i }));
    expect(screen.getByText('focus.half_life')).toBeInTheDocument();

    // Search respects Overridden mode; ArrowLeft back to All reveals non-overridden match
    const searchInput = screen.getByLabelText('Filter policy fields');
    await user.type(searchInput, 'allow_untagged');
    expect(screen.queryByText('allow_untagged_active_mode')).not.toBeInTheDocument();

    overriddenRadio.focus();
    await user.keyboard('{ArrowLeft}');
    expect(allRadio).toHaveFocus();
    expect(allRadio).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByText('allow_untagged_active_mode')).toBeInTheDocument();
  });

  it('filters modifier scope fields with mutually exclusive Active / All / Overridden radiogroup', async () => {
    const user = userEvent.setup();
    const policiesWithSparseModifier: PoliciesOverviewResponse = {
      ...MOCK_POLICIES,
      modifiers: {
        vip: {
          scope_type: 'modifier',
          scope_key: 'vip',
          fields: [
            {
              field_path: 'priority',
              effective_value: 10,
              baseline_value: 10,
              source_tier: 'modifier',
              overridden: false,
              quarantined: false,
            },
            {
              field_path: 'mode',
              effective_value: 'shadow_draft',
              baseline_value: null,
              source_tier: 'sqlite_override',
              overridden: true,
              quarantined: false,
            },
            {
              field_path: 'toolpack',
              effective_value: null,
              baseline_value: null,
              source_tier: 'default',
              overridden: false,
              quarantined: false,
            },
            {
              field_path: 'instructions',
              effective_value: null,
              baseline_value: null,
              source_tier: 'default',
              overridden: false,
              quarantined: false,
            },
          ],
        },
      },
      schema: {
        ...MOCK_POLICIES.schema,
        modifier: [
          { field_path: 'priority', type: 'integer', mcp_writable: false },
          {
            field_path: 'mode',
            type: 'policy_mode',
            enum_values: ['autonomous', 'shadow_draft', 'observe_only', 'ignore'],
            mcp_writable: false,
          },
          { field_path: 'toolpack', type: 'string', mcp_writable: false },
          { field_path: 'instructions', type: 'string_list', mcp_writable: false },
        ],
      },
    };

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(policiesWithSparseModifier);
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp(['/modifiers']);

    expect(await screen.findByText('Modifier: vip')).toBeInTheDocument();

    const radioGroup = screen.getByRole('radiogroup', { name: 'Field visibility' });
    const radios = within(radioGroup).getAllByRole('radio');
    expect(radios.map((r) => r.textContent)).toEqual(['Active', 'All', 'Overridden']);

    const activeRadio = within(radioGroup).getByRole('radio', { name: 'Active' });
    const allRadio = within(radioGroup).getByRole('radio', { name: 'All' });
    const overriddenRadio = within(radioGroup).getByRole('radio', { name: 'Overridden' });

    // Default Active shows non-null effective_value and overridden fields, hides sparse null fields
    expect(activeRadio).toHaveAttribute('aria-checked', 'true');
    expect(allRadio).toHaveAttribute('aria-checked', 'false');
    expect(overriddenRadio).toHaveAttribute('aria-checked', 'false');
    expect(screen.getByText('priority')).toBeInTheDocument();
    expect(screen.getByText('mode')).toBeInTheDocument();
    expect(screen.queryByText('toolpack')).not.toBeInTheDocument();

    // Selecting All shows sparse fields too
    await user.click(allRadio);
    expect(activeRadio).toHaveAttribute('aria-checked', 'false');
    expect(allRadio).toHaveAttribute('aria-checked', 'true');
    expect(overriddenRadio).toHaveAttribute('aria-checked', 'false');
    expect(screen.getByText('priority')).toBeInTheDocument();
    expect(screen.getByText('mode')).toBeInTheDocument();
    expect(screen.getByText('toolpack')).toBeInTheDocument();

    // Selecting Overridden shows strictly overridden fields
    await user.click(overriddenRadio);
    expect(activeRadio).toHaveAttribute('aria-checked', 'false');
    expect(allRadio).toHaveAttribute('aria-checked', 'false');
    expect(overriddenRadio).toHaveAttribute('aria-checked', 'true');
    expect(screen.queryByText('priority')).not.toBeInTheDocument();
    expect(screen.getByText('mode')).toBeInTheDocument();
    expect(screen.queryByText('toolpack')).not.toBeInTheDocument();

    // EmptyState on sparse section under Active references "All"
    await user.click(activeRadio);
    await user.click(screen.getByRole('tab', { name: /Instructions & Persona/i }));
    expect(
      screen.getByText('This modifier has no active overrides in this group. Select "All" to add one.'),
    ).toBeInTheDocument();
  });

  it('renders clean sidebar sections without Tier prefixes or override counters and clean page headers', async () => {
    const user = userEvent.setup();
    const policiesWithOverridesAndQuarantine: PoliciesOverviewResponse = {
      ...MOCK_POLICIES,
      quarantine_warnings: [
        {
          scope_type: 'defaults',
          scope_key: 'global',
          field_path: 'unknown_knob',
          value_json: 'true',
          updated_at: '2026-12-03T11:00:00Z',
          updated_by: 'admin',
          reason: 'Unknown field',
        },
      ],
      primary_profiles: {
        friend: {
          ...MOCK_POLICIES.primary_profiles.friend,
          fields: MOCK_POLICIES.primary_profiles.friend.fields.map((f, idx) =>
            idx === 0 ? { ...f, overridden: true } : f,
          ),
        },
      },
      modifiers: {
        vip: {
          ...MOCK_POLICIES.modifiers.vip,
          fields: MOCK_POLICIES.modifiers.vip.fields.map((f) => ({ ...f, overridden: true })),
        },
      },
      chat_overrides: {
        '42': {
          scope_type: 'chat',
          scope_key: '42',
          fields: [
            {
              field_path: 'mode',
              effective_value: 'shadow_draft',
              baseline_value: 'autonomous',
              source_tier: 'sqlite_override',
              overridden: true,
              quarantined: false,
            },
          ],
        },
      },
    };

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(policiesWithOverridesAndQuarantine);
      }
      if (url === '/admin/api/contacts' || url === '/admin/api/contacts?include_unconfigured=true') {
        return jsonResponse({ contacts: [] });
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp();
    expect(await screen.findByText('Operational Overview')).toBeInTheDocument();

    const nav = screen.getByRole('navigation', { name: 'Primary navigation' });
    expect(within(nav).getByText('Global')).toBeInTheDocument();
    expect(within(nav).getByText('Templates')).toBeInTheDocument();
    expect(within(nav).getAllByText('Contacts').length).toBeGreaterThanOrEqual(2);
    expect(within(nav).queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();

    // No override counters on Defaults, Profiles, Modifiers, Contacts nav links
    expect(within(nav).getByRole('link', { name: 'Defaults' })).toHaveTextContent(/^Defaults$/);
    expect(within(nav).getByRole('link', { name: 'Profiles' })).toHaveTextContent(/^Profiles$/);
    expect(within(nav).getByRole('link', { name: 'Modifiers' })).toHaveTextContent(/^Modifiers$/);
    expect(within(nav).getByRole('link', { name: 'Contacts' })).toHaveTextContent(/^Contacts$/);

    // Keep Toolpacks "ro" badge and Quarantine warning count badge
    expect(within(nav).getByRole('link', { name: /Toolpacks/i })).toHaveTextContent(/ro/);
    expect(within(nav).getByRole('link', { name: /Quarantine/i })).toHaveTextContent(/1/);

    // Overview summary rows omit Tier prefixes
    expect(screen.queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();

    // TierPages & ContactsPage headers omit Tier prefixes
    await user.click(within(nav).getByRole('link', { name: 'Defaults' }));
    expect(await screen.findByText('Global Defaults')).toBeInTheDocument();
    expect(screen.queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();

    await user.click(within(nav).getByRole('link', { name: 'Profiles' }));
    expect(await screen.findByText('Profile: friend')).toBeInTheDocument();
    expect(screen.queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();

    await user.click(within(nav).getByRole('link', { name: 'Modifiers' }));
    expect(await screen.findByText('Modifier: vip')).toBeInTheDocument();
    expect(screen.queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();

    await user.click(within(nav).getByRole('link', { name: 'Contacts' }));
    expect(await screen.findByText('No matching contacts')).toBeInTheDocument();
    expect(screen.queryByText(/Tier [123]\s*·/i)).not.toBeInTheDocument();
  });

  it('auto-dismisses ok reload banner after 5s, supports manual dismiss, and clears on navigation', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies' && method === 'GET') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/policies/reload' && method === 'POST') {
        return jsonResponse({
          changed: true,
          primary_profiles: 1,
          modifiers: 1,
          quarantined_overrides: 0,
        });
      }
      return jsonResponse({ error: `Unhandled ${method} ${url}` }, 404);
    });

    renderApp();
    expect(await screen.findByText('Operational Overview')).toBeInTheDocument();

    // 1. Trigger ok reload banner -> auto-dismisses after 5s
    await user.click(screen.getByRole('button', { name: /Reload YAML/i }));
    expect(
      await screen.findByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).toBeInTheDocument();

    await act(async () => {
      vi.advanceTimersByTime(4900);
    });
    expect(
      screen.getByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).toBeInTheDocument();

    await act(async () => {
      vi.advanceTimersByTime(150);
    });
    // CollapsibleReveal starts closing immediately and clears retained exit text after ~230ms.
    expect(
      screen
        .getByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i)
        .closest('.envoy-collapse'),
    ).toHaveAttribute('data-open', 'false');
    await act(async () => {
      vi.advanceTimersByTime(250);
    });
    expect(
      screen.queryByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).not.toBeInTheDocument();

    // 2. Manual dismiss button closes reload banner immediately and clears retained text after collapse
    await user.click(screen.getByRole('button', { name: /Reload YAML/i }));
    expect(
      await screen.findByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Dismiss reload notification' }));
    await act(async () => {
      vi.advanceTimersByTime(250);
    });
    expect(
      screen.queryByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).not.toBeInTheDocument();

    // 3. Navigating to another route closes reload banner and clears retained text after collapse
    await user.click(screen.getByRole('button', { name: /Reload YAML/i }));
    expect(
      await screen.findByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).toBeInTheDocument();
    await user.click(screen.getByRole('link', { name: 'Defaults' }));
    expect(await screen.findByText('Global Defaults')).toBeInTheDocument();
    await act(async () => {
      vi.advanceTimersByTime(250);
    });
    expect(
      screen.queryByText(/Reloaded policies\.yaml \(1 profiles, 1 modifiers\)\./i),
    ).not.toBeInTheDocument();
  });

  it('keeps danger reload banner visible past 5s until manually dismissed or navigated away', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies' && method === 'GET') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/policies/reload' && method === 'POST') {
        return jsonResponse({
          changed: false,
          primary_profiles: 1,
          modifiers: 1,
          quarantined_overrides: 0,
          error: 'YAML syntax error on line 12',
        });
      }
      return jsonResponse({ error: `Unhandled ${method} ${url}` }, 404);
    });

    renderApp();
    expect(await screen.findByText('Operational Overview')).toBeInTheDocument();

    // Trigger danger reload banner -> stays visible past 5s
    await user.click(screen.getByRole('button', { name: /Reload YAML/i }));
    expect(
      await screen.findByText(/Reload failed: YAML syntax error on line 12/i),
    ).toBeInTheDocument();

    await act(async () => {
      vi.advanceTimersByTime(6000);
    });
    expect(
      screen.getByText(/Reload failed: YAML syntax error on line 12/i),
    ).toBeInTheDocument();

    // Manual dismiss closes danger banner and clears retained text after collapse
    await user.click(screen.getByRole('button', { name: 'Dismiss reload notification' }));
    await act(async () => {
      vi.advanceTimersByTime(250);
    });
    expect(
      screen.queryByText(/Reload failed: YAML syntax error on line 12/i),
    ).not.toBeInTheDocument();

    // Re-trigger danger banner -> navigating away clears it
    await user.click(screen.getByRole('button', { name: /Reload YAML/i }));
    expect(
      await screen.findByText(/Reload failed: YAML syntax error on line 12/i),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('link', { name: 'Defaults' }));
    expect(await screen.findByText('Global Defaults')).toBeInTheDocument();
    await act(async () => {
      vi.advanceTimersByTime(250);
    });
    expect(
      screen.queryByText(/Reload failed: YAML syntax error on line 12/i),
    ).not.toBeInTheDocument();
  });

  it('renders optional YAML description on Profiles and falls back when omitted on Modifiers', async () => {
    const user = userEvent.setup();
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(MOCK_POLICIES);
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp();
    expect(await screen.findByText('Operational Overview')).toBeInTheDocument();

    await user.click(screen.getByRole('link', { name: 'Profiles' }));
    expect(await screen.findByText('Profile: friend')).toBeInTheDocument();
    expect(
      screen.getByText('Casual personal chats with relaxed evening windows.'),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('link', { name: 'Modifiers' }));
    expect(await screen.findByText('Modifier: vip')).toBeInTheDocument();
    expect(
      screen.getByText('Only fields explicitly set on this modifier override the contact’s primary profile.'),
    ).toBeInTheDocument();
  });
});

describe('AvailabilityWindowsEditor & TimePicker24h', () => {
  function ControlledAvailability({ initial }: { initial: string[] }) {
    const [windows, setWindows] = useState(initial);
    return (
      <div>
        <AvailabilityWindowsEditor windows={windows} onChange={setWindows} />
        <output data-testid="serialized-windows">{JSON.stringify(windows)}</output>
      </div>
    );
  }

  it('retains focus across multi-character edits, auto-advances HH->MM, and updates span pills', async () => {
    const user = userEvent.setup();
    render(<ControlledAvailability initial={['08:00-23:30']} />);

    expect(screen.getByText('15h 30m')).toBeInTheDocument();

    const startHh = screen.getByLabelText('Window 1 start hour') as HTMLInputElement;
    const startMm = screen.getByLabelText('Window 1 start minute') as HTMLInputElement;

    // Typing 2 digits in HH commits and auto-advances focus to MM without unmounting
    await user.click(startHh);
    await user.keyboard('1430');

    expect(startMm).toHaveFocus();
    expect(screen.getByTestId('serialized-windows')).toHaveTextContent('["14:30-23:30"]');
    expect(screen.getByText('9h')).toBeInTheDocument();

    // Shift+ArrowUp steps MM by 15m and retains focus
    await user.keyboard('{Shift>}{ArrowUp}{/Shift}');
    expect(startMm).toHaveFocus();
    expect(screen.getByTestId('serialized-windows')).toHaveTextContent('["14:45-23:30"]');

    // ArrowLeft moves back to HH, ArrowUp increments hour
    await user.keyboard('{ArrowLeft}');
    expect(startHh).toHaveFocus();
    await user.keyboard('{ArrowUp}');
    expect(startHh).toHaveFocus();
    expect(screen.getByTestId('serialized-windows')).toHaveTextContent('["15:45-23:30"]');

    // ':' moves from HH to MM
    await user.keyboard(':');
    expect(startMm).toHaveFocus();
  });

  it('supports 2-column clock popover, overnight span pills, adding and removing windows', async () => {
    const user = userEvent.setup();
    render(<ControlledAvailability initial={['22:00-02:00']} />);

    expect(screen.getByText('overnight · 4h')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Remove window/i })).not.toBeInTheDocument();

    // Open clock popover on end time and pick 03:15
    await user.click(screen.getByLabelText('Window 1 end picker'));
    expect(screen.getByRole('dialog', { name: 'Window 1 end time options' })).toBeInTheDocument();
    await user.click(screen.getByLabelText('Window 1 end hour 03'));
    await user.click(screen.getByLabelText('Window 1 end minute 15'));
    expect(screen.getByTestId('serialized-windows')).toHaveTextContent('["22:00-03:15"]');
    expect(screen.getByText('overnight · 5h 15m')).toBeInTheDocument();

    await user.keyboard('{Escape}');
    expect(
      screen.queryByRole('dialog', { name: 'Window 1 end time options' }),
    ).not.toBeInTheDocument();

    // Add window reveals remove buttons
    await user.click(screen.getByRole('button', { name: 'Add window' }));
    expect(screen.getByLabelText('Remove window 22:00-03:15')).toBeInTheDocument();
  });
});

describe('AvailabilityTimeline midnight wrap-around & interactions', () => {
  it('wraps pointer drag deltas modulo 1440 without clamping and prevents collapse to start===end', () => {
    // Dragging right edge past 24:00 into overnight wrap: 22:00-23:45 + 60m -> 22:00-00:45
    expect(
      applyWindowDrag({ startMin: 22 * 60, endMin: 23 * 60 + 45 }, 'resize-end', 60),
    ).toEqual({ startMin: 22 * 60, endMin: 45 });

    // Dragging left edge past 00:00 into overnight wrap: 01:00-04:00 - 120m -> 23:00-04:00
    expect(
      applyWindowDrag({ startMin: 60, endMin: 4 * 60 }, 'resize-start', -120),
    ).toEqual({ startMin: 23 * 60, endMin: 4 * 60 });

    // Sliding a bar across midnight wraps both ends modulo 1440
    expect(
      applyWindowDrag({ startMin: 22 * 60, endMin: 60 }, 'move', 180),
    ).toEqual({ startMin: 60, endMin: 4 * 60 });

    // Guard prevents collapsing to start === end (keeps minimum 15-minute span)
    expect(
      applyWindowDrag(
        { startMin: 9 * 60, endMin: 9 * 60 + 30 },
        'resize-end',
        -30,
        { startMin: 9 * 60, endMin: 9 * 60 + 30 },
      ),
    ).toEqual({ startMin: 9 * 60, endMin: 9 * 60 + 15 });

    // Painting left across midnight produces overnight wrap
    expect(computePaintRange(30, -90)).toEqual({ startMin: 23 * 60, endMin: 30 });

    // Overnight range splits into two linked segments
    expect(splitRangeToSegments({ startMin: 22 * 60, endMin: 2 * 60 })).toEqual([
      { startMin: 22 * 60, endMin: 1440, isStartEdge: true, isEndEdge: false },
      { startMin: 0, endMin: 2 * 60, isStartEdge: false, isEndEdge: true },
    ]);
  });

  it('supports click-to-add, drag-to-paint with tooltip, slide, and disabled safety', () => {
    const origPointerEvent = globalThis.PointerEvent;
    if (!origPointerEvent) {
      // jsdom lacks PointerEvent; back it with MouseEvent so clientX/button propagate accurately
      (globalThis as unknown as { PointerEvent: typeof MouseEvent }).PointerEvent = MouseEvent;
    }
    try {
      const onChange = vi.fn();
      const { rerender } = render(
        <AvailabilityTimeline windows={['22:00-02:00']} onChange={onChange} />,
      );

      // Overnight window renders two linked bar segments
      expect(screen.getByTestId('timeline-bar-0-0')).toBeInTheDocument();
      expect(screen.getByTestId('timeline-bar-0-1')).toBeInTheDocument();

      const track = screen.getByTestId('availability-timeline-track');
      vi.spyOn(track, 'getBoundingClientRect').mockReturnValue({
        left: 0,
        top: 0,
        right: 1440,
        bottom: 36,
        width: 1440,
        height: 36,
        x: 0,
        y: 0,
        toJSON: () => ({}),
      });

      // Click empty track at 10:00 (x=600) creates a 2-hour default window 10:00-12:00
      fireEvent.pointerDown(track, { button: 0, clientX: 600 });
      fireEvent.pointerUp(window, { clientX: 600 });
      expect(onChange).toHaveBeenLastCalledWith(['22:00-02:00', '10:00-12:00']);

      // Drag on empty track from 06:00 (360) to 09:00 (540) shows floating tooltip and paints range
      fireEvent.pointerDown(track, { button: 0, clientX: 360 });
      fireEvent.pointerMove(window, { clientX: 540 });
      expect(screen.getByRole('status')).toHaveTextContent('06:00–09:00');
      fireEvent.pointerUp(window, { clientX: 540 });
      expect(onChange).toHaveBeenLastCalledWith(['22:00-02:00', '06:00-09:00']);

      // Slide existing overnight window 22:00-02:00 forward by 180m -> 01:00-05:00
      fireEvent.pointerDown(screen.getByTestId('timeline-bar-0-0'), { button: 0, clientX: 1350 });
      fireEvent.pointerMove(window, { clientX: 1530 });
      expect(screen.getByRole('status')).toHaveTextContent('01:00–05:00');
      fireEvent.pointerUp(window, { clientX: 1530 });
      expect(onChange).toHaveBeenLastCalledWith(['01:00-05:00']);

      // Disabled timeline ignores pointer interactions
      onChange.mockClear();
      rerender(<AvailabilityTimeline windows={['22:00-02:00']} onChange={onChange} disabled />);
      fireEvent.pointerDown(track, { button: 0, clientX: 600 });
      fireEvent.pointerUp(window, { clientX: 600 });
      expect(onChange).not.toHaveBeenCalled();

      // Standalone timeline without onChange renders safely
      rerender(<AvailabilityTimeline windows={['09:00-17:00']} />);
      expect(screen.getByTestId('timeline-bar-0-0')).toBeInTheDocument();
    } finally {
      if (!origPointerEvent) {
        delete (globalThis as unknown as { PointerEvent?: typeof MouseEvent }).PointerEvent;
      }
    }
  });
});

describe('DurationInput', () => {
  function ControlledDuration({ initial }: { initial: string }) {
    const [val, setVal] = useState(initial);
    return (
      <div>
        <DurationInput ariaLabel="focus.half_life" value={val} onChange={setVal} />
        <output data-testid="duration-out">{val}</output>
      </div>
    );
  }

  it('auto-selects cleanest unit and supports pill switching and paste parsing', async () => {
    const user = userEvent.setup();
    const { rerender } = render(<ControlledDuration initial="1200ms" />);
    const input = screen.getByLabelText('focus.half_life') as HTMLInputElement;

    expect(input.value).toBe('1200');
    expect(screen.getByRole('button', { name: 'ms' })).toHaveAttribute('aria-pressed', 'true');

    await user.click(screen.getByRole('button', { name: 's' }));
    expect(screen.getByTestId('duration-out')).toHaveTextContent('1200s');

    // Paste "20m" updates both value and unit
    fireEvent.paste(input, {
      clipboardData: { getData: () => '20m' },
    });
    expect(input.value).toBe('20');
    expect(screen.getByRole('button', { name: 'm' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByTestId('duration-out')).toHaveTextContent('20m');

    // Verify canonical auto-selection for 150s and 2h
    rerender(<DurationInput ariaLabel="focus.half_life" value="150s" onChange={() => {}} />);
    expect((screen.getByLabelText('focus.half_life') as HTMLInputElement).value).toBe('150');
    expect(screen.getByRole('button', { name: 's' })).toHaveAttribute('aria-pressed', 'true');

    rerender(<DurationInput ariaLabel="focus.half_life" value="2h" onChange={() => {}} />);
    expect((screen.getByLabelText('focus.half_life') as HTMLInputElement).value).toBe('2');
    expect(screen.getByRole('button', { name: 'h' })).toHaveAttribute('aria-pressed', 'true');
  });

  it('handles h/m/s keyboard hotkeys including m->s 350ms chord for ms', () => {
    let nowMs = 1_000;
    const nowSpy = vi.spyOn(Date, 'now').mockImplementation(() => nowMs);

    try {
      render(<ControlledDuration initial="150s" />);
      const input = screen.getByLabelText('focus.half_life');

      fireEvent.keyDown(input, { key: 'h' });
      expect(screen.getByTestId('duration-out')).toHaveTextContent('150h');

      // Press 'm' at t=1000, then 's' at t=1200 (<= 350ms) -> switches to ms
      nowMs = 1_000;
      fireEvent.keyDown(input, { key: 'm' });
      expect(screen.getByTestId('duration-out')).toHaveTextContent('150m');

      nowMs = 1_200;
      fireEvent.keyDown(input, { key: 's' });
      expect(screen.getByTestId('duration-out')).toHaveTextContent('150ms');

      // Press 'm' at t=2000, then 's' at t=2500 (> 350ms) -> switches to s
      nowMs = 2_000;
      fireEvent.keyDown(input, { key: 'm' });
      expect(screen.getByTestId('duration-out')).toHaveTextContent('150m');

      nowMs = 2_500;
      fireEvent.keyDown(input, { key: 's' });
      expect(screen.getByTestId('duration-out')).toHaveTextContent('150s');
    } finally {
      nowSpy.mockRestore();
    }
  });
});

describe('ContactDetailPage Prompt Inspector', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  const sampleContactDetail = {
    contact: {
      chat_id: 1001,
      configured: true,
      tags: ['friend'],
      policy_profile: 'friend',
      policy_mode: 'autonomous',
      effective_mode: 'autonomous',
      temporary_autonomy_active: false,
      autonomy_paused: false,
      display_name: 'Alice',
      username: 'alice_tg',
      availability_windows: ['10:00-23:30'],
      allow_emergency_quiet_hours_bypass: true,
    },
    provenance: {
      chat_id: 1001,
      tags: ['friend'],
      primary_profile: 'friend',
      applied_modifiers: [],
      fields: [
        {
          field_path: 'mode',
          effective_value: 'autonomous',
          baseline_value: 'autonomous',
          source_tier: 'profile',
          overridden: false,
          quarantined: false,
        },
      ],
    },
    effective_honcho_peer_id: 'tg_1001',
    default_honcho_peer_id: 'tg_1001',
  };

  it('switches to Prompt Inspector tab, handles empty state, and masks Block 3 behind click-to-reveal', async () => {
    const user = userEvent.setup();
    let promptAvailable = false;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/contacts/1001') {
        return jsonResponse(sampleContactDetail);
      }
      if (url === '/admin/api/contacts/1001/prompt') {
        if (!promptAvailable) {
          return jsonResponse({ chat_id: 1001, available: false });
        }
        return jsonResponse({
          chat_id: 1001,
          available: true,
          snapshot: {
            chat_id: 1001,
            assembled_at: '2026-12-05T20:00:00Z',
            session_key: 'sess-1001',
            policy_profile: 'friend',
            mode: 'autonomous',
            model: 'moonshotai/kimi-k3.1-pro',
            cache_ttl: '5m',
            reasoning_effort: 'low',
            tool_names: ['read_chat', 'send_message'],
            tool_rounds: 2,
            terminal_action: 'send_message',
            usage: {
              input_tokens: 300,
              output_tokens: 45,
              cache_creation_input_tokens: 200,
              cache_read_input_tokens: 1500,
              reasoning_tokens: 12,
              cost_usd: 0.0025,
            },
            block1: { text: 'Block 1 global runtime rules', estimated_tokens: 120, cached: true },
            block2: { text: 'Block 2 frozen style profile', estimated_tokens: 240, cached: true },
            block3: {
              message_count: 2,
              estimated_tokens: 310,
              cached: true,
              has_binary_media_placeholders: true,
              messages: [
                {
                  role: 'user',
                  parts: [
                    { type: 'text', text: 'SECRET_PEER_CHAT_LINE' },
                    { type: 'image', mime_type: 'image/jpeg', approx_bytes: 2048 },
                  ],
                },
                {
                  role: 'assistant',
                  reasoning_content: 'Thinking about dinner.',
                  parts: [
                    {
                      type: 'tool_use',
                      tool_use_id: 'call_1',
                      tool_name: 'send_message',
                      arguments_json: '{"text":"sure!"}',
                    },
                  ],
                },
              ],
            },
            block4: { text: '<turn_state>unread=1</turn_state>', estimated_tokens: 45, cached: false },
            total_estimated_tokens: 715,
          },
        });
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    renderApp(['/contacts/1001']);

    // Default tab is Policy & Identity
    expect(await screen.findByText('Identity, Tags & Mode Override')).toBeInTheDocument();
    const promptTab = screen.getByRole('tab', { name: 'Prompt Inspector' });
    expect(promptTab).toHaveAttribute('aria-selected', 'false');

    // Switch to Prompt Inspector -> empty state when no turn has run yet
    await user.click(promptTab);
    expect(await screen.findByText('No prompt snapshot captured yet')).toBeInTheDocument();

    // Turn completes -> Refresh loads all 4 blocks with Block 3 masked inline
    promptAvailable = true;
    await user.click(screen.getByRole('button', { name: 'Refresh' }));

    expect(await screen.findByText('Block 1 global runtime rules')).toBeInTheDocument();
    expect(screen.getByText('Block 2 frozen style profile')).toBeInTheDocument();
    expect(screen.getByText('<turn_state>unread=1</turn_state>')).toBeInTheDocument();
    expect(screen.getByText('Recent chat excerpt — click to reveal')).toBeInTheDocument();
    expect(screen.queryByText('SECRET_PEER_CHAT_LINE')).not.toBeInTheDocument();

    // Clicking the inline placeholder reveals Block 3 chat messages, media placeholder, and reasoning
    await user.click(screen.getByRole('button', { name: /Recent chat excerpt — click to reveal/i }));
    expect(screen.getByText('SECRET_PEER_CHAT_LINE')).toBeInTheDocument();
    expect(screen.getByText(/image\/jpeg · 2\.0 KiB/i)).toBeInTheDocument();
    expect(screen.getByText('Thinking about dinner.')).toBeInTheDocument();

    // Clicking Hide re-masks Block 3 cleanly
    await user.click(screen.getByRole('button', { name: 'Hide' }));
    expect(screen.queryByText('SECRET_PEER_CHAT_LINE')).not.toBeInTheDocument();
    expect(screen.getByText('Recent chat excerpt — click to reveal')).toBeInTheDocument();
  });

  it('highlights cross-block origin spans and header pills on hover, click-to-pin, Escape, and Always show toggle', async () => {
    const user = userEvent.setup();

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/auth/session') {
        return jsonResponse({ authenticated: true, auth_method: 'cookie' });
      }
      if (url === '/admin/api/status') {
        return jsonResponse(MOCK_STATUS);
      }
      if (url === '/admin/api/policies') {
        return jsonResponse(MOCK_POLICIES);
      }
      if (url === '/admin/api/contacts/1001') {
        return jsonResponse(sampleContactDetail);
      }
      if (url === '/admin/api/contacts/1001/prompt') {
        return jsonResponse({
          chat_id: 1001,
          available: true,
          snapshot: {
            chat_id: 1001,
            assembled_at: '2026-12-05T20:00:00Z',
            session_key: 'sess-1001',
            policy_profile: 'friend',
            mode: 'autonomous',
            model: 'moonshotai/kimi-k3.1-pro',
            cache_ttl: '5m',
            reasoning_effort: 'medium',
            tool_names: ['read_chat', 'send_message', 'send_sticker', 'send_reaction'],
            tool_rounds: 1,
            terminal_action: 'write_batch',
            executed_actions: ['send_reaction', 'send_message', 'send_sticker'],
            usage: {
              input_tokens: 100,
              output_tokens: 20,
              cache_creation_input_tokens: 0,
              cache_read_input_tokens: 900,
              reasoning_tokens: 0,
              cost_usd: 0.0012,
            },
            sources: [
              {
                source_id: 'system:dm-runtime-rules',
                label: 'runtime · dm-runtime-rules.md',
                tier: 'system',
                storage: 'classpath',
              },
              {
                source_id: 'policy:profile:friend:yaml',
                label: 'profile: friend · YAML',
                tier: 'profile',
                storage: 'yaml',
              },
              {
                source_id: 'policy:chat:1001:db:mcp',
                label: 'chat: 1001 · DB (mcp)',
                tier: 'chat',
                storage: 'db',
                updated_by: 'mcp',
              },
            ],
            field_origins: {
              model: 'policy:profile:friend:yaml',
              mode: 'policy:profile:friend:yaml',
              reasoning_effort: 'policy:profile:friend:yaml',
              cache_ttl: 'policy:profile:friend:yaml',
              toolpack: 'policy:profile:friend:yaml',
            },
            block1: {
              text: 'Runtime rules line',
              estimated_tokens: 50,
              cached: true,
              spans: [{ text: 'Runtime rules line', source_id: 'system:dm-runtime-rules' }],
            },
            block2: {
              text: '## Policy Instructions\n- Keep replies casual.\n- Prefer ramen on Friday.',
              estimated_tokens: 80,
              cached: true,
              spans: [
                { text: '## Policy Instructions', source_id: null },
                { text: '- Keep replies casual.', source_id: 'policy:profile:friend:yaml' },
                { text: '- Prefer ramen on Friday.', source_id: 'policy:chat:1001:db:mcp' },
              ],
            },
            block3: {
              message_count: 1,
              estimated_tokens: 20,
              cached: true,
              has_binary_media_placeholders: false,
              messages: [{ role: 'user', parts: [{ type: 'text', text: 'hi' }] }],
            },
            block4: { text: '<turn_state>unread=1</turn_state>', estimated_tokens: 15, cached: false },
            total_estimated_tokens: 165,
          },
        });
      }
      return jsonResponse({ error: `Unhandled ${url}` }, 404);
    });

    const { container } = renderApp(['/contacts/1001']);
    expect(await screen.findByText('Identity, Tags & Mode Override')).toBeInTheDocument();
    await user.click(screen.getByRole('tab', { name: 'Prompt Inspector' }));

    expect(await screen.findByText('- Keep replies casual.')).toBeInTheDocument();
    const promptReactionBadge = screen.getAllByText('send_reaction')[0];
    const promptMessageBadge = screen.getAllByText('send_message')[0];
    const promptStickerBadge = screen.getAllByText('send_sticker')[0];
    expect(promptReactionBadge.className).toContain('bg-[var(--ok-bg)]');
    expect(promptMessageBadge.className).toContain('bg-[var(--ok-bg)]');
    expect(promptStickerBadge.className).toContain('bg-[var(--ok-bg)]');
    expect(promptReactionBadge.parentElement?.textContent).toContain(
      'send_reactionsend_messagesend_sticker',
    );

    // Default display mode is Hover origins (data-origin-show-all="false")
    const rootWrapper = container.querySelector('[data-origin-show-all]');
    expect(rootWrapper).toHaveAttribute('data-origin-show-all', 'false');

    // Hovering the `model` header pill activates all matching `policy:profile:friend:yaml` pills AND Block 2 span
    const friendElements = Array.from(
      container.querySelectorAll('[data-origin-source="policy:profile:friend:yaml"]'),
    );
    const chatElement = container.querySelector('[data-origin-source="policy:chat:1001:db:mcp"]');
    expect(friendElements.length).toBeGreaterThanOrEqual(6); // 5 header pills + 1 Block 2 span
    expect(chatElement).not.toBeNull();

    await user.hover(friendElements[0]);
    for (const el of friendElements) {
      expect(el).toHaveAttribute('data-active', 'true');
    }
    expect(chatElement).toHaveAttribute('data-active', 'false');

    // Clicking pins the source; unhovering keeps it active; Escape clears the pin
    await user.click(friendElements[0]);
    await user.unhover(friendElements[0]);
    expect(friendElements[0]).toHaveAttribute('data-pinned', 'true');
    expect(friendElements[0]).toHaveAttribute('data-active', 'true');

    await user.keyboard('{Escape}');
    expect(friendElements[0]).toHaveAttribute('data-pinned', 'false');
    expect(friendElements[0]).toHaveAttribute('data-active', 'false');

    // Switching to Always show sets data-origin-show-all="true"
    await user.click(screen.getByRole('tab', { name: 'Always show' }));
    expect(rootWrapper).toHaveAttribute('data-origin-show-all', 'true');
  });
});

describe('policySections', () => {
  it('groups the 7 promoted behavioral focus.* fields under pickup across profile, modifier, and chat scopes', () => {
    const promotedFocusFields = [
      'focus.half_life',
      'focus.peer_message_boost',
      'focus.pickup_exponent',
      'focus.warm_min_delay',
      'focus.warm_max_delay',
      'focus.high_focus_mean_hold',
      'focus.low_focus_mean_hold',
    ];
    for (const scope of ['primary_profile', 'modifier', 'chat'] as const) {
      const sections = buildSectionsForScope(scope, ['mode', 'typing_patience', 'pickup_curve.min_delay', ...promotedFocusFields]);
      expect(sections.find((s) => s.id === 'other')).toBeUndefined();
      const pickup = sections.find((s) => s.id === 'pickup');
      expect(pickup).toBeDefined();
      for (const path of promotedFocusFields) {
        expect(pickup!.match(path)).toBe(true);
      }
    }
  });

  it('groups takeover_cooldown.* fields in Availability/Pickup sections across defaults, profile, modifier, and chat scopes', () => {
    const takeoverFields = [
      'takeover_cooldown.outgoing_message',
      'takeover_cooldown.read_receipt',
      'takeover_cooldown.draft',
    ];

    const defaultsSections = buildSectionsForScope('defaults', [
      'allow_untagged_active_mode',
      ...takeoverFields,
    ]);
    expect(defaultsSections.find((s) => s.id === 'other')).toBeUndefined();
    const availability = defaultsSections.find((s) => s.id === 'availability');
    expect(availability).toBeDefined();
    for (const path of takeoverFields) {
      expect(availability!.match(path)).toBe(true);
    }

    for (const scope of ['primary_profile', 'modifier', 'chat'] as const) {
      const sections = buildSectionsForScope(scope, ['mode', ...takeoverFields]);
      expect(sections.find((s) => s.id === 'other')).toBeUndefined();
      const pickup = sections.find((s) => s.id === 'pickup');
      expect(pickup).toBeDefined();
      for (const path of takeoverFields) {
        expect(pickup!.match(path)).toBe(true);
      }
    }
  });

  it('renders, edits, and resets takeover_cooldown.* duration fields in PolicyScopeEditor', async () => {
    const user = userEvent.setup();
    const onSaved = vi.fn(async () => {});
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url === '/admin/api/policies/modifier/instant_pickup' && method === 'PATCH') {
        return jsonResponse({ scope_type: 'modifier', scope_key: 'instant_pickup', fields: [] });
      }
      return jsonResponse({}, 404);
    });

    render(
      <MemoryRouter>
        <PolicyScopeEditor
          scopeType="modifier"
          scopeKey="instant_pickup"
          title="Modifier: instant_pickup"
          fields={[
            {
              field_path: 'takeover_cooldown.outgoing_message',
              effective_value: '0s',
              baseline_value: '15m',
              source_tier: 'sqlite_override',
              overridden: true,
              updated_by: 'admin',
              quarantined: false,
            },
            {
              field_path: 'takeover_cooldown.read_receipt',
              effective_value: '2m',
              baseline_value: '2m',
              source_tier: 'default',
              overridden: false,
              quarantined: false,
            },
            {
              field_path: 'takeover_cooldown.draft',
              effective_value: '3m',
              baseline_value: '3m',
              source_tier: 'default',
              overridden: false,
              quarantined: false,
            },
          ]}
          schema={[
            {
              field_path: 'takeover_cooldown.outgoing_message',
              type: 'duration',
              mcp_writable: false,
              description: 'Behavioral blackout cooldown applied after a manual owner outgoing message.',
            },
            {
              field_path: 'takeover_cooldown.read_receipt',
              type: 'duration',
              mcp_writable: false,
              description: 'Behavioral blackout cooldown applied after the owner reads the chat.',
            },
            {
              field_path: 'takeover_cooldown.draft',
              type: 'duration',
              mcp_writable: false,
              description: 'Behavioral blackout cooldown applied after the owner starts typing a draft.',
            },
          ]}
          toolpacks={{}}
          onSaved={onSaved}
        />
      </MemoryRouter>,
    );

    await user.click(screen.getByRole('tab', { name: /Pickup & Windows/i }));
    expect(screen.getByText('takeover_cooldown.outgoing_message')).toBeInTheDocument();
    expect(screen.getByText('takeover_cooldown.read_receipt')).toBeInTheDocument();
    expect(screen.getByText('takeover_cooldown.draft')).toBeInTheDocument();

    const draftInput = screen.getByLabelText('takeover_cooldown.draft') as HTMLInputElement;
    expect(draftInput.value).toBe('3');

    await user.clear(draftInput);
    await user.type(draftInput, '5');
    await user.click(screen.getByRole('button', { name: 'Reset' }));
    await user.click(screen.getByRole('button', { name: 'Save Changes' }));

    await waitFor(() => {
      expect(onSaved).toHaveBeenCalledTimes(1);
    });
    const patchCall = fetchMock.mock.calls.find(
      ([u, i]) =>
        String(u) === '/admin/api/policies/modifier/instant_pickup' &&
        (i?.method ?? 'GET').toUpperCase() === 'PATCH',
    );
    expect(patchCall).toBeTruthy();
    expect(JSON.parse(String(patchCall?.[1]?.body))).toEqual({
      fields: { 'takeover_cooldown.draft': '5m' },
      clear_fields: ['takeover_cooldown.outgoing_message'],
    });
  });

  it('groups cold_start_multiturn_owner_turns under Global Defaults models section only', () => {
    const defaultsSections = buildSectionsForScope('defaults', ['cold_start_multiturn_owner_turns']);
    expect(defaultsSections.find((s) => s.id === 'models')?.match('cold_start_multiturn_owner_turns')).toBe(true);
    expect(defaultsSections.some((s) => s.id === 'other')).toBe(false);

    for (const scope of ['primary_profile', 'modifier', 'chat'] as const) {
      const tierSections = buildSectionsForScope(scope, ['cold_start_multiturn_owner_turns']);
      expect(tierSections.find((s) => s.id === 'budgets')?.match('cold_start_multiturn_owner_turns')).toBe(false);
    }
  });
});
