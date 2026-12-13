import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  ArrowDown,
  ArrowUp,
  Copy,
  CornerDownRight,
  Download,
  Pencil,
  Plus,
  Trash2,
  X,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  CuratedPragmaticsProfile,
  CuratedStyleExcerpt,
  StyleLibraryDetail,
  StyleLibraryScopeReference,
} from '../../api/types';
import { StickySaveBar } from '../../ui/composites';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  CollapsibleReveal,
  EmptyState,
  Select,
  SubtlePanel,
  Switch,
  TextArea,
  TextInput,
  type BadgeTone,
  type SelectOption,
} from '../../ui/primitives';
import { formatScopeReferenceLabel } from './styleProfileValue';

const MAX_LIBRARY_NOTES = 20;
const MAX_LIBRARY_EXCERPTS = 20;
const MAX_EXCERPT_MESSAGES = 30;
const MAX_PRAGMATICS_EMOJIS = 30;
const MAX_PRAGMATICS_REACTIONS = 30;

const SLOT_OPTIONS: readonly SelectOption[] = [
  { value: 'multi_bubble_reply', label: 'multi_bubble_reply' },
  { value: 'quote_reply', label: 'quote_reply' },
  { value: 'owner_opener', label: 'owner_opener' },
  { value: 'concise_or_reaction', label: 'concise_or_reaction' },
  { value: 'general', label: 'general' },
];

function slotBadgeTone(slot: string): BadgeTone {
  switch (slot) {
    case 'quote_reply':
    case 'reaction':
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

function scopeNavigationPath(ref: StyleLibraryScopeReference): string {
  switch (ref.scope_type) {
    case 'defaults':
      return '/defaults?tab=style';
    case 'primary_profile':
      return '/profiles?tab=style';
    case 'modifier':
      return '/modifiers?tab=style';
    case 'chat':
      return `/contacts/${encodeURIComponent(ref.scope_key)}?tab=style`;
    default:
      return '/defaults?tab=style';
  }
}

function StickerThumb({
  stickerId,
  fallbackEmoji,
}: {
  stickerId: string;
  fallbackEmoji?: string | null;
}) {
  const [failed, setFailed] = useState(false);
  const src = `/admin/api/stickers/${encodeURIComponent(stickerId)}/thumbnail`;

  if (failed) {
    return (
      <div className="w-12 h-12 rounded-[var(--radius-ctrl)] bg-[var(--surface-subtle)] border border-[var(--border-subtle)] flex items-center justify-center text-xl shrink-0">
        {fallbackEmoji || '🏷️'}
      </div>
    );
  }
  return (
    <img
      src={src}
      alt={fallbackEmoji ? `Sticker ${fallbackEmoji}` : `Sticker ${stickerId}`}
      width={48}
      height={48}
      onError={() => setFailed(true)}
      className="w-12 h-12 rounded-[var(--radius-ctrl)] object-contain bg-[var(--surface-subtle)] border border-[var(--border-subtle)] shrink-0"
    />
  );
}

function cloneExcerpts(excerpts: CuratedStyleExcerpt[]): CuratedStyleExcerpt[] {
  return excerpts.map((ex) => ({
    ...ex,
    messages: ex.messages.map((m) => ({
      ...m,
      reactions: m.reactions ? m.reactions.map((r) => ({ ...r })) : [],
    })),
  }));
}

function clonePragmatics(
  pragmatics: CuratedPragmaticsProfile | null | undefined,
): CuratedPragmaticsProfile {
  return {
    stickers: (pragmatics?.stickers ?? []).map((s) => ({ ...s })),
    emojis: (pragmatics?.emojis ?? []).map((e) => ({ ...e })),
    reactions: (pragmatics?.reactions ?? []).map((r) => ({ ...r })),
  };
}

/**
 * Renumbers synthetic msg_ids sequentially (1..N) across excerpts while remapping
 * internal reply_to_msg_id references and dropping dangling pointers.
 */
function normalizeExcerptsForSave(excerpts: CuratedStyleExcerpt[]): CuratedStyleExcerpt[] {
  let nextId = 1;
  return excerpts
    .filter((ex) => ex.messages.length > 0)
    .map((ex, idx) => {
      const idMap = new Map<number, number>();
      const remapped = ex.messages.map((m) => {
        const assigned = nextId;
        nextId += 1;
        idMap.set(m.msg_id, assigned);
        return { msg: m, assigned };
      });
      return {
        snippet_id: ex.snippet_id.trim() || `ex_${idx + 1}`,
        slot: ex.slot.trim() || 'general',
        why: ex.why?.trim() ? ex.why.trim() : null,
        messages: remapped.map(({ msg, assigned }) => ({
          ...msg,
          msg_id: assigned,
          reply_to_msg_id:
            msg.reply_to_msg_id != null ? (idMap.get(msg.reply_to_msg_id) ?? null) : null,
        })),
      };
    });
}

export interface StyleLibraryEditorProps {
  profile: StyleLibraryDetail;
  initialEditing?: boolean;
  onConsumeInitialEditing?: () => void;
  onSaved: (updated: StyleLibraryDetail) => Promise<void>;
  onRequestClone: () => void;
  onRequestExport: () => void;
  onRequestDelete: () => void;
}

/**
 * Full read-only-by-default viewer and free-text editor for a saved Style Library profile
 * on `/style-library` (ADR 0017 §6).
 */
export function StyleLibraryEditor({
  profile,
  initialEditing = false,
  onConsumeInitialEditing,
  onSaved,
  onRequestClone,
  onRequestExport,
  onRequestDelete,
}: StyleLibraryEditorProps) {
  const navigate = useNavigate();

  const [editing, setEditing] = useState(false);
  const [draftName, setDraftName] = useState(profile.name);
  const [draftDescription, setDraftDescription] = useState(profile.description ?? '');
  const [draftNotes, setDraftNotes] = useState<string[]>([]);
  const [newNoteDraft, setNewNoteDraft] = useState('');
  const [draftExcerpts, setDraftExcerpts] = useState<CuratedStyleExcerpt[]>([]);
  const [draftPragmatics, setDraftPragmatics] = useState<CuratedPragmaticsProfile>(() =>
    clonePragmatics(profile.pragmatics),
  );
  const [newEmojiChar, setNewEmojiChar] = useState('');
  const [newEmojiMeaning, setNewEmojiMeaning] = useState('');
  const [newReactionChar, setNewReactionChar] = useState('');
  const [newReactionUsage, setNewReactionUsage] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  const hydrateDraftsFromProfile = (source: StyleLibraryDetail) => {
    setDraftName(source.name);
    setDraftDescription(source.description ?? '');
    setDraftNotes([...(source.curated?.pragmatic_notes ?? [])]);
    setNewNoteDraft('');
    setDraftExcerpts(cloneExcerpts(source.curated?.excerpts ?? []));
    setDraftPragmatics(clonePragmatics(source.pragmatics));
    setNewEmojiChar('');
    setNewEmojiMeaning('');
    setNewReactionChar('');
    setNewReactionUsage('');
    setSaveError(null);
  };

  useEffect(() => {
    hydrateDraftsFromProfile(profile);
    if (initialEditing) {
      setEditing(true);
      onConsumeInitialEditing?.();
    } else {
      setEditing(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [profile.slug, profile.updated_at]);

  const enterEdit = () => {
    hydrateDraftsFromProfile(profile);
    setEditing(true);
  };

  const handleDiscard = () => {
    hydrateDraftsFromProfile(profile);
    setEditing(false);
  };

  const handleSave = async () => {
    if (!draftName.trim()) {
      setSaveError('Profile name must not be blank.');
      return;
    }
    setSaving(true);
    setSaveError(null);
    try {
      const cleanedNotes = [
        ...draftNotes.map((n) => n.trim()).filter((n) => n.length > 0),
        ...(newNoteDraft.trim() ? [newNoteDraft.trim()] : []),
      ];
      const cleanedExcerpts = normalizeExcerptsForSave(draftExcerpts);

      const hasAnyPragmatics =
        draftPragmatics.emojis.length > 0 ||
        draftPragmatics.reactions.length > 0 ||
        draftPragmatics.stickers.length > 0;

      const updated = await adminApi.updateStyleLibraryProfile(profile.slug, {
        name: draftName.trim(),
        description: draftDescription.trim(),
        curated: {
          pragmatic_notes: cleanedNotes,
          excerpts: cleanedExcerpts,
          top_emojis: profile.curated?.top_emojis ?? [],
          top_reactions: profile.curated?.top_reactions ?? [],
        },
        metrics: profile.metrics ?? null,
        pragmatics: hasAnyPragmatics ? draftPragmatics : null,
        source_meta: profile.source_meta ?? null,
        curated_model: profile.curated_model ?? null,
      });

      setEditing(false);
      await onSaved(updated);
    } catch (err) {
      setSaveError(
        err instanceof AdminApiError ? err.message : 'Failed to save style library profile',
      );
    } finally {
      setSaving(false);
    }
  };

  const shownNotes = editing ? draftNotes : (profile.curated?.pragmatic_notes ?? []);
  const shownExcerpts = editing ? draftExcerpts : (profile.curated?.excerpts ?? []);
  const shownPragmatics = editing ? draftPragmatics : (profile.pragmatics ?? null);
  const topEmojis = profile.curated?.top_emojis ?? [];
  const topReactions = profile.curated?.top_reactions ?? [];
  const emojis = shownPragmatics?.emojis ?? [];
  const reactions = shownPragmatics?.reactions ?? [];
  const stickers = shownPragmatics?.stickers ?? [];
  const hasPragmatics = emojis.length > 0 || reactions.length > 0 || stickers.length > 0;

  const moveNote = (idx: number, delta: -1 | 1) => {
    setDraftNotes((prev) => {
      const target = idx + delta;
      if (target < 0 || target >= prev.length) return prev;
      const copy = [...prev];
      [copy[idx], copy[target]] = [copy[target], copy[idx]];
      return copy;
    });
  };

  const addNote = () => {
    const trimmed = newNoteDraft.trim();
    if (!trimmed || draftNotes.length >= MAX_LIBRARY_NOTES) return;
    setDraftNotes((prev) => [...prev, trimmed]);
    setNewNoteDraft('');
  };

  const moveExcerpt = (idx: number, delta: -1 | 1) => {
    setDraftExcerpts((prev) => {
      const target = idx + delta;
      if (target < 0 || target >= prev.length) return prev;
      const copy = [...prev];
      [copy[idx], copy[target]] = [copy[target], copy[idx]];
      return copy;
    });
  };

  const addExcerpt = () => {
    if (draftExcerpts.length >= MAX_LIBRARY_EXCERPTS) return;
    const maxId = draftExcerpts
      .flatMap((ex) => ex.messages)
      .reduce((acc, m) => Math.max(acc, m.msg_id), 0);
    const nextIdx = draftExcerpts.length + 1;
    setDraftExcerpts((prev) => [
      ...prev,
      {
        snippet_id: `ex_${nextIdx}`,
        slot: 'multi_bubble_reply',
        why: '',
        messages: [
          { msg_id: maxId + 1, role: 'peer', timestamp: 0, text: '', reactions: [] },
          { msg_id: maxId + 2, role: 'owner', timestamp: 0, text: '', reactions: [] },
        ],
      },
    ]);
  };

  const updateExcerptField = (exIdx: number, patch: Partial<CuratedStyleExcerpt>) => {
    setDraftExcerpts((prev) => prev.map((ex, i) => (i === exIdx ? { ...ex, ...patch } : ex)));
  };

  const updateBubble = (
    exIdx: number,
    msgIdx: number,
    patch: { text?: string; role?: 'owner' | 'peer' },
  ) => {
    setDraftExcerpts((prev) =>
      prev.map((ex, i) =>
        i !== exIdx
          ? ex
          : {
              ...ex,
              messages: ex.messages.map((m, j) => (j === msgIdx ? { ...m, ...patch } : m)),
            },
      ),
    );
  };

  const addBubble = (exIdx: number) => {
    setDraftExcerpts((prev) => {
      const maxId = prev.flatMap((ex) => ex.messages).reduce((acc, m) => Math.max(acc, m.msg_id), 0);
      return prev.map((ex, i) => {
        if (i !== exIdx || ex.messages.length >= MAX_EXCERPT_MESSAGES) return ex;
        const lastRole = ex.messages[ex.messages.length - 1]?.role;
        const nextRole = lastRole === 'peer' ? 'owner' : 'owner';
        return {
          ...ex,
          messages: [
            ...ex.messages,
            { msg_id: maxId + 1, role: nextRole, timestamp: 0, text: '', reactions: [] },
          ],
        };
      });
    });
  };

  const removeBubble = (exIdx: number, msgIdx: number) => {
    setDraftExcerpts((prev) =>
      prev
        .map((ex, i) =>
          i !== exIdx ? ex : { ...ex, messages: ex.messages.filter((_, j) => j !== msgIdx) },
        )
        .filter((ex) => ex.messages.length > 0),
    );
  };

  const addEmojiEntry = () => {
    const emoji = newEmojiChar.trim();
    const meaning = newEmojiMeaning.trim();
    if (!emoji || !meaning || draftPragmatics.emojis.length >= MAX_PRAGMATICS_EMOJIS) return;
    if (draftPragmatics.emojis.some((e) => e.emoji === emoji)) {
      setSaveError(`Emoji "${emoji}" is already listed.`);
      return;
    }
    setSaveError(null);
    setDraftPragmatics((prev) => ({
      ...prev,
      emojis: [
        ...prev.emojis,
        { emoji, owner_send_count: 1, meaning_and_register: meaning, disabled: false },
      ],
    }));
    setNewEmojiChar('');
    setNewEmojiMeaning('');
  };

  const addReactionEntry = () => {
    const emoji = newReactionChar.trim();
    const usage = newReactionUsage.trim();
    if (!emoji || !usage || draftPragmatics.reactions.length >= MAX_PRAGMATICS_REACTIONS) return;
    if (draftPragmatics.reactions.some((r) => r.emoji === emoji)) {
      setSaveError(`Reaction "${emoji}" is already listed.`);
      return;
    }
    setSaveError(null);
    setDraftPragmatics((prev) => ({
      ...prev,
      reactions: [
        ...prev.reactions,
        { emoji, owner_reaction_count: 1, when_to_use: usage, disabled: false },
      ],
    }));
    setNewReactionChar('');
    setNewReactionUsage('');
  };

  const changedCount = useMemo(() => (editing ? 1 : 0), [editing]);

  return (
    <div className="space-y-4">
      {/* Summary Header Card */}
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>{profile.name}</span>
              <Badge tone="accent" mono>
                library:{profile.slug}
              </Badge>
              {editing ? (
                <Badge tone="override">Editing</Badge>
              ) : (
                <Badge tone="neutral">Read-Only</Badge>
              )}
            </span>
          }
          description={
            profile.description?.trim() ||
            'Reusable reference voice template injected into Block 2 with anti-bleed framing.'
          }
          actions={
            <div className="flex flex-wrap items-center gap-1.5">
              {!editing ? (
                <>
                  <Button
                    variant="secondary"
                    size="sm"
                    icon={<Pencil className="w-3.5 h-3.5" />}
                    onClick={enterEdit}
                  >
                    Edit
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<Copy className="w-3.5 h-3.5" />}
                    onClick={onRequestClone}
                  >
                    Clone
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<Download className="w-3.5 h-3.5" />}
                    onClick={onRequestExport}
                  >
                    Export JSON
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<Trash2 className="w-3.5 h-3.5" />}
                    onClick={onRequestDelete}
                  >
                    Delete
                  </Button>
                </>
              ) : (
                <Button variant="ghost" size="sm" disabled={saving} onClick={handleDiscard}>
                  Cancel Edit
                </Button>
              )}
            </div>
          }
        />
        <CardBody className="space-y-3">
          <SubtlePanel className="p-3 flex flex-wrap items-center gap-x-5 gap-y-2 text-xs">
            <div>
              <span className="text-[var(--ink-muted)]">Origin: </span>
              <span className="font-mono font-medium text-[var(--ink-primary)]">
                {profile.curated_model || 'Hand-authored / imported'}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Notes: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {shownNotes.length}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">References: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {shownExcerpts.length}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Pragmatics: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {emojis.length + reactions.length + stickers.length}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Updated: </span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatShortTimestamp(profile.updated_at)}
              </span>
            </div>
          </SubtlePanel>

          {profile.referencing_scopes.length > 0 ? (
            <div className="flex flex-wrap items-center gap-1.5 text-xs">
              <span className="text-[var(--ink-muted)] font-medium mr-1">Assigned to:</span>
              {profile.referencing_scopes.map((ref) => (
                <button
                  key={`${ref.scope_type}:${ref.scope_key}:${ref.source}`}
                  type="button"
                  onClick={() => navigate(scopeNavigationPath(ref))}
                  className="cursor-pointer hover:opacity-85 transition-opacity"
                  title={`Open ${formatScopeReferenceLabel(ref)} (${ref.source})`}
                >
                  <Badge tone={ref.source === 'policies_yaml' ? 'neutral' : 'override'} mono>
                    {formatScopeReferenceLabel(ref)}
                  </Badge>
                </button>
              ))}
            </div>
          ) : (
            <div className="text-xs text-[var(--ink-muted)]">
              Not currently assigned to any policy scope.
            </div>
          )}

          {/* Inline metadata editor when unlocked */}
          <CollapsibleReveal open={editing}>
            <div className="p-3.5 rounded-[var(--radius-panel)] border border-[var(--accent-border)] bg-[var(--accent-soft)]/25 space-y-3">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div className="space-y-1">
                  <label
                    htmlFor="style-lib-edit-name"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    Profile Name
                  </label>
                  <TextInput
                    id="style-lib-edit-name"
                    value={draftName}
                    disabled={saving}
                    onChange={(e) => setDraftName(e.target.value)}
                    placeholder="e.g. Client Concise"
                  />
                </div>
                <div className="space-y-1">
                  <label
                    htmlFor="style-lib-edit-description"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    Description
                  </label>
                  <TextInput
                    id="style-lib-edit-description"
                    value={draftDescription}
                    disabled={saving}
                    onChange={(e) => setDraftDescription(e.target.value)}
                    placeholder="When to use this voice template"
                  />
                </div>
              </div>
              <div className="text-[11px] text-[var(--ink-muted)]">
                Saving updates <code className="font-mono">library:{profile.slug}</code> in place
                and immediately evicts active prompt-cache sessions bound to this profile.
              </div>
            </div>
          </CollapsibleReveal>
        </CardBody>
      </Card>

      {/* Card 1: Deterministic Style Metrics */}
      {profile.metrics ? (
        <Card>
          <CardHeader
            title="Deterministic Style Metrics"
            description="Reference baseline metrics carried by this library template."
          />
          <CardBody className="space-y-3">
            <div className="grid grid-cols-2 sm:grid-cols-4 lg:grid-cols-7 gap-2.5">
              {[
                { label: 'Bubbles / turn', value: profile.metrics.mean_bubbles.toFixed(2) },
                {
                  label: 'Median chars',
                  value: `${Math.round(profile.metrics.median_bubble_chars)}`,
                },
                { label: 'Lowercase', value: formatPct(profile.metrics.lowercase_frac) },
                {
                  label: 'Trailing period',
                  value: formatPct(profile.metrics.trailing_period_frac),
                },
                { label: 'Emoji rate', value: formatPct(profile.metrics.emoji_rate) },
                { label: 'Reaction rate', value: formatPct(profile.metrics.reaction_rate) },
                { label: 'Sticker share', value: formatPct(profile.metrics.sticker_share) },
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

      {/* Card 2: Pragmatic Voice Notes */}
      <Card>
        <CardHeader
          title={
            <span className="flex items-center gap-2">
              <span>Pragmatic Voice Notes</span>
              <Badge tone="neutral" mono>
                {shownNotes.length}
                {editing ? ` / ${MAX_LIBRARY_NOTES}` : ''}
              </Badge>
            </span>
          }
          description="Qualitative voice and pacing habits rendered in Block 2."
        />
        <CardBody className="space-y-2.5">
          {shownNotes.length === 0 ? (
            <div className="text-xs italic text-[var(--ink-muted)]">
              No pragmatic notes configured in this template yet.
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
                    onChange={(e) =>
                      setDraftNotes((prev) =>
                        prev.map((n, i) => (i === idx ? e.target.value : n)),
                      )
                    }
                  />
                  <Button
                    variant="ghost"
                    size="sm"
                    disabled={saving}
                    aria-label={`Remove note ${idx + 1}`}
                    onClick={() => setDraftNotes((prev) => prev.filter((_, i) => i !== idx))}
                    className="mt-1 shrink-0"
                  >
                    <Trash2 className="w-3.5 h-3.5" />
                  </Button>
                </div>
              ))}
            </div>
          ) : (
            <div className="space-y-2">
              {shownNotes.map((note, idx) => (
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
                disabled={saving || draftNotes.length >= MAX_LIBRARY_NOTES}
                placeholder="Add a qualitative voice habit…"
                aria-label="New pragmatic note"
                onChange={(e) => setNewNoteDraft(e.target.value)}
              />
              <Button
                variant="secondary"
                size="sm"
                disabled={saving || !newNoteDraft.trim() || draftNotes.length >= MAX_LIBRARY_NOTES}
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

      {/* Card 3: Reference Style Excerpts */}
      <Card>
        <CardHeader
          title={
            <span className="flex items-center gap-2">
              <span>Style References</span>
              <Badge tone="neutral" mono>
                {shownExcerpts.length}
                {editing ? ` / ${MAX_LIBRARY_EXCERPTS}` : ''}
              </Badge>
            </span>
          }
          description="Sanitized example exchanges demonstrating tone, punctuation, and bubble cadence."
          actions={
            editing ? (
              <Button
                variant="secondary"
                size="sm"
                disabled={saving || draftExcerpts.length >= MAX_LIBRARY_EXCERPTS}
                icon={<Plus className="w-3.5 h-3.5" />}
                onClick={addExcerpt}
              >
                Add reference
              </Button>
            ) : null
          }
        />
        <CardBody className="space-y-3">
          {shownExcerpts.length === 0 ? (
            <EmptyState
              title="Notes-only template"
              description={
                editing
                  ? 'Add a synthetic exchange above, or save without style references to rely purely on pragmatic notes.'
                  : 'This library profile does not include style references; Block 2 will rely on its pragmatic notes and metrics.'
              }
            />
          ) : (
            shownExcerpts.map((excerpt, exIdx) => (
              <div
                key={`${excerpt.snippet_id}-${exIdx}`}
                className="rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] overflow-hidden"
              >
                <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
                  <div className="flex flex-wrap items-center gap-2 flex-1 min-w-0">
                    <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                      #{exIdx + 1}
                    </span>
                    {editing ? (
                      <>
                        <div className="w-44">
                          <Select
                            ariaLabel={`Excerpt ${exIdx + 1} slot`}
                            value={excerpt.slot}
                            options={
                              SLOT_OPTIONS.some((o) => o.value === excerpt.slot)
                                ? SLOT_OPTIONS
                                : [{ value: excerpt.slot, label: excerpt.slot }, ...SLOT_OPTIONS]
                            }
                            disabled={saving}
                            onChange={(slot) => updateExcerptField(exIdx, { slot })}
                            className="w-full h-8 text-xs"
                          />
                        </div>
                        <TextInput
                          value={excerpt.why ?? ''}
                          disabled={saving}
                          aria-label={`Excerpt ${exIdx + 1} rationale`}
                          placeholder="Why this example matters (optional)"
                          onChange={(e) => updateExcerptField(exIdx, { why: e.target.value })}
                          className="flex-1 min-w-[160px] h-8"
                        />
                      </>
                    ) : (
                      <>
                        <Badge tone={slotBadgeTone(excerpt.slot)} mono>
                          {excerpt.slot}
                        </Badge>
                        <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                          {excerpt.snippet_id}
                        </span>
                        <span className="text-[11px] text-[var(--ink-muted)]">
                          · {excerpt.messages.length} bubble
                          {excerpt.messages.length === 1 ? '' : 's'}
                        </span>
                      </>
                    )}
                  </div>
                  {editing ? (
                    <div className="flex items-center gap-1 shrink-0">
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving || exIdx === 0}
                        aria-label={`Move excerpt ${exIdx + 1} up`}
                        onClick={() => moveExcerpt(exIdx, -1)}
                        className="px-1.5"
                      >
                        <ArrowUp className="w-3.5 h-3.5" />
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving || exIdx === draftExcerpts.length - 1}
                        aria-label={`Move excerpt ${exIdx + 1} down`}
                        onClick={() => moveExcerpt(exIdx, 1)}
                        className="px-1.5"
                      >
                        <ArrowDown className="w-3.5 h-3.5" />
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving}
                        aria-label={`Remove excerpt ${exIdx + 1}`}
                        onClick={() =>
                          setDraftExcerpts((prev) => prev.filter((_, i) => i !== exIdx))
                        }
                        className="px-1.5"
                      >
                        <Trash2 className="w-3.5 h-3.5" />
                      </Button>
                    </div>
                  ) : excerpt.why ? (
                    <span className="text-[11px] text-[var(--ink-muted)] italic truncate max-w-[420px]">
                      {excerpt.why}
                    </span>
                  ) : null}
                </div>

                <div className="p-3 space-y-2">
                  {excerpt.messages.map((msg, msgIdx) => {
                    const isOwner = msg.role === 'owner';
                    return (
                      <div
                        key={`${excerpt.snippet_id}-${msg.msg_id}-${msgIdx}`}
                        className={`flex items-start gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border text-xs ${
                          isOwner
                            ? 'bg-[var(--accent-soft)]/50 border-[var(--accent-border)]'
                            : 'bg-[var(--surface-card)] border-[var(--border-subtle)]'
                        }`}
                      >
                        <div className="min-w-0 flex-1 space-y-1.5">
                          <div className="flex flex-wrap items-center gap-1.5">
                            {editing ? (
                              <button
                                type="button"
                                disabled={saving}
                                onClick={() =>
                                  updateBubble(exIdx, msgIdx, {
                                    role: isOwner ? 'peer' : 'owner',
                                  })
                                }
                                title="Click to toggle speaker role"
                                className="cursor-pointer"
                              >
                                <Badge tone={isOwner ? 'accent' : 'neutral'} mono>
                                  {isOwner ? 'owner' : 'peer'} #{msg.msg_id}
                                </Badge>
                              </button>
                            ) : (
                              <Badge tone={isOwner ? 'accent' : 'neutral'} mono>
                                {isOwner ? 'owner' : 'peer'} #{msg.msg_id}
                              </Badge>
                            )}
                            {msg.reply_to_msg_id ? (
                              <span className="inline-flex items-center gap-1 text-[10px] font-mono text-[var(--ink-muted)]">
                                <CornerDownRight className="w-3 h-3" />
                                reply to #{msg.reply_to_msg_id}
                              </span>
                            ) : null}
                            {msg.media_type ? (
                              <Badge tone="neutral" mono>
                                {msg.media_type}
                                {msg.sticker_emoji ? ` ${msg.sticker_emoji}` : ''}
                              </Badge>
                            ) : null}
                          </div>

                          {editing ? (
                            <TextInput
                              value={msg.text ?? ''}
                              disabled={saving}
                              placeholder={
                                isOwner ? 'Owner reply bubble text…' : 'Peer message text…'
                              }
                              aria-label={`Excerpt ${exIdx + 1} bubble ${msg.msg_id}`}
                              onChange={(e) =>
                                updateBubble(exIdx, msgIdx, { text: e.target.value })
                              }
                            />
                          ) : msg.text ? (
                            <div className="whitespace-pre-wrap break-words text-[var(--ink-primary)] leading-relaxed">
                              {msg.text}
                            </div>
                          ) : (
                            <div className="italic text-[var(--ink-muted)]">
                              (media or reaction only)
                            </div>
                          )}

                          {msg.reactions && msg.reactions.length > 0 ? (
                            <div className="flex flex-wrap gap-1 pt-0.5">
                              {msg.reactions.map((r, rIdx) => (
                                <Badge
                                  key={`${r.emoji}-${rIdx}`}
                                  tone={r.chosen ? 'accent' : 'neutral'}
                                  mono
                                >
                                  {r.emoji} ×{r.count}
                                  {r.chosen ? ' (owner)' : ''}
                                </Badge>
                              ))}
                            </div>
                          ) : null}
                        </div>

                        {editing ? (
                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving}
                            aria-label={`Remove bubble #${msg.msg_id}`}
                            onClick={() => removeBubble(exIdx, msgIdx)}
                            className="px-1.5 shrink-0"
                          >
                            <X className="w-3.5 h-3.5" />
                          </Button>
                        ) : null}
                      </div>
                    );
                  })}

                  {editing ? (
                    <div className="pt-1">
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={saving || excerpt.messages.length >= MAX_EXCERPT_MESSAGES}
                        icon={<Plus className="w-3.5 h-3.5" />}
                        onClick={() => addBubble(exIdx)}
                      >
                        Add bubble
                      </Button>
                    </div>
                  ) : null}
                </div>
              </div>
            ))
          )}
        </CardBody>
      </Card>

      {/* Card 4: Sticker, Emoji & Reaction Pragmatics */}
      {hasPragmatics || editing ? (
        <Card>
          <CardHeader
            title="Sticker, Emoji & Reaction Pragmatics"
            description="Toolpack-gated at runtime; disabled entries are omitted from Block 2."
          />
          <CardBody className="space-y-4">
            {/* Inline Emojis */}
            {emojis.length > 0 || editing ? (
              <div className="space-y-2">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Inline Emojis ({emojis.filter((e) => !e.disabled).length}/{emojis.length} enabled)
                </div>
                <div className="space-y-2">
                  {emojis.map((entry, idx) => (
                    <div
                      key={entry.emoji}
                      className={`flex flex-wrap items-center gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled
                          ? 'opacity-55 bg-[var(--surface-subtle)]'
                          : 'bg-[var(--surface-card)]'
                      }`}
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <Badge tone="neutral" mono>
                        ×{entry.owner_send_count}
                      </Badge>
                      {editing ? (
                        <TextInput
                          value={entry.meaning_and_register}
                          disabled={saving}
                          aria-label={`Emoji ${entry.emoji} meaning`}
                          onChange={(e) =>
                            setDraftPragmatics((prev) => ({
                              ...prev,
                              emojis: prev.emojis.map((item, i) =>
                                i === idx
                                  ? { ...item, meaning_and_register: e.target.value }
                                  : item,
                              ),
                            }))
                          }
                          className="flex-1 min-w-[180px]"
                        />
                      ) : (
                        <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                          {entry.meaning_and_register}
                        </span>
                      )}
                      {editing ? (
                        <div className="flex items-center gap-1.5">
                          <Switch
                            checked={!entry.disabled}
                            disabled={saving}
                            ariaLabel={`Enable emoji ${entry.emoji}`}
                            onChange={(enabled) =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                emojis: prev.emojis.map((item, i) =>
                                  i === idx ? { ...item, disabled: !enabled } : item,
                                ),
                              }))
                            }
                          />
                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving}
                            aria-label={`Remove emoji ${entry.emoji}`}
                            onClick={() =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                emojis: prev.emojis.filter((_, i) => i !== idx),
                              }))
                            }
                            className="px-1.5"
                          >
                            <Trash2 className="w-3.5 h-3.5" />
                          </Button>
                        </div>
                      ) : entry.disabled ? (
                        <Badge tone="neutral">disabled</Badge>
                      ) : null}
                    </div>
                  ))}
                </div>

                {editing ? (
                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <TextInput
                      value={newEmojiChar}
                      disabled={saving || emojis.length >= MAX_PRAGMATICS_EMOJIS}
                      placeholder="Emoji (e.g. 👍)"
                      aria-label="New emoji character"
                      onChange={(e) => setNewEmojiChar(e.target.value)}
                      className="w-28"
                    />
                    <TextInput
                      value={newEmojiMeaning}
                      disabled={saving || emojis.length >= MAX_PRAGMATICS_EMOJIS}
                      placeholder="Meaning and register…"
                      aria-label="New emoji meaning"
                      onChange={(e) => setNewEmojiMeaning(e.target.value)}
                      className="flex-1 min-w-[180px]"
                    />
                    <Button
                      variant="secondary"
                      size="sm"
                      disabled={
                        saving ||
                        !newEmojiChar.trim() ||
                        !newEmojiMeaning.trim() ||
                        emojis.length >= MAX_PRAGMATICS_EMOJIS
                      }
                      icon={<Plus className="w-3.5 h-3.5" />}
                      onClick={addEmojiEntry}
                    >
                      Add emoji
                    </Button>
                  </div>
                ) : null}
              </div>
            ) : null}

            {/* Reactions */}
            {reactions.length > 0 || editing ? (
              <div className="space-y-2 pt-2 border-t border-[var(--border-subtle)] first:border-t-0 first:pt-0">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Reactions ({reactions.filter((r) => !r.disabled).length}/{reactions.length}{' '}
                  enabled)
                </div>
                <div className="space-y-2">
                  {reactions.map((entry, idx) => (
                    <div
                      key={entry.emoji}
                      className={`flex flex-wrap items-center gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled
                          ? 'opacity-55 bg-[var(--surface-subtle)]'
                          : 'bg-[var(--surface-card)]'
                      }`}
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <Badge tone="neutral" mono>
                        ×{entry.owner_reaction_count}
                      </Badge>
                      {editing ? (
                        <TextInput
                          value={entry.when_to_use}
                          disabled={saving}
                          aria-label={`Reaction ${entry.emoji} usage`}
                          onChange={(e) =>
                            setDraftPragmatics((prev) => ({
                              ...prev,
                              reactions: prev.reactions.map((item, i) =>
                                i === idx ? { ...item, when_to_use: e.target.value } : item,
                              ),
                            }))
                          }
                          className="flex-1 min-w-[180px]"
                        />
                      ) : (
                        <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                          {entry.when_to_use}
                        </span>
                      )}
                      {editing ? (
                        <div className="flex items-center gap-1.5">
                          <Switch
                            checked={!entry.disabled}
                            disabled={saving}
                            ariaLabel={`Enable reaction ${entry.emoji}`}
                            onChange={(enabled) =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                reactions: prev.reactions.map((item, i) =>
                                  i === idx ? { ...item, disabled: !enabled } : item,
                                ),
                              }))
                            }
                          />
                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving}
                            aria-label={`Remove reaction ${entry.emoji}`}
                            onClick={() =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                reactions: prev.reactions.filter((_, i) => i !== idx),
                              }))
                            }
                            className="px-1.5"
                          >
                            <Trash2 className="w-3.5 h-3.5" />
                          </Button>
                        </div>
                      ) : entry.disabled ? (
                        <Badge tone="neutral">disabled</Badge>
                      ) : null}
                    </div>
                  ))}
                </div>

                {editing ? (
                  <div className="flex flex-wrap items-center gap-2 pt-1">
                    <TextInput
                      value={newReactionChar}
                      disabled={saving || reactions.length >= MAX_PRAGMATICS_REACTIONS}
                      placeholder="Emoji (e.g. 🔥)"
                      aria-label="New reaction emoji"
                      onChange={(e) => setNewReactionChar(e.target.value)}
                      className="w-28"
                    />
                    <TextInput
                      value={newReactionUsage}
                      disabled={saving || reactions.length >= MAX_PRAGMATICS_REACTIONS}
                      placeholder="When to react…"
                      aria-label="New reaction usage"
                      onChange={(e) => setNewReactionUsage(e.target.value)}
                      className="flex-1 min-w-[180px]"
                    />
                    <Button
                      variant="secondary"
                      size="sm"
                      disabled={
                        saving ||
                        !newReactionChar.trim() ||
                        !newReactionUsage.trim() ||
                        reactions.length >= MAX_PRAGMATICS_REACTIONS
                      }
                      icon={<Plus className="w-3.5 h-3.5" />}
                      onClick={addReactionEntry}
                    >
                      Add reaction
                    </Button>
                  </div>
                ) : null}
              </div>
            ) : null}

            {/* Stickers */}
            {stickers.length > 0 ? (
              <div className="space-y-2 pt-2 border-t border-[var(--border-subtle)]">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Stickers ({stickers.filter((s) => !s.disabled).length}/{stickers.length} enabled)
                </div>
                <div className="space-y-2">
                  {stickers.map((entry, idx) => (
                    <div
                      key={entry.sticker_id}
                      className={`flex items-center gap-3 px-3 py-2.5 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] text-xs ${
                        entry.disabled
                          ? 'opacity-55 bg-[var(--surface-subtle)]'
                          : 'bg-[var(--surface-card)]'
                      }`}
                    >
                      <StickerThumb
                        stickerId={entry.sticker_id}
                        fallbackEmoji={entry.sticker_emoji}
                      />
                      <div className="min-w-0 flex-1 space-y-1.5">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="font-mono text-[11px] text-[var(--ink-secondary)]">
                            {entry.sticker_id}
                          </span>
                          {entry.tone && !editing ? <Badge tone="accent">{entry.tone}</Badge> : null}
                          {!editing && entry.disabled ? (
                            <Badge tone="neutral">disabled</Badge>
                          ) : null}
                        </div>
                        {editing ? (
                          <div className="flex flex-wrap items-center gap-2">
                            <TextInput
                              value={entry.when_to_use ?? ''}
                              disabled={saving}
                              placeholder="When to send this sticker…"
                              aria-label={`Sticker ${entry.sticker_id} usage`}
                              onChange={(e) =>
                                setDraftPragmatics((prev) => ({
                                  ...prev,
                                  stickers: prev.stickers.map((item, i) =>
                                    i === idx ? { ...item, when_to_use: e.target.value } : item,
                                  ),
                                }))
                              }
                              className="flex-1 min-w-[180px]"
                            />
                            <TextInput
                              value={entry.tone ?? ''}
                              disabled={saving}
                              placeholder="Tone (e.g. playful)"
                              aria-label={`Sticker ${entry.sticker_id} tone`}
                              onChange={(e) =>
                                setDraftPragmatics((prev) => ({
                                  ...prev,
                                  stickers: prev.stickers.map((item, i) =>
                                    i === idx ? { ...item, tone: e.target.value } : item,
                                  ),
                                }))
                              }
                              className="w-36"
                            />
                          </div>
                        ) : (
                          <div className="text-[var(--ink-primary)]">
                            {entry.when_to_use || entry.visual_summary || 'No usage trigger'}
                          </div>
                        )}
                      </div>
                      {editing ? (
                        <div className="flex items-center gap-1.5 shrink-0">
                          <Switch
                            checked={!entry.disabled}
                            disabled={saving}
                            ariaLabel={`Enable sticker ${entry.sticker_id}`}
                            onChange={(enabled) =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                stickers: prev.stickers.map((item, i) =>
                                  i === idx ? { ...item, disabled: !enabled } : item,
                                ),
                              }))
                            }
                          />
                          <Button
                            variant="ghost"
                            size="sm"
                            disabled={saving}
                            aria-label={`Remove sticker ${entry.sticker_id}`}
                            onClick={() =>
                              setDraftPragmatics((prev) => ({
                                ...prev,
                                stickers: prev.stickers.filter((_, i) => i !== idx),
                              }))
                            }
                            className="px-1.5"
                          >
                            <Trash2 className="w-3.5 h-3.5" />
                          </Button>
                        </div>
                      ) : null}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}
          </CardBody>
        </Card>
      ) : null}

      <CollapsibleReveal open={Boolean(saveError)}>
        {saveError ? <Banner tone="danger">{saveError}</Banner> : null}
      </CollapsibleReveal>

      <StickySaveBar
        changedCount={changedCount}
        saving={saving}
        error={saveError}
        onDiscard={handleDiscard}
        onSave={() => void handleSave()}
      />
    </div>
  );
}
