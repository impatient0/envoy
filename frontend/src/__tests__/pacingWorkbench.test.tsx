import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import type {
  FieldProvenance,
  PacingAutoFitResponse,
  PacingSimulateResponse,
  PoliciesOverviewResponse,
} from '../api/types';
import {
  eagernessToOverrides,
  engagementToOverrides,
  formatDurationSec,
  parseDurationToSec,
} from '../features/pacing/pacingMacros';
import { PacingWorkbench } from '../features/pacing/PacingWorkbench';
import { DefaultsPage, ProfilesPage } from '../features/policies/TierPages';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

const SAMPLE_SIM_RESPONSE: PacingSimulateResponse = {
  scope_type: 'primary_profile',
  scope_key: 'friend',
  lookback_days: 90,
  seed: 42,
  pool_seeds: 5,
  sufficiency: {
    level: 'insufficient',
    auto_fit_recommended: false,
    warning_message: 'Insufficient data — auto-fit not recommended (1 chats, 12 clean reply pairs)',
    chats: 1,
    clean_reply_pairs: 12,
  },
  sample_summary: {
    sampled_chats: 1,
    chats_with_clean_history: 1,
    chats_with_clean_pairs: 1,
    raw_messages: 60,
    retained_messages: 42,
    clean_human_sessions: 4,
    excluded_daemon_sessions: 2,
    excluded_span_ms: 7200000,
    clean_reply_pairs: 12,
    used_untagged_fallback: false,
    fallback_message: null,
    truncated: false,
    fetched_at: '2026-12-06T12:00:00Z',
  },
  current_macros: {
    engagement: 50,
    eagerness: 50,
    custom_raw_mix: false,
    cold_min_delay_sec: 30,
    cold_max_delay_sec: 1200,
  },
  human_quantiles: { count: 12, p10: 14, p25: 32, p50: 95, p75: 280, p90: 620 },
  simulated_quantiles: { count: 60, p10: 18, p25: 45, p50: 140, p75: 410, p90: 900 },
  ks_distance: 0.215,
  log10_wasserstein1: 0.184,
  loss: 0.243,
  simulated_turns: 60,
  online_duty_cycle: 0.042,
  regime_breakdown: { in_chat: 12, warm: 20, cold: 24, quiet_clamped: 4 },
  ecdf: {
    human: [
      { t_sec: 10, cdf: 0.1 },
      { t_sec: 95, cdf: 0.5 },
      { t_sec: 620, cdf: 0.9 },
    ],
    simulated: [
      { t_sec: 15, cdf: 0.1 },
      { t_sec: 140, cdf: 0.5 },
      { t_sec: 900, cdf: 0.9 },
    ],
  },
  trace: null,
};

const SAMPLE_TRACE_RESPONSE: PacingSimulateResponse = {
  ...SAMPLE_SIM_RESPONSE,
  trace: {
    db_path: 'mcp/ro',
    policies_path: 'live',
    timezone: '+03:00',
    seed: 42,
    llm_latency_sec: 3.0,
    focus_half_life_sec: 150,
    default_patience: 0.65,
    observation_start_ms: 1795974000000,
    observation_end_ms: 1795975200000,
    contacts: [
      {
        chat_id: 1001,
        display_name: 'Alex',
        profile: 'friend',
        tags: ['friend'],
        early_read_before_llm: 'always_after_media_gate',
        availability_windows: ['10:00-23:30'],
        peer_messages: [{ msg_id: 1, ts_ms: 1795974000000, char_len: 20 }],
        human_replies: [
          { peer_ts_ms: 1795974000000, reply_ts_ms: 1795974045000, delay_sec: 45, origin: 'human' },
        ],
      },
    ],
    scenarios: [
      {
        label: 'baseline',
        simulated_turns: 1,
        online_duty_cycle: 0.05,
        chats: [
          {
            chat_id: 1001,
            profile: 'friend',
            turns: [
              {
                turn_index: 0,
                burst_msg_count: 1,
                unread_chars: 20,
                outgoing_bubble_count: 1,
                first_arrival_ms: 1795974000000,
                last_arrival_ms: 1795974000000,
                burst_settled_ms: 1795974002000,
                wake_planned_ms: 1795974040000,
                turn_start_ms: 1795974040000,
                pickup_delay_sec: 38,
                quiet_hours_clamped: false,
                daemon_in_chat_at_settle: false,
                daemon_in_chat_at_turn_start: false,
                early_read: true,
                read_at_ms: 1795974040000,
                llm_done_at_ms: 1795974043000,
                typing_start_at_ms: 1795974043000,
                first_reply_at_ms: 1795974046000,
                send_complete_at_ms: 1795974046000,
                focus_before_settle: 0,
                focus_at_settle: 0.1,
                focus_at_turn_start: 0.08,
                focus_after_send: 0.36,
                dwell_level: 'normal',
                dwell_boost: 0.3,
                patience_level: 'normal',
                patience_value: 0.65,
                hold_in_chat_sec: 28,
                viewport_open_until_ms: 1795974074000,
                offline_delay_sec: 12,
                online_start_ms: 1795974040000,
                online_end_ms: 1795974086000,
                time_to_read_sec: 40,
                time_to_first_reply_sec: 46,
                regime: 'cold',
              },
            ],
            focus_knots: [
              { ts_ms: 1795974002000, focus_before: 0, focus_after: 0.1, event: 'peer_message' },
              { ts_ms: 1795974046000, focus_before: 0.08, focus_after: 0.36, event: 'outbound_send' },
            ],
            in_chat_intervals: [{ start_ms: 1795974046000, end_ms: 1795974074000 }],
            online_intervals: [{ start_ms: 1795974040000, end_ms: 1795974086000 }],
          },
        ],
      },
    ],
  },
};

const SAMPLE_AUTOFIT_RESPONSE: PacingAutoFitResponse = {
  scope_type: 'primary_profile',
  scope_key: 'friend',
  lookback_days: 90,
  seed: 42,
  pool_seeds: 8,
  fit_focus: true,
  sufficiency: SAMPLE_SIM_RESPONSE.sufficiency,
  sample_summary: SAMPLE_SIM_RESPONSE.sample_summary,
  current_macros: SAMPLE_SIM_RESPONSE.current_macros,
  proposed_overrides: {
    'pickup_curve.min_delay': '20s',
    'pickup_curve.max_delay': '12m',
  },
  proposed_macros: {
    engagement: 54,
    eagerness: 52,
    custom_raw_mix: false,
    cold_min_delay_sec: 20,
    cold_max_delay_sec: 720,
  },
  baseline_loss: 0.243,
  fitted_loss: 0.095,
  evaluations: 34,
  duration_ms: 210,
  converged: true,
  before_metrics: {
    simulated_turns: 60,
    simulated_quantiles: SAMPLE_SIM_RESPONSE.simulated_quantiles,
    ks_distance: 0.215,
    log10_wasserstein1: 0.184,
    loss: 0.243,
    online_duty_cycle: 0.042,
    regime_breakdown: SAMPLE_SIM_RESPONSE.regime_breakdown,
  },
  after_metrics: {
    simulated_turns: 60,
    simulated_quantiles: { count: 60, p10: 15, p25: 34, p50: 98, p75: 290, p90: 640 },
    ks_distance: 0.072,
    log10_wasserstein1: 0.065,
    loss: 0.095,
    online_duty_cycle: 0.048,
    regime_breakdown: { in_chat: 14, warm: 22, cold: 20, quiet_clamped: 4 },
  },
  ecdf_before: SAMPLE_SIM_RESPONSE.ecdf,
  ecdf_after: [
    { t_sec: 12, cdf: 0.1 },
    { t_sec: 98, cdf: 0.5 },
    { t_sec: 640, cdf: 0.9 },
  ],
};

const FRIEND_FIELDS: FieldProvenance[] = [
  {
    field_path: 'pickup_curve.min_delay',
    effective_value: '30s',
    baseline_value: '30s',
    source_tier: 'profile',
    overridden: false,
    quarantined: false,
  },
  {
    field_path: 'pickup_curve.max_delay',
    effective_value: '20m',
    baseline_value: '20m',
    source_tier: 'profile',
    overridden: false,
    quarantined: false,
  },
  {
    field_path: 'early_read_before_llm',
    effective_value: 'always_after_media_gate',
    baseline_value: 'always_after_media_gate',
    source_tier: 'profile',
    overridden: false,
    quarantined: false,
  },
  {
    field_path: 'typing_patience',
    effective_value: 0.65,
    baseline_value: 0.65,
    source_tier: 'default',
    overridden: false,
    quarantined: false,
  },
];

describe('pacingMacros', () => {
  it('reproduces exact stock defaults at 50% macro anchors', () => {
    const eng = engagementToOverrides(50, 240);
    expect(eng['focus.half_life']).toBe('150s');
    expect(eng['focus.high_focus_mean_hold']).toBe('75s');
    expect(eng['focus.low_focus_mean_hold']).toBe('8s');
    expect(eng['focus.peer_message_boost']).toBe(0.1);

    const eag = eagernessToOverrides(50);
    expect(eag['focus.pickup_exponent']).toBe(1);
    expect(eag['focus.warm_min_delay']).toBe('1s');
    expect(eag['focus.warm_max_delay']).toBe('4s');
  });

  it('clamps high_focus_mean_hold to maxHoldSec and parses/formats durations', () => {
    const eng = engagementToOverrides(100, 60);
    expect(eng['focus.high_focus_mean_hold']).toBe('60s');
    expect(parseDurationToSec('20m', 0)).toBe(1200);
    expect(formatDurationSec(1200)).toBe('20m');
  });
});

describe('PacingWorkbench', () => {
  it('renders ECDF, warning-only sufficiency banner, Auto-Fit diff modal, Save, and Timeline', async () => {
    const onSaved = vi.fn().mockResolvedValue(undefined);
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url === '/admin/api/pacing/simulate') {
        const body = JSON.parse(String(init?.body ?? '{}'));
        return new Response(
          JSON.stringify(body.include_trace ? SAMPLE_TRACE_RESPONSE : SAMPLE_SIM_RESPONSE),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (url === '/admin/api/pacing/autofit') {
        return new Response(JSON.stringify(SAMPLE_AUTOFIT_RESPONSE), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (url === '/admin/api/policies/primary_profile/friend' && init?.method === 'PATCH') {
        return new Response(
          JSON.stringify({ scope_type: 'primary_profile', scope_key: 'friend', fields: FRIEND_FIELDS }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ error: 'unexpected' }), { status: 404 });
    });
    vi.stubGlobal('fetch', fetchMock);

    render(
      <PacingWorkbench
        scopeType="primary_profile"
        scopeKey="friend"
        title="Pacing Workbench: friend"
        fields={FRIEND_FIELDS}
        onSaved={onSaved}
      />,
    );

    // Initial simulate completes, renders ECDF SVG, telemetry, and warning-only sufficiency banner
    await waitFor(() => {
      expect(screen.getByText(/Insufficient data — auto-fit not recommended/i)).toBeInTheDocument();
    });
    expect(screen.getByText(/2 daemon sessions excluded/i)).toBeInTheDocument();
    expect(screen.getByRole('img', { name: /empirical cumulative distribution/i })).toBeInTheDocument();

    // Auto-Fit remains clickable even under 'insufficient' warning (warning-only guardrail)
    const autoFitBtn = screen.getByRole('button', { name: /Auto-Fit Preview/i });
    expect(autoFitBtn).not.toBeDisabled();
    fireEvent.click(autoFitBtn);

    await waitFor(() => {
      expect(screen.getByText(/Auto-Fit preview ready/i)).toBeInTheDocument();
    });

    // Save Overrides opens confirmation diff modal and commits via PATCH
    const saveBtn = screen.getByRole('button', { name: /Save Overrides/i });
    expect(saveBtn).not.toBeDisabled();
    fireEvent.click(saveBtn);

    expect(screen.getByText(/Save pacing overrides to primary_profile:friend/i)).toBeInTheDocument();
    expect(screen.getByText('pickup_curve.min_delay')).toBeInTheDocument();
    expect(screen.getByText('pickup_curve.max_delay')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /Confirm & Save/i }));
    await waitFor(() => {
      expect(onSaved).toHaveBeenCalledTimes(1);
    });

    // Load single-seed timeline inspector
    fireEvent.click(screen.getByRole('button', { name: /Load Timeline/i }));
    await waitFor(() => {
      expect(screen.getByRole('img', { name: /3-track pacing timeline/i })).toBeInTheDocument();
    });
  });

  it('mounts consistent UnderlineTabs across DefaultsPage and ProfilesPage', async () => {
    const fetchMock = vi.fn(async () =>
      new Response(JSON.stringify(SAMPLE_SIM_RESPONSE), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const policies: PoliciesOverviewResponse = {
      quarantine_warnings: [],
      defaults: { scope_type: 'defaults', scope_key: 'global', fields: [] },
      primary_profiles: {
        friend: { scope_type: 'primary_profile', scope_key: 'friend', fields: FRIEND_FIELDS },
      },
      modifiers: {},
      chat_overrides: {},
      toolpacks: {},
      schema: { defaults: [], primary_profile: [], modifier: [], chat: [] },
    };

    const { rerender } = render(
      <MemoryRouter>
        <DefaultsPage policies={policies} onRefresh={async () => {}} />
      </MemoryRouter>,
    );
    expect(screen.getByRole('tab', { name: 'Policy' })).toHaveAttribute('aria-selected', 'true');
    const defaultsPacingTab = screen.getByRole('tab', { name: 'Pacing Workbench' });
    fireEvent.click(defaultsPacingTab);
    expect(defaultsPacingTab).toHaveAttribute('aria-selected', 'true');
    await waitFor(() => {
      expect(screen.getByText('Global Pacing Workbench')).toBeInTheDocument();
    });

    rerender(
      <MemoryRouter>
        <ProfilesPage policies={policies} onRefresh={async () => {}} />
      </MemoryRouter>,
    );
    const profilePacingTab = screen.getByRole('tab', { name: 'Pacing Workbench' });
    fireEvent.click(profilePacingTab);
    await waitFor(() => {
      expect(screen.getByText('Pacing Workbench: friend')).toBeInTheDocument();
    });
  });
});
