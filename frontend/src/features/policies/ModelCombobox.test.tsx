import { useState } from 'react';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { adminApi } from '../../api/client';
import type { ModelCatalogResponse } from '../../api/types';
import { getModelFieldConfig, ModelCombobox } from './ModelCombobox';

vi.mock('../../api/client', async () => {
  const actual = await vi.importActual<typeof import('../../api/client')>('../../api/client');
  return {
    ...actual,
    adminApi: {
      ...actual.adminApi,
      getModels: vi.fn(),
      refreshModels: vi.fn(),
    },
  };
});

const mockedGetModels = vi.mocked(adminApi.getModels);
const mockedRefreshModels = vi.mocked(adminApi.refreshModels);

const SAMPLE_CATALOG: ModelCatalogResponse = {
  default_provider: 'openrouter',
  refreshing: false,
  providers: [
    {
      provider: 'openrouter',
      preset: 'openrouter',
      configured: true,
      status: 'ok',
      model_count: 2,
      fetched_at: '2026-12-14T00:00:00Z',
      error: null,
    },
    {
      provider: 'google',
      preset: 'google',
      configured: true,
      status: 'error',
      model_count: 0,
      fetched_at: null,
      error: 'HTTP 403',
    },
  ],
  models: [
    {
      policy_value: 'moonshotai/kimi-k3.1-pro',
      provider: 'openrouter',
      model_id: 'moonshotai/kimi-k3.1-pro',
      display_name: 'Kimi K3.1 Pro',
      is_route_alias: true,
      context_length: 262144,
      input_modalities: ['text', 'image'],
      output_modalities: ['text'],
      prompt_price_per_million: 0.6,
      completion_price_per_million: 2.5,
      capability_match: 'supported',
    },
    {
      policy_value: 'google:gemini-3-flash-preview',
      provider: 'google',
      model_id: 'gemini-3-flash-preview',
      display_name: 'Gemini 3 Flash Preview',
      is_route_alias: false,
      context_length: 1048576,
      input_modalities: ['text', 'image', 'audio'],
      output_modalities: ['text'],
      prompt_price_per_million: 0.15,
      completion_price_per_million: 0.6,
      capability_match: 'supported',
    },
  ],
};

describe('ModelCombobox', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockedGetModels.mockResolvedValue(SAMPLE_CATALOG);
    mockedRefreshModels.mockResolvedValue({ providers: SAMPLE_CATALOG.providers });
  });

  it('defines expected sentinels and default capabilities for all 5 model fields', () => {
    expect(getModelFieldConfig('model').sentinels.map((s) => s.value)).toEqual(['none']);
    expect(getModelFieldConfig('model').defaultCapability).toBeUndefined();

    expect(getModelFieldConfig('stt_model').sentinels).toEqual([]);
    expect(getModelFieldConfig('stt_model').defaultCapability).toBe('audio');

    expect(getModelFieldConfig('vision_summary_model').sentinels.map((s) => s.value)).toEqual(['same']);
    expect(getModelFieldConfig('vision_summary_model').defaultCapability).toBe('vision');

    expect(getModelFieldConfig('semantic_classifier.model').sentinels.map((s) => s.value)).toEqual(['']);
    expect(getModelFieldConfig('style_curator.model').sentinels.map((s) => s.value)).toEqual(['', 'same']);
  });

  it('queries with soft capability filter, supports Show all toggle, metadata badges, and Refresh', async () => {
    const onChange = vi.fn();
    const user = userEvent.setup();

    render(
      <ModelCombobox
        fieldPath="vision_summary_model"
        value="same"
        onChange={onChange}
      />,
    );

    const input = screen.getByRole('combobox', { name: 'vision_summary_model' });
    await user.click(input);

    await waitFor(() => {
      expect(mockedGetModels).toHaveBeenCalledWith({
        q: '',
        capability: 'vision',
        limit: 50,
      });
    });

    // Renders sentinel, route badge, provider badges, capability badges, context, price, and error indicator.
    expect(screen.getByText('same')).toBeInTheDocument();
    expect(screen.getByText('moonshotai/kimi-k3.1-pro')).toBeInTheDocument();
    expect(screen.getByText('route')).toBeInTheDocument();
    expect(screen.getByText('1M ctx')).toBeInTheDocument();
    expect(screen.getByText('$0.15 / $0.60')).toBeInTheDocument();
    expect(screen.getByText('1 provider error')).toBeInTheDocument();

    // Toggle "Show all" clears capability filter.
    await user.click(screen.getByRole('button', { name: /Vision-capable · Show all/i }));
    await waitFor(() => {
      expect(mockedGetModels).toHaveBeenCalledWith({
        q: '',
        capability: undefined,
        limit: 50,
      });
    });

    // Click Refresh calls POST /admin/api/models/refresh.
    await user.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => {
      expect(mockedRefreshModels).toHaveBeenCalledTimes(1);
    });
  });

  it('supports keyboard selection and unrestricted free-text input', async () => {
    const onChange = vi.fn();
    const user = userEvent.setup();

    function ControlledWrapper() {
      const [val, setVal] = useState('');
      return (
        <ModelCombobox
          fieldPath="model"
          value={val}
          onChange={(next) => {
            setVal(next);
            onChange(next);
          }}
        />
      );
    }

    render(<ControlledWrapper />);

    const input = screen.getByRole('combobox', { name: 'model' });
    await user.type(input, 'custom/my-model');
    expect(onChange).toHaveBeenLastCalledWith('custom/my-model');

    await waitFor(() => {
      expect(screen.getByText('moonshotai/kimi-k3.1-pro')).toBeInTheDocument();
    });

    // ArrowDown twice: index 0 = sentinel 'none', index 1 = 'moonshotai/kimi-k3.1-pro'.
    await user.keyboard('{ArrowDown}{ArrowDown}{Enter}');
    expect(onChange).toHaveBeenLastCalledWith('moonshotai/kimi-k3.1-pro');
  });

  it('hides match count on empty search and displays result count when searching', async () => {
    const user = userEvent.setup();

    function ControlledWrapper() {
      const [val, setVal] = useState('');
      return <ModelCombobox fieldPath="model" value={val} onChange={setVal} />;
    }

    render(<ControlledWrapper />);
    const input = screen.getByRole('combobox', { name: 'model' });
    await user.click(input);

    await waitFor(() => {
      expect(screen.getByText('2 providers · type to filter')).toBeInTheDocument();
    });
    expect(screen.queryByText(/matches/i)).not.toBeInTheDocument();

    await user.type(input, 'gemini');
    await waitFor(() => {
      expect(screen.getByText('2 results')).toBeInTheDocument();
    });
  });

  it('polls until background lazy refresh finishes and clears the refreshing state', async () => {
    mockedGetModels
      .mockResolvedValueOnce({
        ...SAMPLE_CATALOG,
        refreshing: true,
        models: [SAMPLE_CATALOG.models[0]],
      })
      .mockResolvedValueOnce({
        ...SAMPLE_CATALOG,
        refreshing: false,
      });

    const user = userEvent.setup();
    render(<ModelCombobox fieldPath="model" value="" onChange={vi.fn()} />);

    await user.click(screen.getByRole('combobox', { name: 'model' }));

    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Refreshing…' })).toBeDisabled();
    });

    await waitFor(
      () => {
        expect(screen.getByRole('button', { name: 'Refresh' })).not.toBeDisabled();
        expect(screen.getByText('google:gemini-3-flash-preview')).toBeInTheDocument();
      },
      { timeout: 3000 },
    );
  });
});
