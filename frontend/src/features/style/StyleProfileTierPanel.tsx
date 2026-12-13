import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Copy,
  ExternalLink,
  RotateCcw,
  Settings2,
  Sparkles,
} from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  FieldProvenance,
  ScopeProvenance,
  ScopeType,
  StyleLibraryDetail,
  StyleLibrarySummary,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CardHeader,
  CollapsibleReveal,
  EmptyState,
  RadioGroup,
  Select,
  type BadgeTone,
  type RadioOption,
  type SelectOption,
} from '../../ui/primitives';
import { CloneCustomizeModal } from './CloneCustomizeModal';
import { StyleLibraryPreview } from './StyleLibraryPreview';
import {
  formatStyleProfileValue,
  parseStyleProfileValue,
  type StyleProfileMode,
} from './styleProfileValue';

const MODE_OPTIONS: readonly RadioOption<StyleProfileMode>[] = [
  { id: 'curator', label: 'Curator' },
  { id: 'library', label: 'Library' },
  { id: 'off', label: 'Off' },
];

export interface StyleProfileTierPanelProps {
  scopeType: ScopeType;
  scopeKey: string;
  scopeLabel: string;
  /** Resolved fields for this scope (ScopeProvenance.fields for Tier 1/2, ResolvedChatProvenance.fields for Tier 3). */
  fields: FieldProvenance[];
  /** Optional raw chat_overrides ScopeProvenance so Tier 3 knows if style_profile is overridden on THIS chat. */
  chatScopeOverrides?: ScopeProvenance | null;
  /** Optional defaults fields so non-contact tiers can show effective style_curator.model status. */
  defaultsFields?: FieldProvenance[];
  /** Optional human-readable inherited origin label (e.g. "Inherited from profile: client"). */
  inheritedSourceLabel?: string;
  /** Called after saving, resetting, or cloning+applying a style_profile change. */
  onSaved: () => Promise<void>;
  /** Optional callback to jump to Global Defaults -> Style Curator settings. */
  onOpenCuratorSettings?: () => void;
  /** Rendered below the header when scopeType === 'chat' and effective mode is 'curator'. */
  children?: React.ReactNode;
}

function buildProvenanceBadge(
  provenance: FieldProvenance | undefined,
  overriddenOnThisScope: boolean,
  scopeType: ScopeType,
  inheritedSourceLabel?: string,
): { label: string; tone: BadgeTone; title?: string } {
  if (!provenance) {
    return { label: 'default', tone: 'neutral' };
  }
  if (provenance.quarantined) {
    return {
      label: 'Quarantined',
      tone: 'danger',
      title: provenance.quarantine_reason ?? 'Invalid style_profile override quarantined on load',
    };
  }
  if (overriddenOnThisScope) {
    const actor = provenance.updated_by ? ` · ${provenance.updated_by}` : '';
    const when = formatShortTimestamp(provenance.updated_at);
    return {
      label: `Overridden · SQLite${actor}`,
      tone: 'override',
      title: when ? `Updated ${when}` : undefined,
    };
  }
  if (inheritedSourceLabel) {
    return { label: inheritedSourceLabel, tone: 'neutral' };
  }
  if (scopeType === 'defaults') {
    return { label: 'YAML baseline', tone: 'neutral' };
  }
  switch (provenance.source_tier) {
    case 'default':
      return { label: 'Inherited from defaults', tone: 'neutral' };
    case 'profile':
      return { label: 'Inherited from profile', tone: 'neutral' };
    case 'modifier':
      return { label: 'Inherited from modifier', tone: 'neutral' };
    case 'yaml_chat_override':
      return { label: 'YAML chat override', tone: 'neutral' };
    case 'sqlite_override':
      return {
        label: 'Inherited · SQLite',
        tone: 'accent',
        title: 'Inherited from an upstream defaults/profile/modifier SQLite override',
      };
    default:
      return { label: 'Inherited from defaults', tone: 'neutral' };
  }
}

export function StyleProfileTierPanel({
  scopeType,
  scopeKey,
  scopeLabel,
  fields,
  chatScopeOverrides,
  defaultsFields,
  inheritedSourceLabel,
  onSaved,
  onOpenCuratorSettings,
  children,
}: StyleProfileTierPanelProps) {
  const navigate = useNavigate();

  const styleProvenance = useMemo(
    () => fields.find((f) => f.field_path === 'style_profile'),
    [fields],
  );
  const coldStartNotes = useMemo(() => {
    const field = fields.find((f) => f.field_path === 'cold_start_voice_notes');
    return Array.isArray(field?.effective_value)
      ? field.effective_value.filter((v): v is string => typeof v === 'string' && v.trim().length > 0)
      : [];
  }, [fields]);
  const curatorModel = useMemo(() => {
    const source = defaultsFields ?? fields;
    const field = source.find((f) => f.field_path === 'style_curator.model');
    return typeof field?.effective_value === 'string' ? field.effective_value.trim() : '';
  }, [defaultsFields, fields]);

  const overriddenOnThisScope = useMemo(() => {
    if (scopeType === 'chat' && chatScopeOverrides) {
      const chatRow = chatScopeOverrides.fields.find((f) => f.field_path === 'style_profile');
      return Boolean(chatRow?.overridden);
    }
    return Boolean(styleProvenance?.overridden);
  }, [scopeType, chatScopeOverrides, styleProvenance]);

  const effectiveParsed = useMemo(
    () => parseStyleProfileValue(styleProvenance?.effective_value ?? 'curator'),
    [styleProvenance],
  );

  // Library catalog list + active detail preview
  const [libraryProfiles, setLibraryProfiles] = useState<StyleLibrarySummary[]>([]);
  const [libraryLoading, setLibraryLoading] = useState(true);
  const [libraryError, setLibraryError] = useState<string | null>(null);

  const [draftMode, setDraftMode] = useState<StyleProfileMode>(effectiveParsed.mode);
  const [draftSlug, setDraftSlug] = useState<string>(effectiveParsed.slug ?? '');
  const [saving, setSaving] = useState(false);
  const [resetting, setResetting] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);

  const [activeDetail, setActiveDetail] = useState<StyleLibraryDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [cloneModalOpen, setCloneModalOpen] = useState(false);

  // Sync draft state whenever effective value changes (e.g., after save, reset, or scope switch)
  useEffect(() => {
    setDraftMode(effectiveParsed.mode);
    setDraftSlug(effectiveParsed.slug ?? '');
    setActionError(null);
  }, [effectiveParsed.mode, effectiveParsed.slug, scopeType, scopeKey]);

  const loadLibraryList = useCallback(async () => {
    setLibraryLoading(true);
    setLibraryError(null);
    try {
      const res = await adminApi.listStyleLibrary();
      setLibraryProfiles(res.profiles);
    } catch (err) {
      setLibraryError(
        err instanceof AdminApiError ? err.message : 'Failed to load Style Library profiles',
      );
    } finally {
      setLibraryLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadLibraryList();
  }, [loadLibraryList]);

  // Preview whichever library slug is currently selected (draft or inherited)
  const previewSlug = draftMode === 'library' ? draftSlug.trim() : '';

  useEffect(() => {
    if (!previewSlug) {
      setActiveDetail(null);
      setDetailError(null);
      setDetailLoading(false);
      return;
    }
    let cancelled = false;
    setDetailLoading(true);
    setDetailError(null);
    adminApi
      .getStyleLibraryProfile(previewSlug)
      .then((detail) => {
        if (!cancelled) {
          setActiveDetail(detail);
        }
      })
      .catch((err) => {
        if (!cancelled) {
          setActiveDetail(null);
          setDetailError(
            err instanceof AdminApiError && err.status === 404
              ? `Style library profile "${previewSlug}" does not exist.`
              : err instanceof AdminApiError
                ? err.message
                : 'Failed to load library profile preview',
          );
        }
      })
      .finally(() => {
        if (!cancelled) setDetailLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [previewSlug]);

  const existingSlugs = useMemo(
    () => new Set(libraryProfiles.map((p) => p.slug)),
    [libraryProfiles],
  );

  const selectOptions: SelectOption[] = useMemo(() => {
    const opts: SelectOption[] = libraryProfiles.map((p) => ({
      value: p.slug,
      label: `${p.name} (${p.slug})`,
    }));
    if (draftSlug && !existingSlugs.has(draftSlug)) {
      opts.unshift({
        value: draftSlug,
        label: `Missing profile (${draftSlug})`,
      });
    }
    if (opts.length === 0) {
      opts.push({ value: '', label: '— No library profiles yet —' });
    }
    return opts;
  }, [libraryProfiles, draftSlug, existingSlugs]);

  const draftValue = formatStyleProfileValue(draftMode, draftSlug);
  const isDirty = draftValue !== effectiveParsed.raw;
  const canSave =
    isDirty &&
    !saving &&
    (draftMode !== 'library' || (draftSlug.trim().length > 0 && existingSlugs.has(draftSlug.trim())));

  const handleModeChange = (nextMode: StyleProfileMode) => {
    setActionError(null);
    setDraftMode(nextMode);
    if (nextMode === 'library' && !draftSlug && libraryProfiles.length > 0) {
      setDraftSlug(libraryProfiles[0].slug);
    }
  };

  const handleSave = async () => {
    if (!canSave) return;
    setSaving(true);
    setActionError(null);
    try {
      await adminApi.patchPolicyScope(scopeType, scopeKey, {
        fields: {
          style_profile: draftValue,
        },
      });
      await onSaved();
    } catch (err) {
      setActionError(err instanceof AdminApiError ? err.message : 'Failed to save style_profile');
    } finally {
      setSaving(false);
    }
  };

  const handleReset = async () => {
    setResetting(true);
    setActionError(null);
    try {
      await adminApi.resetPolicyField(scopeType, scopeKey, 'style_profile');
      await onSaved();
    } catch (err) {
      setActionError(err instanceof AdminApiError ? err.message : 'Failed to reset style_profile');
    } finally {
      setResetting(false);
    }
  };

  const badge = buildProvenanceBadge(
    styleProvenance,
    overriddenOnThisScope,
    scopeType,
    inheritedSourceLabel,
  );

  const resetLabel = scopeType === 'defaults' ? 'Reset to YAML baseline' : 'Reset to inherited';

  return (
    <div className="space-y-4">
      <Card>
        <CardHeader
          title={
            <span className="inline-flex flex-wrap items-center gap-2">
              <span>Style Profile Source</span>
              <Badge tone={badge.tone} title={badge.title}>
                {badge.label}
              </Badge>
            </span>
          }
          description={`Controls how ${scopeLabel} resolves writing voice and pragmatics in Block 2. Lower tiers override higher tiers.`}
          actions={
            overriddenOnThisScope ? (
              <Button
                variant="ghost"
                size="sm"
                loading={resetting}
                disabled={saving}
                icon={<RotateCcw className="w-3.5 h-3.5" />}
                onClick={handleReset}
              >
                {resetLabel}
              </Button>
            ) : null
          }
        />
        <CardBody className="space-y-3">
          <CollapsibleReveal open={Boolean(styleProvenance?.quarantined)}>
            {styleProvenance?.quarantined ? (
              <Banner tone="danger">
                <strong>Quarantined override:</strong>{' '}
                {styleProvenance.quarantine_reason ??
                  'Referenced style library profile was not found; falling back to nearest valid parent (or off at defaults).'}
              </Banner>
            ) : null}
          </CollapsibleReveal>

          <CollapsibleReveal open={Boolean(actionError || libraryError)}>
            {actionError || libraryError ? (
              <Banner tone="danger">{actionError || libraryError}</Banner>
            ) : null}
          </CollapsibleReveal>

          <div className="flex flex-wrap items-center gap-3">
            <RadioGroup
              options={MODE_OPTIONS}
              value={draftMode}
              onChange={(nextMode) => {
                if (saving || resetting) return;
                handleModeChange(nextMode);
              }}
              ariaLabel="Style profile mode"
            />

            {draftMode === 'library' ? (
              <div className="min-w-[240px] flex-1 max-w-md">
                <Select
                  ariaLabel="Style Library profile"
                  value={draftSlug}
                  options={selectOptions}
                  disabled={saving || resetting || libraryLoading}
                  onChange={(nextSlug) => {
                    setActionError(null);
                    setDraftSlug(nextSlug);
                  }}
                  className="w-full"
                />
              </div>
            ) : null}

            {isDirty ? (
              <div className="flex items-center gap-2 ml-auto">
                <Button
                  variant="ghost"
                  size="sm"
                  disabled={saving}
                  onClick={() => {
                    setDraftMode(effectiveParsed.mode);
                    setDraftSlug(effectiveParsed.slug ?? '');
                    setActionError(null);
                  }}
                >
                  Discard
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  loading={saving}
                  disabled={!canSave}
                  onClick={handleSave}
                >
                  Save
                </Button>
              </div>
            ) : null}
          </div>

          {draftMode === 'library' && !libraryLoading && libraryProfiles.length === 0 ? (
            <Banner tone="info">
              No reusable profiles exist in the Style Library yet. Create or extract one in{' '}
              <button
                type="button"
                className="underline font-medium"
                onClick={() => navigate('/style-library')}
              >
                Style Library
              </button>{' '}
              first.
            </Banner>
          ) : null}
        </CardBody>
      </Card>

      {/* Effective mode body */}
      {draftMode === 'library' ? (
        detailLoading ? (
          <Card>
            <CardBody className="py-10 text-center text-xs text-[var(--ink-muted)]">
              Loading library profile preview…
            </CardBody>
          </Card>
        ) : detailError ? (
          <Banner tone="danger">{detailError}</Banner>
        ) : activeDetail ? (
          <>
            <StyleLibraryPreview
              profile={activeDetail}
              headerActions={
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    variant="secondary"
                    size="sm"
                    icon={<Copy className="w-3.5 h-3.5" />}
                    onClick={() => setCloneModalOpen(true)}
                  >
                    Clone & Customize
                  </Button>
                  <Button
                    variant="ghost"
                    size="sm"
                    icon={<ExternalLink className="w-3.5 h-3.5" />}
                    onClick={() =>
                      navigate(`/style-library?slug=${encodeURIComponent(activeDetail.slug)}`)
                    }
                  >
                    Open in Style Library
                  </Button>
                </div>
              }
            />
            <CloneCustomizeModal
              open={cloneModalOpen}
              sourceProfile={activeDetail}
              scopeType={scopeType}
              scopeKey={scopeKey}
              scopeLabel={scopeLabel}
              existingSlugs={existingSlugs}
              onClose={() => setCloneModalOpen(false)}
              onCompleted={async (created) => {
                await Promise.all([loadLibraryList(), onSaved()]);
                setDraftMode('library');
                setDraftSlug(created.slug);
              }}
            />
          </>
        ) : (
          <EmptyState
            title="Select a Style Library profile"
            description="Choose a reusable style template above to preview its voice notes, sanitized excerpts, and pragmatics."
          />
        )
      ) : draftMode === 'off' ? (
        <Card>
          <CardBody className="space-y-4">
            <EmptyState
              title="Style profile injection disabled"
              description={`Per-chat style curation, pragmatics curation, and /mcp/ro style sampling are skipped for ${scopeLabel}. Replies fall back strictly to policy instructions and cold-start voice notes.`}
            />
            {coldStartNotes.length > 0 ? (
              <div className="pt-3 border-t border-[var(--border-subtle)] space-y-1.5">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Active Cold-Start Voice Notes
                </div>
                <ul className="list-disc pl-4 space-y-1 text-xs text-[var(--ink-secondary)]">
                  {coldStartNotes.map((note, idx) => (
                    <li key={idx}>{note}</li>
                  ))}
                </ul>
              </div>
            ) : null}
          </CardBody>
        </Card>
      ) : scopeType === 'chat' ? (
        <>{children}</>
      ) : (
        <Card>
          <CardHeader
            title="Dynamic Per-Contact Style Curator"
            description="Curation runs autonomously per individual contact against that chat's authentic owner history."
            actions={
              onOpenCuratorSettings ? (
                <Button
                  variant="secondary"
                  size="sm"
                  icon={<Settings2 className="w-3.5 h-3.5" />}
                  onClick={onOpenCuratorSettings}
                >
                  Style Curator Settings
                </Button>
              ) : null
            }
          />
          <CardBody className="space-y-3">
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <Sparkles className="w-4 h-4 text-[var(--accent-ink)] shrink-0" />
              <span className="text-[var(--ink-primary)]">
                Final curated notes, verbatim excerpts, and pragmatics are generated per contact and
                can be inspected or edited inside each contact&rsquo;s{' '}
                <strong>Style Profile</strong> tab.
              </span>
            </div>
            <div className="flex flex-wrap items-center gap-2 text-xs text-[var(--ink-muted)]">
              <span>Global curator model:</span>
              {curatorModel ? (
                <Badge tone="ok" mono>
                  {curatorModel}
                </Badge>
              ) : (
                <Badge tone="warn">Unconfigured (mechanical fallback only)</Badge>
              )}
            </div>
          </CardBody>
        </Card>
      )}
    </div>
  );
}
