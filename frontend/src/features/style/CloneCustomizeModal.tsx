import { useEffect, useState } from 'react';
import { Copy, Plus, Trash2, X } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  CuratedPragmaticsProfile,
  CuratedStyleExcerpt,
  ScopeType,
  StyleLibraryDetail,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  CollapsibleReveal,
  Modal,
  SubtlePanel,
  Switch,
  TextArea,
  TextInput,
} from '../../ui/primitives';
import {
  formatStyleProfileValue,
  isValidStyleSlug,
  slugifyStyleName,
} from './styleProfileValue';

export interface CloneCustomizeModalProps {
  open: boolean;
  sourceProfile: StyleLibraryDetail;
  scopeType: ScopeType;
  scopeKey: string;
  scopeLabel: string;
  existingSlugs: ReadonlySet<string>;
  onClose: () => void;
  onCompleted: (created: StyleLibraryDetail) => Promise<void>;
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

export function CloneCustomizeModal({
  open,
  sourceProfile,
  scopeType,
  scopeKey,
  scopeLabel,
  existingSlugs,
  onClose,
  onCompleted,
}: CloneCustomizeModalProps) {
  const [name, setName] = useState('');
  const [slug, setSlug] = useState('');
  const [slugTouched, setSlugTouched] = useState(false);
  const [description, setDescription] = useState('');
  const [notes, setNotes] = useState<string[]>([]);
  const [excerpts, setExcerpts] = useState<CuratedStyleExcerpt[]>([]);
  const [pragmatics, setPragmatics] = useState<CuratedPragmaticsProfile | null>(null);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    const defaultName = `${sourceProfile.name} (${scopeLabel})`;
    const defaultSlug = makeUniqueSlug(
      slugifyStyleName(`${sourceProfile.slug}-${scopeKey}`, `${sourceProfile.slug}-custom`),
      existingSlugs,
    );
    setName(defaultName);
    setSlug(defaultSlug);
    setSlugTouched(false);
    setDescription(sourceProfile.description ?? '');
    setNotes([...(sourceProfile.curated?.pragmatic_notes ?? [])]);
    setExcerpts(
      (sourceProfile.curated?.excerpts ?? []).map((ex) => ({
        ...ex,
        messages: ex.messages.map((m) => ({
          ...m,
          reactions: m.reactions ? m.reactions.map((r) => ({ ...r })) : undefined,
        })),
      })),
    );
    setPragmatics(
      sourceProfile.pragmatics
        ? {
            stickers: sourceProfile.pragmatics.stickers.map((s) => ({ ...s })),
            emojis: sourceProfile.pragmatics.emojis.map((e) => ({ ...e })),
            reactions: sourceProfile.pragmatics.reactions.map((r) => ({ ...r })),
          }
        : null,
    );
    setError(null);
  }, [open, sourceProfile, scopeKey, scopeLabel, existingSlugs]);

  const handleNameChange = (nextName: string) => {
    setName(nextName);
    if (!slugTouched) {
      setSlug(makeUniqueSlug(slugifyStyleName(nextName, `${sourceProfile.slug}-custom`), existingSlugs));
    }
  };

  const trimmedSlug = slug.trim();
  const slugValid = isValidStyleSlug(trimmedSlug);
  const slugTaken = existingSlugs.has(trimmedSlug);
  const canSave = name.trim().length > 0 && slugValid && !slugTaken && !saving;

  const handleSave = async () => {
    if (!canSave) return;
    setSaving(true);
    setError(null);
    try {
      const cleanedNotes = notes.map((n) => n.trim()).filter((n) => n.length > 0);
      const cleanedExcerpts = excerpts.filter((ex) => ex.messages.length > 0);
      const created = await adminApi.createStyleLibraryProfile({
        slug: trimmedSlug,
        name: name.trim(),
        description: description.trim(),
        curated: {
          pragmatic_notes: cleanedNotes,
          excerpts: cleanedExcerpts,
          top_emojis: sourceProfile.curated?.top_emojis ?? [],
          top_reactions: sourceProfile.curated?.top_reactions ?? [],
        },
        metrics: sourceProfile.metrics ?? null,
        pragmatics,
        source_meta: {
          cloned_from: sourceProfile.slug,
          created_for_scope: `${scopeType}:${scopeKey}`,
        },
        curated_model: sourceProfile.curated_model ?? null,
      });

      await adminApi.patchPolicyScope(scopeType, scopeKey, {
        fields: {
          style_profile: formatStyleProfileValue('library', created.slug),
        },
      });

      await onCompleted(created);
      onClose();
    } catch (err) {
      setError(
        err instanceof AdminApiError
          ? err.message
          : 'Failed to clone and apply customized style profile',
      );
    } finally {
      setSaving(false);
    }
  };

  const updateNote = (idx: number, val: string) => {
    setNotes((prev) => prev.map((n, i) => (i === idx ? val : n)));
  };

  const removeNote = (idx: number) => {
    setNotes((prev) => prev.filter((_, i) => i !== idx));
  };

  const updateBubbleText = (exIdx: number, msgIdx: number, text: string) => {
    setExcerpts((prev) =>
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
    setExcerpts((prev) =>
      prev
        .map((ex, i) =>
          i !== exIdx ? ex : { ...ex, messages: ex.messages.filter((_, j) => j !== msgIdx) },
        )
        .filter((ex) => ex.messages.length > 0),
    );
  };

  const removeExcerpt = (exIdx: number) => {
    setExcerpts((prev) => prev.filter((_, i) => i !== exIdx));
  };

  return (
    <Modal
      open={open}
      onClose={saving ? () => undefined : onClose}
      size="xl"
      title={`Clone & Customize for ${scopeLabel}`}
      description={`Creates a new profile in the Style Library cloned from "${sourceProfile.name}" and binds ${scopeType}:${scopeKey} to it atomically.`}
      footer={
        <>
          <Button variant="ghost" size="sm" disabled={saving} onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={saving}
            disabled={!canSave}
            icon={<Copy className="w-3.5 h-3.5" />}
            onClick={handleSave}
          >
            Save to Library & Apply
          </Button>
        </>
      }
    >
      <div className="space-y-5 max-h-[68vh] overflow-y-auto pr-1">
        <CollapsibleReveal open={Boolean(error)}>
          {error ? <Banner tone="danger">{error}</Banner> : null}
        </CollapsibleReveal>

        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <div className="space-y-1">
            <label
              htmlFor="clone-style-name"
              className="block text-xs font-medium text-[var(--ink-primary)]"
            >
              Profile Name
            </label>
            <TextInput
              id="clone-style-name"
              value={name}
              onChange={(e) => handleNameChange(e.target.value)}
              placeholder="e.g. Client Formal (Company A)"
              disabled={saving}
            />
          </div>
          <div className="space-y-1">
            <label
              htmlFor="clone-style-slug"
              className="block text-xs font-medium text-[var(--ink-primary)]"
            >
              Library Slug
            </label>
            <TextInput
              id="clone-style-slug"
              mono
              value={slug}
              onChange={(e) => {
                setSlugTouched(true);
                setSlug(e.target.value);
              }}
              placeholder="client-formal-company-a"
              disabled={saving}
            />
            {!slugValid ? (
              <p className="text-[11px] text-[var(--danger-ink)]">
                Lowercase letters, digits, hyphens, or underscores (`a-z0-9_-`, max 64 chars).
              </p>
            ) : slugTaken ? (
              <p className="text-[11px] text-[var(--danger-ink)]">
                Slug <code className="font-mono">{trimmedSlug}</code> already exists in Style Library.
              </p>
            ) : (
              <p className="text-[11px] text-[var(--ink-muted)]">
                Will apply <code className="font-mono">library:{trimmedSlug}</code> to{' '}
                <code className="font-mono">
                  {scopeType}:{scopeKey}
                </code>
                .
              </p>
            )}
          </div>
        </div>

        <div className="space-y-1">
          <label
            htmlFor="clone-style-description"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Description
          </label>
          <TextInput
            id="clone-style-description"
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            placeholder="Brief note describing when to apply this style template"
            disabled={saving}
          />
        </div>

        <div className="space-y-2">
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-semibold text-[var(--ink-primary)]">
              Pragmatic Voice Notes ({notes.length})
            </span>
            <Button
              variant="secondary"
              size="sm"
              icon={<Plus className="w-3 h-3" />}
              disabled={saving || notes.length >= 20}
              onClick={() => setNotes((prev) => [...prev, ''])}
            >
              Add Note
            </Button>
          </div>
          {notes.length === 0 ? (
            <div className="text-xs text-[var(--ink-muted)] italic">
              No pragmatic notes. Click &ldquo;Add Note&rdquo; to add voice guidance.
            </div>
          ) : (
            <div className="space-y-2">
              {notes.map((note, idx) => (
                <div key={idx} className="flex items-start gap-2">
                  <TextArea
                    rows={2}
                    value={note}
                    onChange={(e) => updateNote(idx, e.target.value)}
                    placeholder="Concise voice or register habit..."
                    disabled={saving}
                    className="flex-1"
                  />
                  <Button
                    variant="ghost"
                    size="sm"
                    aria-label={`Remove note ${idx + 1}`}
                    disabled={saving}
                    onClick={() => removeNote(idx)}
                    icon={<Trash2 className="w-3.5 h-3.5" />}
                  />
                </div>
              ))}
            </div>
          )}
        </div>

        {excerpts.length > 0 ? (
          <div className="space-y-2">
            <div className="text-xs font-semibold text-[var(--ink-primary)]">
              Reference Excerpts ({excerpts.length})
            </div>
            <div className="space-y-2.5">
              {excerpts.map((ex, exIdx) => (
                <SubtlePanel key={`${ex.snippet_id}-${exIdx}`} className="p-3 space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-1.5">
                      <Badge tone="neutral" mono>
                        {ex.slot}
                      </Badge>
                      <span className="text-[11px] font-mono text-[var(--ink-muted)]">
                        {ex.snippet_id}
                      </span>
                    </div>
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={saving}
                      onClick={() => removeExcerpt(exIdx)}
                      icon={<Trash2 className="w-3 h-3" />}
                    >
                      Remove Excerpt
                    </Button>
                  </div>
                  <div className="space-y-1.5">
                    {ex.messages.map((msg, msgIdx) => (
                      <div key={msg.msg_id} className="flex items-start gap-2">
                        <span className="mt-1.5 shrink-0">
                          <Badge tone={msg.role === 'owner' ? 'accent' : 'neutral'} mono>
                            {msg.role}
                          </Badge>
                        </span>
                        <TextInput
                          value={msg.text ?? ''}
                          onChange={(e) => updateBubbleText(exIdx, msgIdx, e.target.value)}
                          disabled={saving}
                          className="flex-1"
                        />
                        <Button
                          variant="ghost"
                          size="sm"
                          aria-label={`Remove bubble ${msg.msg_id}`}
                          disabled={saving}
                          onClick={() => removeBubble(exIdx, msgIdx)}
                          icon={<X className="w-3.5 h-3.5" />}
                        />
                      </div>
                    ))}
                  </div>
                </SubtlePanel>
              ))}
            </div>
          </div>
        ) : null}

        {pragmatics &&
        (pragmatics.emojis.length > 0 ||
          pragmatics.reactions.length > 0 ||
          pragmatics.stickers.length > 0) ? (
          <div className="space-y-3">
            <div className="text-xs font-semibold text-[var(--ink-primary)]">
              Pragmatics Toggles
            </div>
            {pragmatics.emojis.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-[11px] text-[var(--ink-muted)]">Inline Emojis</div>
                {pragmatics.emojis.map((entry, idx) => (
                  <div
                    key={entry.emoji}
                    className="flex items-center gap-2 px-2.5 py-1.5 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs"
                  >
                    <span className="text-base leading-none">{entry.emoji}</span>
                    <span className="flex-1 truncate text-[var(--ink-primary)]">
                      {entry.meaning_and_register}
                    </span>
                    <Switch
                      checked={!entry.disabled}
                      disabled={saving}
                      ariaLabel={`Enable emoji ${entry.emoji}`}
                      onChange={(enabled) =>
                        setPragmatics((prev) =>
                          prev
                            ? {
                                ...prev,
                                emojis: prev.emojis.map((e, i) =>
                                  i === idx ? { ...e, disabled: !enabled } : e,
                                ),
                              }
                            : prev,
                        )
                      }
                    />
                  </div>
                ))}
              </div>
            ) : null}
            {pragmatics.reactions.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-[11px] text-[var(--ink-muted)]">Reactions</div>
                {pragmatics.reactions.map((entry, idx) => (
                  <div
                    key={entry.emoji}
                    className="flex items-center gap-2 px-2.5 py-1.5 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs"
                  >
                    <span className="text-base leading-none">{entry.emoji}</span>
                    <span className="flex-1 truncate text-[var(--ink-primary)]">
                      {entry.when_to_use}
                    </span>
                    <Switch
                      checked={!entry.disabled}
                      disabled={saving}
                      ariaLabel={`Enable reaction ${entry.emoji}`}
                      onChange={(enabled) =>
                        setPragmatics((prev) =>
                          prev
                            ? {
                                ...prev,
                                reactions: prev.reactions.map((r, i) =>
                                  i === idx ? { ...r, disabled: !enabled } : r,
                                ),
                              }
                            : prev,
                        )
                      }
                    />
                  </div>
                ))}
              </div>
            ) : null}
            {pragmatics.stickers.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-[11px] text-[var(--ink-muted)]">Stickers</div>
                {pragmatics.stickers.map((entry, idx) => (
                  <div
                    key={entry.sticker_id}
                    className="flex items-center gap-2 px-2.5 py-1.5 rounded-[var(--radius-control)] border border-[var(--border-subtle)] text-xs"
                  >
                    <span className="font-mono text-[11px] text-[var(--ink-secondary)]">
                      {entry.sticker_emoji ? `${entry.sticker_emoji} ` : ''}
                      {entry.sticker_id}
                    </span>
                    <span className="flex-1 truncate text-[var(--ink-primary)]">
                      {entry.when_to_use || entry.visual_summary || ''}
                    </span>
                    <Switch
                      checked={!entry.disabled}
                      disabled={saving}
                      ariaLabel={`Enable sticker ${entry.sticker_id}`}
                      onChange={(enabled) =>
                        setPragmatics((prev) =>
                          prev
                            ? {
                                ...prev,
                                stickers: prev.stickers.map((s, i) =>
                                  i === idx ? { ...s, disabled: !enabled } : s,
                                ),
                              }
                            : prev,
                        )
                      }
                    />
                  </div>
                ))}
              </div>
            ) : null}
          </div>
        ) : null}
      </div>
    </Modal>
  );
}
