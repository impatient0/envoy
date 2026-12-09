import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  ArrowDown,
  ArrowUp,
  CornerDownRight,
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
  ContactStyleProfileResponse,
  CuratedStyleExcerpt,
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
  EmptyState,
  SubtlePanel,
  TextArea,
  type BadgeTone,
} from '../../ui/primitives';

// Matches StyleProfileCuratorService.MAX_MANUAL_PRAGMATIC_NOTES (ADR 0012 §3 / Slice S4a).
const MAX_MANUAL_PRAGMATIC_NOTES = 8;
const REFRESH_POLL_INTERVAL_MS = 2000;
const MAX_REFRESH_POLL_ATTEMPTS = 20;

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

function countOwnerMessages(messages: readonly StyleCandidateMessage[]): number {
  return messages.filter((m) => m.role.toLowerCase() === 'owner').length;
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
  const pollAttemptsRef = useRef(0);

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
    async (opts: { silent?: boolean; preserveDrafts?: boolean } = {}) => {
      if (!opts.silent) {
        setLoading(true);
      }
      setError(null);
      try {
        const resp = await adminApi.getContactStyleProfile(chatId);
        setProfile(resp);
        if (!opts.preserveDrafts) {
          syncDraftsFromProfile(resp);
        }
      } catch (err) {
        setError(err instanceof AdminApiError ? err.message : 'Failed to load style profile');
      } finally {
        if (!opts.silent) {
          setLoading(false);
        }
      }
    },
    [chatId, syncDraftsFromProfile],
  );

  useEffect(() => {
    pollAttemptsRef.current = 0;
    setFeedback(null);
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

  // Poll automatically while background LLM curation is in progress.
  useEffect(() => {
    if (profile?.status !== 'refreshing') {
      pollAttemptsRef.current = 0;
      return;
    }
    if (pollAttemptsRef.current >= MAX_REFRESH_POLL_ATTEMPTS) {
      return;
    }
    const timer = window.setTimeout(() => {
      pollAttemptsRef.current += 1;
      void loadProfile({ silent: true, preserveDrafts: isDirty });
    }, REFRESH_POLL_INTERVAL_MS);
    return () => window.clearTimeout(timer);
  }, [profile?.status, profile?.updated_at, isDirty, loadProfile]);

  const handleDiscard = () => {
    if (!profile) return;
    syncDraftsFromProfile(profile);
  };

  const handleSave = async () => {
    if (!profile || !isDirty) return;
    setSaving(true);
    setSaveError(null);
    setFeedback(null);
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
    setFeedback(null);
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
    setFeedback(null);
    triggerSpin();
    try {
      pollAttemptsRef.current = 0;
      const resp = await adminApi.refreshContactStyleProfile(chatId);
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
    setFeedback(null);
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
        if (countOwnerMessages(remaining) < 1) {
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
    <div className="space-y-4">
      {feedback ? (
        <Banner tone={feedback.tone} onDismiss={() => setFeedback(null)}>
          {feedback.message}
        </Banner>
      ) : null}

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
            </span>
          }
          description="SQLite-persisted Block 2 owner voice baseline and verbatim excerpts (ADR 0012 §3). Manual edits auto-pin and evict active session cache."
          actions={
            <div className="flex flex-wrap items-center gap-1.5">
              <Button
                variant="ghost"
                size="sm"
                icon={<Settings2 className="w-3.5 h-3.5" />}
                onClick={() => navigate('/defaults')}
              >
                Curator prompt
              </Button>
              {profile.available ? (
                <Button
                  variant={profile.pinned ? 'secondary' : 'ghost'}
                  size="sm"
                  loading={pinBusy}
                  disabled={saving || refreshBusy || resetBusy}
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
                >
                  {profile.pinned ? 'Unpin' : 'Pin'}
                </Button>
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
              Style curation is running in the background for this contact. This view polls
              automatically and updates when complete.
            </Banner>
          ) : null}

          {profile.status === 'failed' ? (
            <Banner tone="warn">
              Last style curation attempt failed
              {profile.available
                ? '; the previous ready profile below is still active (fail-open).'
                : '. Ensure defaults.style_curator.model is configured and retry.'}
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
                onClick={() => navigate('/defaults')}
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
                No pragmatic notes configured. Add one below or leave empty to rely on metrics and
                verbatim excerpts.
              </div>
            ) : (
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
            )}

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
            description="Individual bubble text stays 100% verbatim from tg-cadence. You can reorder excerpts, remove whole excerpts, or trim noisy bubbles (≥ 1 owner bubble per excerpt; ≥ 1 excerpt overall)."
          />
          <CardBody className="space-y-3">
            {draftExcerpts.map((excerpt, exIdx) => {
              const ownerCount = countOwnerMessages(excerpt.messages);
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
                      const cannotTrim = isOwner && ownerCount <= 1;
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

                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving || cannotTrim}
                            aria-label={`Trim bubble #${msg.msg_id}`}
                            title={
                              cannotTrim
                                ? 'Each excerpt must retain at least 1 owner bubble'
                                : 'Trim this bubble from the excerpt'
                            }
                            onClick={() => trimBubble(exIdx, msg.msg_id)}
                            className="px-1.5 shrink-0"
                          >
                            <X className="w-3.5 h-3.5" />
                          </Button>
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
  );
}
