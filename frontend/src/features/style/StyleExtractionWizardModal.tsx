import { useEffect, useMemo, useState } from 'react';
import {
  ArrowLeft,
  Check,
  CornerDownRight,
  Pencil,
  Plus,
  Search,
  Sparkles,
  Trash2,
  X,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  ContactSummary,
  CuratedPragmaticsProfile,
  CuratedStyleExcerpt,
  StyleLibraryDetail,
  StyleLibraryExtractionPreview,
  StyleLibraryRedactionHighlight,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Checkbox,
  Modal,
  NumberInput,
  SubtlePanel,
  Switch,
  TextArea,
  TextInput,
  type BadgeTone,
} from '../../ui/primitives';
import { isValidStyleSlug, makeUniqueStyleSlug, slugifyStyleName } from './styleProfileValue';

const MAX_SOURCE_CHATS = 5;
const MAX_LIBRARY_NOTES = 20;

function modeBadgeTone(mode: string): BadgeTone {
  switch (mode) {
    case 'autonomous':
      return 'ok';
    case 'shadow_draft':
      return 'override';
    case 'observe_only':
      return 'accent';
    default:
      return 'neutral';
  }
}

interface RedactedTextSegment {
  kind: 'text' | 'redaction';
  text: string;
  original?: string;
}

/**
 * Splits a sanitized message string into plain segments and highlighted redaction spans.
 * Falls back gracefully to plain text if the operator edited the bubble so spans no longer align.
 */
function buildRedactedSegments(
  sanitizedText: string,
  highlights: StyleLibraryRedactionHighlight[],
): RedactedTextSegment[] {
  if (!sanitizedText || highlights.length === 0) {
    return [{ kind: 'text', text: sanitizedText }];
  }
  const valid = highlights
    .filter(
      (h) =>
        h.start >= 0 &&
        h.end <= sanitizedText.length &&
        h.end >= h.start &&
        sanitizedText.slice(h.start, h.end) === h.replacement,
    )
    .sort((a, b) => a.start - b.start);

  if (valid.length === 0) {
    return [{ kind: 'text', text: sanitizedText }];
  }

  const segments: RedactedTextSegment[] = [];
  let cursor = 0;
  for (const h of valid) {
    if (h.start < cursor) continue;
    if (h.start > cursor) {
      segments.push({ kind: 'text', text: sanitizedText.slice(cursor, h.start) });
    }
    segments.push({
      kind: 'redaction',
      text: h.replacement,
      original: h.original_text,
    });
    cursor = h.end;
  }
  if (cursor < sanitizedText.length) {
    segments.push({ kind: 'text', text: sanitizedText.slice(cursor) });
  }
  return segments;
}

export interface StyleExtractionWizardModalProps {
  open: boolean;
  existingSlugs: ReadonlySet<string>;
  onClose: () => void;
  onSaved: (created: StyleLibraryDetail) => Promise<void>;
}

/**
 * Two-step Multi-Chat Style Extraction Wizard & Interactive Redaction Diff Review
 * (ADR 0017 §4 & §6).
 */
export function StyleExtractionWizardModal({
  open,
  existingSlugs,
  onClose,
  onSaved,
}: StyleExtractionWizardModalProps) {
  const [step, setStep] = useState<'select' | 'review'>('select');

  // Step 1: chat picker + extraction options
  const [contacts, setContacts] = useState<ContactSummary[]>([]);
  const [contactsLoading, setContactsLoading] = useState(false);
  const [contactsError, setContactsError] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedChatIds, setSelectedChatIds] = useState<number[]>([]);
  const [lookbackDays, setLookbackDays] = useState(180);
  const [includeExcerpts, setIncludeExcerpts] = useState(true);
  const [includePragmatics, setIncludePragmatics] = useState(true);
  const [includeStickers, setIncludeStickers] = useState(false);
  const [instructions, setInstructions] = useState('');
  const [extracting, setExtracting] = useState(false);
  const [extractError, setExtractError] = useState<string | null>(null);

  // Step 2: redaction diff review + inline edits + identity
  const [preview, setPreview] = useState<StyleLibraryExtractionPreview | null>(null);
  const [draftName, setDraftName] = useState('');
  const [draftSlug, setDraftSlug] = useState('');
  const [slugTouched, setSlugTouched] = useState(false);
  const [draftDescription, setDraftDescription] = useState('');
  const [draftNotes, setDraftNotes] = useState<string[]>([]);
  const [newNoteDraft, setNewNoteDraft] = useState('');
  const [draftExcerpts, setDraftExcerpts] = useState<CuratedStyleExcerpt[]>([]);
  const [editingBubbleKeys, setEditingBubbleKeys] = useState<Set<string>>(new Set());
  const [draftPragmatics, setDraftPragmatics] = useState<CuratedPragmaticsProfile | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setStep('select');
    setSearchQuery('');
    setSelectedChatIds([]);
    setLookbackDays(180);
    setIncludeExcerpts(true);
    setIncludePragmatics(true);
    setIncludeStickers(false);
    setInstructions('');
    setExtractError(null);
    setPreview(null);
    setSaveError(null);
    setEditingBubbleKeys(new Set());

    let cancelled = false;
    setContactsLoading(true);
    setContactsError(null);
    adminApi
      .listContacts({ includeUnconfigured: true })
      .then((res) => {
        if (!cancelled) {
          setContacts(res.contacts);
        }
      })
      .catch((err) => {
        if (!cancelled) {
          setContactsError(
            err instanceof AdminApiError ? err.message : 'Failed to load contacts list',
          );
        }
      })
      .finally(() => {
        if (!cancelled) setContactsLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open]);

  const filteredContacts = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return contacts;
    return contacts.filter((c) => {
      const haystack = [
        c.display_name ?? '',
        c.username ?? '',
        String(c.chat_id),
        c.policy_mode,
        c.policy_profile,
        ...c.tags,
      ]
        .join(' ')
        .toLowerCase();
      return haystack.includes(q);
    });
  }, [contacts, searchQuery]);

  const toggleChat = (chatId: number) => {
    setExtractError(null);
    setSelectedChatIds((prev) => {
      if (prev.includes(chatId)) {
        return prev.filter((id) => id !== chatId);
      }
      if (prev.length >= MAX_SOURCE_CHATS) {
        return prev;
      }
      return [...prev, chatId];
    });
  };

  const handleExtract = async () => {
    if (selectedChatIds.length === 0) {
      setExtractError('Select between 1 and 5 source chats to extract from.');
      return;
    }
    setExtracting(true);
    setExtractError(null);
    try {
      const clampedLookback = Math.max(1, Math.min(365, Math.round(lookbackDays || 180)));
      const res = await adminApi.extractStyleLibraryPreview({
        source_chat_ids: selectedChatIds,
        lookback_days: clampedLookback,
        include_excerpts: includeExcerpts,
        include_pragmatics: includePragmatics,
        include_stickers: includePragmatics ? includeStickers : false,
        instructions: instructions.trim() ? instructions.trim() : undefined,
      });

      const defaultName = 'Extracted Style';
      const defaultSlug = makeUniqueStyleSlug(slugifyStyleName(defaultName), existingSlugs);

      setPreview(res);
      setDraftName(defaultName);
      setDraftSlug(defaultSlug);
      setSlugTouched(false);
      setDraftDescription(
        `Extracted from ${selectedChatIds.length} ${selectedChatIds.length === 1 ? 'chat' : 'chats'} (${clampedLookback}d lookback).`,
      );
      setDraftNotes([...(res.curated?.pragmatic_notes ?? [])]);
      setNewNoteDraft('');
      setDraftExcerpts(
        (res.curated?.excerpts ?? []).map((ex) => ({
          ...ex,
          messages: ex.messages.map((m) => ({
            ...m,
            reactions: m.reactions ? m.reactions.map((r) => ({ ...r })) : [],
          })),
        })),
      );
      setDraftPragmatics(
        res.pragmatics
          ? {
              stickers: res.pragmatics.stickers.map((s) => ({ ...s })),
              emojis: res.pragmatics.emojis.map((e) => ({ ...e })),
              reactions: res.pragmatics.reactions.map((r) => ({ ...r })),
            }
          : null,
      );
      setEditingBubbleKeys(new Set());
      setSaveError(null);
      setStep('review');
    } catch (err) {
      setExtractError(
        err instanceof AdminApiError ? err.message : 'Failed to extract style profile preview',
      );
    } finally {
      setExtracting(false);
    }
  };

  const redactionsByBubble = useMemo(() => {
    const map = new Map<string, StyleLibraryRedactionHighlight[]>();
    for (const h of preview?.redactions ?? []) {
      const key = `${h.snippet_id}:${h.msg_id}`;
      const list = map.get(key) ?? [];
      list.push(h);
      map.set(key, list);
    }
    return map;
  }, [preview]);

  const trimmedSlug = draftSlug.trim();
  const slugValid = isValidStyleSlug(trimmedSlug);
  const slugTaken = existingSlugs.has(trimmedSlug);

  const handleNameChange = (nextName: string) => {
    setDraftName(nextName);
    if (!slugTouched) {
      setDraftSlug(makeUniqueStyleSlug(slugifyStyleName(nextName), existingSlugs));
    }
  };

  const toggleBubbleEdit = (bubbleKey: string) => {
    setEditingBubbleKeys((prev) => {
      const next = new Set(prev);
      if (next.has(bubbleKey)) {
        next.delete(bubbleKey);
      } else {
        next.add(bubbleKey);
      }
      return next;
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

  const addNote = () => {
    const trimmed = newNoteDraft.trim();
    if (!trimmed || draftNotes.length >= MAX_LIBRARY_NOTES) return;
    setDraftNotes((prev) => [...prev, trimmed]);
    setNewNoteDraft('');
  };

  const handleSaveExtracted = async () => {
    if (!preview) return;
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
          top_emojis: preview.curated?.top_emojis ?? [],
          top_reactions: preview.curated?.top_reactions ?? [],
        },
        metrics: preview.metrics ?? null,
        pragmatics: draftPragmatics,
        source_meta: preview.source_meta ?? null,
        curated_model: preview.curated_model ?? null,
      });
      await onSaved(created);
      onClose();
    } catch (err) {
      setSaveError(
        err instanceof AdminApiError ? err.message : 'Failed to save extracted style profile',
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      onClose={() => {
        if (!extracting && !saving) onClose();
      }}
      size="xl"
      title={
        <span className="flex items-center gap-2">
          <Sparkles className="w-4 h-4 text-[var(--accent)]" />
          <span>
            {step === 'select'
              ? 'Extract Style Profile from Chats'
              : 'Review Redactions & Save Style Profile'}
          </span>
        </span>
      }
      description={
        step === 'select'
          ? 'Synthesize a person-neutral reference template from 1–5 mirrored chats (including ignore and observe_only history). Nothing is saved until you review the redaction diff.'
          : 'Inspect every deterministic redaction highlight, polish notes or bubbles inline, and name your template before saving.'
      }
      footer={
        step === 'select' ? (
          <>
            <Button variant="ghost" size="sm" disabled={extracting} onClick={onClose}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={extracting}
              disabled={selectedChatIds.length === 0 || extracting}
              icon={<Sparkles className="w-3.5 h-3.5" />}
              onClick={() => void handleExtract()}
            >
              Extract Preview ({selectedChatIds.length})
            </Button>
          </>
        ) : (
          <>
            <Button
              variant="ghost"
              size="sm"
              disabled={saving}
              icon={<ArrowLeft className="w-3.5 h-3.5" />}
              onClick={() => {
                setSaveError(null);
                setStep('select');
              }}
            >
              Back
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={saving}
              disabled={saving || !draftName.trim() || !slugValid || slugTaken}
              icon={<Check className="w-3.5 h-3.5" />}
              onClick={() => void handleSaveExtracted()}
            >
              Save to Style Library
            </Button>
          </>
        )
      }
    >
      {step === 'select' ? (
        <div className="space-y-4">
          {extractError ? <Banner tone="danger">{extractError}</Banner> : null}
          {contactsError ? <Banner tone="danger">{contactsError}</Banner> : null}

          {/* Multi-chat picker */}
          <div className="space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                Source Chats (select 1–{MAX_SOURCE_CHATS})
              </div>
              <Badge tone={selectedChatIds.length > 0 ? 'accent' : 'neutral'} mono>
                {selectedChatIds.length} / {MAX_SOURCE_CHATS} selected
              </Badge>
            </div>

            <div className="relative">
              <Search className="w-3.5 h-3.5 text-[var(--ink-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
              <TextInput
                value={searchQuery}
                disabled={extracting}
                placeholder="Search contacts by name, @username, tag, mode, or chat ID…"
                aria-label="Search source chats"
                onChange={(e) => setSearchQuery(e.target.value)}
                className="pl-8"
              />
            </div>

            <div className="max-h-60 overflow-y-auto rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] divide-y divide-[var(--border-subtle)] bg-[var(--surface-card)]">
              {contactsLoading ? (
                <div className="py-8 text-center text-xs text-[var(--ink-muted)]">
                  Loading mirrored chats…
                </div>
              ) : filteredContacts.length === 0 ? (
                <div className="py-8 text-center text-xs text-[var(--ink-muted)]">
                  No chats match your filter.
                </div>
              ) : (
                filteredContacts.map((contact) => {
                  const checked = selectedChatIds.includes(contact.chat_id);
                  const limitReached = !checked && selectedChatIds.length >= MAX_SOURCE_CHATS;
                  const label = contact.display_name?.trim() || `Chat ${contact.chat_id}`;
                  return (
                    <label
                      key={contact.chat_id}
                      className={`flex items-center justify-between gap-3 px-3 py-2.5 text-xs transition-colors ${
                        checked
                          ? 'bg-[var(--accent-soft)]/45'
                          : limitReached
                            ? 'opacity-50 cursor-not-allowed'
                            : 'hover:bg-[var(--surface-subtle)] cursor-pointer'
                      }`}
                    >
                      <div className="flex items-center gap-2.5 min-w-0">
                        <Checkbox
                          checked={checked}
                          disabled={extracting || limitReached}
                          onChange={() => toggleChat(contact.chat_id)}
                          ariaLabel={`Select chat ${label}`}
                        />
                        <div className="min-w-0">
                          <div className="font-medium text-[var(--ink-primary)] truncate">
                            {label}
                            {contact.username ? (
                              <span className="ml-1.5 font-mono text-[11px] font-normal text-[var(--ink-muted)]">
                                @{contact.username}
                              </span>
                            ) : null}
                          </div>
                          <div className="text-[11px] font-mono text-[var(--ink-muted)]">
                            #{contact.chat_id}
                            {!contact.configured ? ' · unconfigured' : ''}
                          </div>
                        </div>
                      </div>
                      <div className="flex flex-wrap items-center justify-end gap-1.5 shrink-0">
                        {contact.tags.map((tag) => (
                          <Badge key={tag} tone="neutral" mono>
                            {tag}
                          </Badge>
                        ))}
                        <Badge tone={modeBadgeTone(contact.policy_mode)} mono>
                          {contact.policy_mode}
                        </Badge>
                      </div>
                    </label>
                  );
                })
              )}
            </div>
          </div>

          {/* Extraction Options */}
          <SubtlePanel className="p-4 space-y-4">
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
              <div className="space-y-2">
                <label className="block text-xs font-medium text-[var(--ink-primary)]">
                  Lookback window (days)
                </label>
                <div className="flex items-center gap-2">
                  <NumberInput
                    value={String(lookbackDays)}
                    onChangeNumber={(n) => setLookbackDays(Math.max(1, Math.min(365, n)))}
                    step={30}
                    disabled={extracting}
                    ariaLabel="Lookback days"
                    className="w-32"
                  />
                  <span className="text-[11px] text-[var(--ink-muted)]">1–365 days</span>
                </div>
              </div>

              <div className="space-y-2.5">
                <div className="flex items-center justify-between gap-3">
                  <span className="text-xs text-[var(--ink-primary)]">
                    Include style references
                  </span>
                  <Switch
                    checked={includeExcerpts}
                    disabled={extracting}
                    ariaLabel="Include style references"
                    onChange={setIncludeExcerpts}
                  />
                </div>
                <div className="flex items-center justify-between gap-3">
                  <span className="text-xs text-[var(--ink-primary)]">
                    Include emoji &amp; reaction pragmatics
                  </span>
                  <Switch
                    checked={includePragmatics}
                    disabled={extracting}
                    ariaLabel="Include emoji and reaction pragmatics"
                    onChange={(next) => {
                      setIncludePragmatics(next);
                      if (!next) setIncludeStickers(false);
                    }}
                  />
                </div>
                <div className="flex items-center justify-between gap-3">
                  <div>
                    <div className="text-xs text-[var(--ink-primary)]">
                      Include connector-local stickers
                    </div>
                    <div className="text-[11px] text-[var(--ink-muted)]">
                      Off by default so templates stay portable across accounts.
                    </div>
                  </div>
                  <Switch
                    checked={includeStickers}
                    disabled={extracting || !includePragmatics}
                    ariaLabel="Include connector-local stickers"
                    onChange={setIncludeStickers}
                  />
                </div>
              </div>
            </div>

            <div className="space-y-2 pt-1">
              <label
                htmlFor="extract-guidance"
                className="block text-xs font-medium text-[var(--ink-primary)]"
              >
                Optional operator guidance
              </label>
              <TextArea
                id="extract-guidance"
                rows={2}
                value={instructions}
                disabled={extracting}
                placeholder="e.g. Focus on concise client scheduling replies; strip all company and project names."
                onChange={(e) => setInstructions(e.target.value)}
              />
            </div>
          </SubtlePanel>
        </div>
      ) : preview ? (
        <div className="space-y-4">
          {saveError ? <Banner tone="danger">{saveError}</Banner> : null}

          {preview.warnings.length > 0 ? (
            <Banner tone="warn">
              <div className="space-y-1">
                <div className="font-semibold">Extraction warnings</div>
                <ul className="list-disc pl-4 space-y-0.5">
                  {preview.warnings.map((w, idx) => (
                    <li key={idx}>{w}</li>
                  ))}
                </ul>
              </div>
            </Banner>
          ) : null}

          {/* Summary Strip */}
          <SubtlePanel className="p-3 flex flex-wrap items-center gap-x-5 gap-y-2 text-xs">
            <div>
              <span className="text-[var(--ink-muted)]">Redactions applied: </span>
              <Badge tone={preview.redactions.length > 0 ? 'accent' : 'neutral'} mono>
                {preview.redactions.length}
              </Badge>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">Notes: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {draftNotes.length}
              </span>
            </div>
            <div>
              <span className="text-[var(--ink-muted)]">References: </span>
              <span className="font-mono font-semibold text-[var(--ink-primary)]">
                {draftExcerpts.length}
              </span>
            </div>
            {preview.curated_model ? (
              <div>
                <span className="text-[var(--ink-muted)]">Model: </span>
                <span className="font-mono text-[var(--ink-secondary)]">
                  {preview.curated_model}
                </span>
              </div>
            ) : null}
          </SubtlePanel>

          {/* Identity Fields */}
          <div className="p-3.5 rounded-[var(--radius-panel)] border border-[var(--accent-border)] bg-[var(--accent-soft)]/25 space-y-3">
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <div className="space-y-1">
                <label
                  htmlFor="extract-save-name"
                  className="block text-xs font-medium text-[var(--ink-primary)]"
                >
                  Profile Name
                </label>
                <TextInput
                  id="extract-save-name"
                  value={draftName}
                  disabled={saving}
                  onChange={(e) => handleNameChange(e.target.value)}
                  placeholder="e.g. Client Concise"
                />
              </div>
              <div className="space-y-1">
                <label
                  htmlFor="extract-save-slug"
                  className="block text-xs font-medium text-[var(--ink-primary)]"
                >
                  Library Slug
                </label>
                <TextInput
                  id="extract-save-slug"
                  mono
                  value={draftSlug}
                  disabled={saving}
                  onChange={(e) => {
                    setSlugTouched(true);
                    setDraftSlug(e.target.value);
                  }}
                  placeholder="client-concise"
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
                htmlFor="extract-save-desc"
                className="block text-xs font-medium text-[var(--ink-primary)]"
              >
                Description
              </label>
              <TextInput
                id="extract-save-desc"
                value={draftDescription}
                disabled={saving}
                onChange={(e) => setDraftDescription(e.target.value)}
                placeholder="Brief note describing when to apply this template"
              />
            </div>
          </div>

          {/* Redaction Diff Review for Excerpts */}
          <div className="space-y-2.5">
            <div className="flex items-center justify-between">
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                Redaction Diff Review ({draftExcerpts.length}{' '}
                {draftExcerpts.length === 1 ? 'reference' : 'references'})
              </div>
              <span className="text-[11px] text-[var(--ink-muted)]">
                Redacted spans show <span className="line-through">original</span> →{' '}
                <span className="font-medium text-[var(--accent-soft-ink)]">replacement</span>.
                Click pencil on any bubble to edit text.
              </span>
            </div>

            {draftExcerpts.length === 0 ? (
              <SubtlePanel className="p-3 text-xs italic text-[var(--ink-muted)]">
                No style references included in this extraction preview.
              </SubtlePanel>
            ) : (
              draftExcerpts.map((excerpt, exIdx) => (
                <div
                  key={`${excerpt.snippet_id}-${exIdx}`}
                  className="rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-subtle)] overflow-hidden"
                >
                  <div className="flex items-center justify-between gap-2 px-3 py-2 border-b border-[var(--border-subtle)] bg-[var(--surface-card)]">
                    <div className="flex flex-wrap items-center gap-2 text-xs">
                      <Badge tone="neutral" mono>
                        {excerpt.slot}
                      </Badge>
                      <span className="font-mono text-[11px] text-[var(--ink-muted)]">
                        {excerpt.snippet_id}
                      </span>
                      {excerpt.why ? (
                        <span className="text-[11px] text-[var(--ink-muted)] italic">
                          — {excerpt.why}
                        </span>
                      ) : null}
                    </div>
                    <Button
                      variant="ghost"
                      size="sm"
                      disabled={saving}
                      aria-label={`Remove extracted excerpt ${exIdx + 1}`}
                      onClick={() =>
                        setDraftExcerpts((prev) => prev.filter((_, i) => i !== exIdx))
                      }
                      className="px-1.5"
                    >
                      <Trash2 className="w-3.5 h-3.5" />
                    </Button>
                  </div>

                  <div className="p-3 space-y-2">
                    {excerpt.messages.map((msg, msgIdx) => {
                      const isOwner = msg.role === 'owner';
                      const bubbleKey = `${excerpt.snippet_id}:${msg.msg_id}`;
                      const highlights = redactionsByBubble.get(bubbleKey) ?? [];
                      const isEditingBubble = editingBubbleKeys.has(bubbleKey);
                      const segments = buildRedactedSegments(msg.text ?? '', highlights);

                      return (
                        <div
                          key={`${bubbleKey}-${msgIdx}`}
                          className={`flex items-start gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border text-xs ${
                            isOwner
                              ? 'bg-[var(--accent-soft)]/50 border-[var(--accent-border)]'
                              : 'bg-[var(--surface-card)] border-[var(--border-subtle)]'
                          }`}
                        >
                          <div className="min-w-0 flex-1 space-y-1.5">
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
                              {highlights.length > 0 ? (
                                <Badge tone="override" mono>
                                  {highlights.length}{' '}
                                  {highlights.length === 1 ? 'redaction' : 'redactions'}
                                </Badge>
                              ) : null}
                            </div>

                            {isEditingBubble ? (
                              <TextInput
                                value={msg.text ?? ''}
                                disabled={saving}
                                aria-label={`Edit extracted bubble #${msg.msg_id}`}
                                onChange={(e) => updateBubbleText(exIdx, msgIdx, e.target.value)}
                              />
                            ) : msg.text ? (
                              <div className="whitespace-pre-wrap break-words text-[var(--ink-primary)] leading-relaxed">
                                {segments.map((seg, sIdx) =>
                                  seg.kind === 'redaction' ? (
                                    <span
                                      key={sIdx}
                                      className="inline-flex flex-wrap items-baseline gap-1 mx-0.5 px-1.5 py-0.5 rounded-[var(--radius-ctrl)] border border-[var(--accent-border)] bg-[var(--surface-card)]"
                                    >
                                      <del className="line-through text-[var(--danger-ink)] text-[11px]">
                                        {seg.original}
                                      </del>
                                      <span className="text-[var(--ink-muted)] text-[10px]">→</span>
                                      <mark className="bg-[var(--accent-soft)] text-[var(--accent-soft-ink)] font-medium px-1 rounded-sm">
                                        {seg.text}
                                      </mark>
                                    </span>
                                  ) : (
                                    <span key={sIdx}>{seg.text}</span>
                                  ),
                                )}
                              </div>
                            ) : (
                              <div className="italic text-[var(--ink-muted)]">
                                (media or reaction only)
                              </div>
                            )}
                          </div>

                          <div className="flex items-center gap-1 shrink-0">
                            <Button
                              variant="ghost"
                              size="sm"
                              disabled={saving}
                              aria-label={
                                isEditingBubble
                                  ? `Done editing bubble #${msg.msg_id}`
                                  : `Edit bubble #${msg.msg_id}`
                              }
                              onClick={() => toggleBubbleEdit(bubbleKey)}
                              className="px-1.5"
                            >
                              {isEditingBubble ? (
                                <Check className="w-3.5 h-3.5" />
                              ) : (
                                <Pencil className="w-3.5 h-3.5" />
                              )}
                            </Button>
                            <Button
                              variant="ghost"
                              size="sm"
                              disabled={saving}
                              aria-label={`Remove extracted bubble #${msg.msg_id}`}
                              onClick={() => removeBubble(exIdx, msgIdx)}
                              className="px-1.5"
                            >
                              <X className="w-3.5 h-3.5" />
                            </Button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </div>
              ))
            )}
          </div>

          {/* Extracted Pragmatic Notes */}
          <div className="space-y-2">
            <div className="text-xs font-semibold text-[var(--ink-primary)]">
              Pragmatic Voice Notes ({draftNotes.length} / {MAX_LIBRARY_NOTES})
            </div>
            <div className="space-y-2">
              {draftNotes.map((note, idx) => (
                <div key={idx} className="flex items-start gap-2">
                  <TextArea
                    rows={2}
                    value={note}
                    disabled={saving}
                    aria-label={`Extracted pragmatic note ${idx + 1}`}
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
                    aria-label={`Remove extracted note ${idx + 1}`}
                    onClick={() => setDraftNotes((prev) => prev.filter((_, i) => i !== idx))}
                    className="mt-1 shrink-0"
                  >
                    <Trash2 className="w-3.5 h-3.5" />
                  </Button>
                </div>
              ))}
              <div className="flex items-start gap-2">
                <TextArea
                  rows={2}
                  value={newNoteDraft}
                  disabled={saving || draftNotes.length >= MAX_LIBRARY_NOTES}
                  placeholder="Add an extra note before saving…"
                  aria-label="New extracted pragmatic note"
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
                  Add
                </Button>
              </div>
            </div>
          </div>

          {/* Extracted Pragmatics */}
          {draftPragmatics &&
          (draftPragmatics.emojis.length > 0 ||
            draftPragmatics.reactions.length > 0 ||
            draftPragmatics.stickers.length > 0) ? (
            <div className="space-y-3">
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                Extracted Pragmatics
              </div>

              {draftPragmatics.emojis.length > 0 ? (
                <div className="space-y-1.5">
                  <div className="text-[11px] font-medium text-[var(--ink-muted)]">
                    Inline Emojis ({draftPragmatics.emojis.length})
                  </div>
                  {draftPragmatics.emojis.map((entry, idx) => (
                    <div
                      key={entry.emoji}
                      className="flex items-center gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-card)] text-xs"
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <TextInput
                        value={entry.meaning_and_register}
                        disabled={saving}
                        aria-label={`Extracted emoji ${entry.emoji} meaning`}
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
                        className="flex-1"
                      />
                      <Switch
                        checked={!entry.disabled}
                        disabled={saving}
                        ariaLabel={`Enable extracted emoji ${entry.emoji}`}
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
                    </div>
                  ))}
                </div>
              ) : null}

              {draftPragmatics.reactions.length > 0 ? (
                <div className="space-y-1.5">
                  <div className="text-[11px] font-medium text-[var(--ink-muted)]">
                    Reactions ({draftPragmatics.reactions.length})
                  </div>
                  {draftPragmatics.reactions.map((entry, idx) => (
                    <div
                      key={entry.emoji}
                      className="flex items-center gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-card)] text-xs"
                    >
                      <span className="text-base leading-none">{entry.emoji}</span>
                      <TextInput
                        value={entry.when_to_use}
                        disabled={saving}
                        aria-label={`Extracted reaction ${entry.emoji} usage`}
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
                        className="flex-1"
                      />
                      <Switch
                        checked={!entry.disabled}
                        disabled={saving}
                        ariaLabel={`Enable extracted reaction ${entry.emoji}`}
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
                    </div>
                  ))}
                </div>
              ) : null}

              {draftPragmatics.stickers.length > 0 ? (
                <div className="space-y-1.5">
                  <div className="text-[11px] font-medium text-[var(--ink-muted)]">
                    Stickers ({draftPragmatics.stickers.length})
                  </div>
                  {draftPragmatics.stickers.map((entry, idx) => (
                    <div
                      key={entry.sticker_id}
                      className="flex items-center gap-2.5 px-3 py-2 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-card)] text-xs"
                    >
                      <span className="font-mono text-[11px] text-[var(--ink-secondary)]">
                        {entry.sticker_emoji ? `${entry.sticker_emoji} ` : ''}
                        {entry.sticker_id}
                      </span>
                      <TextInput
                        value={entry.when_to_use ?? ''}
                        disabled={saving}
                        aria-label={`Extracted sticker ${entry.sticker_id} usage`}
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
                        className="flex-1"
                      />
                      <Switch
                        checked={!entry.disabled}
                        disabled={saving}
                        ariaLabel={`Enable extracted sticker ${entry.sticker_id}`}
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
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}
    </Modal>
  );
}
