import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Activity, ChevronRight, Search } from 'lucide-react';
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
  EmptyState,
  Modal,
  Select,
  TextInput,
  type BadgeTone,
  type SelectOption,
} from '../../ui/primitives';
import { formatLiveState } from '../live/liveFormatters';

const SUMMARY_POLL_MS = 5000;

function modeTone(mode: string): BadgeTone {
  switch (mode) {
    case 'autonomous':
      return 'ok';
    case 'shadow_draft':
    case 'observe_only':
      return 'accent';
    default:
      return 'neutral';
  }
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
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [search, setSearch] = useState('');
  const [tagFilter, setTagFilter] = useState('');
  const [modeFilter, setModeFilter] = useState('');
  const [pausedOnly, setPausedOnly] = useState(false);
  const [liveOnly, setLiveOnly] = useState(false);
  const [includeUnconfigured, setIncludeUnconfigured] = useState(false);
  const [liveByChatId, setLiveByChatId] = useState<Map<number, ActiveChatSummary>>(new Map());

  const [pauseTarget, setPauseTarget] = useState<ContactSummary | null>(null);
  const [pauseReason, setPauseReason] = useState('');
  const [mutatingChatId, setMutatingChatId] = useState<number | null>(null);

  const loadContacts = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const resp = await adminApi.listContacts({ includeUnconfigured });
      setContacts(resp.contacts);
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to load contacts');
    } finally {
      setLoading(false);
    }
  }, [includeUnconfigured]);

  useEffect(() => {
    void loadContacts();
  }, [loadContacts]);

  const loadLiveSummary = useCallback(async () => {
    try {
      const summary = await adminApi.getLiveSummary();
      const map = new Map<number, ActiveChatSummary>();
      for (const item of summary.active_chats) {
        map.set(item.chat_id, item);
      }
      setLiveByChatId(map);
    } catch {
      // Best-effort Envoy-local live badges; do not block contact list.
    }
  }, []);

  useEffect(() => {
    void loadLiveSummary();
  }, [loadLiveSummary]);

  useVisibilityInterval(loadLiveSummary, SUMMARY_POLL_MS, true);

  // Dynamically derive non-empty tag & mode filter options (with live counts) from loaded contacts.
  const tagOptions = useMemo<SelectOption[]>(() => {
    const counts = new Map<string, number>();
    for (const c of contacts) {
      for (const tag of c.tags) {
        counts.set(tag, (counts.get(tag) ?? 0) + 1);
      }
    }
    const sorted = Array.from(counts.entries()).sort((a, b) => a[0].localeCompare(b[0]));
    return [
      { value: '', label: 'All tags', count: contacts.length },
      ...sorted.map(([tag, count]) => ({ value: tag, label: tag, count })),
    ];
  }, [contacts]);

  const modeOptions = useMemo<SelectOption[]>(() => {
    const counts = new Map<string, number>();
    for (const c of contacts) {
      if (c.policy_mode) {
        counts.set(c.policy_mode, (counts.get(c.policy_mode) ?? 0) + 1);
      }
    }
    const sorted = Array.from(counts.entries()).sort((a, b) => a[0].localeCompare(b[0]));
    return [
      { value: '', label: 'All modes', count: contacts.length },
      ...sorted.map(([mode, count]) => ({ value: mode, label: mode, count })),
    ];
  }, [contacts]);

  // Clear stale filter selections if the underlying contact list changes (e.g. toggling includeUnconfigured).
  useEffect(() => {
    if (tagFilter && !tagOptions.some((o) => o.value === tagFilter)) {
      setTagFilter('');
    }
  }, [tagFilter, tagOptions]);

  useEffect(() => {
    if (modeFilter && !modeOptions.some((o) => o.value === modeFilter)) {
      setModeFilter('');
    }
  }, [modeFilter, modeOptions]);

  const filteredContacts = useMemo(() => {
    const q = search.trim().toLowerCase();
    return contacts.filter((c) => {
      if (tagFilter && !c.tags.includes(tagFilter)) return false;
      if (modeFilter && c.policy_mode !== modeFilter) return false;
      if (pausedOnly && !c.autonomy_paused) return false;
      if (liveOnly && !liveByChatId.has(c.chat_id)) return false;
      if (!q) return true;
      const idStr = String(c.chat_id);
      const name = (c.display_name ?? '').toLowerCase();
      const user = (c.username ?? '').toLowerCase();
      return idStr.includes(q) || name.includes(q) || user.includes(q);
    });
  }, [contacts, search, tagFilter, modeFilter, pausedOnly, liveOnly, liveByChatId]);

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
            <div className="relative flex-1 min-w-[200px] max-w-xs">
              <Search className="w-3.5 h-3.5 text-[var(--ink-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
              <TextInput
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                placeholder="Search name, @username, or chat_id…"
                aria-label="Search contacts"
                className="pl-8 h-8 text-xs"
              />
            </div>

            <Select
              ariaLabel="Filter by tag"
              size="sm"
              value={tagFilter}
              options={tagOptions}
              onChange={setTagFilter}
              className="min-w-[132px]"
            />

            <Select
              ariaLabel="Filter by mode"
              size="sm"
              value={modeFilter}
              options={modeOptions}
              onChange={setModeFilter}
              className="min-w-[144px]"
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

            <Button
              variant={pausedOnly ? 'primary' : 'secondary'}
              size="sm"
              aria-pressed={pausedOnly}
              onClick={() => setPausedOnly((v) => !v)}
            >
              Paused only
            </Button>

            <Button
              variant={includeUnconfigured ? 'primary' : 'secondary'}
              size="sm"
              aria-pressed={includeUnconfigured}
              onClick={() => setIncludeUnconfigured((v) => !v)}
            >
              Include unconfigured
            </Button>
          </div>

          {error ? <Banner tone="danger">{error}</Banner> : null}
        </CardBody>

        <div className="border-t border-[var(--border-subtle)]">
          {loading ? (
            <div className="py-12 text-center text-xs text-[var(--ink-muted)]">
              Loading contacts…
            </div>
          ) : filteredContacts.length === 0 ? (
            <div className="p-5">
              <EmptyState
                title="No matching contacts"
                description="Try adjusting your search query or enabling 'Include unconfigured' to view untagged Telegram dialogs."
              />
            </div>
          ) : (
            <div className="divide-y divide-[var(--border-subtle)]">
              {filteredContacts.map((contact) => {
                const overrides = countChatOverrides(contact.chat_id);
                const busy = mutatingChatId === contact.chat_id;
                const live = liveByChatId.get(contact.chat_id);
                const liveState = live
                  ? formatLiveState(live.state, live.active_phase, live.next_pending_wake_at)
                  : null;
                return (
                  <div
                    key={contact.chat_id}
                    className="px-5 py-3.5 flex flex-wrap items-center justify-between gap-3 hover:bg-[var(--surface-subtle)]/55 transition-colors"
                  >
                    <button
                      type="button"
                      onClick={() => navigate(`/contacts/${contact.chat_id}`)}
                      className="flex-1 min-w-[220px] text-left space-y-1.5 cursor-pointer"
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-sm font-semibold text-[var(--ink-primary)]">
                          {contact.display_name || `Chat ${contact.chat_id}`}
                        </span>
                        <span className="text-xs font-mono text-[var(--ink-muted)]">
                          {contact.username ? `@${contact.username} · ` : ''}
                          {contact.chat_id}
                        </span>
                        <Badge tone={modeTone(contact.policy_mode)}>{contact.policy_mode}</Badge>
                        {contact.autonomy_paused ? (
                          <Badge tone="warn" title={contact.autonomy_paused_reason ?? 'Paused'}>
                            Paused
                          </Badge>
                        ) : null}
                        {live && liveState ? (
                          <Badge tone={liveState.tone}>{liveState.label}</Badge>
                        ) : null}
                        {live && live.pending_draft_count > 0 ? (
                          <Badge tone="override" mono>
                            {live.pending_draft_count} draft
                            {live.pending_draft_count === 1 ? '' : 's'}
                          </Badge>
                        ) : null}
                        {live && live.focus > 0.05 ? (
                          <Badge tone="neutral" mono>
                            Focus {live.focus.toFixed(2)}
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
                    </button>

                    <div className="flex items-center gap-2 shrink-0">
                      <Button
                        variant="ghost"
                        size="sm"
                        icon={<Activity className="w-3.5 h-3.5" />}
                        aria-label={`Live monitor for ${contact.display_name || contact.chat_id}`}
                        onClick={() => navigate(`/contacts/${contact.chat_id}?tab=live`)}
                      >
                        Live
                      </Button>
                      <PauseResumeButton
                        paused={contact.autonomy_paused}
                        loading={busy}
                        onClick={() => {
                          if (contact.autonomy_paused) {
                            void handleResume(contact.chat_id);
                          } else {
                            setPauseTarget(contact);
                            setPauseReason('');
                          }
                        }}
                      />
                      <Button
                        variant="ghost"
                        size="sm"
                        aria-label={`Open ${contact.display_name || contact.chat_id}`}
                        onClick={() => navigate(`/contacts/${contact.chat_id}`)}
                      >
                        <ChevronRight className="w-4 h-4" />
                      </Button>
                    </div>
                  </div>
                );
              })}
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
