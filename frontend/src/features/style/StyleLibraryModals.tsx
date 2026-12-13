import { useEffect, useState } from 'react';
import { AlertTriangle, Check, Copy, Download, Plus, Trash2 } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import type {
  StyleLibraryDeleteResult,
  StyleLibraryDetail,
  StyleLibraryScopeReference,
} from '../../api/types';
import { Badge, Banner, Button, Checkbox, Modal, SubtlePanel, TextInput } from '../../ui/primitives';
import {
  formatScopeReferenceLabel,
  isValidStyleSlug,
  makeUniqueStyleSlug,
  slugifyStyleName,
} from './styleProfileValue';

/* ---------- New Blank Profile Modal ---------- */

export interface CreateBlankProfileModalProps {
  open: boolean;
  existingSlugs: ReadonlySet<string>;
  onClose: () => void;
  onCreated: (created: StyleLibraryDetail) => Promise<void>;
}

export function CreateBlankProfileModal({
  open,
  existingSlugs,
  onClose,
  onCreated,
}: CreateBlankProfileModalProps) {
  const [name, setName] = useState('');
  const [slug, setSlug] = useState('');
  const [slugTouched, setSlugTouched] = useState(false);
  const [description, setDescription] = useState('');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setName('');
    setSlug('');
    setSlugTouched(false);
    setDescription('');
    setSaving(false);
    setError(null);
  }, [open]);

  const trimmedSlug = slug.trim();
  const slugValid = isValidStyleSlug(trimmedSlug);
  const slugTaken = existingSlugs.has(trimmedSlug);

  const handleNameChange = (next: string) => {
    setName(next);
    setError(null);
    if (!slugTouched) {
      setSlug(next.trim() ? makeUniqueStyleSlug(slugifyStyleName(next), existingSlugs) : '');
    }
  };

  const handleCreate = async () => {
    if (!name.trim()) {
      setError('Profile name must not be blank.');
      return;
    }
    if (!slugValid) {
      setError('Slug must match a-z, 0-9, hyphens, or underscores (max 64 chars).');
      return;
    }
    if (slugTaken) {
      setError(`Slug "${trimmedSlug}" already exists.`);
      return;
    }
    setSaving(true);
    setError(null);
    try {
      const created = await adminApi.createStyleLibraryProfile({
        slug: trimmedSlug,
        name: name.trim(),
        description: description.trim(),
        curated: {
          pragmatic_notes: [],
          excerpts: [],
          top_emojis: [],
          top_reactions: [],
        },
      });
      await onCreated(created);
      onClose();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to create style profile');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      onClose={() => {
        if (!saving) onClose();
      }}
      title="New Blank Style Profile"
      description="Create an empty library template and open it in the editor to author notes, examples, and pragmatics."
      footer={
        <>
          <Button variant="ghost" size="sm" disabled={saving} onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={saving}
            disabled={saving || !name.trim() || !slugValid || slugTaken}
            icon={<Plus className="w-3.5 h-3.5" />}
            onClick={() => void handleCreate()}
          >
            Create Profile
          </Button>
        </>
      }
    >
      <div className="space-y-3">
        {error ? <Banner tone="danger">{error}</Banner> : null}

        <div className="space-y-1">
          <label
            htmlFor="create-style-name"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Profile Name
          </label>
          <TextInput
            id="create-style-name"
            value={name}
            disabled={saving}
            placeholder="e.g. Executive Brief"
            onChange={(e) => handleNameChange(e.target.value)}
          />
        </div>

        <div className="space-y-1">
          <label
            htmlFor="create-style-slug"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Library Slug
          </label>
          <TextInput
            id="create-style-slug"
            mono
            value={slug}
            disabled={saving}
            placeholder="executive-brief"
            onChange={(e) => {
              setSlugTouched(true);
              setError(null);
              setSlug(e.target.value);
            }}
          />
          {trimmedSlug && !slugValid ? (
            <p className="text-[11px] text-[var(--danger-ink)]">
              Use lowercase letters, digits, hyphens, or underscores (max 64 chars).
            </p>
          ) : trimmedSlug && slugTaken ? (
            <p className="text-[11px] text-[var(--danger-ink)]">
              Slug <code className="font-mono">{trimmedSlug}</code> already exists.
            </p>
          ) : trimmedSlug ? (
            <p className="text-[11px] text-[var(--ink-muted)]">
              Policy reference: <code className="font-mono">library:{trimmedSlug}</code>
            </p>
          ) : null}
        </div>

        <div className="space-y-1">
          <label
            htmlFor="create-style-desc"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            Description (optional)
          </label>
          <TextInput
            id="create-style-desc"
            value={description}
            disabled={saving}
            placeholder="Short summary of when to apply this style template"
            onChange={(e) => setDescription(e.target.value)}
          />
        </div>
      </div>
    </Modal>
  );
}

/* ---------- Clone Profile Modal ---------- */

export interface CloneStyleProfileModalProps {
  open: boolean;
  source: StyleLibraryDetail | null;
  existingSlugs: ReadonlySet<string>;
  onClose: () => void;
  onCloned: (cloned: StyleLibraryDetail) => Promise<void>;
}

export function CloneStyleProfileModal({
  open,
  source,
  existingSlugs,
  onClose,
  onCloned,
}: CloneStyleProfileModalProps) {
  const [name, setName] = useState('');
  const [slug, setSlug] = useState('');
  const [slugTouched, setSlugTouched] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open || !source) return;
    const defaultName = `${source.name} Copy`;
    const defaultSlug = makeUniqueStyleSlug(`${source.slug}-copy`, existingSlugs);
    setName(defaultName);
    setSlug(defaultSlug);
    setSlugTouched(false);
    setSaving(false);
    setError(null);
  }, [open, source, existingSlugs]);

  const trimmedSlug = slug.trim();
  const slugValid = isValidStyleSlug(trimmedSlug);
  const slugTaken = existingSlugs.has(trimmedSlug);

  const handleClone = async () => {
    if (!source) return;
    if (!name.trim() || !slugValid || slugTaken) return;
    setSaving(true);
    setError(null);
    try {
      const cloned = await adminApi.cloneStyleLibraryProfile(source.slug, {
        slug: trimmedSlug,
        name: name.trim(),
      });
      await onCloned(cloned);
      onClose();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to clone style profile');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open && Boolean(source)}
      onClose={() => {
        if (!saving) onClose();
      }}
      title="Clone Style Profile"
      description={
        source
          ? `Duplicate "${source.name}" (${source.slug}) into a new independent library template.`
          : undefined
      }
      footer={
        <>
          <Button variant="ghost" size="sm" disabled={saving} onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={saving}
            disabled={saving || !name.trim() || !slugValid || slugTaken}
            icon={<Copy className="w-3.5 h-3.5" />}
            onClick={() => void handleClone()}
          >
            Clone Profile
          </Button>
        </>
      }
    >
      <div className="space-y-3">
        {error ? <Banner tone="danger">{error}</Banner> : null}

        <div className="space-y-1">
          <label
            htmlFor="clone-style-name"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            New Profile Name
          </label>
          <TextInput
            id="clone-style-name"
            value={name}
            disabled={saving}
            onChange={(e) => {
              const next = e.target.value;
              setName(next);
              setError(null);
              if (!slugTouched) {
                setSlug(makeUniqueStyleSlug(slugifyStyleName(next), existingSlugs));
              }
            }}
          />
        </div>

        <div className="space-y-1">
          <label
            htmlFor="clone-style-slug"
            className="block text-xs font-medium text-[var(--ink-primary)]"
          >
            New Library Slug
          </label>
          <TextInput
            id="clone-style-slug"
            mono
            value={slug}
            disabled={saving}
            onChange={(e) => {
              setSlugTouched(true);
              setError(null);
              setSlug(e.target.value);
            }}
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
    </Modal>
  );
}

/* ---------- Export JSON Modal ---------- */

export interface ExportStyleProfileModalProps {
  open: boolean;
  profile: StyleLibraryDetail | null;
  onClose: () => void;
}

export function ExportStyleProfileModal({
  open,
  profile,
  onClose,
}: ExportStyleProfileModalProps) {
  const [includeStickers, setIncludeStickers] = useState(false);
  const [exporting, setExporting] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    setIncludeStickers(false);
    setExporting(false);
    setCopied(false);
    setError(null);
  }, [open]);

  const stickerCount = profile?.pragmatics?.stickers?.length ?? 0;

  const handleDownload = async () => {
    if (!profile) return;
    setExporting(true);
    setError(null);
    try {
      const bundle = await adminApi.exportStyleLibraryProfile(profile.slug, includeStickers);
      const json = JSON.stringify(bundle, null, 2);
      const blob = new Blob([json], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `${profile.slug}.envoy-style.json`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      onClose();
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to export style profile');
    } finally {
      setExporting(false);
    }
  };

  const handleCopy = async () => {
    if (!profile) return;
    setExporting(true);
    setError(null);
    try {
      const bundle = await adminApi.exportStyleLibraryProfile(profile.slug, includeStickers);
      await navigator.clipboard.writeText(JSON.stringify(bundle, null, 2));
      setCopied(true);
      window.setTimeout(() => setCopied(false), 2000);
    } catch (err) {
      setError(err instanceof AdminApiError ? err.message : 'Failed to copy exported JSON');
    } finally {
      setExporting(false);
    }
  };

  return (
    <Modal
      open={open && Boolean(profile)}
      onClose={() => {
        if (!exporting) onClose();
      }}
      title="Export .envoy-style.json"
      description={
        profile
          ? `Download a portable schema v1 bundle for "${profile.name}" (${profile.slug}.envoy-style.json).`
          : undefined
      }
      footer={
        <>
          <Button variant="ghost" size="sm" disabled={exporting} onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="secondary"
            size="sm"
            disabled={exporting}
            icon={copied ? <Check className="w-3.5 h-3.5" /> : <Copy className="w-3.5 h-3.5" />}
            onClick={() => void handleCopy()}
          >
            {copied ? 'Copied JSON' : 'Copy JSON'}
          </Button>
          <Button
            variant="primary"
            size="sm"
            loading={exporting}
            icon={<Download className="w-3.5 h-3.5" />}
            onClick={() => void handleDownload()}
          >
            Download JSON
          </Button>
        </>
      }
    >
      <div className="space-y-3.5">
        {error ? <Banner tone="danger">{error}</Banner> : null}

        {profile ? (
          <SubtlePanel className="p-3 text-xs space-y-1">
            <div>
              <span className="text-[var(--ink-muted)]">File: </span>
              <code className="font-mono text-[var(--ink-primary)]">
                {profile.slug}.envoy-style.json
              </code>
            </div>
            <div className="text-[var(--ink-muted)]">
              Includes pragmatic notes ({profile.curated?.pragmatic_notes?.length ?? 0}), style
              references ({profile.curated?.excerpts?.length ?? 0}), metrics, emojis, and reactions.
            </div>
          </SubtlePanel>
        ) : null}

        <label className="flex items-start gap-2.5 p-3 rounded-[var(--radius-ctrl)] border border-[var(--border-subtle)] bg-[var(--surface-card)] cursor-pointer text-xs">
          <Checkbox
            checked={includeStickers}
            disabled={exporting}
            onChange={(next) => {
              setIncludeStickers(next);
              setCopied(false);
            }}
            className="mt-0.5"
          />
          <div className="space-y-0.5">
            <div className="font-medium text-[var(--ink-primary)]">
              Include connector-local stickers ({stickerCount})
            </div>
            <div className="text-[11px] text-[var(--ink-muted)]">
              Off by default. Sticker IDs are tied to your Telegram connector; importing them on
              another account auto-disables any missing stickers with a warning.
            </div>
          </div>
        </label>
      </div>
    </Modal>
  );
}

/* ---------- Reference-Safe Delete Modal ---------- */

export interface DeleteStyleProfileModalProps {
  open: boolean;
  profile: StyleLibraryDetail | null;
  onClose: () => void;
  onDeleted: (slug: string, result: StyleLibraryDeleteResult) => Promise<void>;
}

export function DeleteStyleProfileModal({
  open,
  profile,
  onClose,
  onDeleted,
}: DeleteStyleProfileModalProps) {
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [blockedScopes, setBlockedScopes] = useState<StyleLibraryScopeReference[] | null>(null);

  useEffect(() => {
    if (!open) return;
    setDeleting(false);
    setError(null);
    setBlockedScopes(null);
  }, [open, profile?.slug]);

  const handleDelete = async (force: boolean) => {
    if (!profile) return;
    setDeleting(true);
    setError(null);
    try {
      const result = await adminApi.deleteStyleLibraryProfile(profile.slug, force);
      await onDeleted(profile.slug, result);
      onClose();
    } catch (err) {
      if (
        !force &&
        err instanceof AdminApiError &&
        err.status === 409 &&
        (err.code === 'style_library_referenced' || err.referencingScopes.length > 0)
      ) {
        setBlockedScopes(
          err.referencingScopes.length > 0 ? err.referencingScopes : profile.referencing_scopes,
        );
        setError(err.message);
      } else {
        setError(err instanceof AdminApiError ? err.message : 'Failed to delete style profile');
      }
    } finally {
      setDeleting(false);
    }
  };

  const shownScopes = blockedScopes ?? profile?.referencing_scopes ?? [];

  return (
    <Modal
      open={open && Boolean(profile)}
      onClose={() => {
        if (!deleting) onClose();
      }}
      title={
        <span className="flex items-center gap-2">
          <AlertTriangle className="w-4 h-4 text-[var(--danger-ink)]" />
          <span>{blockedScopes ? 'Profile Is Currently Referenced' : 'Delete Style Profile'}</span>
        </span>
      }
      description={
        profile
          ? `Permanently delete "${profile.name}" (library:${profile.slug}) from the Style Library.`
          : undefined
      }
      footer={
        <>
          <Button variant="ghost" size="sm" disabled={deleting} onClick={onClose}>
            Cancel
          </Button>
          {blockedScopes ? (
            <Button
              variant="danger-soft"
              size="sm"
              loading={deleting}
              icon={<Trash2 className="w-3.5 h-3.5" />}
              onClick={() => void handleDelete(true)}
            >
              Force Delete &amp; Clear Overrides
            </Button>
          ) : (
            <Button
              variant="danger-soft"
              size="sm"
              loading={deleting}
              icon={<Trash2 className="w-3.5 h-3.5" />}
              onClick={() => void handleDelete(false)}
            >
              Delete Profile
            </Button>
          )}
        </>
      }
    >
      <div className="space-y-3 text-xs">
        {error ? <Banner tone={blockedScopes ? 'warn' : 'danger'}>{error}</Banner> : null}

        {blockedScopes ? (
          <div className="space-y-2">
            <p className="text-[var(--ink-primary)]">
              This profile is referenced by the following policy scopes:
            </p>
            <div className="flex flex-wrap gap-1.5">
              {blockedScopes.map((ref) => (
                <Badge
                  key={`${ref.scope_type}:${ref.scope_key}:${ref.source}`}
                  tone={ref.source === 'policies_yaml' ? 'danger' : 'override'}
                  mono
                >
                  {formatScopeReferenceLabel(ref)} ({ref.source === 'policies_yaml' ? 'YAML' : 'SQLite'})
                </Badge>
              ))}
            </div>
            <SubtlePanel className="p-3 text-[11px] text-[var(--ink-secondary)]">
              Force-deleting removes the library profile, automatically clears all referencing
              SQLite overrides (falling back to the nearest valid parent), and preserves any
              baseline <code className="font-mono">policies.yaml</code> references as quarantined
              warnings.
            </SubtlePanel>
          </div>
        ) : (
          <div className="space-y-2">
            <p className="text-[var(--ink-primary)]">
              Are you sure you want to delete{' '}
              <strong>{profile?.name}</strong> (
              <code className="font-mono">library:{profile?.slug}</code>)?
            </p>
            {shownScopes.length > 0 ? (
              <SubtlePanel className="p-3 space-y-1.5">
                <div className="font-medium text-[var(--ink-primary)]">
                  Referenced by {shownScopes.length}{' '}
                  {shownScopes.length === 1 ? 'scope' : 'scopes'}:
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {shownScopes.map((ref) => (
                    <Badge
                      key={`${ref.scope_type}:${ref.scope_key}:${ref.source}`}
                      tone="override"
                      mono
                    >
                      {formatScopeReferenceLabel(ref)}
                    </Badge>
                  ))}
                </div>
                <div className="text-[11px] text-[var(--ink-muted)]">
                  Deleting will check active references first and prompt before clearing overrides.
                </div>
              </SubtlePanel>
            ) : null}
          </div>
        )}
      </div>
    </Modal>
  );
}
