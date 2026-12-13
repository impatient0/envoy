import { useCallback, useEffect, useMemo, useState } from 'react';
import { useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { ArrowLeft, BookOpen, ChevronRight, Plus, Search, Sparkles, Upload } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import { formatShortTimestamp } from '../../api/policySections';
import type {
  StyleLibraryDeleteResult,
  StyleLibraryDetail,
  StyleLibrarySummary,
} from '../../api/types';
import {
  Badge,
  Banner,
  Button,
  Card,
  CardBody,
  CollapsibleReveal,
  EmptyState,
  Select,
  TextInput,
  type SelectOption,
} from '../../ui/primitives';
import { StyleExtractionWizardModal } from './StyleExtractionWizardModal';
import { StyleImportModal } from './StyleImportModal';
import { StyleLibraryEditor } from './StyleLibraryEditor';
import {
  CloneStyleProfileModal,
  CreateBlankProfileModal,
  DeleteStyleProfileModal,
  ExportStyleProfileModal,
} from './StyleLibraryModals';
import { formatScopeReferenceLabel } from './styleProfileValue';

interface StyleLibraryFeedback {
  tone: 'ok' | 'info' | 'warn';
  message: string;
}

interface StyleLibraryLocationState {
  feedback?: StyleLibraryFeedback;
  openInEditMode?: boolean;
}

export interface StyleLibraryPageProps {
  onPoliciesRefresh?: () => Promise<void>;
}

/**
 * Dedicated `/style-library` index and `/style-library/:slug` full-width detail page for
 * reusable, person-neutral Style Library profiles, multi-chat de-identifying extraction,
 * and `.envoy-style.json` transfer (ADR 0017 §4–§6).
 */
export function StyleLibraryPage({ onPoliciesRefresh }: StyleLibraryPageProps) {
  const { slug: routeSlug } = useParams<{ slug?: string }>();
  const [searchParams] = useSearchParams();
  const navigate = useNavigate();
  const location = useLocation();
  const navState = (location.state as StyleLibraryLocationState | null) ?? null;

  const querySlug = searchParams.get('slug')?.trim() || '';
  const activeSlug = routeSlug?.trim() || '';

  const [profiles, setProfiles] = useState<StyleLibrarySummary[]>([]);
  const [listLoading, setListLoading] = useState(true);
  const [listError, setListError] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState('');

  const [detail, setDetail] = useState<StyleLibraryDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [openInEditMode, setOpenInEditMode] = useState(Boolean(navState?.openInEditMode));
  const [feedback, setFeedback] = useState<StyleLibraryFeedback | null>(navState?.feedback ?? null);

  // Modals
  const [createOpen, setCreateOpen] = useState(false);
  const [extractOpen, setExtractOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [cloneOpen, setCloneOpen] = useState(false);
  const [exportOpen, setExportOpen] = useState(false);
  const [deleteOpen, setDeleteOpen] = useState(false);

  // Support legacy `?slug=<slug>` deep-links by redirecting cleanly to `/style-library/:slug`
  useEffect(() => {
    if (!activeSlug && querySlug) {
      navigate(`/style-library/${encodeURIComponent(querySlug)}`, { replace: true });
    }
  }, [activeSlug, querySlug, navigate]);

  // Pick up transient feedback or edit-mode flags passed via router navigation state
  useEffect(() => {
    if (navState?.feedback) {
      setFeedback(navState.feedback);
    }
    if (navState?.openInEditMode) {
      setOpenInEditMode(true);
    }
  }, [location.key, navState?.feedback, navState?.openInEditMode]);

  const loadList = useCallback(async (): Promise<StyleLibrarySummary[]> => {
    setListLoading(true);
    setListError(null);
    try {
      const res = await adminApi.listStyleLibrary();
      setProfiles(res.profiles);
      return res.profiles;
    } catch (err) {
      setListError(
        err instanceof AdminApiError ? err.message : 'Failed to load Style Library profiles',
      );
      return [];
    } finally {
      setListLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadList();
  }, [loadList]);

  useEffect(() => {
    if (!activeSlug) {
      setDetail(null);
      setDetailError(null);
      setDetailLoading(false);
      return;
    }
    let cancelled = false;
    setDetailLoading(true);
    setDetailError(null);
    adminApi
      .getStyleLibraryProfile(activeSlug)
      .then((fetched) => {
        if (!cancelled) {
          setDetail(fetched);
        }
      })
      .catch((err) => {
        if (!cancelled) {
          setDetail(null);
          setDetailError(
            err instanceof AdminApiError && err.status === 404
              ? `Style library profile "${activeSlug}" was not found.`
              : err instanceof AdminApiError
                ? err.message
                : 'Failed to load style profile details',
          );
        }
      })
      .finally(() => {
        if (!cancelled) setDetailLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [activeSlug]);

  const existingSlugs = useMemo(() => new Set(profiles.map((p) => p.slug)), [profiles]);

  const filteredProfiles = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return profiles;
    return profiles.filter((p) => {
      const haystack = [
        p.name,
        p.slug,
        p.description,
        ...p.referencing_scopes.map(formatScopeReferenceLabel),
      ]
        .join(' ')
        .toLowerCase();
      return haystack.includes(q);
    });
  }, [profiles, searchQuery]);

  const switcherOptions: SelectOption[] = useMemo(
    () =>
      profiles.map((p) => ({
        value: p.slug,
        label: `${p.name} (${p.slug})`,
      })),
    [profiles],
  );

  const handleProfileCreated = async (created: StyleLibraryDetail, startEditing = false) => {
    await loadList();
    setDetail(created);
    if (onPoliciesRefresh) await onPoliciesRefresh();
    const nextFeedback: StyleLibraryFeedback = {
      tone: 'ok',
      message: `Created style profile "${created.name}" (library:${created.slug}).`,
    };
    navigate(`/style-library/${encodeURIComponent(created.slug)}`, {
      state: { feedback: nextFeedback, openInEditMode: startEditing },
    });
  };

  const handleProfileSaved = async (updated: StyleLibraryDetail) => {
    setDetail(updated);
    await loadList();
    setFeedback({
      tone: 'ok',
      message: `Saved "${updated.name}" (library:${updated.slug}) and evicted bound warm sessions.`,
    });
  };

  const handleProfileImported = async (imported: StyleLibraryDetail) => {
    await loadList();
    setDetail(imported);
    if (onPoliciesRefresh) await onPoliciesRefresh();
    const nextFeedback: StyleLibraryFeedback = {
      tone: 'ok',
      message: `Imported "${imported.name}" as library:${imported.slug}.`,
    };
    navigate(`/style-library/${encodeURIComponent(imported.slug)}`, {
      state: { feedback: nextFeedback },
    });
  };

  const handleProfileDeleted = async (slug: string, result: StyleLibraryDeleteResult) => {
    const clearedNote =
      result.cleared_override_count > 0
        ? ` Cleared ${result.cleared_override_count} SQLite override${result.cleared_override_count === 1 ? '' : 's'}.`
        : '';
    const yamlNote =
      result.remaining_yaml_references.length > 0
        ? ` ${result.remaining_yaml_references.length} policies.yaml reference${result.remaining_yaml_references.length === 1 ? '' : 's'} quarantined.`
        : '';
    const nextFeedback: StyleLibraryFeedback = {
      tone: result.remaining_yaml_references.length > 0 ? 'warn' : 'ok',
      message: `Deleted library:${slug}.${clearedNote}${yamlNote}`,
    };
    setDetail(null);
    navigate('/style-library', { replace: true, state: { feedback: nextFeedback } });
    await loadList();
    if (onPoliciesRefresh) await onPoliciesRefresh();
  };

  // ---------- Full-Width Detail View (`/style-library/:slug`) ----------
  if (activeSlug) {
    return (
      <div className="space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <Button
            variant="ghost"
            size="sm"
            icon={<ArrowLeft className="w-3.5 h-3.5" />}
            onClick={() => {
              setOpenInEditMode(false);
              navigate('/style-library');
            }}
          >
            Back to Style Library
          </Button>

          {switcherOptions.length > 1 ? (
            <div className="w-64">
              <Select
                ariaLabel="Switch Style Library profile"
                value={activeSlug}
                options={switcherOptions}
                onChange={(nextSlug) => {
                  if (nextSlug && nextSlug !== activeSlug) {
                    setOpenInEditMode(false);
                    navigate(`/style-library/${encodeURIComponent(nextSlug)}`);
                  }
                }}
                className="w-full h-8 text-xs"
              />
            </div>
          ) : null}
        </div>

        <CollapsibleReveal open={Boolean(feedback)}>
          {feedback ? (
            <Banner
              tone={feedback.tone}
              onDismiss={() => setFeedback(null)}
              dismissLabel="Dismiss style library notification"
            >
              {feedback.message}
            </Banner>
          ) : null}
        </CollapsibleReveal>

        {detailLoading ? (
          <Card>
            <CardBody className="py-12 text-center text-xs text-[var(--ink-muted)]">
              Loading profile details…
            </CardBody>
          </Card>
        ) : detailError ? (
          <Banner tone="danger">{detailError}</Banner>
        ) : detail ? (
          <StyleLibraryEditor
            profile={detail}
            initialEditing={openInEditMode}
            onConsumeInitialEditing={() => setOpenInEditMode(false)}
            onSaved={handleProfileSaved}
            onRequestClone={() => setCloneOpen(true)}
            onRequestExport={() => setExportOpen(true)}
            onRequestDelete={() => setDeleteOpen(true)}
          />
        ) : null}

        <CloneStyleProfileModal
          open={cloneOpen}
          source={detail}
          existingSlugs={existingSlugs}
          onClose={() => setCloneOpen(false)}
          onCloned={(cloned) => handleProfileCreated(cloned, false)}
        />

        <ExportStyleProfileModal
          open={exportOpen}
          profile={detail}
          onClose={() => setExportOpen(false)}
        />

        <DeleteStyleProfileModal
          open={deleteOpen}
          profile={detail}
          onClose={() => setDeleteOpen(false)}
          onDeleted={handleProfileDeleted}
        />
      </div>
    );
  }

  // ---------- Full-Width Index View (`/style-library`) ----------
  return (
    <div className="space-y-5">
      {/* Page Header */}
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="space-y-1">
          <div className="flex items-center gap-2.5">
            <h1 className="text-xl font-semibold tracking-tight text-[var(--ink-primary)]">
              Style Library
            </h1>
            <Badge tone="neutral" mono>
              {profiles.length}
            </Badge>
          </div>
          <p className="text-xs text-[var(--ink-muted)] max-w-2xl">
            Reusable, person-neutral writing voice templates assignable to Global Defaults,
            Primary Profiles, Modifiers, or individual Contacts.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Button
            variant="secondary"
            size="sm"
            icon={<Plus className="w-3.5 h-3.5" />}
            onClick={() => setCreateOpen(true)}
          >
            New Blank Profile
          </Button>
          <Button
            variant="primary"
            size="sm"
            icon={<Sparkles className="w-3.5 h-3.5" />}
            onClick={() => setExtractOpen(true)}
          >
            Extract from Chats…
          </Button>
          <Button
            variant="secondary"
            size="sm"
            icon={<Upload className="w-3.5 h-3.5" />}
            onClick={() => setImportOpen(true)}
          >
            Import JSON
          </Button>
        </div>
      </div>

      <CollapsibleReveal open={Boolean(feedback)}>
        {feedback ? (
          <Banner
            tone={feedback.tone}
            onDismiss={() => setFeedback(null)}
            dismissLabel="Dismiss style library notification"
          >
            {feedback.message}
          </Banner>
        ) : null}
      </CollapsibleReveal>

      <CollapsibleReveal open={Boolean(listError)}>
        {listError ? <Banner tone="danger">{listError}</Banner> : null}
      </CollapsibleReveal>

      {listLoading && profiles.length === 0 ? (
        <Card>
          <CardBody className="py-12 text-center text-xs text-[var(--ink-muted)]">
            Loading Style Library…
          </CardBody>
        </Card>
      ) : profiles.length === 0 ? (
        <EmptyState
          title="No Style Library profiles yet"
          description="Create a blank template from scratch, extract a person-neutral voice from 1–5 existing chats, or import a portable .envoy-style.json bundle."
          action={
            <div className="flex flex-wrap items-center justify-center gap-2">
              <Button
                variant="primary"
                size="sm"
                icon={<Sparkles className="w-3.5 h-3.5" />}
                onClick={() => setExtractOpen(true)}
              >
                Extract from Chats…
              </Button>
              <Button
                variant="secondary"
                size="sm"
                icon={<Plus className="w-3.5 h-3.5" />}
                onClick={() => setCreateOpen(true)}
              >
                New Blank Profile
              </Button>
              <Button
                variant="ghost"
                size="sm"
                icon={<Upload className="w-3.5 h-3.5" />}
                onClick={() => setImportOpen(true)}
              >
                Import JSON
              </Button>
            </div>
          }
        />
      ) : (
        <div className="space-y-4">
          <div className="relative max-w-md">
            <Search className="w-3.5 h-3.5 text-[var(--ink-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
            <TextInput
              value={searchQuery}
              placeholder="Filter library profiles by name, slug, or assigned scope…"
              aria-label="Filter style library profiles"
              onChange={(e) => setSearchQuery(e.target.value)}
              className="pl-8"
            />
          </div>

          {filteredProfiles.length === 0 ? (
            <Card>
              <CardBody className="py-8 text-center text-xs text-[var(--ink-muted)]">
                No profiles match &ldquo;{searchQuery}&rdquo;.
              </CardBody>
            </Card>
          ) : (
            <div
              className="grid grid-cols-1 md:grid-cols-2 gap-4"
              role="list"
              aria-label="Style Library profiles"
            >
              {filteredProfiles.map((item) => {
                const pragmaticsCount =
                  item.emoji_count + item.reaction_count + item.sticker_count;
                return (
                  <button
                    key={item.slug}
                    type="button"
                    role="listitem"
                    onClick={() => {
                      setOpenInEditMode(false);
                      navigate(`/style-library/${encodeURIComponent(item.slug)}`);
                    }}
                    className="group w-full text-left p-4 rounded-[var(--radius-card)] border border-[var(--border-subtle)] bg-[var(--surface-card)] hover:bg-[var(--surface-subtle)]/70 hover:border-[var(--border-strong)] shadow-[var(--shadow-card)] transition-colors cursor-pointer flex flex-col justify-between gap-3"
                  >
                    <div className="space-y-2">
                      <div className="flex items-start justify-between gap-2">
                        <div className="min-w-0 space-y-1">
                          <div className="flex flex-wrap items-center gap-2">
                            <BookOpen className="w-3.5 h-3.5 text-[var(--accent)] shrink-0" />
                            <span className="text-sm font-semibold text-[var(--ink-primary)] truncate">
                              {item.name}
                            </span>
                            <Badge tone="accent" mono>
                              library:{item.slug}
                            </Badge>
                          </div>
                          {item.description ? (
                            <p className="text-xs text-[var(--ink-muted)] line-clamp-2 leading-relaxed">
                              {item.description}
                            </p>
                          ) : null}
                        </div>
                        <ChevronRight className="w-4 h-4 text-[var(--ink-muted)] group-hover:text-[var(--ink-primary)] group-hover:translate-x-0.5 transition-all shrink-0 mt-0.5" />
                      </div>
                    </div>

                    <div className="space-y-2 pt-2 border-t border-[var(--border-subtle)]">
                      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--ink-muted)] font-mono">
                        <div className="flex flex-wrap items-center gap-x-2.5 gap-y-1">
                          <span>{item.note_count} notes</span>
                          <span>·</span>
                          <span>{item.excerpt_count} references</span>
                          <span>·</span>
                          <span>{pragmaticsCount} pragmatics</span>
                        </div>
                        <span>{formatShortTimestamp(item.updated_at)}</span>
                      </div>

                      {item.referencing_scopes.length > 0 ? (
                        <div className="flex flex-wrap gap-1">
                          {item.referencing_scopes.slice(0, 4).map((ref) => (
                            <Badge
                              key={`${ref.scope_type}:${ref.scope_key}:${ref.source}`}
                              tone={ref.source === 'policies_yaml' ? 'neutral' : 'override'}
                              mono
                            >
                              {formatScopeReferenceLabel(ref)}
                            </Badge>
                          ))}
                          {item.referencing_scopes.length > 4 ? (
                            <Badge tone="neutral" mono>
                              +{item.referencing_scopes.length - 4}
                            </Badge>
                          ) : null}
                        </div>
                      ) : (
                        <div className="text-[11px] text-[var(--ink-muted)]">
                          Unassigned template
                        </div>
                      )}
                    </div>
                  </button>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* Modals */}
      <CreateBlankProfileModal
        open={createOpen}
        existingSlugs={existingSlugs}
        onClose={() => setCreateOpen(false)}
        onCreated={(created) => handleProfileCreated(created, true)}
      />

      <StyleExtractionWizardModal
        open={extractOpen}
        existingSlugs={existingSlugs}
        onClose={() => setExtractOpen(false)}
        onSaved={(created) => handleProfileCreated(created, false)}
      />

      <StyleImportModal
        open={importOpen}
        existingSlugs={existingSlugs}
        onClose={() => setImportOpen(false)}
        onImported={handleProfileImported}
      />
    </div>
  );
}
