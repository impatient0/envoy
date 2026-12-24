import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ArrowUpRight,
  Check,
  Clock,
  CornerUpLeft,
  Eye,
  EyeOff,
  Flame,
  Lock,
  Pause,
  Play,
  Plus,
  RefreshCw,
  Send,
  ShieldAlert,
  Sparkles,
  Square,
  Trash2,
  X,
  Zap,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  ActiveDirectiveSummary,
  ContactLiveSnapshot,
  ContactMessagesPage,
  LiveChatMessage,
  PendingDraftSummary,
  TurnDecisionSummary,
  TurnEvent,
} from '../../api/types';
import { useRefreshSpin } from '../../hooks/useRefreshSpin';
import { useVisibilityInterval } from '../../hooks/useVisibilityInterval';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  Checkbox,
  CollapsibleReveal,
  EmptyState,
  Modal,
  SubtlePanel,
  TextInput,
} from '../../ui/primitives';
import {
  formatCacheHitPct,
  formatCountdown,
  formatDurationCompact,
  formatLiveState,
  formatTurnPhase,
  formatUnixTime,
  resolveActionBadgeTone,
  resolveClampCause,
  resolveExecutedActions,
} from '../live/liveFormatters';

const POLL_INTERVAL_MS = 3000;
const PAGE_LIMIT = 30;
const MAX_STEERING_HINT_CHARS = 500;
const MAX_TIMELINE_ENTRIES = 15;

type TurnTimelineEntry =
  | {
      kind: 'decision';
      sortMs: number;
      key: string;
      decision: TurnDecisionSummary;
    }
  | {
      kind: 'event';
      sortMs: number;
      key: string;
      event: TurnEvent;
    };

function formatMotorPhase(motorPhase: string | null | undefined): string | null {
  if (!motorPhase) return null;
  switch (motorPhase) {
    case 'idle':
      return null;
    case 'reading_pause':
      return 'Reading pause';
    case 'pre_typing_delay':
      return 'Pre-typing delay';
    case 'typing':
      return 'Typing';
    case 'inter_bubble_pause':
      return 'Inter-bubble pause';
    case 'yielding_to_peer_typing':
      return 'Yielding to peer';
    case 'viewport_hold':
      return 'Viewport hold';
    case 'offline_teardown':
      return 'Offline teardown';
    default:
      return motorPhase;
  }
}

function formatTakeoverReason(reason: string | null | undefined): string {
  switch (reason) {
    case 'outgoing_message':
      return 'Owner outgoing message';
    case 'read_receipt':
      return 'Owner read receipt';
    case 'draft':
      return 'Owner typing draft';
    default:
      return reason ? reason.replace(/_/g, ' ') : 'Human takeover';
  }
}

function parseTimestampMs(iso?: string | null): number {
  if (!iso) return 0;
  const parsed = Date.parse(iso);
  return Number.isNaN(parsed) ? 0 : parsed;
}

function findEarliestTempAutonomyDeadline(
  directives: ActiveDirectiveSummary[],
  referenceTimestampIso: string,
): string | null {
  const refMs = Date.parse(referenceTimestampIso);
  let earliestIso: string | null = null;
  let earliestMs = Number.POSITIVE_INFINITY;
  for (const dir of directives) {
    if (!dir.temporary_autonomy || !dir.deadline_at) continue;
    const ms = Date.parse(dir.deadline_at);
    if (!Number.isFinite(ms)) continue;
    if (Number.isFinite(refMs) && ms <= refMs) continue;
    if (ms < earliestMs) {
      earliestMs = ms;
      earliestIso = dir.deadline_at;
    }
  }
  return earliestIso;
}

function buildTurnTimeline(
  decisions: TurnDecisionSummary[],
  events: TurnEvent[],
): TurnTimelineEntry[] {
  const entries: TurnTimelineEntry[] = [];
  events.forEach((event, idx) => {
    entries.push({
      kind: 'event',
      sortMs: parseTimestampMs(event.at),
      key: `event-${idx}-${event.at}-${event.code}`,
      event,
    });
  });
  decisions.forEach((decision, idx) => {
    entries.push({
      kind: 'decision',
      sortMs: parseTimestampMs(decision.created_at),
      key: `decision-${decision.id ?? idx}`,
      decision,
    });
  });
  // ADR 0010 §2: Interleave persisted turn_telemetry decisions and in-memory recent_events newest-first, capped at 15.
  entries.sort((a, b) => b.sortMs - a.sortMs);
  return entries.slice(0, MAX_TIMELINE_ENTRIES);
}

function mergeMessagesChronological(
  existing: LiveChatMessage[],
  incoming: LiveChatMessage[],
): LiveChatMessage[] {
  const byId = new Map<number, LiveChatMessage>();
  for (const m of existing) {
    byId.set(m.msg_id, m);
  }
  for (const m of incoming) {
    byId.set(m.msg_id, m);
  }
  return Array.from(byId.values()).sort((a, b) => a.msg_id - b.msg_id);
}

function originLabel(origin: string): string {
  if (origin === 'daemon') return 'Envoy';
  if (origin === 'human') return 'Owner (manual)';
  return 'Peer';
}

function originBubbleClasses(origin: string): string {
  if (origin === 'daemon') {
    return 'ml-auto bg-[var(--accent-soft)] border-[var(--accent-border)] text-[var(--ink-primary)]';
  }
  if (origin === 'human') {
    return 'ml-auto bg-[var(--surface-subtle)] border-[var(--border-strong)] text-[var(--ink-primary)]';
  }
  return 'mr-auto bg-[var(--surface-card)] border-[var(--border-subtle)] text-[var(--ink-primary)]';
}

function DraftReviewCard({
  draft,
  busy,
  onApprove,
  onDiscard,
}: {
  draft: PendingDraftSummary;
  busy: boolean;
  onApprove: (draftId: string, editedBubbles?: string[]) => Promise<void>;
  onDiscard: (draftId: string) => Promise<void>;
}) {
  const [bubbles, setBubbles] = useState<string[]>(() =>
    draft.bubbles.length > 0 ? [...draft.bubbles] : [''],
  );

  useEffect(() => {
    setBubbles(draft.bubbles.length > 0 ? [...draft.bubbles] : ['']);
  }, [draft.draft_id, draft.bubbles]);

  const nonBlankBubbles = useMemo(
    () => bubbles.map((b) => b.trim()).filter((b) => b.length > 0),
    [bubbles],
  );

  const edited = useMemo(() => {
    if (nonBlankBubbles.length !== draft.bubbles.length) return true;
    return nonBlankBubbles.some((b, i) => b !== draft.bubbles[i]?.trim());
  }, [nonBlankBubbles, draft.bubbles]);

  return (
    <Card className="border-[var(--override-border)]">
      <CardHeader
        title="Pending Shadow Draft"
        description={
          draft.created_at
            ? `Created ${formatShortTimestamp(draft.created_at)}${draft.notes ? ` · ${draft.notes}` : ''}`
            : draft.notes ?? 'Review, edit bubbles if needed, and approve or discard.'
        }
        actions={
          <Badge tone="override" mono>
            {draft.draft_id}
          </Badge>
        }
      />
      <CardBody className="space-y-3">
        <div className="space-y-2">
          {bubbles.map((text, idx) => (
            <div key={idx} className="flex items-start gap-2">
              <textarea
                aria-label={`Draft bubble ${idx + 1}`}
                rows={2}
                value={text}
                onChange={(e) => {
                  const next = [...bubbles];
                  next[idx] = e.target.value;
                  setBubbles(next);
                }}
                className="flex-1 rounded-md border border-[var(--border-strong)] bg-[var(--surface-card)] px-2.5 py-1.5 text-xs text-[var(--ink-primary)] focus:outline-none focus:ring-2 focus:ring-[var(--accent)]"
              />
              {bubbles.length > 1 ? (
                <Button
                  variant="ghost"
                  size="sm"
                  aria-label={`Remove bubble ${idx + 1}`}
                  disabled={busy}
                  onClick={() => setBubbles((prev) => prev.filter((_, i) => i !== idx))}
                >
                  <X className="w-3.5 h-3.5" />
                </Button>
              ) : null}
            </div>
          ))}
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
          <Button
            variant="ghost"
            size="sm"
            icon={<Plus className="w-3.5 h-3.5" />}
            disabled={busy}
            onClick={() => setBubbles((prev) => [...prev, ''])}
          >
            Add bubble
          </Button>

          <div className="flex items-center gap-2">
            <Button
              variant="secondary"
              size="sm"
              icon={<Trash2 className="w-3.5 h-3.5" />}
              disabled={busy}
              onClick={() => void onDiscard(draft.draft_id)}
            >
              Discard
            </Button>
            <Button
              variant="primary"
              size="sm"
              icon={<Send className="w-3.5 h-3.5" />}
              loading={busy}
              disabled={nonBlankBubbles.length === 0}
              onClick={() =>
                void onApprove(draft.draft_id, edited ? nonBlankBubbles : undefined)
              }
            >
              {edited ? 'Approve Edited & Send' : 'Approve & Send'}
            </Button>
          </div>
        </div>
      </CardBody>
    </Card>
  );
}

/**
 * Envoy-only Live Contact Monitor & Control Plane tab (ADR 0009 §2–§3, ADR 0010 §3).
 * Connects via native {@code EventSource} SSE push ({@code live_snapshot}, {@code messages_hint},
 * {@code heartbeat}) with automatic visibility-aware 3s polling fallback, default-blurred stealth
 * chat stream, inline shadow draft review, and granular controls.
 */
export function LiveMonitorTab({
  chatId,
  onJumpToPrompt,
  onContactChanged,
  onLiveTempAutonomyChange,
}: {
  chatId: number;
  onJumpToPrompt: () => void;
  onContactChanged?: () => Promise<void> | void;
  onLiveTempAutonomyChange: (active: boolean, earliestDeadlineAt: string | null) => void;
}) {
  const [live, setLive] = useState<ContactLiveSnapshot | null>(null);
  const [messagesPage, setMessagesPage] = useState<ContactMessagesPage | null>(null);
  const [messages, setMessages] = useState<LiveChatMessage[]>([]);
  const [hasMoreOlder, setHasMoreOlder] = useState(false);
  const [nextBeforeMsgId, setNextBeforeMsgId] = useState<number | null>(null);
  const latestMsgIdRef = useRef<number | null>(null);
  const connectorReachableRef = useRef<boolean>(true);
  const chatScrollRef = useRef<HTMLDivElement | null>(null);
  const didInitialScrollRef = useRef<boolean>(false);
  const snapshotReceivedAtRef = useRef<number>(Date.now());
  const eventSourceRef = useRef<EventSource | null>(null);
  const incrementalFetchInFlightRef = useRef<boolean>(false);
  const pendingHintMsgIdRef = useRef<number | null>(null);

  const [loading, setLoading] = useState(true);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [liveError, setLiveError] = useState<string | null>(null);
  const [messagesError, setMessagesError] = useState<string | null>(null);

  // ADR 0009 §2–§3: default blurred for shoulder-surfing safety (matches PromptInspectorTab).
  const [masked, setMasked] = useState(true);
  const [autoPoll, setAutoPoll] = useState(true);
  const [pollCycle, setPollCycle] = useState(0);
  const supportsEventSource = typeof EventSource !== 'undefined';
  const [sseFallback, setSseFallback] = useState(false);
  const [sseConnected, setSseConnected] = useState(false);
  const [documentHidden, setDocumentHidden] = useState(() =>
    typeof document !== 'undefined' ? document.hidden : false,
  );
  const [nowMs, setNowMs] = useState(() => Date.now());
  const { spinKey: refreshSpinKey, triggerSpin: triggerRefreshSpin } = useRefreshSpin();

  // Controls state
  const [steeringHint, setSteeringHint] = useState('');
  const [cancelModalOpen, setCancelModalOpen] = useState(false);
  const [cancelOutboundJob, setCancelOutboundJob] = useState(true);
  const [actionBusy, setActionBusy] = useState<'wake' | 'cancel' | 'evict' | 'clear_blackout' | null>(null);
  const [draftBusyId, setDraftBusyId] = useState<string | null>(null);
  const [actionFeedback, setActionFeedback] = useState<{
    tone: 'ok' | 'warn' | 'danger';
    message: string;
    code?: string | null;
  } | null>(null);

  // Brief manual takeover composer state (ADR 0010 §4)
  const [composerText, setComposerText] = useState('');
  const [replyToMsg, setReplyToMsg] = useState<LiveChatMessage | null>(null);
  const [composerFocused, setComposerFocused] = useState(false);
  const [sendingHuman, setSendingHuman] = useState(false);
  const [localHoldExpiresAt, setLocalHoldExpiresAt] = useState<string | null>(null);
  const holdTtlSecRef = useRef<number>(30);
  const holdActiveLocallyRef = useRef<boolean>(false);
  const composerTextareaRef = useRef<HTMLTextAreaElement | null>(null);
  const composerBoxRef = useRef<HTMLDivElement | null>(null);

  const loadAll = useCallback(
    async (mode: 'initial' | 'poll' | 'manual') => {
      if (mode === 'initial') {
        setLoading(true);
      } else if (mode === 'manual') {
        setRefreshing(true);
      }

      const skipMessagesOnPoll = mode === 'poll' && !connectorReachableRef.current;

      const [liveRes, msgRes] = await Promise.allSettled([
        adminApi.getContactLive(chatId),
        skipMessagesOnPoll
          ? Promise.resolve<ContactMessagesPage | null>(null)
          : mode === 'poll' && latestMsgIdRef.current !== null
            ? adminApi.getContactMessages(chatId, {
                limit: PAGE_LIMIT,
                afterMsgId: latestMsgIdRef.current,
              })
            : adminApi.getContactMessages(chatId, { limit: PAGE_LIMIT }),
      ]);

      let connectorRecovered = false;
      if (liveRes.status === 'fulfilled') {
        const wasReachable = connectorReachableRef.current;
        const nowReachable = liveRes.value.connector.reachable;
        connectorReachableRef.current = nowReachable;
        connectorRecovered = !wasReachable && nowReachable && skipMessagesOnPoll;
        snapshotReceivedAtRef.current = Date.now();
        setNowMs(snapshotReceivedAtRef.current);
        setLive(liveRes.value);
        if (!liveRes.value.composing_hold_active) {
          setLocalHoldExpiresAt(null);
        } else if (liveRes.value.composing_hold_expires_at) {
          setLocalHoldExpiresAt(liveRes.value.composing_hold_expires_at);
        }
        setLiveError(null);
      } else {
        const err = liveRes.reason;
        setLiveError(err instanceof AdminApiError ? err.message : 'Failed to load live status');
      }

      if (msgRes.status === 'fulfilled' && msgRes.value !== null) {
        const page = msgRes.value;
        setMessagesPage(page);
        setMessagesError(null);
        if (mode === 'poll' && latestMsgIdRef.current !== null) {
          if (page.messages.length > 0) {
            setMessages((prev) => {
              const merged = mergeMessagesChronological(prev, page.messages);
              latestMsgIdRef.current = merged[merged.length - 1]?.msg_id ?? latestMsgIdRef.current;
              return merged;
            });
          }
        } else {
          const sorted = mergeMessagesChronological([], page.messages);
          setMessages(sorted);
          setHasMoreOlder(page.has_more);
          setNextBeforeMsgId(page.next_before_msg_id ?? sorted[0]?.msg_id ?? null);
          latestMsgIdRef.current = sorted[sorted.length - 1]?.msg_id ?? null;
        }
      } else if (msgRes.status === 'rejected') {
        const err = msgRes.reason;
        setMessagesError(
          err instanceof AdminApiError ? err.message : 'Failed to load stealth chat messages',
        );
      }

      if (connectorRecovered) {
        try {
          const page = await adminApi.getContactMessages(chatId, { limit: PAGE_LIMIT });
          const sorted = mergeMessagesChronological([], page.messages);
          setMessagesPage(page);
          setMessages(sorted);
          setHasMoreOlder(page.has_more);
          setNextBeforeMsgId(page.next_before_msg_id ?? sorted[0]?.msg_id ?? null);
          latestMsgIdRef.current = sorted[sorted.length - 1]?.msg_id ?? null;
          setMessagesError(null);
        } catch {
          // Next poll tick will retry.
        }
      }

      if (mode === 'initial') {
        setLoading(false);
      } else if (mode === 'manual') {
        setRefreshing(false);
      }
    },
    [chatId],
  );

  const fetchIncrementalMessages = useCallback(async () => {
    if (incrementalFetchInFlightRef.current) {
      return;
    }
    incrementalFetchInFlightRef.current = true;
    try {
      const afterId = latestMsgIdRef.current;
      const page = await adminApi.getContactMessages(
        chatId,
        afterId !== null ? { limit: PAGE_LIMIT, afterMsgId: afterId } : { limit: PAGE_LIMIT },
      );
      setMessagesPage(page);
      setMessagesError(null);
      if (afterId !== null) {
        if (page.messages.length > 0) {
          setMessages((prev) => {
            const merged = mergeMessagesChronological(prev, page.messages);
            latestMsgIdRef.current = merged[merged.length - 1]?.msg_id ?? latestMsgIdRef.current;
            return merged;
          });
        }
      } else {
        const sorted = mergeMessagesChronological([], page.messages);
        setMessages(sorted);
        setHasMoreOlder(page.has_more);
        setNextBeforeMsgId(page.next_before_msg_id ?? sorted[0]?.msg_id ?? null);
        latestMsgIdRef.current = sorted[sorted.length - 1]?.msg_id ?? null;
      }
    } catch (err) {
      setMessagesError(
        err instanceof AdminApiError ? err.message : 'Failed to load stealth chat messages',
      );
    } finally {
      incrementalFetchInFlightRef.current = false;
      const pendingHint = pendingHintMsgIdRef.current;
      if (
        pendingHint !== null &&
        (latestMsgIdRef.current === null || pendingHint > latestMsgIdRef.current)
      ) {
        pendingHintMsgIdRef.current = null;
        void fetchIncrementalMessages();
      }
    }
  }, [chatId]);

  useEffect(() => {
    latestMsgIdRef.current = null;
    connectorReachableRef.current = true;
    didInitialScrollRef.current = false;
    pendingHintMsgIdRef.current = null;
    setMessages([]);
    setMessagesPage(null);
    setHasMoreOlder(false);
    setNextBeforeMsgId(null);
    setActionFeedback(null);
    setComposerText('');
    setReplyToMsg(null);
    setComposerFocused(false);
    setLocalHoldExpiresAt(null);
    holdActiveLocallyRef.current = false;
    setSseFallback(false);
    setSseConnected(false);
    setPollCycle((c) => c + 1);
    void loadAll('initial');
    return () => {
      if (holdActiveLocallyRef.current) {
        holdActiveLocallyRef.current = false;
        void adminApi.setComposeHold(chatId, false).catch(() => {});
      }
    };
  }, [chatId, loadAll]);

  useEffect(() => {
    if (!didInitialScrollRef.current && messages.length > 0 && chatScrollRef.current) {
      chatScrollRef.current.scrollTop = chatScrollRef.current.scrollHeight;
      didInitialScrollRef.current = true;
    }
  }, [messages.length]);

  useEffect(() => {
    if (typeof document === 'undefined') return;
    const handleVisibilityChange = () => {
      const hidden = document.hidden;
      setDocumentHidden(hidden);
      if (!hidden && autoPoll && supportsEventSource && !sseFallback) {
        void fetchIncrementalMessages();
      }
    };
    document.addEventListener('visibilitychange', handleVisibilityChange);
    return () => document.removeEventListener('visibilitychange', handleVisibilityChange);
  }, [autoPoll, supportsEventSource, sseFallback, fetchIncrementalMessages]);

  useEffect(() => {
    if (!autoPoll || !supportsEventSource || sseFallback || documentHidden) {
      if (eventSourceRef.current) {
        eventSourceRef.current.close();
        eventSourceRef.current = null;
      }
      setSseConnected(false);
      return;
    }

    // ADR 0010 §3: Native EventSource authenticated via HttpOnly; SameSite=Strict session cookie.
    const es = new EventSource(`/admin/api/contacts/${chatId}/live/stream`);
    eventSourceRef.current = es;

    es.onopen = () => {
      setSseConnected(true);
      setLiveError(null);
    };

    const onLiveSnapshot = (evt: Event) => {
      const msgEvt = evt as MessageEvent;
      try {
        const snapshot = JSON.parse(String(msgEvt.data)) as ContactLiveSnapshot;
        snapshotReceivedAtRef.current = Date.now();
        setNowMs(snapshotReceivedAtRef.current);
        connectorReachableRef.current = snapshot.connector.reachable;
        setLive(snapshot);
        if (!snapshot.composing_hold_active) {
          setLocalHoldExpiresAt(null);
        } else if (snapshot.composing_hold_expires_at) {
          setLocalHoldExpiresAt(snapshot.composing_hold_expires_at);
        }
        setLiveError(null);
        setLoading(false);
        setSseConnected(true);
      } catch {
        // Ignore malformed SSE snapshot frame.
      }
    };

    const onMessagesHint = (evt: Event) => {
      const msgEvt = evt as MessageEvent;
      try {
        const hint = JSON.parse(String(msgEvt.data)) as { latest_msg_id?: number };
        const hintedId = typeof hint.latest_msg_id === 'number' ? hint.latest_msg_id : null;
        if (hintedId === null || (latestMsgIdRef.current !== null && hintedId <= latestMsgIdRef.current)) {
          return;
        }
        pendingHintMsgIdRef.current = hintedId;
        void fetchIncrementalMessages();
      } catch {
        // Ignore malformed SSE hint frame.
      }
    };

    const onHeartbeat = () => {
      setSseConnected(true);
    };

    es.addEventListener('live_snapshot', onLiveSnapshot);
    es.addEventListener('messages_hint', onMessagesHint);
    es.addEventListener('heartbeat', onHeartbeat);

    es.onerror = () => {
      // ADR 0010 §3: Degrade automatically to 3s visibility-aware polling if EventSource fails.
      es.close();
      if (eventSourceRef.current === es) {
        eventSourceRef.current = null;
      }
      setSseConnected(false);
      setSseFallback(true);
    };

    return () => {
      es.removeEventListener('live_snapshot', onLiveSnapshot);
      es.removeEventListener('messages_hint', onMessagesHint);
      es.removeEventListener('heartbeat', onHeartbeat);
      es.close();
      if (eventSourceRef.current === es) {
        eventSourceRef.current = null;
      }
      setSseConnected(false);
    };
  }, [chatId, autoPoll, supportsEventSource, sseFallback, documentHidden, fetchIncrementalMessages]);

  const usingSse = autoPoll && supportsEventSource && !sseFallback;
  const pollingFallbackActive = autoPoll && !loading && (!supportsEventSource || sseFallback);

  useVisibilityInterval(
    () => {
      setPollCycle((c) => c + 1);
      void loadAll('poll');
    },
    POLL_INTERVAL_MS,
    pollingFallbackActive,
  );

  const acquireComposeHold = useCallback(async () => {
    try {
      const res = await adminApi.setComposeHold(chatId, true);
      holdActiveLocallyRef.current = res.active;
      if (res.ttl_sec > 0) {
        holdTtlSecRef.current = res.ttl_sec;
      }
      setLocalHoldExpiresAt(res.expires_at ?? null);
      setNowMs(Date.now());
    } catch {
      // Best-effort composing hold; do not disrupt typing.
    }
  }, [chatId]);

  const releaseComposeHold = useCallback(async () => {
    holdActiveLocallyRef.current = false;
    setLocalHoldExpiresAt(null);
    try {
      await adminApi.setComposeHold(chatId, false);
    } catch {
      // Best-effort release; server TTL will auto-expire if unreachable.
    }
  }, [chatId]);

  useEffect(() => {
    if (!composerFocused) {
      return;
    }
    void acquireComposeHold();
    const intervalMs = Math.max(5000, Math.floor((holdTtlSecRef.current * 1000) / 2));
    const timer = window.setInterval(() => {
      void acquireComposeHold();
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [composerFocused, acquireComposeHold]);

  const isComposingHoldActive = Boolean(
    live?.composing_hold_active || localHoldExpiresAt !== null,
  );

  const hasActiveCountdown = Boolean(
    live &&
      ((live.connector.reachable &&
        live.connector.daemon_in_chat &&
        live.connector.viewport_hold_remaining_sec !== null &&
        live.connector.viewport_hold_remaining_sec !== undefined &&
        live.connector.viewport_hold_remaining_sec > 0) ||
        (live.peer_typing && live.peer_typing_expires_at) ||
        (live.takeover_blackout_until && parseTimestampMs(live.takeover_blackout_until) > nowMs) ||
        (live.connector.reachable &&
          live.connector.human_active_in_chat_recently &&
          live.connector.human_takeover_until != null &&
          nowMs < live.connector.human_takeover_until * 1000)),
  );

  useEffect(() => {
    if (!hasActiveCountdown) {
      return;
    }
    const timer = window.setInterval(() => {
      setNowMs(Date.now());
    }, 1000);
    return () => window.clearInterval(timer);
  }, [hasActiveCountdown]);

  const handleLoadOlder = async () => {
    if (!nextBeforeMsgId || loadingOlder) return;
    setLoadingOlder(true);
    setMessagesError(null);
    try {
      const page = await adminApi.getContactMessages(chatId, {
        limit: PAGE_LIMIT,
        beforeMsgId: nextBeforeMsgId,
      });
      setMessages((prev) => mergeMessagesChronological(page.messages, prev));
      setHasMoreOlder(page.has_more);
      setNextBeforeMsgId(page.next_before_msg_id ?? page.messages[0]?.msg_id ?? null);
    } catch (err) {
      setMessagesError(
        err instanceof AdminApiError ? err.message : 'Failed to load older messages',
      );
    } finally {
      setLoadingOlder(false);
    }
  };

  const handleForceWake = async () => {
    setActionBusy('wake');
    setActionFeedback(null);
    try {
      const res = await adminApi.forceWakeContact(chatId, steeringHint);
      setSteeringHint('');
      setActionFeedback({
        tone: 'ok',
        message: `Force Wake dispatched (${res.source}${res.steering_hint_applied ? ', steering hint attached to Block 4' : ''}).`,
      });
      setCancelModalOpen(false);
      await loadAll('manual');
    } catch (err) {
      if (err instanceof AdminApiError) {
        setActionFeedback({
          tone: err.status === 409 ? 'warn' : 'danger',
          message: err.message,
          code: err.code,
        });
      } else {
        setActionFeedback({ tone: 'danger', message: 'Failed to trigger Force Wake.' });
      }
    } finally {
      setActionBusy(null);
    }
  };

  const handleCancelTurn = async () => {
    setActionBusy('cancel');
    setActionFeedback(null);
    try {
      const res = await adminApi.cancelContactTurn(chatId, cancelOutboundJob);
      const parts: string[] = [];
      if (res.cancelled_in_flight_turn) parts.push('in-flight turn');
      if (res.cancelled_burst) parts.push('burst buffer');
      if (res.cancelled_wakes > 0) parts.push(`${res.cancelled_wakes} wake(s)`);
      if (res.cancelled_outbound_job) parts.push('outbound job');
      const summary = parts.length > 0 ? `Cancelled ${parts.join(', ')}.` : 'Nothing active to cancel.';
      setActionFeedback({
        tone: res.outbound_cancel_error ? 'warn' : 'ok',
        message: res.outbound_cancel_error
          ? `${summary} Outbound cancel warning: ${res.outbound_cancel_error}`
          : summary,
      });
      setCancelModalOpen(false);
      await loadAll('manual');
    } catch (err) {
      setActionFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to cancel active turn.',
        code: err instanceof AdminApiError ? err.code : null,
      });
    } finally {
      setActionBusy(null);
    }
  };

  const handleEvictSession = async () => {
    setActionBusy('evict');
    setActionFeedback(null);
    try {
      const res = await adminApi.evictContactSession(chatId);
      setActionFeedback({
        tone: 'ok',
        message: res.evicted
          ? 'Warm prompt-cache session evicted; next turn will run a cold wake.'
          : 'No warm prompt-cache session was active.',
      });
      setCancelModalOpen(false);
      await loadAll('manual');
    } catch (err) {
      setActionFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to evict session.',
      });
    } finally {
      setActionBusy(null);
    }
  };

  const handleClearBlackout = async () => {
    setActionBusy('clear_blackout');
    setActionFeedback(null);
    try {
      const res = await adminApi.clearTakeoverBlackout(chatId);
      setActionFeedback({
        tone: 'ok',
        message: res.cleared
          ? `Takeover blackout cleared${res.reclamped_wakes > 0 ? ` · reclamped ${res.reclamped_wakes} wake(s)` : ''}.`
          : 'No active takeover blackout to clear.',
      });
      await loadAll('manual');
      await onContactChanged?.();
    } catch (err) {
      setActionFeedback({
        tone: 'danger',
        message:
          err instanceof AdminApiError ? err.message : 'Failed to clear takeover blackout.',
        code: err instanceof AdminApiError ? err.code : null,
      });
    } finally {
      setActionBusy(null);
    }
  };

  const handleApproveDraft = async (draftId: string, editedBubbles?: string[]) => {
    setDraftBusyId(draftId);
    setActionFeedback(null);
    try {
      const res = await adminApi.approveDraft(draftId, editedBubbles);
      setActionFeedback({
        tone: 'ok',
        message: `Draft approved and queued (${res.bubbles_count} bubble${res.bubbles_count === 1 ? '' : 's'}, job ${res.job_id}).`,
      });
      await loadAll('manual');
      await onContactChanged?.();
    } catch (err) {
      setActionFeedback({
        tone: err instanceof AdminApiError && err.status === 409 ? 'warn' : 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to approve shadow draft.',
        code: err instanceof AdminApiError ? err.code : null,
      });
    } finally {
      setDraftBusyId(null);
    }
  };

  const handleDiscardDraft = async (draftId: string) => {
    setDraftBusyId(draftId);
    setActionFeedback(null);
    try {
      await adminApi.discardDraft(draftId);
      setActionFeedback({ tone: 'ok', message: 'Shadow draft discarded.' });
      await loadAll('manual');
      await onContactChanged?.();
    } catch (err) {
      setActionFeedback({
        tone: err instanceof AdminApiError && err.status === 409 ? 'warn' : 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to discard shadow draft.',
        code: err instanceof AdminApiError ? err.code : null,
      });
    } finally {
      setDraftBusyId(null);
    }
  };

  const handleSendHuman = async () => {
    const trimmed = composerText.trim();
    if (!trimmed || sendingHuman) return;
    setSendingHuman(true);
    setActionFeedback(null);
    try {
      const res = await adminApi.sendHumanMessage(chatId, {
        text: trimmed,
        replyToMsgId: replyToMsg?.msg_id ?? null,
        markRead: true,
      });
      setComposerText('');
      setReplyToMsg(null);
      holdActiveLocallyRef.current = false;
      setLocalHoldExpiresAt(null);

      const extras: string[] = [];
      if (res.auto_unpaused) extras.push('chat auto-unpaused');
      if (res.cancelled_jobs > 0) extras.push(`cancelled ${res.cancelled_jobs} outbound job(s)`);
      if (res.cancelled_burst || res.cancelled_wakes > 0) extras.push('cleared stale burst/wake');
      setActionFeedback({
        tone: 'ok',
        message: `Sent manual reply #${res.msg_id} (origin = ${res.origin})${extras.length > 0 ? ` · ${extras.join(' · ')}` : ''}.`,
      });

      await fetchIncrementalMessages();
      if (chatScrollRef.current) {
        chatScrollRef.current.scrollTop = chatScrollRef.current.scrollHeight;
      }
      if (!usingSse) {
        await loadAll('manual');
      }
      if (res.auto_unpaused) {
        await onContactChanged?.();
      }
    } catch (err) {
      setActionFeedback({
        tone: err instanceof AdminApiError && err.status === 409 ? 'warn' : 'danger',
        message:
          err instanceof AdminApiError ? err.message : 'Failed to send manual owner message.',
        code: err instanceof AdminApiError ? err.code : null,
      });
    } finally {
      setSendingHuman(false);
    }
  };

  useEffect(() => {
    if (!live || live.chat_id !== chatId) return;
    onLiveTempAutonomyChange(
      live.temporary_autonomy_active,
      live.temporary_autonomy_active
        ? findEarliestTempAutonomyDeadline(live.active_directives, live.timestamp)
        : null,
    );
  }, [chatId, live, onLiveTempAutonomyChange]);

  const timelineEntries = useMemo(
    () => buildTurnTimeline(live?.recent_decisions ?? [], live?.recent_events ?? []),
    [live?.recent_decisions, live?.recent_events],
  );

  if (loading && !live) {
    return (
      <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
        Loading live monitor…
      </div>
    );
  }

  const nextWake = live?.pending_wakes[0] ?? null;
  const stateDisplay = live
    ? formatLiveState(live.state, live.active_phase, nextWake?.wake_at, nowMs)
    : { label: 'Unknown', tone: 'neutral' as const };
  const focusPct = live ? Math.round(Math.max(0, Math.min(1, live.focus.focus)) * 100) : 0;
  const latestDecision = live?.recent_decisions[0] ?? null;
  const activeOutboundJob =
    live?.connector.active_outbound_job ?? messagesPage?.active_outbound_job ?? null;
  const lastAbortedDraft =
    live?.connector.last_aborted_draft ?? messagesPage?.last_aborted_draft ?? null;

  const elapsedSinceSnapshotSec = Math.max(0, (nowMs - snapshotReceivedAtRef.current) / 1000);
  const peerTypingWindowSec =
    live?.peer_typing_expires_at && live?.timestamp
      ? Math.max(
          0,
          (parseTimestampMs(live.peer_typing_expires_at) - parseTimestampMs(live.timestamp)) / 1000,
        )
      : null;
  const isPeerTyping = Boolean(
    live &&
      ((live.peer_typing &&
        (peerTypingWindowSec === null || elapsedSinceSnapshotSec < peerTypingWindowSec)) ||
        (live.connector.reachable && live.connector.is_typing)),
  );
  const isDaemonTyping = Boolean(live?.connector.reachable && live.connector.daemon_typing);
  const motorPhaseLabel = live?.connector.reachable
    ? formatMotorPhase(live.connector.motor_phase)
    : null;
  const viewportHoldRemainingSec =
    live?.connector.reachable &&
    live.connector.daemon_in_chat &&
    live.connector.viewport_hold_remaining_sec !== null &&
    live.connector.viewport_hold_remaining_sec !== undefined
      ? Math.max(0, live.connector.viewport_hold_remaining_sec - elapsedSinceSnapshotSec)
      : null;

  const takeoverBlackoutUntilMs = parseTimestampMs(live?.takeover_blackout_until);
  const isTakeoverBlackoutActive = Boolean(
    live?.takeover_blackout_until && takeoverBlackoutUntilMs > nowMs,
  );
  const takeoverBlackoutCountdown = isTakeoverBlackoutActive
    ? formatCountdown(live?.takeover_blackout_until, nowMs)
    : null;
  // ADR 0011 §1, §3: Connector mechanical fuse (~5s) decays at human_takeover_until; Envoy blackout does not block Force Wake.
  const isConnectorHumanActiveRecently = Boolean(
    live?.connector.reachable &&
      live.connector.human_active_in_chat_recently &&
      (live.connector.human_takeover_until == null ||
        nowMs < live.connector.human_takeover_until * 1000),
  );

  // ADR 0022 §2, §5: Evaluate effective_mode (checking autonomy_paused first to match LiveContactControlService).
  const wakeDisabledReason = !live
    ? null
    : live.effective_mode === 'ignore'
      ? 'Contact mode is ignore'
      : live.autonomy_paused
        ? 'Autonomy is paused'
        : live.effective_mode === 'observe_only'
          ? 'Contact mode is observe_only'
          : live.active_turn
            ? 'Turn already running — cancel first'
            : isComposingHoldActive
              ? 'Composing hold active — release or send first'
              : isConnectorHumanActiveRecently
                ? 'Owner active in chat recently'
                : null;

  const hasCancelableWork = Boolean(
    live &&
      (live.active_turn ||
        live.pending_burst ||
        live.pending_wakes.length > 0 ||
        live.pending_coordinator_count > 0 ||
        activeOutboundJob),
  );

  return (
    <div>
      <div>
        <CollapsibleReveal open={Boolean(liveError)} innerClassName="pb-5">
          {liveError ? <Banner tone="danger">{liveError}</Banner> : null}
        </CollapsibleReveal>

        <CollapsibleReveal open={Boolean(live && !live.connector.reachable)} innerClassName="pb-5">
          {live && !live.connector.reachable ? (
            <Banner tone="warn">
              <strong>Connector unreachable</strong> — {live.connector.error ?? 'tg-cadence /mcp/ro offline'}.
              Envoy-local runtime state, wakes, shadow drafts, and controls remain available.
            </Banner>
          ) : null}
        </CollapsibleReveal>

        <CollapsibleReveal open={Boolean(actionFeedback)} innerClassName="pb-5">
          {actionFeedback ? (
            <Banner tone={actionFeedback.tone}>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  {actionFeedback.code ? (
                    <Badge tone={actionFeedback.tone === 'danger' ? 'danger' : 'warn'} mono>
                      {actionFeedback.code}
                    </Badge>
                  ) : null}
                  <span>{actionFeedback.message}</span>
                </div>
                <button
                  type="button"
                  onClick={() => setActionFeedback(null)}
                  className="text-xs underline opacity-80 hover:opacity-100 cursor-pointer"
                >
                  Dismiss
                </button>
              </div>
            </Banner>
          ) : null}
        </CollapsibleReveal>

        <CollapsibleReveal
          open={Boolean(isTakeoverBlackoutActive && live?.takeover_blackout_until)}
          innerClassName="pb-5"
        >
          {isTakeoverBlackoutActive && live?.takeover_blackout_until ? (
            <Banner tone="warn">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="space-y-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-semibold">Takeover blackout active</span>
                    <Badge tone="warn" mono>
                      {takeoverBlackoutCountdown && takeoverBlackoutCountdown !== 'due now'
                        ? `${takeoverBlackoutCountdown} left`
                        : 'active'}
                    </Badge>
                    <Badge tone="neutral">
                      {formatTakeoverReason(live.takeover_blackout_reason)}
                    </Badge>
                  </div>
                  <div className="text-xs opacity-90">
                    Non-emergency autonomous wakes deferred until{' '}
                    {formatShortTimestamp(live.takeover_blackout_until)}. Force Wake clears this
                    blackout automatically.
                  </div>
                </div>
                <Button
                  variant="secondary"
                  size="sm"
                  className="whitespace-nowrap shrink-0"
                  loading={actionBusy === 'clear_blackout'}
                  disabled={actionBusy !== null}
                  onClick={() => void handleClearBlackout()}
                >
                  Clear Blackout
                </Button>
              </div>
            </Banner>
          ) : null}
        </CollapsibleReveal>
      </div>

      <div className="space-y-5">

      {/* Top Status, Telemetry & Controls Strip (ADR 0009 §3 Option A) */}
      {live ? (
        <Card>
          <CardBody className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex flex-wrap items-center gap-2">
                <Badge tone={stateDisplay.tone}>{stateDisplay.label}</Badge>
                {live.active_phase ? (
                  <Badge tone="accent" mono>
                    {formatTurnPhase(live.active_phase)}
                  </Badge>
                ) : null}
                {isPeerTyping ? (
                  <Badge tone="accent">Peer is typing…</Badge>
                ) : null}
                {isComposingHoldActive && live.state !== 'composing_hold' ? (
                  <Badge tone="warn">Composing hold</Badge>
                ) : null}
                {isDaemonTyping ? (
                  <Badge tone="ok">Daemon typing…</Badge>
                ) : null}
                {motorPhaseLabel ? (
                  <Badge tone="accent" mono>
                    Motor: {motorPhaseLabel}
                  </Badge>
                ) : null}
                {live.connector.reachable && live.connector.daemon_in_chat ? (
                  <Badge tone="ok" mono={viewportHoldRemainingSec !== null}>
                    {viewportHoldRemainingSec !== null
                      ? `In viewport · ${formatDurationCompact(viewportHoldRemainingSec)}`
                      : 'In viewport'}
                  </Badge>
                ) : null}
                {isConnectorHumanActiveRecently ? (
                  <Badge tone="warn">Owner active recently</Badge>
                ) : null}
                {live.warm_session && !live.warm_session.expired ? (
                  <Badge tone="ok" mono>
                    Warm cache · {live.warm_session.turn_count}t · ~
                    {live.warm_session.estimated_tokens.toLocaleString()} tok
                  </Badge>
                ) : (
                  <Badge tone="neutral">Cold session</Badge>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-2">
                {autoPoll && (!supportsEventSource || sseFallback) ? (
                  <Badge tone="warn">Polling fallback</Badge>
                ) : null}
                <Button
                  variant={autoPoll ? 'secondary' : 'ghost'}
                  size="sm"
                  className="relative overflow-hidden"
                  icon={autoPoll ? <Pause className="w-3.5 h-3.5 relative z-10" /> : <Play className="w-3.5 h-3.5 relative z-10" />}
                  title={
                    usingSse
                      ? sseConnected
                        ? 'Live updates active'
                        : 'Connecting live stream…'
                      : autoPoll
                        ? 'Live updates active (3s polling fallback)'
                        : 'Live updates paused'
                  }
                  onClick={() => {
                    setAutoPoll((v) => {
                      const next = !v;
                      if (next) {
                        setSseFallback(false);
                        setPollCycle((c) => c + 1);
                      }
                      return next;
                    });
                  }}
                >
                  {pollingFallbackActive ? (
                    <span
                      key={pollCycle}
                      aria-hidden="true"
                      className="envoy-poll-fill absolute inset-0 bg-[var(--accent)]/15 pointer-events-none"
                    />
                  ) : null}
                  <span className="relative z-10">
                    {autoPoll ? 'Live' : 'Paused'}
                  </span>
                </Button>
                <Button
                  variant="ghost"
                  size="sm"
                  icon={
                    <RefreshCw
                      key={refreshSpinKey}
                      className={`w-3.5 h-3.5 ${refreshing ? 'animate-spin' : refreshSpinKey > 0 ? 'envoy-spin-once' : ''}`}
                    />
                  }
                  onClick={() => {
                    triggerRefreshSpin();
                    if (autoPoll) {
                      setSseFallback(false);
                      setPollCycle((c) => c + 1);
                    }
                    void loadAll('manual');
                  }}
                >
                  Refresh
                </Button>
              </div>
            </div>

            {/* Focus, Patience & Session Telemetry Row */}
            <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
              <SubtlePanel className="p-3 space-y-1.5">
                <div className="flex items-center justify-between text-xs">
                  <span className="text-[var(--ink-muted)] inline-flex items-center gap-1">
                    <Flame className="w-3.5 h-3.5" />
                    Live Focus
                  </span>
                  <span className="font-mono font-semibold text-[var(--ink-primary)]">
                    {live.focus.focus.toFixed(2)}
                  </span>
                </div>
                <div className="h-2 w-full rounded-full overflow-hidden bg-[var(--surface-card)] border border-[var(--border-subtle)]">
                  <div
                    className="h-full rounded-full bg-[var(--accent)] transition-all"
                    style={{ width: `${focusPct}%` }}
                  />
                </div>
                <div className="flex justify-between text-[11px] font-mono text-[var(--ink-muted)]">
                  <span>
                    Pickup {formatDurationCompact(live.focus.min_pickup_sec)}–
                    {formatDurationCompact(live.focus.max_pickup_sec)}
                  </span>
                  <span>Hold ~{formatDurationCompact(live.focus.expected_hold_sec)}</span>
                </div>
              </SubtlePanel>

              <SubtlePanel className="p-3 space-y-1">
                <div className="flex items-center justify-between text-xs">
                  <span className="text-[var(--ink-muted)]">Typing Patience</span>
                  <span className="font-mono font-semibold text-[var(--ink-primary)]">
                    base {live.typing_patience_baseline.toFixed(2)}
                  </span>
                </div>
                <div className="text-[11px] font-mono text-[var(--ink-muted)] flex flex-wrap gap-x-3 gap-y-0.5">
                  <span>
                    last:{' '}
                    {latestDecision?.pacing_patience !== null &&
                    latestDecision?.pacing_patience !== undefined
                      ? latestDecision.pacing_patience.toFixed(2)
                      : '—'}
                  </span>
                  <span>dwell: {latestDecision?.pacing_dwell ?? '—'}</span>
                  <span>
                    hold:{' '}
                    {latestDecision?.hold_in_chat_sec !== null &&
                    latestDecision?.hold_in_chat_sec !== undefined
                      ? formatDurationCompact(latestDecision.hold_in_chat_sec)
                      : '—'}
                  </span>
                </div>
              </SubtlePanel>

              <SubtlePanel className="p-3 space-y-1">
                <div className="flex items-center justify-between text-xs">
                  <span className="text-[var(--ink-muted)]">Pending Work</span>
                  <span className="font-mono font-semibold text-[var(--ink-primary)]">
                    {live.pending_wakes.length} wake · {live.pending_drafts.length} draft
                  </span>
                </div>
                <div className="text-[11px] font-mono text-[var(--ink-muted)]">
                  {live.pending_burst
                    ? `Settling ${live.pending_burst.message_count} msg(s)${live.pending_burst.extended_by_typing ? ' (peer typing)' : ''}`
                    : nextWake
                      ? (() => {
                          const clampCause = resolveClampCause(nextWake);
                          return `Next wake: ${formatCountdown(nextWake.wake_at, nowMs) ?? 'soon'}${clampCause ? ` (${clampCause.label.toLowerCase()})` : ''}`;
                        })()
                      : 'No burst or wake queued'}
                </div>
              </SubtlePanel>
            </div>

            {/* Inline Quick Controls */}
            <div className="flex flex-wrap items-center gap-2 pt-2 border-t border-[var(--border-subtle)]">
              <div className="flex-1 min-w-[240px] flex items-center gap-2">
                <TextInput
                  aria-label="Optional Block 4 steering hint"
                  value={steeringHint}
                  maxLength={MAX_STEERING_HINT_CHARS}
                  onChange={(e) => setSteeringHint(e.target.value)}
                  placeholder="Optional one-shot Block 4 steering hint (preserves prompt cache)…"
                  className="h-8 text-xs"
                  disabled={actionBusy !== null}
                />
                <Button
                  variant="primary"
                  size="sm"
                  className="whitespace-nowrap shrink-0"
                  icon={<Zap className="w-3.5 h-3.5" />}
                  loading={actionBusy === 'wake'}
                  disabled={actionBusy !== null || wakeDisabledReason !== null}
                  title={
                    wakeDisabledReason ??
                    'Trigger immediate turn (bypasses quiet hours & takeover blackout)'
                  }
                  onClick={() => void handleForceWake()}
                >
                  Force Wake
                </Button>
              </div>

              <div className="flex items-center gap-2 shrink-0">
                <Button
                  variant="secondary"
                  size="sm"
                  className="whitespace-nowrap shrink-0"
                  icon={<Square className="w-3.5 h-3.5" />}
                  disabled={actionBusy !== null || !hasCancelableWork}
                  title="Cancel burst, pending wake, in-flight turn, and optionally outbound job without pausing"
                  onClick={() => {
                    setCancelOutboundJob(true);
                    setCancelModalOpen(true);
                  }}
                >
                  Cancel Turn
                </Button>
                <Button
                  variant="ghost"
                  size="sm"
                  className="whitespace-nowrap shrink-0"
                  icon={<Trash2 className="w-3.5 h-3.5" />}
                  loading={actionBusy === 'evict'}
                  disabled={actionBusy !== null || !live.warm_session}
                  title="Clears Envoy's warm prompt-cache session so the next turn runs a cold wake (rebuilds Block 2 style, memory, and policy)"
                  onClick={() => void handleEvictSession()}
                >
                  Evict Session
                </Button>
              </div>
            </div>
          </CardBody>
        </Card>
      ) : null}

      {/* Responsive 60/40 Split (ADR 0009 §3 Option A) */}
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-5 items-start">
        {/* Left Column (~60%): Stealth Chat Stream + Inline Shadow Draft Review */}
        <div className="lg:col-span-7 space-y-5">
          <Card>
            <CardHeader
              title="Stealth Chat Stream"
              description="Read strictly from tg-cadence's local mirror — zero read receipts and zero takeover side effects."
              actions={
                <Button
                  variant="secondary"
                  size="sm"
                  icon={masked ? <Eye className="w-3.5 h-3.5" /> : <EyeOff className="w-3.5 h-3.5" />}
                  onClick={() => setMasked((v) => !v)}
                >
                  {masked ? 'Reveal' : 'Mask'}
                </Button>
              }
            />
            <CardBody className="flex flex-col h-[560px]">
              <CollapsibleReveal
                open={Boolean(messagesError && live?.connector.reachable !== false)}
                className="shrink-0"
                innerClassName="pb-3"
              >
                {messagesError && live?.connector.reachable !== false ? (
                  <Banner tone="danger">{messagesError}</Banner>
                ) : null}
              </CollapsibleReveal>

              {hasMoreOlder ? (
                <div className="flex justify-center shrink-0 pb-3">
                  <Button
                    variant="ghost"
                    size="sm"
                    loading={loadingOlder}
                    onClick={() => void handleLoadOlder()}
                  >
                    Load older messages
                  </Button>
                </div>
              ) : null}

              {messages.length === 0 && !activeOutboundJob && !isPeerTyping ? (
                <div className="flex-1 min-h-0 flex items-center justify-center">
                <EmptyState
                  title={
                    live?.connector.reachable === false
                      ? 'Connector offline'
                      : 'No mirrored messages yet'
                  }
                  description={
                    live?.connector.reachable === false
                      ? 'Stealth chat history requires tg-cadence /mcp/ro. Envoy-local state and controls above remain active.'
                      : messagesError
                        ? 'Unable to reach tg-cadence /mcp/ro read_chat right now.'
                        : 'Once messages arrive in tg-cadence, they will appear here without emitting read receipts.'
                  }
                />
                </div>
              ) : (
                <div
                  ref={chatScrollRef}
                  className="flex-1 min-h-0 overflow-y-auto pr-1.5 pb-3 space-y-2.5"
                >
                  {messages.map((msg) => {
                    const enrich = msg.media_enrichment;
                    return (
                      <div
                        key={msg.msg_id}
                        className={`max-w-[88%] rounded-lg border px-3 py-2 space-y-1.5 ${originBubbleClasses(msg.origin)}`}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--ink-muted)]">
                          <div className="flex items-center gap-1.5">
                            <Badge
                              tone={
                                msg.origin === 'daemon'
                                  ? 'accent'
                                  : msg.origin === 'human'
                                    ? 'warn'
                                    : 'neutral'
                              }
                            >
                              {originLabel(msg.origin)}
                            </Badge>
                            <span className="font-mono">#{msg.msg_id}</span>
                            {msg.reply_to_msg_id ? (
                              <span className="font-mono">↩ #{msg.reply_to_msg_id}</span>
                            ) : null}
                          </div>
                          <div className="flex items-center gap-1.5 font-mono">
                            {msg.edited_at ? <span>edited</span> : null}
                            {msg.deleted_at ? <span>deleted</span> : null}
                            <span>{formatUnixTime(msg.timestamp)}</span>
                            <button
                              type="button"
                              aria-label={`Reply to message #${msg.msg_id}`}
                              title={`Reply to #${msg.msg_id}`}
                              onClick={() => {
                                setReplyToMsg(msg);
                                composerTextareaRef.current?.focus();
                              }}
                              className="inline-flex items-center rounded p-0.5 text-[var(--ink-muted)] hover:text-[var(--ink-primary)] hover:bg-[var(--surface-subtle)] cursor-pointer transition"
                            >
                              <CornerUpLeft className="w-3 h-3" />
                            </button>
                          </div>
                        </div>

                        <div
                          className={`text-xs whitespace-pre-wrap break-words leading-relaxed transition ${
                            masked ? 'blur-sm select-none cursor-pointer' : ''
                          }`}
                          onClick={masked ? () => setMasked(false) : undefined}
                          title={masked ? 'Click to reveal chat stream' : undefined}
                        >
                          {msg.text && msg.text.trim().length > 0 ? (
                            msg.text
                          ) : msg.media_type ? (
                            <span className="italic text-[var(--ink-muted)]">
                              [{msg.media_type}
                              {msg.media_meta?.file_name ? `: ${msg.media_meta.file_name}` : ''}]
                            </span>
                          ) : (
                            <span className="italic text-[var(--ink-muted)]">(empty message)</span>
                          )}
                        </div>

                        {enrich ? (
                          <div
                            className={`rounded border border-[var(--border-subtle)] bg-[var(--surface-subtle)]/70 px-2.5 py-1.5 text-[11px] space-y-1 ${
                              masked ? 'blur-sm select-none' : ''
                            }`}
                          >
                            <div className="flex flex-wrap items-center gap-1.5 text-[var(--ink-muted)]">
                              <Sparkles className="w-3 h-3" />
                              <span className="font-medium">
                                {enrich.media_type ?? msg.media_type ?? 'media'}
                              </span>
                              {enrich.duration_sec ? (
                                <span className="font-mono">
                                  {formatDurationCompact(enrich.duration_sec)}
                                </span>
                              ) : null}
                              {enrich.tone_note ? (
                                <Badge tone="neutral">tone: {enrich.tone_note}</Badge>
                              ) : null}
                            </div>
                            {enrich.transcript ? (
                              <div className="text-[var(--ink-primary)]">
                                <span className="text-[var(--ink-muted)]">Transcript: </span>
                                {enrich.transcript}
                              </div>
                            ) : null}
                            {enrich.summary_text ? (
                              <div className="text-[var(--ink-primary)]">
                                <span className="text-[var(--ink-muted)]">Summary: </span>
                                {enrich.summary_text}
                              </div>
                            ) : null}
                            {enrich.extracted_text ? (
                              <div className="text-[var(--ink-primary)] line-clamp-3">
                                <span className="text-[var(--ink-muted)]">Extracted: </span>
                                {enrich.extracted_text}
                              </div>
                            ) : null}
                          </div>
                        ) : null}

                        {msg.reactions && msg.reactions.length > 0 ? (
                          <div className="flex flex-wrap gap-1 pt-0.5">
                            {msg.reactions.map((r, i) => (
                              <span
                                key={i}
                                className="inline-flex items-center gap-1 rounded-full border border-[var(--border-subtle)] bg-[var(--surface-card)] px-1.5 py-0.5 text-[10px]"
                              >
                                {r.emoticon}
                                {r.count && r.count > 1 ? <span>{r.count}</span> : null}
                              </span>
                            ))}
                          </div>
                        ) : null}
                      </div>
                    );
                  })}

                  {/* Live peer typing indicator (ADR 0010 §3) */}
                  {isPeerTyping ? (
                    <div className="mr-auto max-w-[75%] rounded-lg border border-dashed border-[var(--accent-border)] bg-[var(--surface-subtle)] px-3 py-1.5 text-xs text-[var(--ink-muted)] italic">
                      Peer is typing…
                    </div>
                  ) : null}

                  {/* Active outbound job sending indicator (scrolls naturally at bottom of stream) */}
                  {activeOutboundJob ? (
                    <div className="ml-auto max-w-[88%] rounded-lg border border-dashed border-[var(--accent-border)] bg-[var(--accent-soft)]/50 px-3 py-2 space-y-1">
                      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px]">
                        <div className="flex items-center gap-1.5">
                          <Badge tone="ok">
                            {isDaemonTyping
                              ? 'Daemon typing…'
                              : `Sending (${activeOutboundJob.status})…`}
                          </Badge>
                          {motorPhaseLabel ? (
                            <Badge tone="accent" mono>
                              {motorPhaseLabel}
                            </Badge>
                          ) : null}
                        </div>
                        <span className="font-mono text-[var(--ink-muted)]">
                          {activeOutboundJob.job_id}
                        </span>
                      </div>
                      {activeOutboundJob.bubbles && activeOutboundJob.bubbles.length > 0 ? (
                        <div
                          className={`text-xs space-y-1 ${masked ? 'blur-sm select-none' : ''}`}
                        >
                          {activeOutboundJob.bubbles.map((b, i) => (
                            <div key={i} className="flex flex-wrap items-baseline gap-1.5">
                              {b.reply_to_msg_id !== null && b.reply_to_msg_id !== undefined ? (
                                <Badge tone="neutral" mono>
                                  ↩ #{b.reply_to_msg_id}
                                </Badge>
                              ) : null}
                              <p className="whitespace-pre-wrap">{b.text}</p>
                            </div>
                          ))}
                        </div>
                      ) : null}
                    </div>
                  ) : null}
                </div>
              )}

              {/* Last aborted draft callout */}
              <CollapsibleReveal open={Boolean(lastAbortedDraft)} className="shrink-0" innerClassName="pb-3">
                {lastAbortedDraft ? (
                  <Banner tone="warn">
                    <div className="space-y-1 text-xs">
                      <div className="font-medium">
                        Last outbound draft aborted ({lastAbortedDraft.status ?? 'aborted'})
                      </div>
                      {lastAbortedDraft.unsent_bubbles && lastAbortedDraft.unsent_bubbles.length > 0 ? (
                        <div className={masked ? 'blur-sm select-none' : ''}>
                          Unsent: {lastAbortedDraft.unsent_bubbles.join(' / ')}
                        </div>
                      ) : null}
                    </div>
                  </Banner>
                ) : null}
              </CollapsibleReveal>

              {/* Brief manual takeover composer (ADR 0010 §4) */}
              <div
                ref={composerBoxRef}
                onBlur={(e) => {
                  const nextTarget = e.relatedTarget as Node | null;
                  if (nextTarget && e.currentTarget.contains(nextTarget)) {
                    return;
                  }
                  setComposerFocused(false);
                  if (holdActiveLocallyRef.current) {
                    void releaseComposeHold();
                  }
                }}
                className="shrink-0 pt-3 border-t border-[var(--border-subtle)]"
              >
                <CollapsibleReveal open={isComposingHoldActive} innerClassName="pb-2">
                  <div className="flex items-center gap-1.5 rounded-md border border-[var(--warn-border)] bg-[var(--warn-soft)] px-2.5 py-1.5 text-[11px] font-medium text-[var(--warn-ink)]">
                    <Lock className="w-3 h-3 shrink-0" />
                    <span>Composing hold active — Envoy replies deferred while focused</span>
                  </div>
                </CollapsibleReveal>

                <CollapsibleReveal open={Boolean(replyToMsg)} innerClassName="pb-2">
                  {replyToMsg ? (
                    <div className="flex items-center justify-between gap-2 rounded-md border border-[var(--border-subtle)] bg-[var(--surface-subtle)] px-2.5 py-1.5 text-[11px]">
                      <div className="min-w-0 flex items-center gap-1.5">
                        <CornerUpLeft className="w-3 h-3 shrink-0 text-[var(--ink-muted)]" />
                        <span className="font-mono text-[var(--ink-muted)] shrink-0">
                          Replying to #{replyToMsg.msg_id} ({originLabel(replyToMsg.origin)})
                        </span>
                        <span
                          className={`truncate text-[var(--ink-primary)] ${
                            masked ? 'blur-sm select-none' : ''
                          }`}
                        >
                          {replyToMsg.text && replyToMsg.text.trim().length > 0
                            ? replyToMsg.text
                            : replyToMsg.media_type
                              ? `[${replyToMsg.media_type}]`
                              : '(empty message)'}
                        </span>
                      </div>
                      <button
                        type="button"
                        aria-label="Clear reply target"
                        onClick={() => setReplyToMsg(null)}
                        className="p-0.5 rounded text-[var(--ink-muted)] hover:text-[var(--ink-primary)] cursor-pointer shrink-0"
                      >
                        <X className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  ) : null}
                </CollapsibleReveal>

                <div className="space-y-2">
                  <textarea
                    ref={composerTextareaRef}
                    aria-label="Manual owner message"
                    rows={2}
                    value={composerText}
                    disabled={sendingHuman || live?.connector.reachable === false}
                    onFocus={() => setComposerFocused(true)}
                    onChange={(e) => setComposerText(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                        e.preventDefault();
                        void handleSendHuman();
                      }
                    }}
                    placeholder={
                      live?.connector.reachable === false
                        ? 'Connector offline — manual send unavailable'
                        : 'Send a brief manual reply as Owner (origin = "human")… Enter to send, Shift+Enter for newline'
                    }
                    className="w-full rounded-md border border-[var(--border-strong)] bg-[var(--surface-card)] px-3 py-2 text-xs text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] focus:outline-none focus:ring-2 focus:ring-[var(--accent)] disabled:opacity-50 resize-y"
                  />

                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="text-[11px] text-[var(--ink-muted)]">
                      {live?.autonomy_paused ? (
                        <span className="text-[var(--warn-ink)]">
                          Sending will auto-unpause this contact
                        </span>
                      ) : (
                        <span>Bypasses takeover cooldown</span>
                      )}
                    </div>

                    <Button
                      variant="primary"
                      size="sm"
                      icon={<Send className="w-3.5 h-3.5" />}
                      loading={sendingHuman}
                      disabled={
                        sendingHuman ||
                        composerText.trim().length === 0 ||
                        live?.connector.reachable === false
                      }
                      onClick={() => void handleSendHuman()}
                    >
                      Send as Owner
                    </Button>
                  </div>
                </div>
              </div>
            </CardBody>
          </Card>

          {/* Inline Shadow Draft Review Card(s) */}
          {live && live.pending_drafts.length > 0 ? (
            <div className="space-y-3">
              {live.pending_drafts.map((draft) => (
                <DraftReviewCard
                  key={draft.draft_id}
                  draft={draft}
                  busy={draftBusyId === draft.draft_id}
                  onApprove={handleApproveDraft}
                  onDiscard={handleDiscardDraft}
                />
              ))}
            </div>
          ) : null}
        </div>

        {/* Right Column (~40%): Recent Turn Events + Pending Wakes & Active Directives */}
        <div className="lg:col-span-5 space-y-5">
          {/* Recent Turn Events */}
          <Card>
            <CardHeader
              title="Recent Turn Events"
              description="Persisted turns from turn_telemetry interleaved with recent interruptions and errors."
              actions={
                live?.prompt_snapshot_available ? (
                  <Button
                    variant="secondary"
                    size="sm"
                    icon={<ArrowUpRight className="w-3.5 h-3.5" />}
                    onClick={onJumpToPrompt}
                  >
                    View in Prompt Inspector
                  </Button>
                ) : null
              }
            />
            <CardBody className="space-y-3">
              {live?.last_error ? (
                <Banner tone="danger">
                  <div className="flex items-start gap-2 text-xs">
                    <ShieldAlert className="w-4 h-4 shrink-0 mt-0.5" />
                    <div>
                      <div className="font-medium">
                        Last turn error
                        {live.last_error_at ? ` · ${formatShortTimestamp(live.last_error_at)}` : ''}
                      </div>
                      <div className="font-mono text-[11px] break-all">{live.last_error}</div>
                    </div>
                  </div>
                </Banner>
              ) : null}

              {live?.last_interruption ? (
                <Banner tone="warn">
                  <div className="flex items-start gap-2 text-xs">
                    <AlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
                    <div>
                      <div className="font-medium">
                        Last turn interruption
                        {live.last_interruption_at
                          ? ` · ${formatShortTimestamp(live.last_interruption_at)}`
                          : ''}
                      </div>
                      <div className="font-mono text-[11px] break-all">
                        {live.last_interruption}
                      </div>
                    </div>
                  </div>
                </Banner>
              ) : null}

              {live?.last_noop_reason ? (
                <SubtlePanel className="p-2.5 text-xs space-y-0.5">
                  <div className="flex items-center justify-between text-[11px] text-[var(--ink-muted)]">
                    <span className="inline-flex items-center gap-1 font-medium">
                      <AlertTriangle className="w-3.5 h-3.5" />
                      Last noop reason
                    </span>
                    {live.last_noop_at ? (
                      <span className="font-mono">{formatShortTimestamp(live.last_noop_at)}</span>
                    ) : null}
                  </div>
                  <div className="text-[var(--ink-primary)]">{live.last_noop_reason}</div>
                </SubtlePanel>
              ) : null}

              {!live || timelineEntries.length === 0 ? (
                <div className="py-6 text-center text-xs text-[var(--ink-muted)]">
                  No turns or events recorded for this contact yet.
                </div>
              ) : (
                <div className="divide-y divide-[var(--border-subtle)]">
                  {timelineEntries.map((entry) => {
                    if (entry.kind === 'event') {
                      const ev = entry.event;
                      const evTone = ev.kind === 'error' ? 'danger' : 'warn';
                      return (
                        <div key={entry.key} className="py-2.5 first:pt-0 last:pb-0 space-y-1">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex items-center gap-1.5">
                              <Badge tone={evTone}>{ev.kind}</Badge>
                              <Badge tone={evTone} mono>
                                {ev.code}
                              </Badge>
                            </div>
                            <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                              {ev.at ? formatShortTimestamp(ev.at) : '—'}
                            </span>
                          </div>
                          <div className="text-xs font-mono text-[var(--ink-primary)] break-words">
                            {ev.message}
                          </div>
                        </div>
                      );
                    }
                    const d = entry.decision;
                    return (
                      <div key={entry.key} className="py-2.5 first:pt-0 last:pb-0 space-y-1">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex flex-wrap items-center gap-1.5">
                            {resolveExecutedActions(d).map((action, idx) => (
                              <Badge key={`${action}-${idx}`} tone={resolveActionBadgeTone(action)}>
                                {action}
                              </Badge>
                            ))}
                            <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                              {d.latency_ms}ms · {d.tool_rounds}r
                            </span>
                          </div>
                          <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                            {d.created_at ? formatShortTimestamp(d.created_at) : '—'}
                          </span>
                        </div>
                        <div className="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-[11px] font-mono text-[var(--ink-muted)]">
                          <span>
                            cache{' '}
                            {formatCacheHitPct(
                              d.input_tokens,
                              d.cache_creation_input_tokens,
                              d.cache_read_input_tokens,
                            )}
                          </span>
                          {d.focus_after !== null && d.focus_after !== undefined ? (
                            <span>focus {d.focus_after.toFixed(2)}</span>
                          ) : null}
                          {d.hold_in_chat_sec !== null && d.hold_in_chat_sec !== undefined ? (
                            <span>hold {formatDurationCompact(d.hold_in_chat_sec)}</span>
                          ) : null}
                          {d.pacing_dwell ? <span>dwell {d.pacing_dwell}</span> : null}
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </CardBody>
          </Card>

          {/* Pending Wakes & Active Directives Peek */}
          <Card>
            <CardHeader
              title="Pending Wakes & Active Directives"
              description="Scheduled wake queue (showing quiet-hours and takeover-blackout clamping) and active mission directives."
            />
            <CardBody className="space-y-4">
              <div className="space-y-2">
                <div className="text-xs font-medium text-[var(--ink-primary)] inline-flex items-center gap-1.5">
                  <Clock className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
                  Pending Wakes ({live?.pending_wakes.length ?? 0})
                </div>
                {!live || live.pending_wakes.length === 0 ? (
                  <div className="text-xs text-[var(--ink-muted)]">No pending wakes scheduled.</div>
                ) : (
                  <div className="space-y-2">
                    {live.pending_wakes.map((w, idx) => {
                      const clampCause = resolveClampCause(w);
                      return (
                        <SubtlePanel key={w.id ?? idx} className="p-2.5 space-y-1 text-xs">
                          <div className="flex flex-wrap items-center justify-between gap-2">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <Badge tone={clampCause ? 'warn' : 'accent'}>
                                {w.urgency}
                              </Badge>
                              {clampCause ? (
                                <Badge tone="warn">{clampCause.label}</Badge>
                              ) : null}
                              <span className="font-mono text-[11px]">{w.reason}</span>
                            </div>
                            <span className="font-mono font-medium">
                              {formatCountdown(w.wake_at, nowMs) ?? formatShortTimestamp(w.wake_at)}
                            </span>
                          </div>
                          <div className="text-[11px] font-mono text-[var(--ink-muted)] flex flex-wrap gap-x-3">
                            <span>wake: {formatShortTimestamp(w.wake_at)}</span>
                            {clampCause && w.raw_wake_at ? (
                              <span className="text-[var(--warn-ink)]">
                                clamped from {formatShortTimestamp(w.raw_wake_at)}
                              </span>
                            ) : null}
                          </div>
                        </SubtlePanel>
                      );
                    })}
                  </div>
                )}
              </div>

              <div className="space-y-2 pt-3 border-t border-[var(--border-subtle)]">
                <div className="text-xs font-medium text-[var(--ink-primary)] inline-flex items-center gap-1.5">
                  <Check className="w-3.5 h-3.5 text-[var(--ink-muted)]" />
                  Active Directives ({live?.active_directives.length ?? 0})
                </div>
                {!live || live.active_directives.length === 0 ? (
                  <div className="text-xs text-[var(--ink-muted)]">No active directives.</div>
                ) : (
                  <div className="space-y-2">
                    {live.active_directives.map((dir) => (
                      <SubtlePanel key={dir.directive_id} className="p-2.5 space-y-1 text-xs">
                        <div className="text-[var(--ink-primary)] leading-snug">
                          {dir.instruction}
                        </div>
                        <div className="flex flex-wrap items-center gap-1.5">
                          {dir.one_shot ? <Badge tone="accent">one_shot</Badge> : null}
                          {dir.wrap_up_only ? <Badge tone="warn">wrap_up_only</Badge> : null}
                          {dir.temporary_autonomy ? <Badge tone="warn">temp_autonomy</Badge> : null}
                          {dir.deadline_at ? (
                            <Badge tone="neutral" mono>
                              due {formatShortTimestamp(dir.deadline_at)}
                            </Badge>
                          ) : null}
                        </div>
                      </SubtlePanel>
                    ))}
                  </div>
                )}
              </div>
            </CardBody>
          </Card>
        </div>
      </div>
      <Modal
        open={cancelModalOpen}
        onClose={() => setCancelModalOpen(false)}
        title="Cancel active turn & pending work?"
        description="Stops any in-flight LLM turn, unsettled incoming burst, and pending scheduled wakes for this contact without pausing future autonomy."
        footer={
          <>
            <Button variant="ghost" size="sm" onClick={() => setCancelModalOpen(false)}>
              Keep Running
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={actionBusy === 'cancel'}
              onClick={() => void handleCancelTurn()}
            >
              Cancel Turn
            </Button>
          </>
        }
      >
        <label className="inline-flex items-start gap-2 text-xs text-[var(--ink-primary)] cursor-pointer select-none">
          <Checkbox
            checked={cancelOutboundJob}
            onChange={setCancelOutboundJob}
            className="mt-0.5"
          />
          <span>
            Also cancel any active <code className="font-mono">tg-cadence</code> outbound typing /
            sending job
          </span>
        </label>
      </Modal>
      </div>
    </div>
  );
}
