import { useEffect, useMemo, useState } from 'react';
import {
  ArrowDown,
  ArrowUp,
  CornerDownRight,
  ExternalLink,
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
  ScopeType,
  StyleLibraryDetail,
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
  SubtlePanel,
  Switch,
  TextArea,
  TextInput,
  type BadgeTone,
} from '../../ui/primitives';
import {
  formatStyleProfileValue,
  isValidStyleSlug,
  slugifyStyleName,
} from './styleProfileValue';

const MAX_LIBRARY_NOTES = 20;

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

function makeUniqueSlug(baseSlug: string, existingSlugs: ReadonlySet<string>): string {
  if (!existingSlugs.has(baseSlug)) return baseSlug;
  for (let i = 2; i < 100; i += 1) {
    const suffix = `-${i}`;
    const candidate = `${baseSlug.slice(0, Math.max(1, 64 - suffix.length))}${suffix}`;
    if (!existingSlugs.has(candidate)) {
      return candidate;
    }
  }
  return baseSlug;
}

export interface StyleLibraryDocumentProps {
  profile: StyleLibraryDetail;
  scopeType: ScopeType;
  scopeKey: string;
  scopeLabel: string;
  existingSlugs: ReadonlySet<string>;
  onOpenInLibrary: () => void;
  onEditingChange?: (editing: boolean) => void;
  onClonedAndApplied: (created: StyleLibraryDetail) => Promise<void>;
}

/**
 * Unified Style Library profile viewer and inline "Clone & Customize" editor matching the
 * 4-card visual design of per-chat Curated Style Profiles (ADR 0017 §6).
 */
export function StyleLibraryDocument({
  profile,
  scopeType,
  scopeKey,
  scopeLabel,
  existingSlugs,
  onOpenInLibrary,
  onEditingChange,
  onClonedAndApplied,
}: StyleLibraryDocumentProps) {
  const [editing, setEditing] = useState(false);
  const [draftName, setDraftName] = useState('');
  const [draftSlug, setDraftSlug] = useState('');
  const [slugTouched, setSlugTouched] = useState(false);
  const [draftDescription, setDraftDescription] = useState('');
  const [draftNotes, setDraftNotes] = useState<string[]>([]);
  const [newNoteDraft, setNewNoteDraft] = useState('');
  const [draftExcerpts, setDraftExcerpts] = useState<CuratedStyleExcerpt[]>([]);
  const [draftPragmatics, setDraftPragmatics] = useState<CuratedPragmaticsProfile | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  useEffect(() => {
    onEditingChange?.(editing);
    return () => {
      onEditingChange?.(false);
    };
  }, [editing, onEditingChange]);
  useEffect(() => {
    setEditing(false);
    setSaveError(null);
    setNewNoteDraft('');
  }, [profile.slug, profile.updated_at, scopeType, scopeKey]);

  const enterCloneCustomize = () => {
    const defaultName = `${profile.name} (${scopeLabel})`;
    const defaultSlug = makeUniqueSlug(
      slugifyStyleName(`${profile.slug}-${scopeKey}`, `${profile.slug}-custom`),
      existingSlugs,
    );
    setDraftName(defaultName);
    setDraftSlug(defaultSlug);
    setSlugTouched(false);
    setDraftDescription(profile.description ?? '');
    setDraftNotes([...(profile.curated?.pragmatic_notes ?? [])]);
    setNewNoteDraft('');
    setDraftExcerpts(
      (profile.curated?.excerpts ?? []).map((ex) => ({
        ...ex,
        messages: ex.messages.map((m) => ({
          ...m,
          reactions: m.reactions ? m.reactions.map((r) => ({ ...r })) : undefined,
        })),
      })),
    );
    setDraftPragmatics(
      profile.pragmatics
        ? {
            stickers: profile.pragmatics.stickers.map((s) => ({ ...s })),
            emojis: profile.pragmatics.emojis.map((e) => ({ ...e })),
            reactions: profile.pragmatics.reactions.map((r) => ({ ...r })),
          }
        : null,
    );
    setSaveError(null);
    setEditing(true);
  };

  const handleDiscard = () => {
    setEditing(false);
    setSaveError(null);
    setNewNoteDraft('');
  };

  const handleNameChange = (nextName: string) => {
    setDraftName(nextName);
    if (!slugTouched) {
      setDraftSlug(
        makeUniqueSlug(slugifyStyleName(nextName, `${profile.slug}-custom`), existingSlugs),
      );
    }
  };

  const trimmedSlug = draftSlug.trim();
  const slugValid = isValidStyleSlug(trimmedSlug);
  const slugTaken = existingSlugs.has(trimmedSlug);

  const handleSaveClone = async () => {
    if (!draftName.trim()) {
      setSaveError('Profile name must not be blank.');
      return;
    }
    if (!slugValid) {
      setSaveError('Slug must match a-z, 0-9, hyphens, or underscores (max 64 chars).');
      return;
    }
    if (slugTaken) {
      setSaveError(`Slug "${trimmedSlug}" already exists in the Style Library.`);
      return;
    }
    setSaving(true);
    setSaveError(null);
    try {
      const cleanedNotes = [
        ...draftNotes.map((n) => n.trim()).filter((n) => n.length > 0),
        ...(newNoteDraft.trim() ? [newNoteDraft.trim()] : []),
      ];
      const cleanedExcerpts = draftExcerpts.filter((ex) => ex.messages.length > 0);
      const created = await adminApi.createStyleLibraryProfile({
        slug: trimmedSlug,
        name: draftName.trim(),
        description: draftDescription.trim(),
        curated: {
          pragmatic_notes: cleanedNotes,
          excerpts: cleanedExcerpts,
          top_emojis: profile.curated?.top_emojis ?? [],
          top_reactions: profile.curated?.top_reactions ?? [],
        },
        metrics: profile.metrics ?? null,
        pragmatics: draftPragmatics,
        source_meta: {
          cloned_from: profile.slug,
          created_for_scope: `${scopeType}:${scopeKey}`,
        },
        curated_model: profile.curated_model ?? null,
      });

      await adminApi.patchPolicyScope(scopeType, scopeKey, {
        fields: {
          style_profile: formatStyleProfileValue('library', created.slug),
        },
      });

      setEditing(false);
      await onClonedAndApplied(created);
    } catch (err) {
      setSaveError(
        err instanceof AdminApiError
          ? err.message
          : 'Failed to clone and apply customized style profile',
      );
    } finally {
      setSaving(false);
    }
  };

  // Display state switches seamlessly between read-only profile and unlocked inline drafts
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

  const updateBubbleText = (exIdx: number, msgIdx: number, text: string) => {
    setDraftExcerpts((prev) =>
      prev.map((ex, i) =>
        i !== exIdx
          ? ex
          : {
              ...ex,
              messages: ex.messages.map((m, j) => (j === msgIdx ? { ...m, text } : m)),
            },
      ),
    );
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

  const changedSectionCount = useMemo(() => (editing ? 1 : 0), [editing]);

  return (
    <div className="space-y-4">
      {/* Summary Header Card (matching Curated Style Profile card geometry) */}
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>{profile.name}</span>
              <Badge tone="accent" mono>
                library:{profile.slug}
              </Badge>
              {editing ? (
                <Badge tone="override">Cloning &amp; Customizing</Badge>
              ) : (
                <Badge tone="neutral">Read-Only Preview</Badge>
              )}
              {profile.referencing_scopes.length > 0 ? (
                <Badge tone="neutral">
                  Used by {profile.referencing_scopes.length}{' '}
                  {profile.referencing_scopes.length === 1 ? 'scope' : 'scopes'}
                </Badge>
              ) : null}
            </span>
          }
          description={
            profile.description?.trim() ||
            'Reusable reference voice template injected into Block 2 with anti-bleed framing.'
          }
          actions={
            <div className="flex flex-wrap items-center gap-2">
              {!editing ? (
                <Button
                  variant="secondary"
                  size="sm"
                  icon={<Pencil className="w-3.5 h-3.5" />}
                  onClick={enterCloneCustomize}
                >
                  Clone &amp; Customize
                </Button>
              ) : (
                <Button variant="ghost" size="sm" disabled={saving} onClick={handleDiscard}>
                  Cancel Edit
                </Button>
              )}
              <Button
                variant="ghost"
                size="sm"
                icon={<ExternalLink className="w-3.5 h-3.5" />}
                onClick={onOpenInLibrary}
              >
                Open in Style Library
              </Button>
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
              <span className="text-[var(--ink-muted)]">Excerpts: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {shownExcerpts.length}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Updated: </span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatShortTimestamp(profile.updated_at)}
              </span>
            </div>
          </SubtlePanel>

          {/* Inline New Library Profile Identity fields when Clone & Customize is unlocked */}
          <CollapsibleReveal open={editing}>
            <div className="p-3.5 rounded-[var(--radius-panel)] border border-[var(--accent-border)] bg-[var(--accent-soft)]/30 space-y-3">
              <div className="text-xs text-[var(--ink-primary)]">
                Editing a cloned copy of <strong>{profile.name}</strong>. Saving will create a new
                Style Library profile and bind{' '}
                <code className="font-mono">
                  {scopeType}:{scopeKey}
                </code>{' '}
                to it without modifying the original template.
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div className="space-y-1">
                  <label
                    htmlFor="inline-clone-name"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    New Profile Name
                  </label>
                  <TextInput
                    id="inline-clone-name"
                    value={draftName}
                    disabled={saving}
                    onChange={(e) => handleNameChange(e.target.value)}
                    placeholder="e.g. Client Formal (Company A)"
                  />
                </div>
                <div className="space-y-1">
                  <label
                    htmlFor="inline-clone-slug"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    New Library Slug
                  </label>
                  <TextInput
                    id="inline-clone-slug"
                    mono
                    value={draftSlug}
                    disabled={saving}
                    onChange={(e) => {
                      setSlugTouched(true);
                      setDraftSlug(e.target.value);
                    }}
                    placeholder="client-formal-company-a"
                  />
                  {!slugValid ? (
                    <p className="text-[11px] text-[var(--danger-ink)]">
                      Use lowercase letters, digits, hyphens, or underscores (max 64 chars).
                    </p>
                  ) : slugTaken ? (
                    <p className="text-[11px] text-[var(--danger-ink)]">
                      Slug <code className="font-mono">{trimmedSlug}</code> already exists.
                    </p>
                  ) : (
                    <p className="text-[11px] text-[var(--ink-muted)]">
                      Will save as <code className="font-mono">library:{trimmedSlug}</code>.
                    </p>
                  )}
                </div>
              </div>
              <div className="space-y-1">
                <label
                  htmlFor="inline-clone-description"
                  className="block text-xs font-medium text-[var(--ink-primary)]"
                >
                  Description
                </label>
                <TextInput
                  id="inline-clone-description"
                  value={draftDescription}
                  disabled={saving}
                  onChange={(e) => setDraftDescription(e.target.value)}
                  placeholder="Brief note describing when to apply this template"
                />
              </div>
            </div>
          </CollapsibleReveal>
        </CardBody>
      </Card>

      {/* Card 1: Deterministic Style Metrics (identical to StyleProfileTab) */}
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
              No pragmatic notes configured in this template.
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

      {/* Card 3: Reference Style Excerpts (matching StyleProfileTab card & bubble design) */}
      <Card>
        <CardHeader
          title={
            <span className="flex items-center gap-2">
              <span>Reference Style Excerpts</span>
              <Badge tone="neutral" mono>
                {shownExcerpts.length}
              </Badge>
            </span>
          }
          description="Sanitized example exchanges demonstrating tone, punctuation, and bubble cadence."
        />
        <CardBody className="space-y-3">
          {shownExcerpts.length === 0 ? (
            <EmptyState
              title="Notes-only template"
              description="This library profile does not include few-shot excerpts; Block 2 will rely on its pragmatic notes and metrics."
            />
          ) : (
            shownExcerpts.map((excerpt, exIdx) => (
              <div
                key={`${excerpt.snippet_id}-${exIdx}`}
                className="rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] overflow-hidden"
              >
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
                      · {excerpt.messages.length} bubble
                      {excerpt.messages.length === 1 ? '' : 's'}
                    </span>
                  </div>
                  {editing ? (
                    <div className="flex items-center gap-1">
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
                        <div className="min-w-0 flex-1 space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <Badge tone={isOwner ? 'accent' : 'neutral'} mono>
                              {isOwner ? 'owner' : 'peer'} #{msg.msg_id}
                            </Badge>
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
                              aria-label={`Excerpt ${exIdx + 1} bubble ${msg.msg_id}`}
                              onChange={(e) => updateBubbleText(exIdx, msgIdx, e.target.value)}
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
                </div>
              </div>
            ))
          )}
        </CardBody>
      </Card>

      {/* Card 4: Sticker, Emoji & Reaction Pragmatics */}
      {hasPragmatics ? (
        <Card>
          <CardHeader
            title="Sticker, Emoji & Reaction Pragmatics"
            description="Toolpack-gated at runtime; disabled entries are omitted from Block 2."
          />
          <CardBody className="space-y-4">
            {emojis.length > 0 ? (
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
                            setDraftPragmatics((prev) =>
                              prev
                                ? {
                                    ...prev,
                                    emojis: prev.emojis.map((item, i) =>
                                      i === idx
                                        ? { ...item, meaning_and_register: e.target.value }
                                        : item,
                                    ),
                                  }
                                : prev,
                            )
                          }
                          className="flex-1 min-w-[180px]"
                        />
                      ) : (
                        <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                          {entry.meaning_and_register}
                        </span>
                      )}
                      {editing ? (
                        <Switch
                          checked={!entry.disabled}
                          disabled={saving}
                          ariaLabel={`Enable emoji ${entry.emoji}`}
                          onChange={(enabled) =>
                            setDraftPragmatics((prev) =>
                              prev
                                ? {
                                    ...prev,
                                    emojis: prev.emojis.map((item, i) =>
                                      i === idx ? { ...item, disabled: !enabled } : item,
                                    ),
                                  }
                                : prev,
                            )
                          }
                        />
                      ) : entry.disabled ? (
                        <Badge tone="neutral">disabled</Badge>
                      ) : null}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}

            {reactions.length > 0 ? (
              <div className="space-y-2">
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
                            setDraftPragmatics((prev) =>
                              prev
                                ? {
                                    ...prev,
                                    reactions: prev.reactions.map((item, i) =>
                                      i === idx ? { ...item, when_to_use: e.target.value } : item,
                                    ),
                                  }
                                : prev,
                            )
                          }
                          className="flex-1 min-w-[180px]"
                        />
                      ) : (
                        <span className="text-[var(--ink-primary)] flex-1 min-w-[160px]">
                          {entry.when_to_use}
                        </span>
                      )}
                      {editing ? (
                        <Switch
                          checked={!entry.disabled}
                          disabled={saving}
                          ariaLabel={`Enable reaction ${entry.emoji}`}
                          onChange={(enabled) =>
                            setDraftPragmatics((prev) =>
                              prev
                                ? {
                                    ...prev,
                                    reactions: prev.reactions.map((item, i) =>
                                      i === idx ? { ...item, disabled: !enabled } : item,
                                    ),
                                  }
                                : prev,
                            )
                          }
                        />
                      ) : entry.disabled ? (
                        <Badge tone="neutral">disabled</Badge>
                      ) : null}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}

            {stickers.length > 0 ? (
              <div className="space-y-2">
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
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="font-mono text-[11px] text-[var(--ink-secondary)]">
                            {entry.sticker_id}
                          </span>
                          {entry.tone ? <Badge tone="accent">{entry.tone}</Badge> : null}
                          {!editing && entry.disabled ? <Badge tone="neutral">disabled</Badge> : null}
                        </div>
                        {editing ? (
                          <TextInput
                            value={entry.when_to_use ?? ''}
                            disabled={saving}
                            aria-label={`Sticker ${entry.sticker_id} usage`}
                            onChange={(e) =>
                              setDraftPragmatics((prev) =>
                                prev
                                  ? {
                                      ...prev,
                                      stickers: prev.stickers.map((item, i) =>
                                        i === idx ? { ...item, when_to_use: e.target.value } : item,
                                      ),
                                    }
                                  : prev,
                              )
                            }
                          />
                        ) : (
                          <div className="text-[var(--ink-primary)]">
                            {entry.when_to_use || entry.visual_summary || 'No usage trigger'}
                          </div>
                        )}
                      </div>
                      {editing ? (
                        <Switch
                          checked={!entry.disabled}
                          disabled={saving}
                          ariaLabel={`Enable sticker ${entry.sticker_id}`}
                          onChange={(enabled) =>
                            setDraftPragmatics((prev) =>
                              prev
                                ? {
                                    ...prev,
                                    stickers: prev.stickers.map((item, i) =>
                                      i === idx ? { ...item, disabled: !enabled } : item,
                                    ),
                                  }
                                : prev,
                            )
                          }
                        />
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
        changedCount={changedSectionCount}
        saving={saving}
        error={saveError}
        onDiscard={handleDiscard}
        onSave={() => void handleSaveClone()}
      />
    </div>
  );
}
