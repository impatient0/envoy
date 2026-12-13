import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../../api/client';
import type { OwnerProfileMutationResponse, OwnerProfileResponse } from '../../api/types';
import { estimateOwnerProfileTokens, OwnerProfilePage } from './OwnerProfilePage';

vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    adminApi: {
      ...actual.adminApi,
      getOwnerProfile: vi.fn(),
      updateOwnerProfile: vi.fn(),
      resetOwnerProfile: vi.fn(),
    },
  };
});

const mockedGet = vi.mocked(adminApi.getOwnerProfile);
const mockedUpdate = vi.mocked(adminApi.updateOwnerProfile);
const mockedReset = vi.mocked(adminApi.resetOwnerProfile);

const BASE_PROFILE: OwnerProfileResponse = {
  effective_content: '## Public Identity\n- Name: Alex',
  baseline_content: '## Public Identity\n- Name: Alex',
  baseline_exists: true,
  overridden: false,
  source: 'file',
  updated_at: null,
  updated_by: null,
  estimated_tokens: 12,
  active_cache_sessions: 3,
};

describe('OwnerProfilePage', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('loads file baseline provenance and saves override with evict_active_sessions=false by default', async () => {
    mockedGet.mockResolvedValue(BASE_PROFILE);
    const savedResponse: OwnerProfileMutationResponse = {
      ...BASE_PROFILE,
      effective_content: '## Public Identity\n- Name: Alex\n- Timezone: UTC+3',
      overridden: true,
      source: 'sqlite',
      updated_at: '2026-12-14T00:00:00Z',
      updated_by: 'admin',
      estimated_tokens: 18,
      evicted_sessions: 0,
    };
    mockedUpdate.mockResolvedValue(savedResponse);

    const onRefresh = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    render(<OwnerProfilePage onRefresh={onRefresh} />);

    await waitFor(() => {
      expect(screen.getByText('file · config/owner-profile.md')).toBeInTheDocument();
    });
    expect(screen.getByText('3 active sessions')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Reset to Baseline/i })).not.toBeInTheDocument();

    const editor = screen.getByLabelText('Owner profile markdown content');
    await user.type(editor, '\n- Timezone: UTC+3');

    const evictCheckbox = screen.getByRole('checkbox', {
      name: /Also evict 3 active cache sessions now/i,
    });
    expect(evictCheckbox).not.toBeChecked();

    await user.click(screen.getByRole('button', { name: 'Save Override' }));

    await waitFor(() => {
      expect(mockedUpdate).toHaveBeenCalledWith(
        '## Public Identity\n- Name: Alex\n- Timezone: UTC+3',
        false,
      );
    });
    expect(screen.getByText(/Will take effect on each chat’s next cold wake/i)).toBeInTheDocument();
    expect(screen.getByText('SQLite override · admin')).toBeInTheDocument();
    expect(onRefresh).toHaveBeenCalledTimes(1);
  });

  it('supports opt-in cache eviction on save and reset-to-baseline confirmation', async () => {
    mockedGet.mockResolvedValue({
      ...BASE_PROFILE,
      effective_content: '## Override Content',
      overridden: true,
      source: 'sqlite',
      updated_at: '2026-12-14T00:00:00Z',
      updated_by: 'admin',
      estimated_tokens: 8,
      active_cache_sessions: 2,
    });
    mockedUpdate.mockResolvedValue({
      ...BASE_PROFILE,
      effective_content: '## Urgent Rule',
      overridden: true,
      source: 'sqlite',
      updated_at: '2026-12-14T00:05:00Z',
      updated_by: 'admin',
      estimated_tokens: 6,
      active_cache_sessions: 0,
      evicted_sessions: 2,
    });
    mockedReset.mockResolvedValue({
      ...BASE_PROFILE,
      active_cache_sessions: 0,
      evicted_sessions: 0,
    });

    const onRefresh = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    render(<OwnerProfilePage onRefresh={onRefresh} />);

    await waitFor(() => {
      expect(screen.getByText('SQLite override · admin')).toBeInTheDocument();
    });

    const editor = screen.getByLabelText('Owner profile markdown content');
    await user.clear(editor);
    await user.type(editor, '## Urgent Rule');

    const saveEvict = screen.getByRole('checkbox', {
      name: /Also evict 2 active cache sessions now/i,
    });
    await user.click(saveEvict);
    expect(saveEvict).toBeChecked();

    await user.click(screen.getByRole('button', { name: 'Save Override' }));

    await waitFor(() => {
      expect(mockedUpdate).toHaveBeenCalledWith('## Urgent Rule', true);
    });
    expect(screen.getByText(/Evicted 2 active cache sessions immediately/i)).toBeInTheDocument();

    // Open reset dialog and confirm without eviction.
    await user.click(screen.getByRole('button', { name: /Reset to Baseline/i }));
    const confirmButtons = screen.getAllByRole('button', { name: 'Reset to Baseline' });
    await user.click(confirmButtons[confirmButtons.length - 1]);

    await waitFor(() => {
      expect(mockedReset).toHaveBeenCalledWith(false);
    });
    expect(screen.getByText('file · config/owner-profile.md')).toBeInTheDocument();
  });

  it('estimates tokens across ASCII and Cyrillic text', () => {
    expect(estimateOwnerProfileTokens('')).toBe(0);
    expect(estimateOwnerProfileTokens('Hello world')).toBeGreaterThan(0);
    expect(estimateOwnerProfileTokens('Привет мир')).toBeGreaterThan(
      estimateOwnerProfileTokens('Hello'),
    );
  });
});
