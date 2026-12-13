import { useEffect, useState, type ChangeEvent } from 'react';
import { ArrowLeft, Check, FileUp, Upload } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type { StyleLibraryDetail, StyleLibraryImportResult } from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Modal,
  RadioGroup,
  SubtlePanel,
  TextArea,
  TextInput,
  type RadioOption,
} from '../../ui/primitives';
import { isValidStyleSlug, makeUniqueStyleSlug } from './styleProfileValue';

type CollisionMode = 'rename' | 'overwrite';

const COLLISION_OPTIONS: readonly RadioOption<CollisionMode>[] = [
  { id: 'rename', label: 'Import as new slug' },
  { id: 'overwrite', label: 'Overwrite existing' },
];

export interface StyleImportModalProps {
  open: boolean;
  existingSlugs: ReadonlySet<string>;
  onClose: () => void;
  onImported: (imported: StyleLibraryDetail) => Promise<void>;
}

/**
 * Two-step `.envoy-style.json` v1 Import Modal with dry-run validation preview,
 * sticker-probe warnings, and slug-collision resolution (ADR 0017 §5–§6).
 */
export function StyleImportModal({
  open,
  existingSlugs,
  onClose,
  onImported,
}: StyleImportModalProps) {
  const [step, setStep] = useState<'input' | 'preview'>('input');
  const [rawJson, setRawJson] = useState('');
  const [fileName, setFileName] = useState<string | null>(null);
  const [parsedBundle, setParsedBundle] = useState<unknown>(null);
  const [preview, setPreview] = useState<StyleLibraryImportResult | null>(null);
  const [collisionMode, setCollisionMode] = useState<CollisionMode>('rename');
  const [targetSlug, setTargetSlug] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setStep('input');
    setRawJson('');
    setFileName(null);
    setParsedBundle(null);
    setPreview(null);
    setCollisionMode('rename');
    setTargetSlug('');
    setLoading(false);
    setError(null);
  }, [open]);

  const handleFileChange = async (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    setError(null);
    setFileName(file.name);
    try {
      const text = await file.text();
      setRawJson(text);
    } catch {
      setError('Failed to read selected file.');
    }
  };

  const handleDryRunPreview = async () => {
    const trimmed = rawJson.trim();
    if (!trimmed) {
      setError('Upload a .envoy-style.json file or paste JSON first.');
      return;
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(trimmed);
    } catch (err) {
      setError(
        `Invalid JSON: ${err instanceof Error ? err.message : 'Unable to parse JSON input'}`,
      );
      return;
    }

    setLoading(true);
    setError(null);
    try {
      const res = await adminApi.importStyleLibraryProfile(parsed, { dryRun: true });
      setParsedBundle(parsed);
      setPreview(res);
      if (res.collision) {
        setCollisionMode('rename');
        setTargetSlug(makeUniqueStyleSlug(`${res.original_slug}-imported`, existingSlugs));
      } else {
        setTargetSlug(res.resolved_slug);
      }
      setStep('preview');
    } catch (err) {
      setError(
        err instanceof AdminApiError ? err.message : 'Failed to validate .envoy-style.json bundle',
      );
    } finally {
      setLoading(false);
    }
  };

  const trimmedTargetSlug = targetSlug.trim();
  const renameInvalid =
    Boolean(preview?.collision && collisionMode === 'rename') &&
    (!isValidStyleSlug(trimmedTargetSlug) || existingSlugs.has(trimmedTargetSlug));

  const handleConfirmImport = async () => {
    if (!preview || !parsedBundle) return;
    if (preview.collision && collisionMode === 'rename') {
      if (!isValidStyleSlug(trimmedTargetSlug)) {
        setError('Target slug must match a-z, 0-9, hyphens, or underscores (max 64 chars).');
        return;
      }
      if (existingSlugs.has(trimmedTargetSlug)) {
        setError(`Slug "${trimmedTargetSlug}" already exists. Pick a different slug or overwrite.`);
        return;
      }
    }

    setLoading(true);
    setError(null);
    try {
      const options = preview.collision
        ? collisionMode === 'overwrite'
          ? { dryRun: false, overwrite: true }
          : { dryRun: false, targetSlug: trimmedTargetSlug, overwrite: false }
        : { dryRun: false };
      const committed = await adminApi.importStyleLibraryProfile(parsedBundle, options);
      await onImported(committed.profile);
      onClose();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to import style profile');
    } finally {
      setLoading(false);
    }
  };

  const previewProfile = preview?.profile;
  const previewNotes = previewProfile?.curated?.pragmatic_notes ?? [];
  const previewExcerpts = previewProfile?.curated?.excerpts ?? [];
  const previewEmojis = previewProfile?.pragmatics?.emojis ?? [];
  const previewReactions = previewProfile?.pragmatics?.reactions ?? [];
  const previewStickers = previewProfile?.pragmatics?.stickers ?? [];

  return (
    <Modal
      open={open}
      onClose={() => {
        if (!loading) onClose();
      }}
      size="lg"
      title={
        <span className="flex items-center gap-2">
          <Upload className="w-4 h-4 text-[var(--accent)]" />
          <span>
            {step === 'input'
              ? 'Import .envoy-style.json Profile'
              : 'Preview & Confirm Style Profile Import'}
          </span>
        </span>
      }
      description={
        step === 'input'
          ? 'Upload or paste a portable .envoy-style.json (v1) bundle. Envoy validates schema, checks slug collisions, and probes local stickers in a dry-run preview before writing.'
          : 'Review the parsed profile contents, sticker warnings, and target slug before saving.'
      }
      footer={
        step === 'input' ? (
          <>
            <Button variant="ghost" size="sm" disabled={loading} onClick={onClose}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={loading}
              disabled={!rawJson.trim() || loading}
              onClick={() => void handleDryRunPreview()}
            >
              Preview Import
            </Button>
          </>
        ) : (
          <>
            <Button
              variant="ghost"
              size="sm"
              disabled={loading}
              icon={<ArrowLeft className="w-3.5 h-3.5" />}
              onClick={() => {
                setError(null);
                setStep('input');
              }}
            >
              Back
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={loading}
              disabled={loading || renameInvalid}
              icon={<Check className="w-3.5 h-3.5" />}
              onClick={() => void handleConfirmImport()}
            >
              {preview?.collision && collisionMode === 'overwrite'
                ? `Overwrite ${preview.original_slug}`
                : 'Confirm Import'}
            </Button>
          </>
        )
      }
    >
      {step === 'input' ? (
        <div className="space-y-4">
          {error ? <Banner tone="danger">{error}</Banner> : null}

          <div className="space-y-1.5">
            <label
              htmlFor="style-import-file"
              className="flex flex-col items-center justify-center gap-1.5 px-4 py-5 rounded-[var(--radius-panel)] border border-dashed border-[var(--border-strong)] bg-[var(--surface-subtle)] hover:bg-[var(--surface-card)] transition-colors cursor-pointer text-center"
            >
              <FileUp className="w-5 h-5 text-[var(--accent)]" />
              <div className="text-xs font-medium text-[var(--ink-primary)]">
                {fileName ? `Loaded: ${fileName}` : 'Choose a .envoy-style.json file'}
              </div>
              <div className="text-[11px] text-[var(--ink-muted)]">
                Schema v1 · max 1 MiB · or paste JSON directly below
              </div>
              <input
                id="style-import-file"
                type="file"
                accept=".json,.envoy-style.json,application/json"
                disabled={loading}
                onChange={(e) => void handleFileChange(e)}
                className="sr-only"
              />
            </label>
          </div>

          <div className="space-y-1">
            <label
              htmlFor="style-import-json"
              className="block text-xs font-medium text-[var(--ink-primary)]"
            >
              Bundle JSON
            </label>
            <TextArea
              id="style-import-json"
              rows={9}
              mono
              value={rawJson}
              disabled={loading}
              placeholder='{"schema_version": 1, "style_profile": { ... }}'
              onChange={(e) => {
                setError(null);
                setRawJson(e.target.value);
              }}
            />
          </div>
        </div>
      ) : preview && previewProfile ? (
        <div className="space-y-4">
          {error ? <Banner tone="danger">{error}</Banner> : null}

          {preview.warnings.length > 0 ? (
            <Banner tone="warn">
              <div className="space-y-1">
                <div className="font-semibold">
                  Import warnings ({preview.warnings.length})
                </div>
                <ul className="list-disc pl-4 space-y-0.5">
                  {preview.warnings.map((w, idx) => (
                    <li key={idx}>{w}</li>
                  ))}
                </ul>
              </div>
            </Banner>
          ) : null}

          {/* Collision resolution */}
          {preview.collision ? (
            <div className="p-3.5 rounded-[var(--radius-panel)] border border-[var(--warn-border)] bg-[var(--warn-soft)]/35 space-y-3">
              <div className="text-xs text-[var(--ink-primary)]">
                A profile with slug{' '}
                <code className="font-mono font-semibold">{preview.original_slug}</code> already
                exists in the Style Library. Choose how to resolve this collision:
              </div>
              <RadioGroup
                options={COLLISION_OPTIONS}
                value={collisionMode}
                onChange={(next) => {
                  setError(null);
                  setCollisionMode(next);
                }}
                ariaLabel="Slug collision resolution"
              />
              {collisionMode === 'rename' ? (
                <div className="space-y-1">
                  <label
                    htmlFor="style-import-target-slug"
                    className="block text-xs font-medium text-[var(--ink-primary)]"
                  >
                    New Library Slug
                  </label>
                  <TextInput
                    id="style-import-target-slug"
                    mono
                    value={targetSlug}
                    disabled={loading}
                    onChange={(e) => {
                      setError(null);
                      setTargetSlug(e.target.value);
                    }}
                    placeholder="custom-slug"
                  />
                  {!isValidStyleSlug(trimmedTargetSlug) ? (
                    <p className="text-[11px] text-[var(--danger-ink)]">
                      Use lowercase letters, digits, hyphens, or underscores (max 64 chars).
                    </p>
                  ) : existingSlugs.has(trimmedTargetSlug) ? (
                    <p className="text-[11px] text-[var(--danger-ink)]">
                      Slug <code className="font-mono">{trimmedTargetSlug}</code> already exists.
                    </p>
                  ) : (
                    <p className="text-[11px] text-[var(--ink-muted)]">
                      Will import as <code className="font-mono">library:{trimmedTargetSlug}</code>.
                    </p>
                  )}
                </div>
              ) : (
                <p className="text-[11px] text-[var(--ink-secondary)]">
                  Overwriting replaces <code className="font-mono">{preview.original_slug}</code>{' '}
                  and evicts active prompt-cache sessions bound to it.
                </p>
              )}
            </div>
          ) : null}

          {/* Human-readable preview */}
          <SubtlePanel className="p-3.5 space-y-2.5 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2">
                <span className="font-semibold text-sm text-[var(--ink-primary)]">
                  {previewProfile.name}
                </span>
                <Badge tone="accent" mono>
                  library:
                  {preview.collision && collisionMode === 'rename'
                    ? trimmedTargetSlug || preview.original_slug
                    : preview.original_slug}
                </Badge>
                <Badge tone="neutral" mono>
                  schema v{preview.schema_version}
                </Badge>
              </div>
            </div>
            {previewProfile.description ? (
              <p className="text-[var(--ink-secondary)]">{previewProfile.description}</p>
            ) : null}
            <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px] text-[var(--ink-muted)] pt-1">
              <span>
                Notes: <strong className="font-mono text-[var(--ink-primary)]">{previewNotes.length}</strong>
              </span>
              <span>
                References:{' '}
                <strong className="font-mono text-[var(--ink-primary)]">{previewExcerpts.length}</strong>
              </span>
              <span>
                Emojis:{' '}
                <strong className="font-mono text-[var(--ink-primary)]">{previewEmojis.length}</strong>
              </span>
              <span>
                Reactions:{' '}
                <strong className="font-mono text-[var(--ink-primary)]">{previewReactions.length}</strong>
              </span>
              <span>
                Stickers:{' '}
                <strong className="font-mono text-[var(--ink-primary)]">
                  {previewStickers.filter((s) => !s.disabled).length}/{previewStickers.length} enabled
                </strong>
              </span>
            </div>
          </SubtlePanel>

          {previewNotes.length > 0 ? (
            <div className="space-y-1.5">
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                Pragmatic Notes Preview
              </div>
              <div className="space-y-1.5 max-h-40 overflow-y-auto">
                {previewNotes.map((note, idx) => (
                  <SubtlePanel key={idx} className="px-3 py-2 text-xs text-[var(--ink-primary)]">
                    {note}
                  </SubtlePanel>
                ))}
              </div>
            </div>
          ) : null}

          {previewExcerpts.length > 0 ? (
            <div className="space-y-1.5">
              <div className="text-xs font-semibold text-[var(--ink-primary)]">
                Style References Preview ({previewExcerpts.length})
              </div>
              <div className="space-y-2 max-h-48 overflow-y-auto">
                {previewExcerpts.map((ex, idx) => (
                  <SubtlePanel key={`${ex.snippet_id}-${idx}`} className="p-2.5 space-y-1 text-xs">
                    <div className="flex items-center gap-2">
                      <Badge tone="neutral" mono>
                        {ex.slot}
                      </Badge>
                      <span className="text-[11px] text-[var(--ink-muted)]">
                        {ex.messages.length} bubble{ex.messages.length === 1 ? '' : 's'}
                      </span>
                    </div>
                    {ex.messages.slice(0, 3).map((m, mIdx) => (
                      <div key={mIdx} className="text-[11px] text-[var(--ink-primary)] truncate">
                        <span className="font-mono text-[var(--ink-muted)] mr-1.5">
                          [{m.role}]
                        </span>
                        {m.text || '(media)'}
                      </div>
                    ))}
                  </SubtlePanel>
                ))}
              </div>
            </div>
          ) : null}
        </div>
      ) : null}
    </Modal>
  );
}
