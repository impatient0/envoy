import { useCallback, useEffect, useMemo, useState, type CSSProperties } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  DndContext,
  KeyboardSensor,
  PointerSensor,
  closestCenter,
  useSensor,
  useSensors,
  type DragEndEvent,
} from '@dnd-kit/core';
import {
  SortableContext,
  sortableKeyboardCoordinates,
  useSortable,
  verticalListSortingStrategy,
} from '@dnd-kit/sortable';
import { CSS } from '@dnd-kit/utilities';
import {
  Activity,
  ArrowDownWideNarrow,
  ChevronRight,
  Filter,
  GripVertical,
  Search,
  Star,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  ActiveChatSummary,
  ContactSummary,
  PoliciesOverviewResponse,
} from '../../api/types';
import { useVisibilityInterval } from '../../hooks/useVisibilityInterval';
import { PauseResumeButton } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  CollapsibleReveal,
  EmptyState,
  Modal,
  Select,
  TextInput,
  type BadgeTone,
  type SelectOption,
} from '../../ui/primitives';
import { formatCountdown, formatLiveState } from '../live/liveFormatters';
import {
  CONTACT_SORT_OPTIONS,
  formatRelativeInteraction,
  formatVolumeChars,
  formatVolumeTooltip,
  isContactSortMode,
  loadStoredContactSort,
  partitionAndSortContacts,
  reorderVisibleFavorites,
  saveStoredContactSort,
  type ContactSortMode,
} from './contactsSort';

const SUMMARY_POLL_MS = 5000;
const MODE_NON_IGNORED = '__non_ignored__';
const MODE_ORDER: Record<string, number> = {
  autonomous: 0,
  shadow_draft: 1,
  observe_only: 2,
  ignore: 3,
};

function modeTone(mode: string): BadgeTone {
  switch (mode) {
    case 'autonomous':
      return 'ok';
    case 'shadow_draft':
      return 'override';
    case 'observe_only':
    default:
      return 'neutral';
  }
}

interface ContactRowProps {
  contact: ContactSummary;
  pinned: boolean;
  overrides: number;
  busy: boolean;
  live: ActiveChatSummary | undefined;
  nowMs: number;
  onToggleFavorite: (chatId: number) => void;
  onOpenContact: (chatId: number) => void;
  onOpenLive: (chatId: number) => void;
  onPauseOrResume: (contact: ContactSummary) => void;
  dragHandle?: React.ReactNode;
  rowRef?: React.Ref<HTMLDivElement>;
  rowStyle?: CSSProperties;
  isDragging?: boolean;
}

function ContactRow({
  contact,
  pinned,
  overrides,
  busy,
  live,
  nowMs,
  onToggleFavorite,
  onOpenContact,
  onOpenLive,
  onPauseOrResume,
  dragHandle,
  rowRef,
  rowStyle,
  isDragging = false,
}: ContactRowProps) {
  const isWakeOnlyState =
    live?.state === 'waiting_wake' || live?.state === 'quiet_hours_clamped';
  const liveState =
    live && !isWakeOnlyState
      ? formatLiveState(live.state, live.active_phase, live.next_pending_wake_at, nowMs)
      : null;
  const blackoutUntilMs = live?.takeover_blackout_until
    ? Date.parse(live.takeover_blackout_until)
    : Number.NaN;
  const blackoutActive = Number.isFinite(blackoutUntilMs) && blackoutUntilMs > nowMs;
  const quietHoursClamped = Boolean(
    live && (live.state === 'quiet_hours_clamped' || live.next_wake_quiet_hours_clamped),
  );
  const constraintLabel =
    quietHoursClamped && blackoutActive
      ? 'Quiet hours + takeover'
      : quietHoursClamped
        ? 'Quiet hours'
        : blackoutActive
          ? 'Takeover blackout'
          : null;
  const nearestWakeCountdown = live?.next_pending_wake_at
    ? formatCountdown(live.next_pending_wake_at, nowMs)
    : null;
  const nearestWakeLabel = nearestWakeCountdown
    ? nearestWakeCountdown === 'due now'
      ? 'Wake due'
      : `Wake in ${nearestWakeCountdown}`
    : null;
  const relativeLast = formatRelativeInteraction(contact.last_message_at);
  const fullLastTitle =
    contact.last_message_at != null
      ? new Date(contact.last_message_at * 1000).toLocaleString()
      : undefined;
  const volumeLabel = formatVolumeChars(contact.volume_7d_chars);
  const volumeTooltip = formatVolumeTooltip(
    contact.volume_7d_chars,
    contact.volume_7d_text_chars,
    contact.volume_7d_transcript_chars,
  );
  const labelName = contact.display_name || String(contact.chat_id);
  // ADR 0022 §5: Prefer fresher live summary elevation state while keeping policy_mode strictly base-mode.
  const tempAutonomyActive = live
    ? live.temporary_autonomy_active
    : contact.temporary_autonomy_active;

  return (
    <div
      ref={rowRef}
      style={rowStyle}
      data-testid={`contact-row-${contact.chat_id}`}
      className={`px-5 py-3.5 flex flex-wrap items-center justify-between gap-3 transition-colors ${
        isDragging
          ? 'bg-[var(--surface-elevated)] shadow-sm opacity-90 relative z-10'
          : 'hover:bg-[var(--surface-subtle)]/55'
      }`}
    >
      <div className="flex items-center gap-2 flex-1 min-w-[220px]">
        {dragHandle}

        <div
          onClick={() => onOpenContact(contact.chat_id)}
          className="flex-1 min-w-0 text-left space-y-1.5 cursor-pointer"
        >
          <div className="flex flex-wrap items-center gap-2">
            <span className="inline-flex items-center gap-1.5">
              <button
                type="button"
                onClick={(e) => {
                  e.stopPropagation();
                  onOpenContact(contact.chat_id);
                }}
                className="text-sm font-semibold text-[var(--ink-primary)] hover:underline text-left cursor-pointer"
              >
                {contact.display_name || `Chat ${contact.chat_id}`}
              </button>
              <button
                type="button"
                onClick={(e) => {
                  e.stopPropagation();
                  onToggleFavorite(contact.chat_id);
                }}
                aria-label={pinned ? `Unpin ${labelName}` : `Pin ${labelName}`}
                aria-pressed={pinned}
                title={pinned ? 'Unpin from favorites' : 'Pin to top'}
                className={`p-0.5 rounded transition-colors cursor-pointer shrink-0 ${
                  pinned
                    ? 'text-amber-500 hover:text-amber-600'
                    : 'text-[var(--ink-muted)] hover:text-amber-500'
                }`}
              >
                <Star className={`w-3.5 h-3.5 ${pinned ? 'fill-current' : ''}`} />
              </button>
            </span>
            <span className="text-xs font-mono text-[var(--ink-muted)]">
              {contact.username ? `@${contact.username} · ` : ''}
              {contact.chat_id}
            </span>
            {relativeLast ? (
              <span
                className="text-xs text-[var(--ink-muted)]"
                title={fullLastTitle ? `Last message: ${fullLastTitle}` : undefined}
              >
                · {relativeLast}
              </span>
            ) : null}
            <Badge tone={modeTone(contact.policy_mode)}>{contact.policy_mode}</Badge>
            {tempAutonomyActive ? (
              <Badge
                tone="warn"
                title={`Base mode: ${contact.policy_mode} · temporary autonomy active`}
              >
                temp autonomous
              </Badge>
            ) : null}
            {contact.autonomy_paused ? (
              <Badge tone="warn" title={contact.autonomy_paused_reason ?? 'Paused'}>
                Paused
              </Badge>
            ) : null}
            {live && liveState ? (
              <Badge tone={liveState.tone}>{liveState.label}</Badge>
            ) : null}
            {nearestWakeLabel ? (
              <Badge tone="accent">{nearestWakeLabel}</Badge>
            ) : null}
            {constraintLabel ? (
              <Badge
                tone="warn"
                title={
                  blackoutActive && live?.takeover_blackout_reason
                    ? `Takeover blackout (${live.takeover_blackout_reason})`
                    : constraintLabel
                }
              >
                {constraintLabel}
              </Badge>
            ) : null}
            {live && live.pending_draft_count > 0 ? (
              <Badge tone="override">
                {live.pending_draft_count} draft
                {live.pending_draft_count === 1 ? '' : 's'}
              </Badge>
            ) : null}
            {live && live.focus > 0.05 ? (
              <Badge tone="neutral" mono>
                Focus {live.focus.toFixed(2)}
              </Badge>
            ) : null}
            {volumeLabel ? (
              <Badge tone="neutral" mono title={volumeTooltip}>
                {volumeLabel}
              </Badge>
            ) : null}
          </div>

          <div className="flex flex-wrap items-center gap-1.5">
            {contact.tags.length > 0 ? (
              contact.tags.map((tag) => (
                <Badge key={tag} tone="neutral">
                  {tag}
                </Badge>
              ))
            ) : (
              <Badge tone="neutral">untagged</Badge>
            )}
            {contact.availability_windows.length > 0 ? (
              <Badge tone="neutral" mono>
                {contact.availability_windows.join(', ')}
              </Badge>
            ) : null}
            {overrides > 0 ? (
              <Badge tone="override">
                {overrides} chat override{overrides === 1 ? '' : 's'}
              </Badge>
            ) : null}
          </div>
        </div>
      </div>

      <div className="flex items-center gap-2 shrink-0">
        <Button
          variant="ghost"
          size="sm"
          icon={<Activity className="w-3.5 h-3.5" />}
          aria-label={`Live monitor for ${labelName}`}
          onClick={() => onOpenLive(contact.chat_id)}
        >
          Live
        </Button>
        <PauseResumeButton
          paused={contact.autonomy_paused}
          loading={busy}
          onClick={() => onPauseOrResume(contact)}
        />
        <Button
          variant="ghost"
          size="sm"
          aria-label={`Open ${labelName}`}
          onClick={() => onOpenContact(contact.chat_id)}
        >
          <ChevronRight className="w-4 h-4" />
        </Button>
      </div>
    </div>
  );
}

function SortablePinnedContactRow(props: Omit<ContactRowProps, 'pinned' | 'dragHandle' | 'rowRef' | 'rowStyle' | 'isDragging'>) {
  const { attributes, listeners, setNodeRef, transform, transition, isDragging } = useSortable({
    id: props.contact.chat_id,
  });
  const style: CSSProperties = {
    transform: CSS.Transform.toString(transform),
    transition,
  };
  const labelName = props.contact.display_name || String(props.contact.chat_id);

  return (
    <ContactRow
      {...props}
      pinned
      rowRef={setNodeRef}
      rowStyle={style}
      isDragging={isDragging}
      dragHandle={
        <button
          type="button"
          {...attributes}
          {...listeners}
          aria-label={`Reorder ${labelName}`}
          title="Drag to reorder favorite"
          className="p-1 -ml-1 rounded-md text-[var(--ink-muted)] hover:text-[var(--ink-primary)] cursor-grab active:cursor-grabbing touch-none shrink-0"
        >
          <GripVertical className="w-4 h-4" />
        </button>
      }
    />
  );
}

export function ContactsPage({
  policies,
  onPoliciesRefresh,
}: {
  policies: PoliciesOverviewResponse | null;
  onPoliciesRefresh: () => Promise<void>;
}) {
  const navigate = useNavigate();

  const [contacts, setContacts] = useState<ContactSummary[]>([]);
  const [favoriteChatIds, setFavoriteChatIds] = useState<number[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [search, setSearch] = useState('');
  const [tagFilter, setTagFilter] = useState('');
  const [modeFilter, setModeFilter] = useState(MODE_NON_IGNORED);
  const [sortMode, setSortMode] = useState<ContactSortMode>(loadStoredContactSort);
  const [liveOnly, setLiveOnly] = useState(false);
  const [liveByChatId, setLiveByChatId] = useState<Map<number, ActiveChatSummary>>(new Map());
  const [nowMs, setNowMs] = useState(() => Date.now());

  const [pauseTarget, setPauseTarget] = useState<ContactSummary | null>(null);
  const [pauseReason, setPauseReason] = useState('');
  const [mutatingChatId, setMutatingChatId] = useState<number | null>(null);

  const sensors = useSensors(
    useSensor(PointerSensor, { activationConstraint: { distance: 4 } }),
    useSensor(KeyboardSensor, { coordinateGetter: sortableKeyboardCoordinates }),
  );

  const loadContacts = useCallback(async (opts?: { initial?: boolean }) => {
    if (opts?.initial) {
      setLoading(true);
    }
    setError(null);
    try {
      const resp = await adminApi.listContacts({ includeUnconfigured: true });
      setContacts(resp.contacts);
      if (Array.isArray(resp.favorite_chat_ids)) {
        setFavoriteChatIds(resp.favorite_chat_ids);
      }
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to load contacts');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadContacts({ initial: true });
  }, [loadContacts]);

  const loadLiveSummary = useCallback(async () => {
    try {
      const summary = await adminApi.getLiveSummary();
      const map = new Map<number, ActiveChatSummary>();
      for (const item of summary.active_chats) {
        map.set(item.chat_id, item);
      }
      setLiveByChatId(map);
      setNowMs(Date.now());
    } catch {
      // Best-effort Envoy-local live badges; do not block contact list.
    }
  }, []);

  useEffect(() => {
    void loadLiveSummary();
  }, [loadLiveSummary]);

  useVisibilityInterval(loadLiveSummary, SUMMARY_POLL_MS, true);

  const hasActiveCountdown = useMemo(() => {
    for (const item of liveByChatId.values()) {
      if (item.takeover_blackout_until && Date.parse(item.takeover_blackout_until) > nowMs) {
        return true;
      }
      if (item.next_pending_wake_at && Date.parse(item.next_pending_wake_at) > nowMs) {
        return true;
      }
    }
    return false;
  }, [liveByChatId, nowMs]);

  const tickCountdown = useCallback(() => {
    setNowMs(Date.now());
  }, []);

  useVisibilityInterval(tickCountdown, 1000, hasActiveCountdown);

  const matchesMode = useCallback(
    (c: ContactSummary, activeMode: string) => {
      if (activeMode === MODE_NON_IGNORED) return c.policy_mode !== 'ignore';
      if (!activeMode) return true;
      return c.policy_mode === activeMode;
    },
    [],
  );

  const modeScopedContacts = useMemo(
    () => contacts.filter((c) => matchesMode(c, modeFilter)),
    [contacts, modeFilter, matchesMode],
  );

  // Dynamically derive non-empty tag & mode filter options (with live counts) from loaded contacts.
  const tagOptions = useMemo<SelectOption[]>(() => {
    const counts = new Map<string, number>();
    for (const c of modeScopedContacts) {
      for (const tag of c.tags) {
        counts.set(tag, (counts.get(tag) ?? 0) + 1);
      }
    }
    const sorted = Array.from(counts.entries()).sort((a, b) => a[0].localeCompare(b[0]));
    return [
      { value: '', label: 'All tags', count: modeScopedContacts.length },
      ...sorted.map(([tag, count]) => ({ value: tag, label: tag, count })),
    ];
  }, [modeScopedContacts]);

  const modeOptions = useMemo<SelectOption[]>(() => {
    const counts = new Map<string, number>();
    let nonIgnoredCount = 0;
    for (const c of contacts) {
      if (c.policy_mode) {
        counts.set(c.policy_mode, (counts.get(c.policy_mode) ?? 0) + 1);
        if (c.policy_mode !== 'ignore') {
          nonIgnoredCount += 1;
        }
      }
    }
    const sorted = Array.from(counts.entries()).sort((a, b) => {
      const rankA = MODE_ORDER[a[0]] ?? 99;
      const rankB = MODE_ORDER[b[0]] ?? 99;
      return rankA !== rankB ? rankA - rankB : a[0].localeCompare(b[0]);
    });
    return [
      { value: MODE_NON_IGNORED, label: 'Non-ignored', count: nonIgnoredCount },
      { value: '', label: 'All modes', count: contacts.length },
      ...sorted.map(([mode, count]) => ({ value: mode, label: mode, count })),
    ];
  }, [contacts]);

  // Clear stale filter selections if the underlying contact list changes.
  useEffect(() => {
    if (tagFilter && !tagOptions.some((o) => o.value === tagFilter)) {
      setTagFilter('');
    }
  }, [tagFilter, tagOptions]);

  useEffect(() => {
    if (
      modeFilter &&
      modeFilter !== MODE_NON_IGNORED &&
      !modeOptions.some((o) => o.value === modeFilter)
    ) {
      setModeFilter(MODE_NON_IGNORED);
    }
  }, [modeFilter, modeOptions]);

  const handleSortChange = (next: string) => {
    if (isContactSortMode(next)) {
      setSortMode(next);
      saveStoredContactSort(next);
    }
  };

  const matchesSearchAndFacets = useCallback(
    (c: ContactSummary, query: string) => {
      if (tagFilter && !c.tags.includes(tagFilter)) return false;
      if (liveOnly && !liveByChatId.has(c.chat_id)) return false;
      if (!query) return true;
      const idStr = String(c.chat_id);
      const name = (c.display_name ?? '').toLowerCase();
      const user = (c.username ?? '').toLowerCase();
      return idStr.includes(query) || name.includes(query) || user.includes(query);
    },
    [tagFilter, liveOnly, liveByChatId],
  );

  const filteredContacts = useMemo(() => {
    const q = search.trim().toLowerCase();
    return contacts.filter((c) => matchesMode(c, modeFilter) && matchesSearchAndFacets(c, q));
  }, [contacts, search, modeFilter, matchesMode, matchesSearchAndFacets]);

  const hiddenIgnoredSearchMatches = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (modeFilter !== MODE_NON_IGNORED || !q) {
      return 0;
    }
    return contacts.filter((c) => c.policy_mode === 'ignore' && matchesSearchAndFacets(c, q)).length;
  }, [contacts, search, modeFilter, matchesSearchAndFacets]);

  const { pinned: pinnedContacts, unpinned: unpinnedContacts } = useMemo(
    () => partitionAndSortContacts(filteredContacts, favoriteChatIds, sortMode),
    [filteredContacts, favoriteChatIds, sortMode],
  );

  const persistFavorites = useCallback(
    async (nextIds: number[], previousIds: number[]) => {
      setFavoriteChatIds(nextIds);
      setError(null);
      try {
        const resp = await adminApi.updateFavoriteContacts(nextIds);
        setFavoriteChatIds(resp.chat_ids);
      } catch (err) {
        setFavoriteChatIds(previousIds);
        setError(err instanceof AdminApiError ? err.message : 'Failed to update favorites');
      }
    },
    [],
  );

  const handleToggleFavorite = useCallback(
    (chatId: number) => {
      const previous = favoriteChatIds;
      const next = previous.includes(chatId)
        ? previous.filter((id) => id !== chatId)
        : [...previous, chatId];
      void persistFavorites(next, previous);
    },
    [favoriteChatIds, persistFavorites],
  );

  const handleFavoriteDragEnd = useCallback(
    (event: DragEndEvent) => {
      const { active, over } = event;
      if (!over || active.id === over.id) {
        return;
      }
      const activeId = Number(active.id);
      const overId = Number(over.id);
      const visibleIds = pinnedContacts.map((c) => c.chat_id);
      const next = reorderVisibleFavorites(favoriteChatIds, visibleIds, activeId, overId);
      if (next !== favoriteChatIds) {
        void persistFavorites(next, favoriteChatIds);
      }
    },
    [favoriteChatIds, pinnedContacts, persistFavorites],
  );

  const countChatOverrides = (chatId: number): number => {
    const scope = policies?.chat_overrides[String(chatId)];
    if (!scope) return 0;
    return scope.fields.filter((f) => f.overridden).length;
  };

  const handlePauseConfirm = async () => {
    if (!pauseTarget) return;
    setMutatingChatId(pauseTarget.chat_id);
    setError(null);
    try {
      const updated = await adminApi.pauseContact(pauseTarget.chat_id, pauseReason);
      setContacts((prev) => prev.map((c) => (c.chat_id === updated.chat_id ? updated : c)));
      setPauseTarget(null);
      setPauseReason('');
      await onPoliciesRefresh();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to pause contact');
    } finally {
      setMutatingChatId(null);
    }
  };

  const handleResume = async (chatId: number) => {
    setMutatingChatId(chatId);
    setError(null);
    try {
      const updated = await adminApi.resumeContact(chatId);
      setContacts((prev) => prev.map((c) => (c.chat_id === updated.chat_id ? updated : c)));
      await onPoliciesRefresh();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to resume contact');
    } finally {
      setMutatingChatId(null);
    }
  };

  const handlePauseOrResume = (contact: ContactSummary) => {
    if (contact.autonomy_paused) {
      void handleResume(contact.chat_id);
    } else {
      setPauseTarget(contact);
      setPauseReason('');
    }
  };

  return (
    <div className="space-y-4">
      <Card>
        <CardHeader
          title="Contacts"
          description="Inspect resolved per-chat policies, manage tags & autonomy pauses, and configure chat-level overrides."
          actions={<Badge tone="neutral" mono>{filteredContacts.length} shown</Badge>}
        />

        <CardBody className="space-y-4 pb-4">
          <div className="flex flex-wrap items-center gap-2.5">
            <div className="relative flex-1 min-w-[215px] max-w-xs">
              <Search className="w-3.5 h-3.5 text-[var(--ink-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
              <TextInput
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                placeholder="Name, @username, or chat_id…"
                aria-label="Search contacts"
                className="pl-8 h-8 text-xs"
              />
            </div>

            <Select
              ariaLabel="Filter by tag"
              size="sm"
              icon={<Filter className="w-3.5 h-3.5" />}
              value={tagFilter}
              options={tagOptions}
              onChange={setTagFilter}
              className="min-w-[132px]"
            />

            <Select
              ariaLabel="Filter by mode"
              size="sm"
              icon={<Filter className="w-3.5 h-3.5" />}
              value={modeFilter}
              options={modeOptions}
              onChange={setModeFilter}
              className="min-w-[144px]"
            />

            <Select
              ariaLabel="Sort contacts"
              size="sm"
              icon={<ArrowDownWideNarrow className="w-3.5 h-3.5" />}
              value={sortMode}
              options={CONTACT_SORT_OPTIONS}
              onChange={handleSortChange}
              className="min-w-[148px]"
            />

            <Button
              variant={liveOnly ? 'primary' : 'secondary'}
              size="sm"
              aria-pressed={liveOnly}
              icon={<Activity className="w-3.5 h-3.5" />}
              onClick={() => setLiveOnly((v) => !v)}
            >
              Live / Active
              {liveByChatId.size > 0 ? ` (${liveByChatId.size})` : ''}
            </Button>
          </div>

          <CollapsibleReveal open={Boolean(error)} innerClassName="pt-3">
            {error ? <Banner tone="danger">{error}</Banner> : null}
          </CollapsibleReveal>
        </CardBody>

        <div className="border-t border-[var(--border-subtle)]">
          {loading ? (
            <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
              Loading contacts…
            </div>
          ) : filteredContacts.length === 0 ? (
            <div className="p-5">
              {hiddenIgnoredSearchMatches > 0 ? (
                <EmptyState
                  title={`No non-ignored contacts match "${search.trim()}"`}
                  description={`${hiddenIgnoredSearchMatches} ignored contact${
                    hiddenIgnoredSearchMatches === 1 ? ' matches' : 's match'
                  } "${search.trim()}".`}
                  action={
                    <Button variant="secondary" size="sm" onClick={() => setModeFilter('')}>
                      Show ignored
                    </Button>
                  }
                />
              ) : (
                <EmptyState
                  title="No matching contacts"
                  description="Try adjusting your search query or switching the mode filter to 'All modes' or 'ignore' to view hidden Telegram dialogs."
                />
              )}
            </div>
          ) : (
            <div>
              {pinnedContacts.length > 0 ? (
                <div>
                  <div className="px-5 py-1.5 bg-[var(--surface-subtle)]/70 border-b border-[var(--border-subtle)] flex items-center justify-between text-[11px] font-medium uppercase tracking-wider text-[var(--ink-muted)]">
                    <span>Pinned · {pinnedContacts.length}</span>
                    <span className="normal-case tracking-normal font-normal">Drag to reorder</span>
                  </div>
                  <DndContext
                    sensors={sensors}
                    collisionDetection={closestCenter}
                    onDragEnd={handleFavoriteDragEnd}
                  >
                    <SortableContext
                      items={pinnedContacts.map((c) => c.chat_id)}
                      strategy={verticalListSortingStrategy}
                    >
                      <div className="divide-y divide-[var(--border-subtle)]">
                        {pinnedContacts.map((contact) => (
                          <SortablePinnedContactRow
                            key={contact.chat_id}
                            contact={contact}
                            overrides={countChatOverrides(contact.chat_id)}
                            busy={mutatingChatId === contact.chat_id}
                            live={liveByChatId.get(contact.chat_id)}
                            nowMs={nowMs}
                            onToggleFavorite={handleToggleFavorite}
                            onOpenContact={(id) => navigate(`/contacts/${id}`)}
                            onOpenLive={(id) => navigate(`/contacts/${id}?tab=live`)}
                            onPauseOrResume={handlePauseOrResume}
                          />
                        ))}
                      </div>
                    </SortableContext>
                  </DndContext>
                </div>
              ) : null}

              {unpinnedContacts.length > 0 ? (
                <div className={pinnedContacts.length > 0 ? 'border-t border-[var(--border-subtle)]' : ''}>
                  {pinnedContacts.length > 0 ? (
                    <div className="px-5 py-1.5 bg-[var(--surface-subtle)]/70 border-b border-[var(--border-subtle)] text-[11px] font-medium uppercase tracking-wider text-[var(--ink-muted)]">
                      Contacts · {unpinnedContacts.length}
                    </div>
                  ) : null}
                  <div className="divide-y divide-[var(--border-subtle)]">
                    {unpinnedContacts.map((contact) => (
                      <ContactRow
                        key={contact.chat_id}
                        contact={contact}
                        pinned={false}
                        overrides={countChatOverrides(contact.chat_id)}
                        busy={mutatingChatId === contact.chat_id}
                        live={liveByChatId.get(contact.chat_id)}
                        nowMs={nowMs}
                        onToggleFavorite={handleToggleFavorite}
                        onOpenContact={(id) => navigate(`/contacts/${id}`)}
                        onOpenLive={(id) => navigate(`/contacts/${id}?tab=live`)}
                        onPauseOrResume={handlePauseOrResume}
                      />
                    ))}
                  </div>
                </div>
              ) : null}

              {hiddenIgnoredSearchMatches > 0 ? (
                <div className="border-t border-[var(--border-subtle)] bg-[var(--surface-subtle)]/40 px-5 py-2.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[var(--ink-muted)]">
                  <span>
                    {hiddenIgnoredSearchMatches} ignored contact
                    {hiddenIgnoredSearchMatches === 1 ? ' also matches' : 's also match'} &ldquo;{search.trim()}&rdquo;
                  </span>
                  <Button variant="ghost" size="sm" onClick={() => setModeFilter('')}>
                    Show ignored
                  </Button>
                </div>
              ) : null}
            </div>
          )}
        </div>
      </Card>

      <Modal
        open={pauseTarget !== null}
        onClose={() => setPauseTarget(null)}
        title={`Pause autonomy for ${pauseTarget?.display_name || pauseTarget?.chat_id}?`}
        description="Cancels pending Envoy wakes and outbound tg-cadence jobs until resumed."
        footer={
          <>
            <Button variant="ghost" size="sm" onClick={() => setPauseTarget(null)}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={pauseTarget !== null && mutatingChatId === pauseTarget.chat_id}
              onClick={handlePauseConfirm}
            >
              Pause Autonomy
            </Button>
          </>
        }
      >
        <div className="space-y-1.5">
          <label
            htmlFor="pause-reason-input"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Reason (optional)
          </label>
          <TextInput
            id="pause-reason-input"
            value={pauseReason}
            onChange={(e) => setPauseReason(e.target.value)}
            placeholder='e.g. handling manually (defaults to "Paused by admin")'
          />
        </div>
      </Modal>
    </div>
  );
}
