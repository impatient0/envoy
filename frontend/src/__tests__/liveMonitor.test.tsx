import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import type {
  AdminStatusResponse,
  ContactLiveSnapshot,
  ContactMessagesPage,
  GlobalLiveSummaryResponse,
  PoliciesOverviewResponse,
} from '../api/types';
import { ContactsPage } from '../features/contacts/ContactsPage';
import { ContactDetailPage } from '../features/contacts/ContactDetailPage';
import { LiveMonitorTab } from '../features/contacts/LiveMonitorTab';
import { formatShortTimestamp } from '../api/policySections';
import { formatLiveState } from '../features/live/liveFormatters';
import { OverviewPage } from '../features/overview/OverviewPage';

const originalEventSource = globalThis.EventSource;

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  if (originalEventSource === undefined) {
    delete (globalThis as { EventSource?: unknown }).EventSource;
  } else {
    globalThis.EventSource = originalEventSource;
  }
  Object.defineProperty(document, 'hidden', { configurable: true, value: false });
});

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

const SAMPLE_LIVE: ContactLiveSnapshot = {
  chat_id: 100042,
  timestamp: '2026-12-07T00:00:00Z',
  configured: true,
  tags: ['friend'],
  policy_profile: 'friend',
  policy_mode: 'shadow_draft',
  effective_mode: 'shadow_draft',
  temporary_autonomy_active: false,
  autonomy_paused: false,
  typing_patience_baseline: 0.65,
  state: 'waiting_wake',
  active_turn: false,
  pending_coordinator_count: 0,
  focus: {
    focus: 0.72,
    min_pickup_sec: 12,
    max_pickup_sec: 85,
    expected_hold_sec: 44,
  },
  pending_wakes: [
    {
      id: 7,
      chat_id: 100042,
      reason: 'incoming_burst',
      urgency: 'normal',
      wake_at: '2026-12-07T09:00:00Z',
      raw_wake_at: '2026-12-07T00:08:00Z',
      quiet_hours_clamped: true,
      created_at: '2026-12-07T00:00:00Z',
    },
  ],
  warm_session: {
    session_key: 'sess-1',
    last_active_at: '2026-12-06T23:55:00Z',
    expires_at: '2026-12-07T00:55:00Z',
    turn_count: 4,
    wake_baseline_tokens: 12000,
    estimated_tokens: 18500,
    last_reconciled_msg_id: 501,
    expired: false,
  },
  pending_drafts: [
    {
      draft_id: 'draft-abc-123',
      chat_id: 100042,
      bubbles: ['Sounds good!', 'See you at 7'],
      notes: 'Drafted while in shadow_draft mode',
      trigger_msg_id: 501,
      created_at: '2026-12-06T23:58:00Z',
    },
  ],
  active_directives: [
    {
      directive_id: 'dir-1',
      mission_id: 'mission-1',
      instruction: 'Confirm dinner time for Friday.',
      one_shot: true,
      wrap_up_only: false,
      temporary_autonomy: false,
      created_at: '2026-12-06T20:00:00Z',
    },
  ],
  recent_decisions: [
    {
      id: 11,
      terminal_action: 'shadow_draft',
      input_tokens: 4000,
      output_tokens: 300,
      cache_creation_input_tokens: 0,
      cache_read_input_tokens: 16000,
      reasoning_tokens: 120,
      tool_rounds: 1,
      latency_ms: 1420,
      focus_after: 0.72,
      hold_in_chat_sec: 42,
      pacing_dwell: 'normal',
      pacing_patience: 0.7,
      created_at: '2026-12-06T23:58:00Z',
    },
  ],
  prompt_snapshot_available: true,
  last_noop_reason: 'Peer just sent an acknowledgement',
  last_noop_at: '2026-12-06T23:40:00Z',
  connector: {
    reachable: true,
    display_name: 'Alex K',
    username: 'alex_k',
    is_typing: false,
    unread_count: 1,
    daemon_in_chat: true,
    human_active_in_chat_recently: false,
  },
};

const SAMPLE_MESSAGES: ContactMessagesPage = {
  chat_id: 100042,
  display_name: 'Alex K',
  username: 'alex_k',
  unread_count: 1,
  daemon_in_chat: true,
  human_active_in_chat_recently: false,
  has_more: true,
  next_before_msg_id: 500,
  next_after_msg_id: 501,
  messages: [
    {
      msg_id: 500,
      is_outgoing: false,
      origin: 'peer',
      text: 'Are we still on for Friday?',
      timestamp: 1796590000,
      media_enrichment: {
        media_type: 'voice',
        transcript: 'Hey, are we still on for Friday?',
        tone_note: 'casual',
      },
    },
    {
      msg_id: 501,
      is_outgoing: true,
      origin: 'daemon',
      text: 'Yep, totally!',
      timestamp: 1796590060,
    },
  ],
};

const SAMPLE_SUMMARY: GlobalLiveSummaryResponse = {
  timestamp: '2026-12-07T00:00:00Z',
  active_chats: [
    {
      chat_id: 100042,
      tags: ['friend'],
      policy_profile: 'friend',
      policy_mode: 'shadow_draft',
      effective_mode: 'shadow_draft',
      temporary_autonomy_active: false,
      autonomy_paused: false,
      state: 'active_turn',
      active_turn: true,
      pending_coordinator_count: 0,
      active_phase: { phase: 'CALLING_LLM', round: 2 },
      next_wake_quiet_hours_clamped: false,
      pending_wake_count: 1,
      pending_draft_count: 1,
      active_directive_count: 1,
      warm_session: true,
      focus: 0.72,
    },
  ],
  pending_wakes: SAMPLE_LIVE.pending_wakes,
  pending_drafts: SAMPLE_LIVE.pending_drafts,
};

describe('LiveMonitorTab', () => {
  it('renders telemetry, default-blurred stealth stream, draft review, and controls', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = init?.method ?? 'GET';
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse(SAMPLE_LIVE);
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      if (url.endsWith('/admin/api/contacts/100042/wake') && method === 'POST') {
        return jsonResponse({
          chat_id: 100042,
          dispatched: true,
          source: 'pending_wake',
          wake_id: 7,
          steering_hint_applied: true,
        });
      }
      if (url.endsWith('/admin/api/contacts/100042/session') && method === 'DELETE') {
        return jsonResponse({ chat_id: 100042, evicted: true });
      }
      if (url.endsWith('/admin/api/contacts/100042/cancel-turn') && method === 'POST') {
        return jsonResponse({
          chat_id: 100042,
          cancelled_burst: false,
          cancelled_wakes: 1,
          cancelled_in_flight_turn: false,
          cancelled_outbound_job: true,
        });
      }
      if (url.endsWith('/admin/api/drafts/draft-abc-123') && method === 'DELETE') {
        return jsonResponse({ draft_id: 'draft-abc-123', chat_id: 100042, status: 'discarded' });
      }
      return jsonResponse({ error: 'Not found' }, 404);
    });

    const onJumpToPrompt = vi.fn();
    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={onJumpToPrompt}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    // Waits for live snapshot & messages
    expect(await screen.findByText('Stealth Chat Stream')).toBeTruthy();
    expect(screen.getByText('0.72')).toBeTruthy();
    expect(screen.getByText('base 0.65')).toBeTruthy();
    expect(screen.getByText('Pending Shadow Draft')).toBeTruthy();
    expect(screen.getByText('Confirm dinner time for Friday.')).toBeTruthy();

    // Default blurred -> click Reveal switches to Mask
    const revealBtn = screen.getByRole('button', { name: 'Reveal' });
    fireEvent.click(revealBtn);
    expect(screen.getByRole('button', { name: 'Mask' })).toBeTruthy();

    // Prompt Inspector jump button works
    fireEvent.click(screen.getByRole('button', { name: /View in Prompt Inspector/i }));
    expect(onJumpToPrompt).toHaveBeenCalledTimes(1);

    // Force Wake sends steering hint
    const hintInput = screen.getByLabelText('Optional Block 4 steering hint');
    fireEvent.change(hintInput, { target: { value: 'Mention 7pm' } });
    fireEvent.click(screen.getByRole('button', { name: /Force Wake/i }));
    await waitFor(() => {
      expect(screen.getByText(/Force Wake dispatched/i)).toBeTruthy();
    });
    const wakeCall = fetchMock.mock.calls.find(([u]) => String(u).endsWith('/wake'));
    expect(wakeCall).toBeTruthy();
    expect(JSON.parse(String(wakeCall?.[1]?.body))).toEqual({ steering_hint: 'Mention 7pm' });

    // Evict Session calls DELETE .../session
    fireEvent.click(screen.getByRole('button', { name: /Evict Session/i }));
    await waitFor(() => {
      expect(screen.getByText(/Warm prompt-cache session evicted/i)).toBeTruthy();
    });

    // Cancel Turn opens confirmation modal with outbound-job toggle
    fireEvent.click(screen.getByRole('button', { name: /Cancel Turn/i }));
    expect(await screen.findByText('Cancel active turn & pending work?')).toBeTruthy();
    const confirmCancelBtns = screen.getAllByRole('button', { name: /Cancel Turn/i });
    fireEvent.click(confirmCancelBtns[confirmCancelBtns.length - 1]!);
    await waitFor(() => {
      expect(screen.getByText(/Cancelled 1 wake\(s\), outbound job\./i)).toBeTruthy();
    });

    // Discard draft calls DELETE /admin/api/drafts/draft-abc-123
    fireEvent.click(screen.getByRole('button', { name: /^Discard$/i }));
    await waitFor(() => {
      expect(screen.getByText(/Shadow draft discarded/i)).toBeTruthy();
    });
  });

  it('surfaces 409 precondition conflict code and connector-unreachable banner gracefully', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          connector: { reachable: false, error: 'Connection refused', is_typing: false, unread_count: 0, daemon_in_chat: false, human_active_in_chat_recently: false },
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse({ error: 'tg-cadence offline' }, 502);
      }
      if (url.endsWith('/admin/api/contacts/100042/wake')) {
        return jsonResponse(
          { error: 'Turn already running', code: 'turn_already_running' },
          409,
        );
      }
      return jsonResponse({}, 200);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText(/Connector unreachable/i)).toBeTruthy();
    expect(screen.queryByText('tg-cadence offline')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /Force Wake/i }));
    expect(await screen.findByText('turn_already_running')).toBeTruthy();
  });

  it('renders amber last_interruption banner and interleaves recent_events into Recent Turn Events capped at 15', async () => {
    const decisions = Array.from({ length: 10 }, (_, idx) => ({
      id: 100 + idx,
      terminal_action: `decision_action_${idx}`,
      input_tokens: 1000,
      output_tokens: 100,
      cache_creation_input_tokens: 0,
      cache_read_input_tokens: 500,
      reasoning_tokens: 0,
      tool_rounds: 1,
      latency_ms: 200,
      created_at: `2026-12-07T00:${String(10 - idx).padStart(2, '0')}:00Z`,
    }));

    const events = [
      {
        kind: 'interruption' as const,
        code: 'peer_preempted',
        message: 'Preempted by newer peer message',
        at: '2026-12-07T00:15:00Z',
      },
      {
        kind: 'error' as const,
        code: 'turn_error',
        message: 'IllegalStateException: upstream 502',
        at: '2026-12-07T00:08:30Z',
      },
      ...Array.from({ length: 8 }, (_, idx) => ({
        kind: 'interruption' as const,
        code: `extra_code_${idx}`,
        message: `Extra interruption ${idx}`,
        at: `2026-12-07T00:00:${String(50 - idx).padStart(2, '0')}Z`,
      })),
    ];

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          last_error: 'IllegalStateException: upstream 502',
          last_error_at: '2026-12-07T00:08:30Z',
          last_interruption: 'Preempted by newer peer message',
          last_interruption_at: '2026-12-07T00:15:00Z',
          recent_decisions: decisions,
          recent_events: events,
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    const { container } = render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText('Recent Turn Events')).toBeTruthy();
    expect(screen.getByText(/Last turn error/i)).toBeTruthy();
    expect(screen.getByText(/Last turn interruption/i)).toBeTruthy();

    // Amber interruption banner uses warn tokens, distinct from danger error banner.
    const alerts = screen.getAllByRole('alert');
    expect(alerts.some((el) => el.className.includes('var(--warn-bg)') && el.textContent?.includes('Last turn interruption'))).toBe(true);
    expect(alerts.some((el) => el.className.includes('var(--danger-bg)') && el.textContent?.includes('Last turn error'))).toBe(true);

    // Timeline interleaves newest-first (20 total -> capped at 15 visible entries).
    const timelineList = container.querySelector('.divide-y');
    expect(timelineList).toBeTruthy();
    expect(timelineList!.children.length).toBe(15);
    expect(timelineList!.children[0]!.textContent).toContain('peer_preempted');
    expect(timelineList!.children[1]!.textContent).toContain('decision_action_0');
    expect(timelineList!.children[3]!.textContent).toContain('turn_error');
    // Oldest entries beyond 15 are excluded.
    expect(screen.queryByText('Extra interruption 7')).toBeNull();
  });

  it('connects via EventSource, applies live_snapshot + messages_hint, handles typing/motor telemetry, and falls back to polling on error', async () => {
    class MockEventSource {
      static instances: MockEventSource[] = [];
      readonly url: string;
      onopen: ((ev: Event) => void) | null = null;
      onerror: ((ev: Event) => void) | null = null;
      closed = false;
      private listeners = new Map<string, Set<(ev: Event) => void>>();

      constructor(url: string) {
        this.url = url;
        MockEventSource.instances.push(this);
      }

      addEventListener(type: string, listener: EventListener) {
        let set = this.listeners.get(type);
        if (!set) {
          set = new Set();
          this.listeners.set(type, set);
        }
        set.add(listener as (ev: Event) => void);
      }

      removeEventListener(type: string, listener: EventListener) {
        this.listeners.get(type)?.delete(listener as (ev: Event) => void);
      }

      emit(type: string, data: unknown) {
        const evt = new MessageEvent(type, { data: JSON.stringify(data) });
        this.listeners.get(type)?.forEach((fn) => fn(evt));
      }

      close() {
        this.closed = true;
      }
    }

    (globalThis as { EventSource?: unknown }).EventSource = MockEventSource as unknown as typeof EventSource;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse(SAMPLE_LIVE);
      }
      if (url.includes('after_msg_id=501')) {
        return jsonResponse({
          ...SAMPLE_MESSAGES,
          next_after_msg_id: 502,
          messages: [
            {
              msg_id: 502,
              is_outgoing: false,
              origin: 'peer',
              text: 'Just sent via SSE hint!',
              timestamp: 1796590120,
            },
          ],
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText('Stealth Chat Stream')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Live' })).toBeTruthy();
    expect(MockEventSource.instances).toHaveLength(1);
    const es = MockEventSource.instances[0]!;
    expect(es.url).toBe('/admin/api/contacts/100042/live/stream');

    // Push live_snapshot with peer typing, daemon typing, motor_phase, and viewport_hold_remaining_sec
    act(() => {
      es.emit('live_snapshot', {
        ...SAMPLE_LIVE,
        state: 'sending_outbound',
        peer_typing: true,
        peer_typing_expires_at: '2026-12-07T00:00:06Z',
        connector: {
          ...SAMPLE_LIVE.connector,
          is_typing: true,
          daemon_in_chat: true,
          daemon_typing: true,
          motor_phase: 'typing',
          viewport_hold_remaining_sec: 42,
        },
      });
    });

    expect(screen.getAllByText('Peer is typing…').length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText('Daemon typing…')).toBeTruthy();
    expect(screen.getByText('Motor: Typing')).toBeTruthy();
    expect(screen.getByText('In viewport · 42s')).toBeTruthy();

    // Push messages_hint -> triggers immediate incremental fetch after_msg_id=501
    act(() => {
      es.emit('messages_hint', { latest_msg_id: 502 });
    });

    expect(await screen.findByText('Just sent via SSE hint!')).toBeTruthy();
    expect(
      fetchMock.mock.calls.some(([u]) => String(u).includes('/admin/api/contacts/100042/messages?limit=30&after_msg_id=501')),
    ).toBe(true);

    // Pause SSE when document becomes hidden, reconnect when visible again
    act(() => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: true });
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect(es.closed).toBe(true);

    act(() => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: false });
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect(MockEventSource.instances).toHaveLength(2);
    const es2 = MockEventSource.instances[1]!;

    // EventSource error -> closes SSE and switches to Polling fallback
    act(() => {
      es2.onerror?.(new Event('error'));
    });
    expect(es2.closed).toBe(true);
    expect(await screen.findByText('Polling fallback')).toBeTruthy();
  });

  it('acquires composing hold on focus, supports quote-reply, and sends origin=human via Enter', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;

    const holdCalls: Array<{ active: boolean }> = [];
    const sendCalls: Array<Record<string, unknown>> = [];
    let messagesAfterSend = false;

    const pausedLive: ContactLiveSnapshot = {
      ...SAMPLE_LIVE,
      autonomy_paused: true,
      state: 'paused',
    };

    const onContactChanged = vi.fn();

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse(
          messagesAfterSend ? { ...pausedLive, autonomy_paused: false, state: 'idle' } : pausedLive,
        );
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        const sentMsg = {
          msg_id: 502,
          is_outgoing: true,
          origin: 'human',
          text: 'Jumping in briefly!',
          reply_to_msg_id: 501,
          timestamp: 1796580500,
        };
        if (messagesAfterSend && url.includes('after_msg_id=501')) {
          return jsonResponse({
            ...SAMPLE_MESSAGES,
            messages: [sentMsg],
            next_after_msg_id: 502,
          });
        }
        return jsonResponse(
          messagesAfterSend
            ? {
                ...SAMPLE_MESSAGES,
                messages: [...SAMPLE_MESSAGES.messages, sentMsg],
                next_after_msg_id: 502,
              }
            : SAMPLE_MESSAGES,
        );
      }
      if (url.endsWith('/admin/api/contacts/100042/compose-hold')) {
        const body = JSON.parse(String(init?.body ?? '{}')) as { active: boolean };
        holdCalls.push(body);
        return jsonResponse({
          chat_id: 100042,
          active: body.active,
          expires_at: body.active ? new Date(Date.now() + 30_000).toISOString() : null,
          ttl_sec: 30,
          cancelled_in_flight_turn: false,
        });
      }
      if (url.endsWith('/admin/api/contacts/100042/send-human')) {
        const body = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>;
        sendCalls.push(body);
        messagesAfterSend = true;
        return jsonResponse({
          chat_id: 100042,
          msg_id: 502,
          timestamp: 1796580500,
          origin: 'human',
          cancelled_jobs: 0,
          cancelled_burst: true,
          cancelled_wakes: 1,
          auto_unpaused: true,
        });
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onContactChanged={onContactChanged}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    const textarea = (await screen.findByLabelText('Manual owner message')) as HTMLTextAreaElement;
    expect(screen.getByText(/Sending will auto-unpause this contact/i)).toBeTruthy();

    // Click Reply on message #501 -> sets quote preview and focuses composer -> acquires composing hold.
    const replyBtn = screen.getByRole('button', { name: 'Reply to message #501' });
    fireEvent.click(replyBtn);

    expect(await screen.findByText(/Replying to #501/i)).toBeTruthy();
    await waitFor(() => {
      expect(holdCalls.some((c) => c.active === true)).toBe(true);
    });
    expect(await screen.findByText(/Composing hold active/i)).toBeTruthy();

    // Type message and press Enter to send.
    fireEvent.change(textarea, { target: { value: 'Jumping in briefly!' } });
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false });

    await waitFor(() => {
      expect(sendCalls).toHaveLength(1);
    });
    expect(sendCalls[0]).toEqual({
      text: 'Jumping in briefly!',
      reply_to_msg_id: 501,
      mark_read: true,
    });
    expect(await screen.findByText(/Sent manual reply #502/i)).toBeTruthy();
    expect(await screen.findByText('Jumping in briefly!')).toBeTruthy();
    expect(onContactChanged).toHaveBeenCalled();
  });

  it('renders takeover-blackout banner, clears blackout via DELETE, and keeps Force Wake enabled unless mechanical fuse is hot', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;

    const futureIso = new Date(Date.now() + 9 * 60_000).toISOString();
    let cleared = false;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          takeover_blackout_until: cleared ? null : futureIso,
          takeover_blackout_reason: cleared ? null : 'draft',
          connector: {
            ...SAMPLE_LIVE.connector,
            human_active_in_chat_recently: false,
            human_takeover_until: null,
          },
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      if (url.endsWith('/admin/api/contacts/100042/takeover-blackout') && method === 'DELETE') {
        cleared = true;
        return jsonResponse({ chat_id: 100042, cleared: true, reclamped_wakes: 2 });
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText('Takeover blackout active')).toBeTruthy();
    expect(screen.getByText('Owner typing draft')).toBeTruthy();

    // Force Wake remains enabled during Envoy behavioral blackout (ADR 0011 §3).
    const wakeBtn = screen.getByRole('button', { name: /Force Wake/i }) as HTMLButtonElement;
    expect(wakeBtn.disabled).toBe(false);

    fireEvent.click(screen.getByRole('button', { name: /Clear Blackout/i }));
    await waitFor(() => {
      expect(screen.getByText(/Takeover blackout cleared · reclamped 2 wake\(s\)\./i)).toBeTruthy();
    });

    const deleteCall = fetchMock.mock.calls.find(
      ([u, i]) =>
        String(u).endsWith('/admin/api/contacts/100042/takeover-blackout') &&
        (i?.method ?? 'GET').toUpperCase() === 'DELETE',
    );
    expect(deleteCall).toBeTruthy();
    expect((deleteCall?.[1]?.headers as Record<string, string>)['X-Envoy-Admin-Request']).toBe('1');
    await waitFor(() => {
      expect(screen.queryByText('Takeover blackout active')).toBeNull();
    });
  });

  it('blocks Force Wake when connector ~5s mechanical fuse is hot', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;

    const fuseUntil = Math.floor(Date.now() / 1000) + 5;
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          connector: {
            ...SAMPLE_LIVE.connector,
            human_active_in_chat_recently: true,
            human_takeover_until: fuseUntil,
          },
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText('Owner active recently')).toBeTruthy();
    const wakeBtn = screen.getByRole('button', { name: /Force Wake/i }) as HTMLButtonElement;
    expect(wakeBtn.disabled).toBe(true);
    expect(wakeBtn.title).toBe('Owner active in chat recently');
  });

  it('renders wake clamp-cause badges and structured outbound bubbles with per-bubble quote chips', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;

    const wakeFuture1 = new Date(Date.now() + 20 * 60_000).toISOString();
    const wakeFuture2 = new Date(Date.now() + 10 * 60_000).toISOString();
    const wakeFuture3 = new Date(Date.now() + 45 * 60_000).toISOString();

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          pending_wakes: [
            {
              id: 10,
              chat_id: 100042,
              reason: 'incoming_burst',
              urgency: 'normal',
              wake_at: wakeFuture1,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: true,
              clamp_reason: 'quiet_hours',
            },
            {
              id: 11,
              chat_id: 100042,
              reason: 'incoming_burst',
              urgency: 'normal',
              wake_at: wakeFuture2,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: false,
              clamp_reason: 'takeover_blackout',
            },
            {
              id: 12,
              chat_id: 100042,
              reason: 'incoming_burst',
              urgency: 'normal',
              wake_at: wakeFuture3,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: true,
              clamp_reason: 'both',
            },
          ],
          connector: {
            ...SAMPLE_LIVE.connector,
            active_outbound_job: {
              job_id: 'job-v16-1',
              chat_id: 100042,
              job_type: 'send_message',
              status: 'typing',
              bubbles: [
                { text: 'First quoted reply', reply_to_msg_id: 401 },
                { text: 'Second unquoted follow-up', reply_to_msg_id: null },
              ],
            },
          },
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    expect(await screen.findByText('Quiet hours')).toBeTruthy();
    expect(screen.getByText('Takeover blackout')).toBeTruthy();
    expect(screen.getByText('Quiet hours + takeover')).toBeTruthy();
    expect(screen.getByText('↩ #401')).toBeTruthy();
    expect(screen.getByText('First quoted reply')).toBeTruthy();
    expect(screen.getByText('Second unquoted follow-up')).toBeTruthy();
  });
});

describe('ContactsPage & OverviewPage live integration', () => {
  const MINIMAL_POLICIES: PoliciesOverviewResponse = {
    quarantine_warnings: [],
    defaults: { scope_type: 'defaults', scope_key: 'global', fields: [] },
    primary_profiles: { friend: { scope_type: 'primary_profile', scope_key: 'friend', fields: [] } },
    modifiers: {},
    chat_overrides: {},
    toolpacks: {},
    schema: { defaults: [], primary_profile: [], modifier: [], chat: [] },
  };

  it('renders live badges and Live / Active filter on ContactsPage', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/live/summary')) {
        return jsonResponse(SAMPLE_SUMMARY);
      }
      if (url.includes('/admin/api/contacts')) {
        return jsonResponse({
          contacts: [
            {
              chat_id: 100042,
              configured: true,
              tags: ['friend'],
              policy_profile: 'friend',
              policy_mode: 'shadow_draft',
              effective_mode: 'shadow_draft',
              temporary_autonomy_active: false,
              autonomy_paused: false,
              display_name: 'Alex K',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
            {
              chat_id: 100999,
              configured: true,
              tags: ['colleague'],
              policy_profile: 'colleague',
              policy_mode: 'autonomous',
              effective_mode: 'autonomous',
              temporary_autonomy_active: false,
              autonomy_paused: false,
              display_name: 'Idle Contact',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });

    render(
      <MemoryRouter>
        <ContactsPage policies={MINIMAL_POLICIES} onPoliciesRefresh={async () => {}} />
      </MemoryRouter>,
    );

    expect(await screen.findByText('Thinking · Round 2')).toBeTruthy();
    expect(screen.getByText('1 draft')).toBeTruthy();
    expect(screen.getByText('Focus 0.72')).toBeTruthy();

    fireEvent.click(screen.getByRole('button', { name: /Live \/ Active/i }));
    expect(screen.getByText('Alex K')).toBeTruthy();
    expect(screen.queryByText('Idle Contact')).toBeNull();
  });

  it('renders takeover-blackout live badge on ContactsPage only when blackout is active in the future', async () => {
    const futureIso = new Date(Date.now() + 12 * 60_000).toISOString();
    const pastIso = new Date(Date.now() - 60_000).toISOString();

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/live/summary')) {
        return jsonResponse({
          ...SAMPLE_SUMMARY,
          active_chats: [
            {
              ...SAMPLE_SUMMARY.active_chats[0]!,
              chat_id: 100042,
              takeover_blackout_until: futureIso,
              takeover_blackout_reason: 'outgoing_message',
            },
            {
              ...SAMPLE_SUMMARY.active_chats[0]!,
              chat_id: 100999,
              takeover_blackout_until: pastIso,
              takeover_blackout_reason: 'read_receipt',
            },
          ],
        });
      }
      if (url.includes('/admin/api/contacts')) {
        return jsonResponse({
          contacts: [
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
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
            {
              chat_id: 100999,
              configured: true,
              tags: ['colleague'],
              policy_profile: 'colleague',
              policy_mode: 'autonomous',
              effective_mode: 'autonomous',
              temporary_autonomy_active: false,
              autonomy_paused: false,
              display_name: 'Expired Blackout',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });

    render(
      <MemoryRouter>
        <ContactsPage policies={MINIMAL_POLICIES} onPoliciesRefresh={async () => {}} />
      </MemoryRouter>,
    );

    const blackoutBadges = await screen.findAllByText('Takeover blackout');
    expect(blackoutBadges).toHaveLength(1);
    expect(blackoutBadges[0]!.getAttribute('title')).toContain('outgoing_message');
  });

  it('formats quiet-hours and wake countdown states unambiguously without "due now" noise', () => {
    const now = Date.parse('2026-12-08T22:00:00Z');
    expect(
      formatLiveState('quiet_hours_clamped', null, '2026-12-08T22:05:30Z', now).label,
    ).toBe('Quiet hours · wakes in 5m 30s');
    expect(
      formatLiveState('quiet_hours_clamped', null, '2026-12-08T21:59:00Z', now).label,
    ).toBe('Quiet hours');
    expect(formatLiveState('quiet_hours_clamped', null, null, now).label).toBe('Quiet hours');
    expect(formatLiveState('waiting_wake', null, '2026-12-08T21:59:00Z', now).label).toBe(
      'Wake due',
    );
  });

  it('opens clickable live KPI drill-down on OverviewPage', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/live/summary')) {
        return jsonResponse(SAMPLE_SUMMARY);
      }
      return jsonResponse({}, 404);
    });

    const status: AdminStatusResponse = {
      timestamp: '2026-12-07T00:00:00Z',
      active_cache_sessions: 1,
      active_dialog_actors: 1,
      pending_wakes: 1,
      pending_shadow_drafts: 1,
      active_missions: 0,
      telemetry_24h: {
        turn_count: 3,
        input_tokens: 10000,
        output_tokens: 1200,
        reasoning_tokens: 300,
        cache_creation_input_tokens: 5000,
        cache_read_input_tokens: 25000,
        cache_hit_ratio: 0.625,
        cost_rub: 0,
        cost_usd: 0.12,
      },
      policy_overrides_count: 2,
      quarantined_overrides_count: 0,
      ui_enabled: true,
    };

    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route path="/" element={<OverviewPage status={status} policies={MINIMAL_POLICIES} />} />
          <Route path="/contacts/:chatId" element={<div>Contact Live Route</div>} />
        </Routes>
      </MemoryRouter>,
    );

    const wakesCard = await screen.findByRole('button', { name: /Pending Wakes/i });
    fireEvent.click(wakesCard);
    expect(await screen.findByText('Pending Scheduled Wakes')).toBeTruthy();
    const fallbackBadge = screen.getByText('Quiet hours');
    expect(fallbackBadge.className).toContain('bg-[var(--warn-bg)]');
  });

  it('renders OverviewPage Pending Wakes clamp_reason badges across quiet_hours, takeover_blackout, both, and unclamped states', async () => {
    const futureWake = new Date(Date.now() + 30 * 60_000).toISOString();
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/live/summary')) {
        return jsonResponse({
          ...SAMPLE_SUMMARY,
          pending_wakes: [
            {
              id: 101,
              chat_id: 100042,
              reason: 'incoming_burst',
              urgency: 'normal',
              wake_at: futureWake,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: true,
              clamp_reason: 'quiet_hours',
            },
            {
              id: 102,
              chat_id: 100043,
              reason: 'incoming_burst',
              urgency: 'normal',
              wake_at: futureWake,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: false,
              clamp_reason: 'takeover_blackout',
            },
            {
              id: 103,
              chat_id: 100044,
              reason: 'incoming_burst',
              urgency: 'high',
              wake_at: futureWake,
              raw_wake_at: '2026-12-07T00:05:00Z',
              quiet_hours_clamped: true,
              clamp_reason: 'both',
            },
            {
              id: 104,
              chat_id: 100045,
              reason: 'incoming_burst',
              urgency: 'urgent',
              wake_at: futureWake,
              raw_wake_at: null,
              quiet_hours_clamped: false,
              clamp_reason: null,
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });

    const status: AdminStatusResponse = {
      timestamp: '2026-12-07T00:00:00Z',
      active_cache_sessions: 1,
      active_dialog_actors: 1,
      pending_wakes: 4,
      pending_shadow_drafts: 0,
      active_missions: 0,
      telemetry_24h: {
        turn_count: 3,
        input_tokens: 10000,
        output_tokens: 1200,
        reasoning_tokens: 300,
        cache_creation_input_tokens: 5000,
        cache_read_input_tokens: 25000,
        cache_hit_ratio: 0.625,
        cost_rub: 0,
        cost_usd: 0.12,
      },
      policy_overrides_count: 0,
      quarantined_overrides_count: 0,
      ui_enabled: true,
    };

    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route path="/" element={<OverviewPage status={status} policies={MINIMAL_POLICIES} />} />
          <Route path="/contacts/:chatId" element={<div>Contact Live Route</div>} />
        </Routes>
      </MemoryRouter>,
    );

    const wakesCard = await screen.findByRole('button', { name: /Pending Wakes/i });
    fireEvent.click(wakesCard);
    expect(await screen.findByText('Pending Scheduled Wakes')).toBeTruthy();

    const quietHoursBadge = screen.getByText('Quiet hours');
    expect(quietHoursBadge.className).toContain('bg-[var(--warn-bg)]');

    const takeoverBadge = screen.getByText('Takeover blackout');
    expect(takeoverBadge.className).toContain('bg-[var(--warn-bg)]');

    const bothBadge = screen.getByText('Quiet hours + takeover');
    expect(bothBadge.className).toContain('bg-[var(--warn-bg)]');

    const unclampedBadge = screen.getByText('urgent');
    expect(unclampedBadge.className).toContain('bg-[var(--accent-soft)]');
  });

  it('renders ordered multi-action badges from executed_actions with fixed tone mapping and legacy fallback', async () => {
    const decisions = [
      {
        id: 101,
        terminal_action: 'write_batch',
        executed_actions: ['send_reaction', 'send_message', 'send_sticker'],
        input_tokens: 1500,
        output_tokens: 120,
        cache_creation_input_tokens: 0,
        cache_read_input_tokens: 3500,
        reasoning_tokens: 0,
        tool_rounds: 1,
        latency_ms: 820,
        created_at: '2026-12-07T00:05:00Z',
      },
      {
        id: 102,
        terminal_action: 'save_shadow_draft',
        executed_actions: null,
        input_tokens: 1200,
        output_tokens: 90,
        cache_creation_input_tokens: 0,
        cache_read_input_tokens: 2400,
        reasoning_tokens: 0,
        tool_rounds: 1,
        latency_ms: 710,
        created_at: '2026-12-07T00:04:00Z',
      },
      {
        id: 103,
        terminal_action: 'escalate_to_owner',
        executed_actions: ['send_message', 'escalate_to_owner'],
        input_tokens: 1100,
        output_tokens: 80,
        cache_creation_input_tokens: 0,
        cache_read_input_tokens: 2000,
        reasoning_tokens: 0,
        tool_rounds: 2,
        latency_ms: 950,
        created_at: '2026-12-07T00:03:00Z',
      },
      {
        id: 104,
        terminal_action: 'noop',
        input_tokens: 900,
        output_tokens: 30,
        cache_creation_input_tokens: 0,
        cache_read_input_tokens: 1800,
        reasoning_tokens: 0,
        tool_rounds: 1,
        latency_ms: 410,
        created_at: '2026-12-07T00:02:00Z',
      },
    ];

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/admin/api/contacts/100042/live') {
        return jsonResponse({
          ...SAMPLE_LIVE,
          recent_decisions: decisions,
        });
      }
      if (url.startsWith('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={() => {}}
      />,
    );

    const reactionBadge = await screen.findByText('send_reaction');
    const stickerBadge = screen.getByText('send_sticker');
    const sendMessageBadges = screen.getAllByText('send_message');
    expect(sendMessageBadges.length).toBe(2);
    expect(reactionBadge.className).toContain('bg-[var(--ok-bg)]');
    expect(stickerBadge.className).toContain('bg-[var(--ok-bg)]');
    expect(sendMessageBadges[0].className).toContain('bg-[var(--ok-bg)]');

    // Legacy fallback & non-write tones
    const draftBadge = screen.getByText('save_shadow_draft');
    expect(draftBadge.className).toContain('bg-[var(--override-bg)]');

    const escalateBadge = screen.getByText('escalate_to_owner');
    expect(escalateBadge.className).toContain('bg-[var(--warn-bg)]');

    const noopBadge = screen.getByText('noop');
    expect(noopBadge.className).toContain('bg-[var(--surface-subtle)]');

    // Ordered inline placement inside the write_batch row
    const batchRow = reactionBadge.closest('div');
    expect(batchRow?.textContent).toContain('send_reactionsend_messagesend_sticker');
  });

  it('renders temp_autonomy directive badge and evaluates Force Wake against effective_mode', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;

    const onTempAutonomyChange = vi.fn();
    let modeFixture: 'elevated' | 'plain_observe' | 'paused_observe' = 'elevated';

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/contacts/100042/live')) {
        if (modeFixture === 'elevated') {
          return jsonResponse({
            ...SAMPLE_LIVE,
            policy_mode: 'observe_only',
            effective_mode: 'autonomous',
            temporary_autonomy_active: true,
            autonomy_paused: false,
            active_directives: [
              {
                directive_id: 'dir-temp-1',
                mission_id: 'mission-temp-1',
                instruction: 'Confirm Friday dinner logistics.',
                one_shot: true,
                wrap_up_only: true,
                temporary_autonomy: true,
                deadline_at: '2026-12-07T04:00:00Z',
                created_at: '2026-12-06T23:00:00Z',
              },
              {
                directive_id: 'dir-regular-1',
                mission_id: 'mission-reg-1',
                instruction: 'Regular non-elevated note.',
                one_shot: false,
                wrap_up_only: false,
                temporary_autonomy: false,
                deadline_at: '2026-12-07T01:00:00Z',
                created_at: '2026-12-06T22:00:00Z',
              },
              {
                directive_id: 'dir-temp-expired',
                mission_id: 'mission-temp-0',
                instruction: 'Expired elevated note awaiting sweep.',
                one_shot: false,
                wrap_up_only: false,
                temporary_autonomy: true,
                deadline_at: '2026-12-06T23:59:59Z',
                created_at: '2026-12-06T21:00:00Z',
              },
              {
                directive_id: 'dir-temp-later',
                mission_id: 'mission-temp-2',
                instruction: 'Later elevated note.',
                one_shot: false,
                wrap_up_only: false,
                temporary_autonomy: true,
                deadline_at: '2026-12-07T08:00:00Z',
                created_at: '2026-12-06T23:10:00Z',
              },
            ],
          });
        }
        if (modeFixture === 'plain_observe') {
          return jsonResponse({
            ...SAMPLE_LIVE,
            policy_mode: 'observe_only',
            effective_mode: 'observe_only',
            temporary_autonomy_active: false,
            autonomy_paused: false,
            active_directives: [],
          });
        }
        return jsonResponse({
          ...SAMPLE_LIVE,
          policy_mode: 'observe_only',
          effective_mode: 'observe_only',
          temporary_autonomy_active: false,
          autonomy_paused: true,
          active_directives: [],
        });
      }
      if (url.includes('/admin/api/contacts/100042/messages')) {
        return jsonResponse(SAMPLE_MESSAGES);
      }
      return jsonResponse({}, 404);
    });

    const { unmount } = render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={onTempAutonomyChange}
      />,
    );

    const tempBadges = await screen.findAllByText('temp_autonomy');
    expect(tempBadges).toHaveLength(3);
    expect(tempBadges[0]!.className).toContain('bg-[var(--warn-bg)]');
    expect(screen.getByText('one_shot')).toBeTruthy();
    expect(screen.getByText('wrap_up_only')).toBeTruthy();

    // Unpaused observe_only elevated to effective_mode=autonomous can be Force-Woken.
    const wakeBtn = screen.getByRole('button', { name: /Force Wake/i }) as HTMLButtonElement;
    expect(wakeBtn.disabled).toBe(false);
    // Reports earliest unexpired temporary_autonomy directive deadline (skips non-temp & expired).
    expect(onTempAutonomyChange).toHaveBeenLastCalledWith(true, '2026-12-07T04:00:00Z');
    unmount();

    modeFixture = 'plain_observe';
    const plain = render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={onTempAutonomyChange}
      />,
    );
    const plainWakeBtn = (await screen.findByRole('button', { name: /Force Wake/i })) as HTMLButtonElement;
    expect(plainWakeBtn.disabled).toBe(true);
    expect(plainWakeBtn.title).toBe('Contact mode is observe_only');
    expect(onTempAutonomyChange).toHaveBeenLastCalledWith(false, null);
    plain.unmount();

    modeFixture = 'paused_observe';
    render(
      <LiveMonitorTab
        chatId={100042}
        onJumpToPrompt={() => {}}
        onLiveTempAutonomyChange={onTempAutonomyChange}
      />,
    );
    const pausedWakeBtn = (await screen.findByRole('button', { name: /Force Wake/i })) as HTMLButtonElement;
    expect(pausedWakeBtn.disabled).toBe(true);
    expect(pausedWakeBtn.title).toBe('Autonomy is paused');
  });

  it('preserves base policy_mode pill/filter and renders temp autonomous badge on ContactsPage', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url.endsWith('/admin/api/live/summary')) {
        return jsonResponse({
          ...SAMPLE_SUMMARY,
          active_chats: [
            {
              ...SAMPLE_SUMMARY.active_chats[0]!,
              chat_id: 100255,
              policy_mode: 'observe_only',
              effective_mode: 'autonomous',
              temporary_autonomy_active: true,
            },
            {
              ...SAMPLE_SUMMARY.active_chats[0]!,
              chat_id: 100300,
              policy_mode: 'shadow_draft',
              effective_mode: 'shadow_draft',
              temporary_autonomy_active: false,
            },
          ],
        });
      }
      if (url.includes('/admin/api/contacts')) {
        return jsonResponse({
          contacts: [
            {
              chat_id: 100255,
              configured: true,
              tags: ['client'],
              policy_profile: 'client',
              policy_mode: 'observe_only',
              effective_mode: 'autonomous',
              temporary_autonomy_active: true,
              autonomy_paused: false,
              display_name: 'Sarah (Elevated)',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
            {
              chat_id: 100300,
              configured: true,
              tags: ['friend'],
              policy_profile: 'friend',
              policy_mode: 'shadow_draft',
              effective_mode: 'shadow_draft',
              // Stale true from /contacts overridden by fresher live summary false.
              temporary_autonomy_active: true,
              autonomy_paused: false,
              display_name: 'Reverted Contact',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
            {
              chat_id: 100400,
              configured: true,
              tags: ['friend'],
              policy_profile: 'friend',
              policy_mode: 'autonomous',
              effective_mode: 'autonomous',
              temporary_autonomy_active: false,
              autonomy_paused: false,
              display_name: 'Base Autonomous',
              availability_windows: [],
              allow_emergency_quiet_hours_bypass: false,
            },
          ],
        });
      }
      return jsonResponse({}, 404);
    });

    render(
      <MemoryRouter>
        <ContactsPage policies={MINIMAL_POLICIES} onPoliciesRefresh={async () => {}} />
      </MemoryRouter>,
    );

    const tempBadge = await screen.findByText('temp autonomous');
    expect(tempBadge.className).toContain('bg-[var(--warn-bg)]');
    expect(tempBadge.getAttribute('title')).toContain('Base mode: observe_only');
    expect(screen.getAllByText('temp autonomous')).toHaveLength(1);
    expect(screen.getByText('observe_only')).toBeTruthy();

    // Mode filter remains base-mode: filtering to observe_only includes Sarah (Elevated).
    fireEvent.click(screen.getByRole('button', { name: 'Filter by mode' }));
    fireEvent.click(screen.getByRole('option', { name: /observe_only/i }));
    expect(screen.getByText('Sarah (Elevated)')).toBeTruthy();
    expect(screen.queryByText('Base Autonomous')).toBeNull();
    expect(screen.queryByText('Reverted Contact')).toBeNull();

    // Filtering to autonomous excludes Sarah (Elevated) whose base mode is observe_only.
    fireEvent.click(screen.getByRole('button', { name: 'Filter by mode' }));
    fireEvent.click(screen.getByRole('option', { name: /autonomous/i }));
    expect(screen.getByText('Base Autonomous')).toBeTruthy();
    expect(screen.queryByText('Sarah (Elevated)')).toBeNull();
  });

  it('preserves base policy_mode pill and displays earliest temp-autonomy deadline tooltip on ContactDetailPage', async () => {
    delete (globalThis as { EventSource?: unknown }).EventSource;
    const earliestDeadline = '2026-12-07T04:00:00Z';
    let paused = false;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString();
      const method = (init?.method ?? 'GET').toUpperCase();
      if (url.endsWith('/admin/api/contacts/100255/pause') && method === 'POST') {
        paused = true;
        return jsonResponse({
          chat_id: 100255,
          configured: true,
          tags: ['client'],
          policy_profile: 'client',
          policy_mode: 'observe_only',
          effective_mode: 'observe_only',
          temporary_autonomy_active: false,
          autonomy_paused: true,
          autonomy_paused_reason: 'Paused by admin',
          availability_windows: [],
          allow_emergency_quiet_hours_bypass: false,
        });
      }
      if (url.endsWith('/admin/api/contacts/100255') && method === 'GET') {
        return jsonResponse({
          contact: {
            chat_id: 100255,
            configured: true,
            tags: ['client'],
            policy_profile: 'client',
            policy_mode: 'observe_only',
            effective_mode: paused ? 'observe_only' : 'autonomous',
            temporary_autonomy_active: !paused,
            autonomy_paused: paused,
            display_name: 'Sarah (Acme)',
            availability_windows: [],
            allow_emergency_quiet_hours_bypass: false,
          },
          provenance: {
            chat_id: 100255,
            tags: ['client'],
            primary_profile: 'client',
            applied_modifiers: [],
            fields: [],
          },
        });
      }
      if (url.endsWith('/admin/api/contacts/100255/live')) {
        return jsonResponse({
          ...SAMPLE_LIVE,
          chat_id: 100255,
          policy_mode: 'observe_only',
          effective_mode: paused ? 'observe_only' : 'autonomous',
          temporary_autonomy_active: !paused,
          autonomy_paused: paused,
          active_directives: paused
            ? []
            : [
                {
                  directive_id: 'dir-temp-1',
                  mission_id: 'mission-temp-1',
                  instruction: 'Confirm deadline',
                  one_shot: true,
                  wrap_up_only: false,
                  temporary_autonomy: true,
                  deadline_at: earliestDeadline,
                  created_at: '2026-12-06T23:00:00Z',
                },
                {
                  directive_id: 'dir-temp-2',
                  mission_id: 'mission-temp-2',
                  instruction: 'Later follow-up',
                  one_shot: false,
                  wrap_up_only: false,
                  temporary_autonomy: true,
                  deadline_at: '2026-12-07T09:00:00Z',
                  created_at: '2026-12-06T23:05:00Z',
                },
              ],
        });
      }
      if (url.includes('/admin/api/contacts/100255/messages')) {
        return jsonResponse({ ...SAMPLE_MESSAGES, chat_id: 100255 });
      }
      return jsonResponse({}, 404);
    });

    render(
      <MemoryRouter initialEntries={['/contacts/100255?tab=live']}>
        <Routes>
          <Route
            path="/contacts/:chatId"
            element={
              <ContactDetailPage policies={MINIMAL_POLICIES} onPoliciesRefresh={async () => {}} />
            }
          />
        </Routes>
      </MemoryRouter>,
    );

    const tempBadge = await screen.findByText('temp autonomous');
    expect(tempBadge.className).toContain('bg-[var(--warn-bg)]');
    expect(screen.getByText('observe_only')).toBeTruthy();
    await waitFor(() => {
      expect(tempBadge.getAttribute('title')).toBe(
        `Base mode: observe_only · temporary autonomy until ${formatShortTimestamp(earliestDeadline)}`,
      );
    });

    // Pausing clears cached live temporary-autonomy state and removes the badge.
    fireEvent.click(screen.getByRole('button', { name: /Pause Autonomy/i }));
    const confirmPauseBtns = await screen.findAllByRole('button', { name: /^Pause Autonomy$/i });
    fireEvent.click(confirmPauseBtns[confirmPauseBtns.length - 1]!);
    await waitFor(() => {
      expect(screen.queryByText('temp autonomous')).toBeNull();
    });
  });
});
