import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  ArrowDown,
  ArrowUp,
  CornerDownRight,
  Pencil,
  Pin,
  PinOff,
  Plus,
  RefreshCw,
  RotateCcw,
  Settings2,
  Trash2,
  Undo2,
  X,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  ContactPragmaticsResponse,
  ContactStyleProfileResponse,
  CuratedStyleExcerpt,
  PragmaticsEmojiHintUpdate,
  PragmaticsReactionHintUpdate,
  PragmaticsStickerHintUpdate,
  StyleCandidateMessage,
  StyleProfileStatus,
} from '../../api/types';
import { useRefreshSpin } from '../../hooks/useRefreshSpin';
import { ConfirmDialog, StickySaveBar } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  CollapsibleReveal,
  EmptyState,
  SubtlePanel,
  Switch,
  TextArea,
  TextInput,
  type BadgeTone,
} from '../../ui/primitives';

// Matches StyleProfileCuratorService.MAX_MANUAL_PRAGMATIC_NOTES (ADR 0012 §3 / Slice S4a).
const MAX_MANUAL_PRAGMATIC_NOTES = 8;
const REFRESH_POLL_INTERVAL_MS = 2000;
const STYLE_POLL_MAX_ATTEMPTS = 45; // 90s at 2s intervals
const PRAGMATICS_POLL_MAX_ATTEMPTS = 90; // 180s at 2s intervals

function useRefreshPolling({
  active,
  maxAttempts,
  chatId,
  onPoll,
}: {
  active: boolean;
  maxAttempts: number;
  chatId: number;
  onPoll: () => Promise<StyleProfileStatus | null>;
}) {
  const attemptsRef = useRef(0);
  const [timedOut, setTimedOut] = useState(false);
  const [runId, setRunId] = useState(0);
  const onPollRef = useRef(onPoll);
  onPollRef.current = onPoll;

  const reset = useCallback(() => {
    attemptsRef.current = 0;
    setTimedOut(false);
    setRunId((n) => n + 1);
  }, []);

  useEffect(() => {
    attemptsRef.current = 0;
    setTimedOut(false);
  }, [chatId]);

  useEffect(() => {
    if (!active) {
      attemptsRef.current = 0;
      setTimedOut(false);
      return;
    }
    if (timedOut) {
      return;
    }

    let cancelled = false;
    let timer: number | null = null;

    const scheduleNext = () => {
      if (cancelled) return;
      timer = window.setTimeout(() => {
        void (async () => {
          if (cancelled) return;
          attemptsRef.current += 1;
          const nextStatus = await onPollRef.current();
          if (cancelled || nextStatus !== 'refreshing') {
            return;
          }
          if (attemptsRef.current >= maxAttempts) {
            setTimedOut(true);
            return;
          }
          scheduleNext();
        })();
      }, REFRESH_POLL_INTERVAL_MS);
    };

    scheduleNext();

    return () => {
      cancelled = true;
      if (timer !== null) {
        window.clearTimeout(timer);
      }
    };
  }, [active, timedOut, maxAttempts, chatId, runId]);

  return { timedOut, reset };
}

function statusBadgeTone(status: StyleProfileStatus): BadgeTone {
  switch (status) {
    case 'ready':
      return 'ok';
    case 'refreshing':
      return 'accent';
    case 'failed':
      return 'danger';
    default:
      return 'neutral';
  }
}

function slotBadgeTone(slot: string): BadgeTone {
  switch (slot) {
    case 'quote_reply':
      return 'accent';
    case 'multi_bubble_reply':
      return 'ok';
    case 'owner_opener':
      return 'override';
    case 'reaction':
      return 'accent';
    default:
      return 'neutral';
  }
}

function formatPct(frac: number | null | undefined): string {
  if (typeof frac !== 'number' || !Number.isFinite(frac)) return '—';
  return `${Math.round(frac * 100)}%`;
}

function formatBubbleTimestamp(epochSec: number | null | undefined): string {
  if (typeof epochSec !== 'number' || !Number.isFinite(epochSec) || epochSec <= 0) return '';
  return formatShortTimestamp(new Date(epochSec * 1000).toISOString());
}

function hasOwnerChosenReaction(msg: StyleCandidateMessage): boolean {
  return (msg.reactions ?? []).some((r) => Boolean(r.chosen));
}

// Matches StyleProfileCuratorService.validateAndReconstructManualExcerpts (ADR 0015 §3.2).
function hasValidExcerptAnchor(messages: readonly StyleCandidateMessage[]): boolean {
  return messages.some(
    (m) => m.role.toLowerCase() === 'owner' || hasOwnerChosenReaction(m),
  );
}

function notesEqual(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i].trim() !== b[i].trim()) return false;
  }
  return true;
}

function excerptsEqual(
  a: readonly CuratedStyleExcerpt[],
  b: readonly CuratedStyleExcerpt[],
): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i].snippet_id !== b[i].snippet_id) return false;
    const aMsgs = a[i].messages;
    const bMsgs = b[i].messages;
    if (aMsgs.length !== bMsgs.length) return false;
    for (let j = 0; j < aMsgs.length; j += 1) {
      if (aMsgs[j].msg_id !== bMsgs[j].msg_id) return false;
    }
  }
  return true;
}

export function StyleProfileTab({ chatId }: { chatId: number }) {
  const navigate = useNavigate();
  const [profile, setProfile] = useState<ContactStyleProfileResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{ tone: 'ok' | 'danger'; message: string } | null>(null);

  // Editable draft state for pragmatic_notes and verbatim excerpts (bubble-trim / remove / reorder).
  const [editing, setEditing] = useState(false);
  const [draftNotes, setDraftNotes] = useState<string[]>([]);
  const [newNoteDraft, setNewNoteDraft] = useState('');
  const [draftExcerpts, setDraftExcerpts] = useState<CuratedStyleExcerpt[]>([]);

  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [pinBusy, setPinBusy] = useState(false);
  const [refreshBusy, setRefreshBusy] = useState(false);
  const [resetBusy, setResetBusy] = useState(false);
  const [confirmPinnedRefresh, setConfirmPinnedRefresh] = useState(false);
  const [confirmReset, setConfirmReset] = useState(false);

  const { spinKey, triggerSpin } = useRefreshSpin();
  const isDirtyRef = useRef(false);

  const syncDraftsFromProfile = useCallback((resp: ContactStyleProfileResponse) => {
    setDraftNotes(resp.curated?.pragmatic_notes ? [...resp.curated.pragmatic_notes] : []);
    setDraftExcerpts(
      resp.curated?.excerpts
        ? resp.curated.excerpts.map((ex) => ({ ...ex, messages: [...ex.messages] }))
        : [],
    );
    setNewNoteDraft('');
    setSaveError(null);
  }, []);

  const loadProfile = useCallback(
    async (
      opts: { silent?: boolean; preserveDrafts?: boolean | (() => boolean) } = {},
    ): Promise<ContactStyleProfileResponse | null> => {
      if (!opts.silent) {
        setLoading(true);
      }
      setError(null);
      try {
        const resp = await adminApi.getContactStyleProfile(chatId);
        setProfile(resp);
        const shouldPreserve =
          typeof opts.preserveDrafts === 'function' ? opts.preserveDrafts() : opts.preserveDrafts;
        if (!shouldPreserve) {
          syncDraftsFromProfile(resp);
        }
        return resp;
      } catch (err) {
        setError(err instanceof AdminApiError ? err.message : 'Failed to load style profile');
        return null;
      } finally {
        if (!opts.silent) {
          setLoading(false);
        }
      }
    },
    [chatId, syncDraftsFromProfile],
  );

  useEffect(() => {
    setFeedback(null);
    setEditing(false);
    void loadProfile();
  }, [loadProfile]);

  useEffect(() => {
    if (feedback?.tone !== 'ok') return;
    const timer = window.setTimeout(() => setFeedback(null), 4500);
    return () => window.clearTimeout(timer);
  }, [feedback]);

  const origNotes = useMemo(
    () => profile?.curated?.pragmatic_notes ?? [],
    [profile?.curated?.pragmatic_notes],
  );
  const origExcerpts = useMemo(
    () => profile?.curated?.excerpts ?? [],
    [profile?.curated?.excerpts],
  );
  const origExcerptById = useMemo(() => {
    const map = new Map<string, CuratedStyleExcerpt>();
    for (const ex of origExcerpts) {
      map.set(ex.snippet_id, ex);
    }
    return map;
  }, [origExcerpts]);

  const notesDirty = useMemo(
    () => Boolean(profile?.available) && !notesEqual(draftNotes, origNotes),
    [profile?.available, draftNotes, origNotes],
  );
  const excerptsDirty = useMemo(
    () => Boolean(profile?.available) && !excerptsEqual(draftExcerpts, origExcerpts),
    [profile?.available, draftExcerpts, origExcerpts],
  );
  const changedSectionsCount = (notesDirty ? 1 : 0) + (excerptsDirty ? 1 : 0);
  const isDirty = changedSectionsCount > 0;
  isDirtyRef.current = isDirty;

  // Poll automatically while background LLM curation is in progress without restarting when drafts change.
  const { timedOut: pollTimedOut, reset: resetPolling } = useRefreshPolling({
    active: !loading && !error && profile?.status === 'refreshing',
    maxAttempts: STYLE_POLL_MAX_ATTEMPTS,
    chatId,
    onPoll: async () => {
      const resp = await loadProfile({
        silent: true,
        preserveDrafts: () => isDirtyRef.current,
      });
      return resp?.status ?? null;
    },
  });

  const handleDiscard = () => {
    if (profile) {
      syncDraftsFromProfile(profile);
    }
    setEditing(false);
  };

  const handleSave = async () => {
    if (!profile || !isDirty) return;
    setSaving(true);
    setSaveError(null);
    try {
      const cleanedNotes = draftNotes.map((n) => n.trim()).filter((n) => n.length > 0);
      const payload = {
        ...(notesDirty ? { pragmatic_notes: cleanedNotes } : {}),
        ...(excerptsDirty
          ? {
              excerpts: draftExcerpts.map((ex) => ({
                snippet_id: ex.snippet_id,
                msg_ids: ex.messages.map((m) => m.msg_id),
              })),
            }
          : {}),
      };
      const updated = await adminApi.updateContactStyleProfile(chatId, payload);
      setProfile(updated);
      syncDraftsFromProfile(updated);
      setEditing(false);
      setFeedback({
        tone: 'ok',
        message: updated.pinned
          ? 'Saved style profile edits, pinned against auto-refresh, and evicted active session cache.'
          : 'Saved style profile edits and evicted active session cache.',
      });
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to save style profile');
    } finally {
      setSaving(false);
    }
  };

  const handleTogglePin = async () => {
    if (!profile || !profile.available) return;
    setPinBusy(true);
    try {
      const nextPinned = !profile.pinned;
      const updated = await adminApi.updateContactStyleProfile(chatId, { pinned: nextPinned });
      setProfile((prev) =>
        prev
          ? {
              ...updated,
              // Preserve local draft state while toggling pin.
            }
          : updated,
      );
      setFeedback({
        tone: 'ok',
        message: nextPinned
          ? 'Pinned style profile — automatic 14-day background refreshes are suppressed.'
          : 'Unpinned style profile — automatic background refreshes re-enabled.',
      });
    } catch (err) {
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to update pin state',
      });
    } finally {
      setPinBusy(false);
    }
  };

  const executeRefresh = async () => {
    setConfirmPinnedRefresh(false);
    setRefreshBusy(true);
    triggerSpin();
    try {
      const resp = await adminApi.refreshContactStyleProfile(chatId);
      resetPolling();
      setProfile(resp);
      syncDraftsFromProfile(resp);
      setFeedback({
        tone: 'ok',
        message: 'Queued manual style curation refresh — status will update automatically when complete.',
      });
    } catch (err) {
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to trigger style refresh',
      });
    } finally {
      setRefreshBusy(false);
    }
  };

  const handleRefreshClick = () => {
    if (profile?.pinned) {
      setConfirmPinnedRefresh(true);
      return;
    }
    void executeRefresh();
  };

  const handleReset = async () => {
    setResetBusy(true);
    try {
      const empty = await adminApi.deleteContactStyleProfile(chatId);
      setConfirmReset(false);
      setProfile(empty);
      syncDraftsFromProfile(empty);
      setFeedback({
        tone: 'ok',
        message: 'Reset style profile, cleared pin, and evicted active session cache.',
      });
    } catch (err) {
      setConfirmReset(false);
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to reset style profile',
      });
    } finally {
      setResetBusy(false);
    }
  };

  // Pragmatic note helpers
  const addNote = () => {
    const trimmed = newNoteDraft.trim();
    if (!trimmed || draftNotes.length >= MAX_MANUAL_PRAGMATIC_NOTES) return;
    setDraftNotes((prev) => [...prev, trimmed]);
    setNewNoteDraft('');
    setSaveError(null);
  };

  const updateNote = (index: number, value: string) => {
    setDraftNotes((prev) => prev.map((item, i) => (i === index ? value : item)));
    setSaveError(null);
  };

  const moveNote = (index: number, delta: -1 | 1) => {
    const target = index + delta;
    if (target < 0 || target >= draftNotes.length) return;
    setDraftNotes((prev) => {
      const next = [...prev];
      [next[index], next[target]] = [next[target], next[index]];
      return next;
    });
    setSaveError(null);
  };

  const removeNote = (index: number) => {
    setDraftNotes((prev) => prev.filter((_, i) => i !== index));
    setSaveError(null);
  };

  // Excerpt reorder / remove / bubble-level trim helpers
  const moveExcerpt = (index: number, delta: -1 | 1) => {
    const target = index + delta;
    if (target < 0 || target >= draftExcerpts.length) return;
    setDraftExcerpts((prev) => {
      const next = [...prev];
      [next[index], next[target]] = [next[target], next[index]];
      return next;
    });
    setSaveError(null);
  };

  const removeExcerpt = (index: number) => {
    if (draftExcerpts.length <= 1) return;
    setDraftExcerpts((prev) => prev.filter((_, i) => i !== index));
    setSaveError(null);
  };

  const trimBubble = (excerptIndex: number, msgId: number) => {
    setDraftExcerpts((prev) =>
      prev.map((ex, i) => {
        if (i !== excerptIndex) return ex;
        const remaining = ex.messages.filter((m) => m.msg_id !== msgId);
        if (!hasValidExcerptAnchor(remaining)) {
          return ex;
        }
        return { ...ex, messages: remaining };
      }),
    );
    setSaveError(null);
  };

  const restoreExcerptBubbles = (snippetId: string) => {
    const original = origExcerptById.get(snippetId);
    if (!original) return;
    setDraftExcerpts((prev) =>
      prev.map((ex) =>
        ex.snippet_id === snippetId ? { ...ex, messages: [...original.messages] } : ex,
      ),
    );
    setSaveError(null);
  };

  if (loading) {
    return (
      <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
        Loading curated style profile…
      </div>
    );
  }

  if (error || !profile) {
    return (
      <Banner
        tone="danger"
        action={
          <Button variant="secondary" size="sm" onClick={() => void loadProfile()}>
            Retry
          </Button>
        }
      >
        {error ?? 'Failed to load style profile.'}
      </Banner>
    );
  }

  const metrics = profile.metrics ?? null;
  const topEmojis = profile.curated?.top_emojis ?? [];
  const topReactions = profile.curated?.top_reactions ?? [];
  const isRefreshing = profile.status === 'refreshing';

  return (
    <div>
      <AnimatedFeedbackBanner
        feedback={feedback}
        onDismiss={() => setFeedback(null)}
        openMarginClass="mb-4"
      />
      <div className="space-y-4">

      {/* Header & Lifecycle Controls */}
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>Curated Style Profile</span>
              <Badge tone={statusBadgeTone(profile.status)} mono>
                {profile.status}
              </Badge>
              {profile.pinned ? (
                <Badge tone="override">
                  <span className="inline-flex items-center gap-1">
                    <Pin className="w-3 h-3" />
                    Pinned
                  </span>
                </Badge>
              ) : null}
              {profile.available && editing ? (
                <Badge tone="override">Editing</Badge>
              ) : null}
            </span>
          }
          description="SQLite-persisted Block 2 owner voice baseline and verbatim excerpts. Manual edits auto-pin and evict active session cache."
          actions={
            <div className="flex flex-wrap items-center gap-1.5">
              {profile.available ? (
                !editing ? (
                  <Button
                    variant="secondary"
                    size="sm"
                    disabled={saving || refreshBusy || resetBusy || pinBusy}
                    icon={<Pencil className="w-3.5 h-3.5" />}
                    onClick={() => setEditing(true)}
                  >
                    {profile.pinned ? 'Edit Pinned' : 'Pin & Customize'}
                  </Button>
                ) : (
                  <Button variant="ghost" size="sm" disabled={saving} onClick={handleDiscard}>
                    Cancel Edit
                  </Button>
                )
              ) : null}
              {profile.available ? (
                <Button
                  variant={profile.pinned ? 'secondary' : 'ghost'}
                  size="sm"
                  loading={pinBusy}
                  disabled={saving || refreshBusy || resetBusy}
                  aria-label={profile.pinned ? 'Unpin' : 'Pin'}
                  icon={
                    profile.pinned ? (
                      <PinOff className="w-3.5 h-3.5" />
                    ) : (
                      <Pin className="w-3.5 h-3.5" />
                    )
                  }
                  onClick={() => void handleTogglePin()}
                  title={
                    profile.pinned
                      ? 'Unpin to re-enable automatic 14-day background refreshes'
                      : 'Pin to freeze this profile against automatic background refreshes'
                  }
                />
              ) : null}
              <Button
                variant="secondary"
                size="sm"
                disabled={refreshBusy || saving || resetBusy}
                icon={
                  <RefreshCw
                    key={spinKey}
                    className={`w-3.5 h-3.5 ${
                      refreshBusy || isRefreshing
                        ? 'animate-spin'
                        : spinKey > 0
                          ? 'envoy-spin-once'
                          : ''
                    }`}
                  />
                }
                onClick={handleRefreshClick}
              >
                {isRefreshing ? 'Refreshing…' : 'Refresh'}
              </Button>
              {profile.status !== 'none' ? (
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={resetBusy || saving || refreshBusy}
                  icon={<RotateCcw className="w-3.5 h-3.5" />}
                  onClick={() => setConfirmReset(true)}
                >
                  Reset
                </Button>
              ) : null}
            </div>
          }
        />
        <CardBody className="space-y-3">
          {isRefreshing ? (
            <Banner tone="info">
              {pollTimedOut
                ? 'Style curation is still running in the background for this contact. Auto-polling stopped after 90s — click Refresh or reload later to check status.'
                : 'Style curation is running in the background for this contact. This view polls automatically and updates when complete.'}
            </Banner>
          ) : null}

          {profile.status === 'failed' ? (
            <Banner tone="warn">
              Last style curation attempt failed
              {profile.available
                ? '; the previous ready profile below is still active (fail-open). Check Envoy logs and connector health/version before retrying.'
                : '. Check Envoy logs, connector health/version, and defaults.style_curator.model before retrying.'}
            </Banner>
          ) : null}

          <SubtlePanel className="p-3 flex flex-wrap items-center gap-x-5 gap-y-2 text-xs">
            <div>
              <span className="text-[var(--ink-muted)]">Curator model: </span>
              <span className="font-mono font-medium text-[var(--ink-primary)]">
                {profile.curated_model || '—'}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Sampled turns: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {profile.source_sample_turns}
              </span>
            </div>
            {profile.source_latest_msg_id ? (
              <div>
                <span className="text-[var(--ink-muted)]">Latest owner msg: </span>
                <span className="font-mono text-[var(--ink-secondary)]">
                  #{profile.source_latest_msg_id}
                </span>
              </div>
            ) : null}
            {profile.curated_at ? (
              <div>
                <span className="text-[var(--ink-muted)]">Curated: </span>
                <span className="font-mono text-[var(--ink-secondary)]">
                  {formatShortTimestamp(profile.curated_at)}
                </span>
              </div>
            ) : null}
            {profile.updated_at ? (
              <div>
                <span className="text-[var(--ink-muted)]">Updated: </span>
                <span className="font-mono text-[var(--ink-secondary)]">
                  {formatShortTimestamp(profile.updated_at)}
                </span>
              </div>
            ) : null}
          </SubtlePanel>
        </CardBody>
      </Card>

      {!profile.available && !isRefreshing ? (
        <EmptyState
          title="No curated style profile yet"
          description="Envoy falls back to deterministic metrics and gap-bounded candidates until the async Style Curator runs. Click Refresh to curate now (requires defaults.style_curator.model to be configured)."
          action={
            <div className="flex items-center gap-2">
              <Button
                variant="primary"
                size="sm"
                loading={refreshBusy}
                icon={<RefreshCw className="w-3.5 h-3.5" />}
                onClick={handleRefreshClick}
              >
                Run Curation
              </Button>
              <Button
                variant="ghost"
                size="sm"
                icon={<Settings2 className="w-3.5 h-3.5" />}
                onClick={() => navigate('/defaults?tab=style')}
              >
                Open Style Curator Defaults
              </Button>
            </div>
          }
        />
      ) : null}

      {/* Deterministic Style Metrics Summary */}
      {metrics ? (
        <Card>
          <CardHeader
            title="Deterministic Style Metrics"
            description="Extracted mechanically from authentic owner turns in tg-cadence (excluding daemon replies)."
          />
          <CardBody className="space-y-3">
            <div className="grid grid-cols-2 sm:grid-cols-4 lg:grid-cols-7 gap-2.5">
              {[
                { label: 'Bubbles / turn', value: metrics.mean_bubbles.toFixed(2) },
                { label: 'Median chars', value: `${Math.round(metrics.median_bubble_chars)}` },
                { label: 'Lowercase', value: formatPct(metrics.lowercase_frac) },
                { label: 'Trailing period', value: formatPct(metrics.trailing_period_frac) },
                { label: 'Emoji rate', value: formatPct(metrics.emoji_rate) },
                { label: 'Reaction rate', value: formatPct(metrics.reaction_rate) },
                { label: 'Sticker share', value: formatPct(metrics.sticker_share) },
              ].map((stat) => (
                <SubtlePanel key={stat.label} className="p-2.5">
                  <div className="text-[11px] text-[var(--ink-muted)] truncate">{stat.label}</div>
                  <div className="mt-0.5 text-sm font-mono font-semibold text-[var(--ink-primary)]">
                    {stat.value}
                  </div>
                </SubtlePanel>
              ))}
            </div>

            {topEmojis.length > 0 || topReactions.length > 0 ? (
              <div className="flex flex-wrap items-center gap-x-6 gap-y-2 pt-1 text-xs">
                {topEmojis.length > 0 ? (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="text-[var(--ink-muted)] font-medium">Top emojis:</span>
                    {topEmojis.map((emoji) => (
                      <Badge key={emoji} tone="neutral">
                        {emoji}
                      </Badge>
                    ))}
                  </div>
                ) : null}
                {topReactions.length > 0 ? (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="text-[var(--ink-muted)] font-medium">Top reactions:</span>
                    {topReactions.map((rx) => (
                      <Badge key={rx} tone="neutral">
                        {rx}
                      </Badge>
                    ))}
                  </div>
                ) : null}
              </div>
            ) : null}
          </CardBody>
        </Card>
      ) : null}

      {/* Editable Pragmatic Notes */}
      {profile.available ? (
        <Card>
          <CardHeader
            title={
              <span className="flex items-center gap-2">
                <span>Pragmatic Voice Notes</span>
                <Badge tone="neutral" mono>
                  {draftNotes.length} / {MAX_MANUAL_PRAGMATIC_NOTES}
                </Badge>
              </span>
            }
            description="Qualitative voice and pacing habits rendered in Block 2. Free-text editable, reorderable, and filtered dynamically against the contact's active toolpack."
          />
          <CardBody className="space-y-2.5">
            {draftNotes.length === 0 ? (
              <div className="text-xs italic text-[var(--ink-muted)]">
                No pragmatic notes configured.
                {editing
                  ? ' Add one below or leave empty to rely on metrics and verbatim excerpts.'
                  : ' Click Pin & Customize to add notes.'}
              </div>
            ) : editing ? (
              <div className="space-y-2">
                {draftNotes.map((note, idx) => (
                  <div key={idx} className="flex items-start gap-2">
                    <div className="flex flex-col gap-1 pt-1 shrink-0">
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving || idx === 0}
                        aria-label={`Move note ${idx + 1} up`}
                        onClick={() => moveNote(idx, -1)}
                        className="px-1.5"
                      >
                        <ArrowUp className="w-3.5 h-3.5" />
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving || idx === draftNotes.length - 1}
                        aria-label={`Move note ${idx + 1} down`}
                        onClick={() => moveNote(idx, 1)}
                        className="px-1.5"
                      >
                        <ArrowDown className="w-3.5 h-3.5" />
                      </Button>
                    </div>
                    <TextArea
                      rows={2}
                      value={note}
                      disabled={saving}
                      aria-label={`Pragmatic note ${idx + 1}`}
                      onChange={(e) => updateNote(idx, e.target.value)}
                    />
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={saving}
                      aria-label={`Remove note ${idx + 1}`}
                      onClick={() => removeNote(idx)}
                      className="mt-1 shrink-0"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </Button>
                  </div>
                ))}
              </div>
            ) : (
              <div className="space-y-2">
                {draftNotes.map((note, idx) => (
                  <SubtlePanel
                    key={idx}
                    className="px-3.5 py-2.5 text-xs text-[var(--ink-primary)] leading-relaxed"
                  >
                    {note}
                  </SubtlePanel>
                ))}
              </div>
            )}

            {editing ? (
              <div className="flex items-start gap-2 pt-2 border-t border-[var(--border-subtle)]">
                <TextArea
                  rows={2}
                  value={newNoteDraft}
                  disabled={saving || draftNotes.length >= MAX_MANUAL_PRAGMATIC_NOTES}
                  placeholder={
                    draftNotes.length >= MAX_MANUAL_PRAGMATIC_NOTES
                      ? `Maximum of ${MAX_MANUAL_PRAGMATIC_NOTES} notes reached`
                      : 'Add a qualitative voice habit (e.g. splits playful banter across 2–3 lowercase bubbles)…'
                  }
                  aria-label="New pragmatic note"
                  onChange={(e) => setNewNoteDraft(e.target.value)}
                />
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={
                    saving ||
                    !newNoteDraft.trim() ||
                    draftNotes.length >= MAX_MANUAL_PRAGMATIC_NOTES
                  }
                  icon={<Plus className="w-3.5 h-3.5" />}
                  onClick={addNote}
                  className="mt-1 shrink-0"
                >
                  Add note
                </Button>
              </div>
            ) : null}
          </CardBody>
        </Card>
      ) : null}

      {/* Verbatim Curated Excerpts (Reorder / Remove / Bubble-Level Trim) */}
      {profile.available ? (
        <Card>
          <CardHeader
            title={
              <span className="flex items-center gap-2">
                <span>Verbatim Style Excerpts</span>
                <Badge tone="neutral" mono>
                  {draftExcerpts.length}
                </Badge>
              </span>
            }
            description="Individual bubble text stays 100% verbatim from tg-cadence. You can reorder excerpts, remove whole excerpts, or trim noisy bubbles (≥ 1 owner bubble or chosen reaction per excerpt; ≥ 1 excerpt overall)."
          />
          <CardBody className="space-y-3">
            {draftExcerpts.map((excerpt, exIdx) => {
              const origExcerpt = origExcerptById.get(excerpt.snippet_id);
              const trimmedCount = origExcerpt
                ? Math.max(0, origExcerpt.messages.length - excerpt.messages.length)
                : 0;

              return (
                <div
                  key={excerpt.snippet_id}
                  data-testid={`style-excerpt-${excerpt.snippet_id}`}
                  className="rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] overflow-hidden"
                >
                  {/* Excerpt Header */}
                  <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                        #{exIdx + 1}
                      </span>
                      <Badge tone={slotBadgeTone(excerpt.slot)} mono>
                        {excerpt.slot}
                      </Badge>
                      <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                        {excerpt.snippet_id}
                      </span>
                      <span className="text-[11px] text-[var(--ink-muted)]">
                        · {excerpt.messages.length} bubble{excerpt.messages.length === 1 ? '' : 's'}
                      </span>
                    </div>

                    {editing ? (
                      <div className="flex items-center gap-1">
                        {trimmedCount > 0 ? (
                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving}
                            icon={<Undo2 className="w-3.5 h-3.5" />}
                            onClick={() => restoreExcerptBubbles(excerpt.snippet_id)}
                          >
                            Restore {trimmedCount} trimmed
                          </Button>
                        ) : null}
                        <Button
                          variant="ghost"
                          size="sm"
                          disabled={saving || exIdx === 0}
                          aria-label={`Move excerpt ${excerpt.snippet_id} up`}
                          onClick={() => moveExcerpt(exIdx, -1)}
                          className="px-1.5"
                        >
                          <ArrowUp className="w-3.5 h-3.5" />
                        </Button>
                        <Button
                          variant="ghost"
                          size="sm"
                          disabled={saving || exIdx === draftExcerpts.length - 1}
                          aria-label={`Move excerpt ${excerpt.snippet_id} down`}
                          onClick={() => moveExcerpt(exIdx, 1)}
                          className="px-1.5"
                        >
                          <ArrowDown className="w-3.5 h-3.5" />
                        </Button>
                        <Button
                          variant="ghost"
                          size="sm"
                          disabled={saving || draftExcerpts.length <= 1}
                          aria-label={`Remove excerpt ${excerpt.snippet_id}`}
                          title={
                            draftExcerpts.length <= 1
                              ? 'Keep at least 1 excerpt (use Reset to clear the profile)'
                              : 'Remove excerpt'
                          }
                          onClick={() => removeExcerpt(exIdx)}
                          className="px-1.5"
                        >
                          <Trash2 className="w-3.5 h-3.5" />
                        </Button>
                      </div>
                    ) : null}
                  </div>

                  {/* Read-only Curator Rationale (`why`) — strictly for self-validation & debugging */}
                  {excerpt.why ? (
                    <div className="px-3.5 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]/60 text-xs text-[var(--ink-muted)] flex flex-wrap items-baseline gap-1.5">
                      <span className="text-[10px] uppercase tracking-wider font-semibold text-[var(--ink-muted)]">
                        Curator rationale:
                      </span>
                      <span className="italic text-[var(--ink-secondary)]">{excerpt.why}</span>
                    </div>
                  ) : null}

                  {/* Verbatim Messages with Bubble-Level Trim */}
                  <div className="p-3 space-y-2">
                    {excerpt.messages.map((msg) => {
                      const isOwner = msg.role.toLowerCase() === 'owner';
                      const cannotTrim = !hasValidExcerptAnchor(
                        excerpt.messages.filter((m) => m.msg_id !== msg.msg_id),
                      );
                      const ts = formatBubbleTimestamp(msg.timestamp);
                      const reactions = msg.reactions ?? [];

                      return (
                        <div
                          key={msg.msg_id}
                          data-testid={`style-bubble-${msg.msg_id}`}
                          className={[
                            'group flex items-start justify-between gap-2.5 p-2.5 rounded-[var(--radius-ctrl)] border',
                            isOwner
                              ? 'bg-[var(--surface-card)] border-[var(--border-strong)]'
                              : 'bg-[var(--surface-card)]/55 border-[var(--border-subtle)]',
                          ].join(' ')}
                        >
                          <div className="min-w-0 flex-1 space-y-1">
                            <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                              <Badge tone={isOwner ? 'accent' : 'neutral'} mono>
                                {isOwner ? 'owner (human)' : 'peer'}
                              </Badge>
                              <span className="font-mono text-[var(--ink-muted)]">
                                #{msg.msg_id}
                              </span>
                              {msg.reply_to_msg_id ? (
                                <span className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded bg-[var(--accent-soft)] text-[var(--accent)] font-mono text-[10px]">
                                  <CornerDownRight className="w-3 h-3" />
                                  reply to #{msg.reply_to_msg_id}
                                </span>
                              ) : null}
                              {msg.media_type ? (
                                <Badge tone="neutral" mono>
                                  media: {msg.media_type}
                                  {msg.sticker_emoji ? ` ${msg.sticker_emoji}` : ''}
                                </Badge>
                              ) : null}
                              {ts ? (
                                <span className="font-mono text-[var(--ink-muted)] ml-auto">
                                  {ts}
                                </span>
                              ) : null}
                            </div>

                            <div className="text-xs text-[var(--ink-primary)] whitespace-pre-wrap break-words leading-relaxed">
                              {msg.text && msg.text.length > 0 ? (
                                msg.text
                              ) : msg.media_type ? (
                                <span className="italic text-[var(--ink-muted)]">
                                  [{msg.media_type}
                                  {msg.sticker_emoji ? ` ${msg.sticker_emoji}` : ''}]
                                </span>
                              ) : (
                                <span className="italic text-[var(--ink-muted)]">[empty]</span>
                              )}
                            </div>

                            {reactions.length > 0 ? (
                              <div className="flex flex-wrap items-center gap-1 pt-0.5">
                                {reactions.map((rx, rIdx) => (
                                  <span
                                    key={`${rx.emoji}-${rIdx}`}
                                    className={[
                                      'inline-flex items-center gap-1 px-1.5 py-0.5 rounded-full border text-[11px]',
                                      rx.chosen
                                        ? 'bg-[var(--accent-soft)] border-[var(--accent)]/40 text-[var(--ink-primary)]'
                                        : 'bg-[var(--surface-subtle)] border-[var(--border-subtle)]',
                                    ].join(' ')}
                                  >
                                    <span>{rx.emoji}</span>
                                    {rx.count > 1 ? (
                                      <span className="font-mono text-[10px] text-[var(--ink-muted)]">
                                        ×{rx.count}
                                      </span>
                                    ) : null}
                                  </span>
                                ))}
                              </div>
                            ) : null}
                          </div>

                          {editing ? (
                            <Button
                              variant="ghost"
                              size="sm"
                              disabled={saving || cannotTrim}
                              aria-label={`Trim bubble #${msg.msg_id}`}
                              title={
                                cannotTrim
                                  ? 'Each excerpt must retain at least 1 owner bubble or chosen reaction'
                                  : 'Trim this bubble from the excerpt'
                              }
                              onClick={() => trimBubble(exIdx, msg.msg_id)}
                              className="px-1.5 shrink-0"
                            >
                              <X className="w-3.5 h-3.5" />
                            </Button>
                          ) : null}
                        </div>
                      );
                    })}
                  </div>
                </div>
              );
            })}
          </CardBody>
        </Card>
      ) : null}

      {/* Decoupled Per-Chat Sticker, Emoji & Reaction Pragmatics (ADR 0013 §3.4; ADR 0015 §3.4) */}
      <PragmaticsSection chatId={chatId} />

      <StickySaveBar
        changedCount={changedSectionsCount}
        saving={saving}
        error={saveError}
        onDiscard={handleDiscard}
        onSave={() => void handleSave()}
      />

      <ConfirmDialog
        open={confirmPinnedRefresh}
        title="Overwrite pinned style profile?"
        description="This contact's style profile is currently pinned. Running a manual LLM refresh will replace the curated notes and excerpts with a fresh curation (while keeping the pinned flag set) and evict any active session cache."
        confirmLabel="Refresh & Overwrite"
        loading={refreshBusy}
        onCancel={() => setConfirmPinnedRefresh(false)}
        onConfirm={() => void executeRefresh()}
      />

      <ConfirmDialog
        open={confirmReset}
        title="Reset curated style profile?"
        description="Deletes the persisted curated style profile and clears its pin for this contact, evicting any active session cache so the next turn falls back to mechanical metrics/candidates or re-curates fresh on cold wake."
        confirmLabel="Reset Profile"
        loading={resetBusy}
        onCancel={() => setConfirmReset(false)}
        onConfirm={() => void handleReset()}
      />
      </div>
    </div>
  );
}

function AnimatedFeedbackBanner({
  feedback,
  onDismiss,
  openMarginClass = 'mb-3',
}: {
  feedback: { tone: 'ok' | 'danger'; message: string } | null;
  onDismiss: () => void;
  openMarginClass?: string;
}) {
  const open = feedback !== null;
  return (
    <CollapsibleReveal open={open} className={open ? openMarginClass : 'mb-0'}>
      {feedback ? (
        <Banner tone={feedback.tone} onDismiss={onDismiss}>
          {feedback.message}
        </Banner>
      ) : null}
    </CollapsibleReveal>
  );
}

function PragmaticsSection({ chatId }: { chatId: number }) {
  const [pragmatics, setPragmatics] = useState<ContactPragmaticsResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{ tone: 'ok' | 'danger'; message: string } | null>(null);
  const [editing, setEditing] = useState(false);
  const [emojiDrafts, setEmojiDrafts] = useState<Record<string, string>>({});
  const [emojiDisabledDrafts, setEmojiDisabledDrafts] = useState<Record<string, boolean>>({});
  const [reactionDrafts, setReactionDrafts] = useState<Record<string, string>>({});
  const [reactionDisabledDrafts, setReactionDisabledDrafts] = useState<Record<string, boolean>>({});
  const [stickerWhenDrafts, setStickerWhenDrafts] = useState<Record<string, string>>({});
  const [stickerToneDrafts, setStickerToneDrafts] = useState<Record<string, string>>({});
  const [stickerDisabledDrafts, setStickerDisabledDrafts] = useState<Record<string, boolean>>({});
  const [savingHints, setSavingHints] = useState(false);
  const [saveHintsError, setSaveHintsError] = useState<string | null>(null);
  const [pinBusy, setPinBusy] = useState(false);
  const [refreshBusy, setRefreshBusy] = useState(false);
  const [resetBusy, setResetBusy] = useState(false);
  const [confirmPinnedRefresh, setConfirmPinnedRefresh] = useState(false);
  const [confirmReset, setConfirmReset] = useState(false);

  const { spinKey, triggerSpin } = useRefreshSpin();
  const hasDirtyHintsRef = useRef(false);

  const clearHintDrafts = useCallback(() => {
    setEmojiDrafts({});
    setEmojiDisabledDrafts({});
    setReactionDrafts({});
    setReactionDisabledDrafts({});
    setStickerWhenDrafts({});
    setStickerToneDrafts({});
    setStickerDisabledDrafts({});
    setSaveHintsError(null);
  }, []);

  const loadPragmatics = useCallback(
    async (
      opts: { silent?: boolean; preserveDrafts?: boolean | (() => boolean) } = {},
    ): Promise<ContactPragmaticsResponse | null> => {
      if (!opts.silent) {
        setLoading(true);
      }
      setError(null);
      try {
        const resp = await adminApi.getContactPragmatics(chatId);
        setPragmatics(resp);
        const shouldPreserve =
          typeof opts.preserveDrafts === 'function' ? opts.preserveDrafts() : opts.preserveDrafts;
        if (!shouldPreserve) {
          clearHintDrafts();
        }
        return resp;
      } catch (err) {
        setError(
          err instanceof AdminApiError
            ? err.message
            : 'Failed to load sticker, emoji & reaction pragmatics',
        );
        return null;
      } finally {
        if (!opts.silent) {
          setLoading(false);
        }
      }
    },
    [chatId, clearHintDrafts],
  );

  useEffect(() => {
    setFeedback(null);
    setEditing(false);
    void loadPragmatics();
  }, [loadPragmatics]);

  useEffect(() => {
    if (feedback?.tone !== 'ok') return;
    const timer = window.setTimeout(() => setFeedback(null), 4500);
    return () => window.clearTimeout(timer);
  }, [feedback]);

  const dirtyEmojiUpdates = useMemo(() => {
    if (!pragmatics) return [];
    const updates: PragmaticsEmojiHintUpdate[] = [];
    for (const entry of pragmatics.emojis) {
      const hasText = entry.emoji in emojiDrafts;
      const hasDisabled = entry.emoji in emojiDisabledDrafts;
      if (!hasText && !hasDisabled) continue;
      const nextText = hasText ? emojiDrafts[entry.emoji] : entry.meaning_and_register;
      const nextDisabled = hasDisabled ? emojiDisabledDrafts[entry.emoji] : Boolean(entry.disabled);
      const textChanged = nextText.trim() !== entry.meaning_and_register.trim();
      const disabledChanged = nextDisabled !== Boolean(entry.disabled);
      if (textChanged || disabledChanged) {
        updates.push({
          emoji: entry.emoji,
          ...(textChanged ? { meaning_and_register: nextText } : {}),
          ...(disabledChanged ? { disabled: nextDisabled } : {}),
        });
      }
    }
    return updates;
  }, [pragmatics, emojiDrafts, emojiDisabledDrafts]);

  const dirtyReactionUpdates = useMemo(() => {
    if (!pragmatics) return [];
    const updates: PragmaticsReactionHintUpdate[] = [];
    for (const entry of pragmatics.reactions ?? []) {
      const hasText = entry.emoji in reactionDrafts;
      const hasDisabled = entry.emoji in reactionDisabledDrafts;
      if (!hasText && !hasDisabled) continue;
      const nextText = hasText ? reactionDrafts[entry.emoji] : entry.when_to_use;
      const nextDisabled = hasDisabled ? reactionDisabledDrafts[entry.emoji] : Boolean(entry.disabled);
      const textChanged = nextText.trim() !== entry.when_to_use.trim();
      const disabledChanged = nextDisabled !== Boolean(entry.disabled);
      if (textChanged || disabledChanged) {
        updates.push({
          emoji: entry.emoji,
          ...(textChanged ? { when_to_use: nextText } : {}),
          ...(disabledChanged ? { disabled: nextDisabled } : {}),
        });
      }
    }
    return updates;
  }, [pragmatics, reactionDrafts, reactionDisabledDrafts]);

  const dirtyStickerUpdates = useMemo(() => {
    if (!pragmatics) return [];
    const updates: PragmaticsStickerHintUpdate[] = [];
    for (const sticker of pragmatics.stickers) {
      const hasWhen = sticker.sticker_id in stickerWhenDrafts;
      const hasTone = sticker.sticker_id in stickerToneDrafts;
      const hasDisabled = sticker.sticker_id in stickerDisabledDrafts;
      if (!hasWhen && !hasTone && !hasDisabled) continue;
      const nextWhen = hasWhen ? stickerWhenDrafts[sticker.sticker_id] : (sticker.when_to_use ?? '');
      const nextTone = hasTone ? stickerToneDrafts[sticker.sticker_id] : (sticker.tone ?? '');
      const nextDisabled = hasDisabled
        ? stickerDisabledDrafts[sticker.sticker_id]
        : Boolean(sticker.disabled);
      const whenChanged = nextWhen.trim() !== (sticker.when_to_use ?? '').trim();
      const toneChanged = nextTone.trim() !== (sticker.tone ?? '').trim();
      const disabledChanged = nextDisabled !== Boolean(sticker.disabled);
      if (whenChanged || toneChanged || disabledChanged) {
        updates.push({
          sticker_id: sticker.sticker_id,
          ...(whenChanged ? { when_to_use: nextWhen } : {}),
          ...(toneChanged ? { tone: nextTone } : {}),
          ...(disabledChanged ? { disabled: nextDisabled } : {}),
        });
      }
    }
    return updates;
  }, [pragmatics, stickerWhenDrafts, stickerToneDrafts, stickerDisabledDrafts]);

  const dirtyHintCount =
    dirtyEmojiUpdates.length + dirtyReactionUpdates.length + dirtyStickerUpdates.length;
  hasDirtyHintsRef.current = dirtyHintCount > 0;

  const { timedOut: pollTimedOut, reset: resetPolling } = useRefreshPolling({
    active: !loading && !error && pragmatics?.status === 'refreshing',
    maxAttempts: PRAGMATICS_POLL_MAX_ATTEMPTS,
    chatId,
    onPoll: async () => {
      const resp = await loadPragmatics({
        silent: true,
        preserveDrafts: () => hasDirtyHintsRef.current,
      });
      return resp?.status ?? null;
    },
  });

  const handleSaveHints = async () => {
    if (!pragmatics || dirtyHintCount === 0) return;
    for (const upd of dirtyEmojiUpdates) {
      if (upd.meaning_and_register !== undefined && !upd.meaning_and_register.trim()) {
        setSaveHintsError(`Usage hint for emoji ${upd.emoji} cannot be empty.`);
        return;
      }
    }
    for (const upd of dirtyReactionUpdates) {
      if (upd.when_to_use !== undefined && !upd.when_to_use.trim()) {
        setSaveHintsError(`Usage hint for reaction ${upd.emoji} cannot be empty.`);
        return;
      }
    }
    for (const upd of dirtyStickerUpdates) {
      if (upd.when_to_use !== undefined && !upd.when_to_use.trim()) {
        setSaveHintsError(`Usage hint for sticker ${upd.sticker_id} cannot be empty.`);
        return;
      }
    }
    const hadTextEdit =
      dirtyEmojiUpdates.some((u) => u.meaning_and_register !== undefined) ||
      dirtyReactionUpdates.some((u) => u.when_to_use !== undefined) ||
      dirtyStickerUpdates.some((u) => u.when_to_use !== undefined || u.tone !== undefined);
    setSavingHints(true);
    setSaveHintsError(null);
    try {
      const updated = await adminApi.updateContactPragmatics(chatId, {
        ...(dirtyStickerUpdates.length > 0 ? { stickers: dirtyStickerUpdates } : {}),
        ...(dirtyEmojiUpdates.length > 0 ? { emojis: dirtyEmojiUpdates } : {}),
        ...(dirtyReactionUpdates.length > 0 ? { reactions: dirtyReactionUpdates } : {}),
      });
      setPragmatics(updated);
      clearHintDrafts();
      setEditing(false);
      setFeedback({
        tone: 'ok',
        message:
          hadTextEdit && updated.pinned
            ? 'Saved pragmatics changes, pinned against auto-refresh, and evicted active session cache.'
            : 'Saved pragmatics changes and evicted active session cache.',
      });
    } catch (err) {
      setSaveHintsError(
        err instanceof AdminApiError ? err.message : 'Failed to save pragmatics changes',
      );
    } finally {
      setSavingHints(false);
    }
  };

  const handleTogglePin = async () => {
    if (!pragmatics) return;
    setPinBusy(true);
    try {
      const nextPinned = !pragmatics.pinned;
      const updated = await adminApi.updateContactPragmatics(chatId, { pinned: nextPinned });
      setPragmatics(updated);
      setFeedback({
        tone: 'ok',
        message: nextPinned
          ? 'Pinned sticker, emoji & reaction pragmatics — automatic background refreshes are suppressed.'
          : 'Unpinned sticker, emoji & reaction pragmatics — automatic background refreshes re-enabled.',
      });
    } catch (err) {
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to update pragmatics pin',
      });
    } finally {
      setPinBusy(false);
    }
  };

  const executeRefresh = async () => {
    setConfirmPinnedRefresh(false);
    setRefreshBusy(true);
    triggerSpin();
    try {
      const resp = await adminApi.refreshContactPragmatics(chatId);
      resetPolling();
      setPragmatics(resp);
      clearHintDrafts();
      setFeedback({
        tone: 'ok',
        message:
          'Queued manual sticker, emoji & reaction pragmatics refresh — status will update automatically when complete.',
      });
    } catch (err) {
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to trigger pragmatics refresh',
      });
    } finally {
      setRefreshBusy(false);
    }
  };

  const handleRefreshClick = () => {
    if (pragmatics?.pinned) {
      setConfirmPinnedRefresh(true);
      return;
    }
    void executeRefresh();
  };

  const handleReset = async () => {
    setResetBusy(true);
    try {
      const empty = await adminApi.deleteContactPragmatics(chatId);
      setConfirmReset(false);
      setPragmatics(empty);
      clearHintDrafts();
      setFeedback({
        tone: 'ok',
        message:
          'Reset sticker, emoji & reaction pragmatics, cleared pin, and evicted active session cache.',
      });
    } catch (err) {
      setConfirmReset(false);
      setFeedback({
        tone: 'danger',
        message: err instanceof AdminApiError ? err.message : 'Failed to reset pragmatics profile',
      });
    } finally {
      setResetBusy(false);
    }
  };

  const isRefreshing = pragmatics?.status === 'refreshing';
  const stickers = pragmatics?.stickers ?? [];
  const emojis = pragmatics?.emojis ?? [];
  const reactions = pragmatics?.reactions ?? [];
  const isEmojiDisabled = (emoji: string, persisted?: boolean) =>
    emoji in emojiDisabledDrafts ? emojiDisabledDrafts[emoji] : Boolean(persisted);
  const isReactionDisabled = (emoji: string, persisted?: boolean) =>
    emoji in reactionDisabledDrafts ? reactionDisabledDrafts[emoji] : Boolean(persisted);
  const isStickerDisabled = (stickerId: string, persisted: boolean) =>
    stickerId in stickerDisabledDrafts ? stickerDisabledDrafts[stickerId] : Boolean(persisted);
  const enabledEmojiCount = emojis.filter((e) => !isEmojiDisabled(e.emoji, e.disabled)).length;
  const enabledReactionCount = reactions.filter((r) => !isReactionDisabled(r.emoji, r.disabled)).length;
  const enabledStickerCount = stickers.filter((s) => !isStickerDisabled(s.sticker_id, s.disabled)).length;

  return (
    <section
      data-testid="pragmatics-section"
      aria-label="Sticker, Emoji and Reaction Pragmatics"
    >
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>Sticker, Emoji &amp; Reaction Pragmatics</span>
              {pragmatics ? (
                <Badge tone={statusBadgeTone(pragmatics.status)} mono>
                  {pragmatics.status}
                </Badge>
              ) : null}
              {pragmatics?.pinned ? (
                <Badge tone="override">
                  <span className="inline-flex items-center gap-1">
                    <Pin className="w-3 h-3" />
                    Pinned
                  </span>
                </Badge>
              ) : null}
              {pragmatics?.available && editing ? (
                <Badge tone="override">Editing</Badge>
              ) : null}
            </span>
          }
          description="Decoupled per-chat sticker library, inline emoji register notes, and owner reaction triggers rendered in Block 2. Usage hint edits auto-pin against background refreshes; enable/disable toggles are preserved across refreshes and applied on Save Changes."
          actions={
            pragmatics ? (
              <div className="flex flex-wrap items-center gap-1.5">
                {pragmatics.available ? (
                  !editing ? (
                    <Button
                      variant="secondary"
                      size="sm"
                      disabled={savingHints || refreshBusy || resetBusy || pinBusy}
                      aria-label={
                        pragmatics.pinned ? 'Edit pinned pragmatics' : 'Pin & Customize pragmatics'
                      }
                      icon={<Pencil className="w-3.5 h-3.5" />}
                      onClick={() => setEditing(true)}
                    >
                      {pragmatics.pinned ? 'Edit Pinned' : 'Pin & Customize'}
                    </Button>
                  ) : (
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={savingHints}
                      onClick={() => {
                        clearHintDrafts();
                        setEditing(false);
                      }}
                    >
                      Cancel Edit
                    </Button>
                  )
                ) : null}
                {pragmatics.status !== 'none' ? (
                  <Button
                    variant={pragmatics.pinned ? 'secondary' : 'ghost'}
                    size="sm"
                    loading={pinBusy}
                    disabled={savingHints || refreshBusy || resetBusy}
                    aria-label={pragmatics.pinned ? 'Unpin pragmatics' : 'Pin pragmatics'}
                    title={
                      pragmatics.pinned
                        ? 'Unpin pragmatics to re-enable automatic refreshes'
                        : 'Pin pragmatics to freeze against automatic refreshes'
                    }
                    icon={
                      pragmatics.pinned ? (
                        <PinOff className="w-3.5 h-3.5" />
                      ) : (
                        <Pin className="w-3.5 h-3.5" />
                      )
                    }
                    onClick={() => void handleTogglePin()}
                  />
                ) : null}
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={savingHints || refreshBusy || resetBusy}
                  aria-label="Refresh pragmatics"
                  icon={
                    <RefreshCw
                      key={spinKey}
                      className={`w-3.5 h-3.5 ${
                        refreshBusy || isRefreshing
                          ? 'animate-spin'
                          : spinKey > 0
                            ? 'envoy-spin-once'
                            : ''
                      }`}
                    />
                  }
                  onClick={handleRefreshClick}
                >
                  {isRefreshing ? 'Refreshing…' : 'Refresh'}
                </Button>
                {pragmatics.status !== 'none' ? (
                  <Button
                    variant="ghost"
                    size="sm"
                    disabled={savingHints || resetBusy || refreshBusy}
                    aria-label="Reset pragmatics"
                    icon={<RotateCcw className="w-3.5 h-3.5" />}
                    onClick={() => setConfirmReset(true)}
                  >
                    Reset
                  </Button>
                ) : null}
              </div>
            ) : null
          }
        />

        <CardBody>
          {loading ? (
            <div className="py-4 text-center text-xs text-[var(--ink-muted)]">
              Loading sticker, emoji &amp; reaction pragmatics…
            </div>
          ) : error || !pragmatics ? (
            <Banner
              tone="danger"
              action={
                <Button variant="secondary" size="sm" onClick={() => void loadPragmatics()}>
                  Retry
                </Button>
              }
            >
              {error ?? 'Failed to load sticker, emoji & reaction pragmatics.'}
            </Banner>
          ) : (
            <div>
              <AnimatedFeedbackBanner
                feedback={feedback}
                onDismiss={() => setFeedback(null)}
                openMarginClass="mb-3"
              />

              <div className="space-y-3">
              {isRefreshing ? (
                <Banner tone="info">
                  {pollTimedOut
                    ? 'Sticker, emoji & reaction pragmatics curation is still running in the background. Auto-polling stopped after 180s — click Refresh or reload later to check status.'
                    : 'Sticker, emoji & reaction pragmatics curation is running in the background. This section polls automatically and updates when complete.'}
                </Banner>
              ) : null}

              {pragmatics.status === 'failed' ? (
                <Banner tone="warn">
                  Last pragmatics curation attempt failed
                  {pragmatics.available
                    ? '; the previous ready catalog below is still active (fail-open). Check Envoy logs and connector health/version before retrying.'
                    : '. Check Envoy logs and connector health/version before retrying.'}
                </Banner>
              ) : null}

              <SubtlePanel className="p-3 flex flex-wrap items-center gap-x-5 gap-y-2 text-xs">
                <div>
                  <span className="text-[var(--ink-muted)]">Curator model: </span>
                  <span className="font-mono font-medium text-[var(--ink-primary)]">
                    {pragmatics.curated_model || '—'}
                  </span>
                </div>
                <div>
                  <span className="text-[var(--ink-muted)]">Sampled msgs: </span>
                  <span className="font-mono font-semibold text-[var(--ink-primary)]">
                    {pragmatics.source_sample_msgs}
                  </span>
                </div>
                {pragmatics.source_latest_msg_id ? (
                  <div>
                    <span className="text-[var(--ink-muted)]">Latest owner msg: </span>
                    <span className="font-mono text-[var(--ink-secondary)]">
                      #{pragmatics.source_latest_msg_id}
                    </span>
                  </div>
                ) : null}
                {pragmatics.curated_at ? (
                  <div>
                    <span className="text-[var(--ink-muted)]">Curated: </span>
                    <span className="font-mono text-[var(--ink-secondary)]">
                      {formatShortTimestamp(pragmatics.curated_at)}
                    </span>
                  </div>
                ) : null}
                {pragmatics.updated_at ? (
                  <div>
                    <span className="text-[var(--ink-muted)]">Updated: </span>
                    <span className="font-mono text-[var(--ink-secondary)]">
                      {formatShortTimestamp(pragmatics.updated_at)}
                    </span>
                  </div>
                ) : null}
              </SubtlePanel>

              {!pragmatics.available && !isRefreshing ? (
                <div className="rounded-[var(--radius-ctrl)] border border-dashed border-[var(--border-subtle)] p-4 text-center text-xs text-[var(--ink-muted)]">
                  {pragmatics.status === 'ready'
                    ? 'No recurring owner stickers, emojis, or reactions were found for this contact in the lookback window.'
                    : 'No sticker, emoji, or reaction pragmatics curated yet. Click Refresh to curate now (requires defaults.style_curator.pragmatics_enabled and a configured curator model).'}
                </div>
              ) : null}

              {emojis.length > 0 ? (
                <div className="space-y-2">
                  <div className="flex items-center gap-2">
                    <h4 className="text-xs font-semibold text-[var(--ink-primary)]">
                      Emoji Pragmatics
                    </h4>
                    <Badge tone="neutral" mono>
                      {enabledEmojiCount} / {emojis.length} enabled
                    </Badge>
                  </div>
                  <div className="divide-y divide-[var(--border-subtle)] rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)]">
                    {emojis.map((entry) => {
                      const draftValue =
                        entry.emoji in emojiDrafts
                          ? emojiDrafts[entry.emoji]
                          : entry.meaning_and_register;
                      const disabled = isEmojiDisabled(entry.emoji, entry.disabled);
                      return (
                        <div
                          key={entry.emoji}
                          data-testid={`pragmatics-emoji-${entry.emoji}`}
                          className={[
                            'flex items-center gap-2.5 px-3 py-2 text-xs transition-opacity',
                            disabled ? 'opacity-60' : '',
                          ].join(' ')}
                        >
                          <span className="text-base leading-none shrink-0">{entry.emoji}</span>
                          <Badge tone="neutral" mono>
                            ×{entry.owner_send_count}
                          </Badge>
                          {disabled ? <Badge tone="warn">disabled</Badge> : null}
                          <div className="flex-1 min-w-0">
                            {editing ? (
                              <TextInput
                                value={draftValue}
                                disabled={savingHints || refreshBusy || resetBusy}
                                aria-label={`Emoji ${entry.emoji} usage hint`}
                                onChange={(e) => {
                                  setEmojiDrafts((prev) => ({
                                    ...prev,
                                    [entry.emoji]: e.target.value,
                                  }));
                                  setSaveHintsError(null);
                                }}
                              />
                            ) : (
                              <div className="text-[var(--ink-primary)] leading-snug">
                                {draftValue}
                              </div>
                            )}
                          </div>
                          {editing ? (
                            <div className="shrink-0">
                              <Switch
                                ariaLabel={`Enable emoji ${entry.emoji}`}
                                checked={!disabled}
                                disabled={savingHints || refreshBusy || resetBusy}
                                onChange={(nextEnabled) => {
                                  setEmojiDisabledDrafts((prev) => ({
                                    ...prev,
                                    [entry.emoji]: !nextEnabled,
                                  }));
                                  setSaveHintsError(null);
                                }}
                              />
                            </div>
                          ) : null}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ) : null}

              {reactions.length > 0 ? (
                <div className="space-y-2">
                  <div className="flex items-center gap-2">
                    <h4 className="text-xs font-semibold text-[var(--ink-primary)]">
                      Reaction Pragmatics
                    </h4>
                    <Badge tone="neutral" mono>
                      {enabledReactionCount} / {reactions.length} enabled
                    </Badge>
                  </div>
                  <div className="divide-y divide-[var(--border-subtle)] rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)]">
                    {reactions.map((entry) => {
                      const draftValue =
                        entry.emoji in reactionDrafts
                          ? reactionDrafts[entry.emoji]
                          : entry.when_to_use;
                      const disabled = isReactionDisabled(entry.emoji, entry.disabled);
                      return (
                        <div
                          key={entry.emoji}
                          data-testid={`pragmatics-reaction-${entry.emoji}`}
                          className={[
                            'flex items-center gap-2.5 px-3 py-2 text-xs transition-opacity',
                            disabled ? 'opacity-60' : '',
                          ].join(' ')}
                        >
                          <span className="text-base leading-none shrink-0">{entry.emoji}</span>
                          <Badge tone="neutral" mono>
                            ×{entry.owner_reaction_count}
                          </Badge>
                          {disabled ? <Badge tone="warn">disabled</Badge> : null}
                          <div className="flex-1 min-w-0">
                            {editing ? (
                              <TextInput
                                value={draftValue}
                                disabled={savingHints || refreshBusy || resetBusy}
                                aria-label={`Reaction ${entry.emoji} usage hint`}
                                onChange={(e) => {
                                  setReactionDrafts((prev) => ({
                                    ...prev,
                                    [entry.emoji]: e.target.value,
                                  }));
                                  setSaveHintsError(null);
                                }}
                              />
                            ) : (
                              <div className="text-[var(--ink-primary)] leading-snug">
                                {draftValue}
                              </div>
                            )}
                          </div>
                          {editing ? (
                            <div className="shrink-0">
                              <Switch
                                ariaLabel={`Enable reaction ${entry.emoji}`}
                                checked={!disabled}
                                disabled={savingHints || refreshBusy || resetBusy}
                                onChange={(nextEnabled) => {
                                  setReactionDisabledDrafts((prev) => ({
                                    ...prev,
                                    [entry.emoji]: !nextEnabled,
                                  }));
                                  setSaveHintsError(null);
                                }}
                              />
                            </div>
                          ) : null}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ) : null}

              {stickers.length > 0 ? (
                <div className="space-y-2">
                  <div className="flex items-center gap-2">
                    <h4 className="text-xs font-semibold text-[var(--ink-primary)]">
                      Sticker Library
                    </h4>
                    <Badge tone="neutral" mono>
                      {enabledStickerCount} / {stickers.length} enabled
                    </Badge>
                  </div>
                  <div className="space-y-2">
                    {stickers.map((sticker) => {
                      const disabled = isStickerDisabled(sticker.sticker_id, sticker.disabled);
                      const whenDraft =
                        sticker.sticker_id in stickerWhenDrafts
                          ? stickerWhenDrafts[sticker.sticker_id]
                          : (sticker.when_to_use ?? '');
                      const toneDraft =
                        sticker.sticker_id in stickerToneDrafts
                          ? stickerToneDrafts[sticker.sticker_id]
                          : (sticker.tone ?? '');
                      return (
                        <div
                          key={sticker.sticker_id}
                          data-testid={`pragmatics-sticker-${sticker.sticker_id}`}
                          className={[
                            'flex items-start justify-between gap-3 rounded-[var(--radius-ctrl)] border px-3 py-2.5 transition-opacity',
                            disabled
                              ? 'border-[var(--border-subtle)] bg-[var(--surface-subtle)] opacity-60'
                              : 'border-[var(--border-subtle)] bg-[var(--surface-card)]',
                          ].join(' ')}
                        >
                          <div className="flex items-start gap-3 min-w-0 flex-1">
                            <StickerThumbnail
                              stickerId={sticker.sticker_id}
                              stickerEmoji={sticker.sticker_emoji}
                              stickerSetName={sticker.sticker_set_name}
                            />
                            <div className="min-w-0 flex-1 space-y-1.5">
                            <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                              {sticker.sticker_emoji ? (
                                <span className="text-base leading-none">
                                  {sticker.sticker_emoji}
                                </span>
                              ) : null}
                              {sticker.sticker_set_name ? (
                                <Badge tone="accent" mono>
                                  {sticker.sticker_set_name}
                                </Badge>
                              ) : null}
                              {sticker.animated ? (
                                <Badge tone="neutral" mono>
                                  animated
                                </Badge>
                              ) : null}
                              <Badge tone="neutral" mono>
                                ×{sticker.owner_send_count}
                              </Badge>
                              {disabled ? (
                                <Badge tone="warn">disabled</Badge>
                              ) : null}
                              <span className="font-mono text-[10px] text-[var(--ink-muted)] truncate">
                                {sticker.sticker_id}
                              </span>
                            </div>

                            {sticker.visual_summary ? (
                              <div className="text-xs text-[var(--ink-primary)] leading-snug">
                                {sticker.visual_summary}
                              </div>
                            ) : (
                              <div className="text-xs italic text-[var(--ink-muted)]">
                                No cached visual summary yet
                              </div>
                            )}

                            {editing ? (
                              <div className="grid grid-cols-1 sm:grid-cols-[1fr_11rem] gap-2 pt-0.5">
                                <div className="space-y-0.5">
                                  <div className="text-[10px] uppercase tracking-wider font-semibold text-[var(--ink-muted)]">
                                    Use when
                                  </div>
                                  <TextInput
                                    value={whenDraft}
                                    disabled={savingHints || refreshBusy || resetBusy}
                                    aria-label={`Sticker ${sticker.sticker_id} usage hint`}
                                    placeholder="When should Envoy send this sticker?"
                                    onChange={(e) => {
                                      setStickerWhenDrafts((prev) => ({
                                        ...prev,
                                        [sticker.sticker_id]: e.target.value,
                                      }));
                                      setSaveHintsError(null);
                                    }}
                                  />
                                </div>
                                <div className="space-y-0.5">
                                  <div className="text-[10px] uppercase tracking-wider font-semibold text-[var(--ink-muted)]">
                                    Tone
                                  </div>
                                  <TextInput
                                    value={toneDraft}
                                    disabled={savingHints || refreshBusy || resetBusy}
                                    aria-label={`Sticker ${sticker.sticker_id} tone`}
                                    placeholder="e.g. playful, ironic"
                                    onChange={(e) => {
                                      setStickerToneDrafts((prev) => ({
                                        ...prev,
                                        [sticker.sticker_id]: e.target.value,
                                      }));
                                      setSaveHintsError(null);
                                    }}
                                  />
                                </div>
                              </div>
                            ) : (
                              <div className="flex flex-wrap items-center gap-2 pt-0.5 text-xs">
                                {whenDraft ? (
                                  <span className="text-[var(--ink-secondary)]">
                                    <span className="text-[var(--ink-muted)]">Use when: </span>
                                    {whenDraft}
                                  </span>
                                ) : null}
                                {toneDraft ? <Badge tone="neutral">{toneDraft}</Badge> : null}
                              </div>
                            )}
                          </div>
                          </div>

                          {editing ? (
                            <div className="pt-0.5 shrink-0">
                              <Switch
                                ariaLabel={`Enable sticker ${sticker.sticker_id}`}
                                checked={!disabled}
                                disabled={savingHints || refreshBusy || resetBusy}
                                onChange={(nextEnabled) => {
                                  setStickerDisabledDrafts((prev) => ({
                                    ...prev,
                                    [sticker.sticker_id]: !nextEnabled,
                                  }));
                                  setSaveHintsError(null);
                                }}
                              />
                            </div>
                          ) : null}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ) : null}

              </div>

              <CollapsibleReveal open={Boolean(saveHintsError)} innerClassName="pt-3">
                {saveHintsError ? (
                  <Banner tone="danger" onDismiss={() => setSaveHintsError(null)}>
                    {saveHintsError}
                  </Banner>
                ) : null}
              </CollapsibleReveal>

              <CollapsibleReveal open={dirtyHintCount > 0} innerClassName="pt-3">
                <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--border-subtle)]">
                  <span className="text-xs text-[var(--ink-secondary)]">
                    <span className="font-mono font-semibold text-[var(--ink-primary)]">
                      {dirtyHintCount}
                    </span>{' '}
                    unsaved pragmatics change{dirtyHintCount === 1 ? '' : 's'}
                  </span>
                  <div className="flex items-center gap-2">
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={savingHints || dirtyHintCount === 0}
                      onClick={clearHintDrafts}
                    >
                      Discard
                    </Button>
                    <Button
                      variant="primary"
                      size="sm"
                      loading={savingHints}
                      disabled={dirtyHintCount === 0}
                      onClick={() => void handleSaveHints()}
                    >
                      Save Changes
                    </Button>
                  </div>
                </div>
              </CollapsibleReveal>
            </div>
          )}
        </CardBody>
      </Card>

      <ConfirmDialog
        open={confirmPinnedRefresh}
        title="Overwrite pinned pragmatics profile?"
        description="This contact's sticker, emoji & reaction pragmatics profile is currently pinned. Running a manual refresh will replace the curated entries (preserving sticker, emoji, and reaction disabled flags and keeping pinned set) and evict any active session cache."
        confirmLabel="Refresh & Overwrite"
        loading={refreshBusy}
        onCancel={() => setConfirmPinnedRefresh(false)}
        onConfirm={() => void executeRefresh()}
      />

      <ConfirmDialog
        open={confirmReset}
        title="Reset sticker, emoji & reaction pragmatics?"
        description="Deletes the persisted sticker, emoji & reaction pragmatics profile and clears its pin for this contact, evicting any active session cache so the next cold wake can re-curate fresh."
        confirmLabel="Reset Pragmatics"
        loading={resetBusy}
        onCancel={() => setConfirmReset(false)}
        onConfirm={() => void handleReset()}
      />
    </section>
  );
}

function StickerThumbnail({
  stickerId,
  stickerEmoji,
  stickerSetName,
}: {
  stickerId: string;
  stickerEmoji?: string | null;
  stickerSetName?: string | null;
}) {
  const [loaded, setLoaded] = useState(false);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    setLoaded(false);
    setFailed(false);
  }, [stickerId]);

  const altText = stickerEmoji
    ? `Sticker ${stickerEmoji}${stickerSetName ? ` (${stickerSetName})` : ''}`
    : `Sticker ${stickerId}`;

  return (
    <div
      data-testid={`sticker-thumbnail-${stickerId}`}
      className="relative w-12 h-12 shrink-0 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] flex items-center justify-center overflow-hidden select-none"
    >
      {!loaded || failed ? (
        <span
          aria-hidden={!failed}
          className={
            stickerEmoji
              ? 'text-2xl leading-none'
              : 'text-[10px] font-mono uppercase text-[var(--ink-muted)]'
          }
        >
          {stickerEmoji || 'stk'}
        </span>
      ) : null}
      {!failed ? (
        <img
          src={`/admin/api/stickers/${encodeURIComponent(stickerId)}/thumbnail`}
          loading="lazy"
          alt={altText}
          onLoad={() => setLoaded(true)}
          onError={() => {
            setLoaded(false);
            setFailed(true);
          }}
          className={`absolute inset-0 w-full h-full object-contain transition-opacity duration-200 ${
            loaded ? 'opacity-100' : 'opacity-0'
          }`}
        />
      ) : null}
    </div>
  );
}
