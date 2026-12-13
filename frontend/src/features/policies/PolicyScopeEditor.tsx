import { useEffect, useMemo, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { RotateCcw, Search } from 'lucide-react';
import { adminApi, AdminApiError } from '../../api/client';
import {
  buildSectionsForScope,
  isStyleTabOwnedField,
  type SectionDef,
} from '../../api/policySections';
import type {
  FieldMetadata,
  FieldProvenance,
  JsonValue,
  ScopeProvenance,
  ScopeType,
  StyleLibrarySummary,
} from '../../api/types';
import { ConfirmDialog, StickySaveBar } from '../../ui/composites';
import {
  Badge,
  Button,
  Card,
  CardBody,
  CardHeader,
  CollapsibleReveal,
  EmptyState,
  RadioGroup,
  SegmentedTabs,
  SubtlePanel,
  TextInput,
  type RadioOption,
} from '../../ui/primitives';
import { PolicyFieldRow } from './PolicyFieldEditor';

type FieldVisibilityMode = 'active' | 'all' | 'overridden';

export interface PolicyScopeEditorProps {
  scopeType: ScopeType;
  scopeKey: string;
  title: string;
  subtitle?: string;
  /** Fields to display (ScopeProvenance.fields for Tier 1/2, or ResolvedChatProvenance.fields for Tier 3). */
  fields: FieldProvenance[];
  /** Optional raw chat_overrides ScopeProvenance so Tier 3 knows which overrides belong directly to this chat. */
  chatScopeOverrides?: ScopeProvenance | null;
  schema: FieldMetadata[];
  toolpacks: Record<string, string[]>;
  /** Optional read-only inherited instructions (e.g. from profile/modifiers) shown on Tier 3 Persona tab. */
  inheritedInstructions?: { source: string; lines: string[] }[];
  /** Optional single-section mode (e.g. Global Style Curator Settings embedded inside Defaults -> Style Profile). */
  embeddedSingleSection?: SectionDef;
  onSaved: () => Promise<void>;
}

export function PolicyScopeEditor({
  scopeType,
  scopeKey,
  title,
  subtitle,
  fields,
  chatScopeOverrides,
  schema,
  toolpacks,
  inheritedInstructions,
  embeddedSingleSection,
  onSaved,
}: PolicyScopeEditorProps) {
  const [searchParams] = useSearchParams();
  const sections = useMemo(
    () =>
      embeddedSingleSection
        ? [embeddedSingleSection]
        : buildSectionsForScope(scopeType, schema.map((s) => s.field_path)),
    [embeddedSingleSection, scopeType, schema],
  );
  const requestedSection = searchParams.get('section');
  const [activeSection, setActiveSection] = useState<string>(() =>
    requestedSection && sections.some((s) => s.id === requestedSection)
      ? requestedSection
      : sections[0].id,
  );

  useEffect(() => {
    if (requestedSection && sections.some((s) => s.id === requestedSection)) {
      setActiveSection(requestedSection);
    }
  }, [requestedSection, sections]);
  const [search, setSearch] = useState('');
  const [visibilityMode, setVisibilityMode] = useState<FieldVisibilityMode>(
    scopeType === 'modifier' ? 'active' : 'all',
  );
  const effectiveVisibility: FieldVisibilityMode =
    scopeType !== 'modifier' && visibilityMode === 'active' ? 'all' : visibilityMode;

  const visibilityOptions: readonly RadioOption<FieldVisibilityMode>[] = useMemo(
    () =>
      scopeType === 'modifier'
        ? [
            { id: 'active', label: 'Active' },
            { id: 'all', label: 'All' },
            { id: 'overridden', label: 'Overridden' },
          ]
        : [
            { id: 'all', label: 'All' },
            { id: 'overridden', label: 'Overridden' },
          ],
    [scopeType],
  );

  const [drafts, setDrafts] = useState<Record<string, JsonValue>>({});
  const [clears, setClears] = useState<Set<string>>(() => new Set());
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [resetDialogOpen, setResetDialogOpen] = useState(false);
  const [resettingScope, setResettingScope] = useState(false);
  const [styleLibraryProfiles, setStyleLibraryProfiles] = useState<StyleLibrarySummary[]>([]);

  const hasStyleProfileField = useMemo(
    () => schema.some((s) => s.field_path === 'style_profile'),
    [schema],
  );

  useEffect(() => {
    if (!hasStyleProfileField) return;
    let cancelled = false;
    adminApi
      .listStyleLibrary()
      .then((res) => {
        if (!cancelled) setStyleLibraryProfiles(res.profiles);
      })
      .catch(() => {
        // Non-blocking: PolicyFieldEditor falls back gracefully if library fetch fails.
      });
    return () => {
      cancelled = true;
    };
  }, [hasStyleProfileField]);

  const schemaByPath = useMemo(() => {
    const map = new Map<string, FieldMetadata>();
    for (const item of schema) {
      map.set(item.field_path, item);
    }
    return map;
  }, [schema]);

  const chatOverrideByPath = useMemo(() => {
    if (!chatScopeOverrides) return null;
    const map = new Map<string, FieldProvenance>();
    for (const f of chatScopeOverrides.fields) {
      map.set(f.field_path, f);
    }
    return map;
  }, [chatScopeOverrides]);

  const isOverriddenOnThisScope = (f: FieldProvenance): boolean => {
    if (scopeType === 'chat' && chatOverrideByPath) {
      return Boolean(chatOverrideByPath.get(f.field_path)?.overridden);
    }
    return f.overridden;
  };

  const totalScopeOverrides = useMemo(
    () => fields.filter((f) => isOverriddenOnThisScope(f)).length,
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [fields, chatOverrideByPath, scopeType],
  );

  const sectionTabs = useMemo(
    () =>
      sections.map((sec) => {
        const count = fields.filter(
          (f) => sec.match(f.field_path) && isOverriddenOnThisScope(f),
        ).length;
        return { id: sec.id, label: sec.label, count };
      }),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [sections, fields, chatOverrideByPath, scopeType],
  );

  const currentSectionDef = sections.find((s) => s.id === activeSection) ?? sections[0];

  const visibleFields = useMemo(() => {
    const query = search.trim().toLowerCase();
    return fields.filter((f) => {
      if (!schemaByPath.has(f.field_path)) return false;
      if (!embeddedSingleSection && isStyleTabOwnedField(scopeType, f.field_path)) return false;
      const onThisScope = isOverriddenOnThisScope(f);
      if (effectiveVisibility === 'overridden' && !onThisScope && drafts[f.field_path] === undefined) {
        return false;
      }
      if (query) {
        return f.field_path.toLowerCase().includes(query);
      }
      if (!currentSectionDef.match(f.field_path)) return false;
      if (effectiveVisibility === 'active') {
        return (
          onThisScope ||
          (f.effective_value !== undefined && f.effective_value !== null) ||
          drafts[f.field_path] !== undefined
        );
      }
      return true;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fields, schemaByPath, search, effectiveVisibility, currentSectionDef, drafts, chatOverrideByPath]);

  const emptyDescription = useMemo(() => {
    if (search.trim()) {
      return effectiveVisibility === 'overridden'
        ? 'No overridden fields match your search. Try clearing the search filter or selecting "All".'
        : 'Try clearing the search filter.';
    }
    if (effectiveVisibility === 'active') {
      return 'This modifier has no active overrides in this group. Select "All" to add one.';
    }
    if (effectiveVisibility === 'overridden') {
      return 'No fields are overridden in this group. Select "All" to add one.';
    }
    return 'No fields are available in this group.';
  }, [effectiveVisibility, search]);

  const fieldByPath = useMemo(() => {
    const map = new Map<string, FieldProvenance>();
    for (const f of fields) {
      map.set(f.field_path, f);
    }
    return map;
  }, [fields]);

  const handleChangeValue = (fieldPath: string, nextValue: JsonValue) => {
    setSaveError(null);
    const original =
      scopeType === 'chat' && fieldPath === 'instructions'
        ? (chatOverrideByPath?.get('instructions')?.effective_value ?? [])
        : fieldByPath.get(fieldPath)?.effective_value;
    const matchesOriginal = JSON.stringify(nextValue) === JSON.stringify(original);
    setDrafts((prev) => {
      if (matchesOriginal) {
        if (!(fieldPath in prev)) return prev;
        const copy = { ...prev };
        delete copy[fieldPath];
        return copy;
      }
      return { ...prev, [fieldPath]: nextValue };
    });
    setClears((prev) => {
      if (!prev.has(fieldPath)) return prev;
      const next = new Set(prev);
      next.delete(fieldPath);
      return next;
    });
  };

  const handleToggleClear = (fieldPath: string) => {
    setSaveError(null);
    setClears((prev) => {
      const next = new Set(prev);
      if (next.has(fieldPath)) {
        next.delete(fieldPath);
      } else {
        next.add(fieldPath);
      }
      return next;
    });
    setDrafts((prev) => {
      if (!(fieldPath in prev)) return prev;
      const copy = { ...prev };
      delete copy[fieldPath];
      return copy;
    });
  };

  const handleDiscard = () => {
    setDrafts({});
    setClears(new Set());
    setSaveError(null);
  };

  const handleSave = async () => {
    setSaving(true);
    setSaveError(null);
    try {
      await adminApi.patchPolicyScope(scopeType, scopeKey, {
        fields: Object.keys(drafts).length > 0 ? drafts : undefined,
        clear_fields: clears.size > 0 ? Array.from(clears) : undefined,
      });
      setDrafts({});
      setClears(new Set());
      await onSaved();
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to save policy changes');
    } finally {
      setSaving(false);
    }
  };

  const handleResetScope = async () => {
    setResettingScope(true);
    setSaveError(null);
    try {
      await adminApi.resetPolicyScope(scopeType, scopeKey);
      setDrafts({});
      setClears(new Set());
      setResetDialogOpen(false);
      await onSaved();
    } catch (err) {
      setSaveError(err instanceof AdminApiError ? err.message : 'Failed to reset scope');
    } finally {
      setResettingScope(false);
    }
  };

  return (
    <div className="space-y-4">
      <Card>
        <CardHeader
          title={
            <span className="flex flex-wrap items-center gap-2">
              <span>{title}</span>
              <Badge tone={totalScopeOverrides > 0 ? 'override' : 'neutral'}>
                {totalScopeOverrides} override{totalScopeOverrides === 1 ? '' : 's'}
              </Badge>
            </span>
          }
          description={subtitle}
          actions={
            !embeddedSingleSection && totalScopeOverrides > 0 ? (
              <Button
                variant="danger-soft"
                size="sm"
                icon={<RotateCcw className="w-3.5 h-3.5" />}
                onClick={() => setResetDialogOpen(true)}
              >
                Reset Scope
              </Button>
            ) : null
          }
        />

        <CardBody className="space-y-4 pb-0">
          {!embeddedSingleSection ? (
            <>
              <div className="flex flex-wrap items-center justify-between gap-3">
                <SegmentedTabs
                  options={sectionTabs}
                  value={activeSection}
                  onChange={(next) => {
                    setActiveSection(next);
                    setSearch('');
                  }}
                  ariaLabel="Policy field groups"
                />

                <div className="flex flex-wrap items-center gap-2">
                  <div className="relative w-52">
                    <Search className="w-3.5 h-3.5 text-[var(--ink-muted)] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
                    <TextInput
                      value={search}
                      onChange={(e) => setSearch(e.target.value)}
                      placeholder="Filter fields…"
                      aria-label="Filter policy fields"
                      className="pl-8 h-8 text-xs"
                    />
                  </div>

                  <RadioGroup
                    options={visibilityOptions}
                    value={effectiveVisibility}
                    onChange={setVisibilityMode}
                    ariaLabel="Field visibility"
                  />
                </div>
              </div>

              <CollapsibleReveal open={!search.trim()}>
                <p className="text-xs text-[var(--ink-muted)]">{currentSectionDef.description}</p>
              </CollapsibleReveal>
            </>
          ) : null}

          <CollapsibleReveal
            open={Boolean(
              activeSection === 'persona' &&
                !search.trim() &&
                inheritedInstructions &&
                inheritedInstructions.length > 0,
            )}
          >
            {inheritedInstructions && inheritedInstructions.length > 0 ? (
              <SubtlePanel className="p-3.5 space-y-2">
                <div className="text-xs font-semibold text-[var(--ink-primary)]">
                  Inherited instructions (composed before this chat’s own instructions)
                </div>
                <div className="space-y-1.5">
                  {inheritedInstructions.map((group) => (
                    <div key={group.source} className="space-y-1">
                      <Badge tone="neutral">{group.source}</Badge>
                      <ul className="list-disc pl-5 text-xs text-[var(--ink-muted)] space-y-0.5">
                        {group.lines.map((line, i) => (
                          <li key={i}>{line}</li>
                        ))}
                      </ul>
                    </div>
                  ))}
                </div>
              </SubtlePanel>
            ) : null}
          </CollapsibleReveal>
        </CardBody>

        <div className="mt-4 border-t border-[var(--border-subtle)]">
          {visibleFields.length === 0 ? (
            <div className="p-5">
              <EmptyState title="No matching fields" description={emptyDescription} />
            </div>
          ) : (
            visibleFields.map((prov) => {
              const meta = schemaByPath.get(prov.field_path)!;
              // PolicyResolver composes instructions additively across profile -> modifiers -> chat (ADR 0007 §1);
              // edit strictly the chat-tier list here so inherited lines are never duplicated into chat overrides.
              let rowProvenance = prov;
              if (scopeType === 'chat' && prov.field_path === 'instructions') {
                const chatOwn = chatOverrideByPath?.get('instructions');
                rowProvenance = {
                  ...prov,
                  effective_value: chatOwn?.effective_value ?? [],
                  baseline_value: chatOwn?.baseline_value ?? [],
                };
              }
              return (
                <PolicyFieldRow
                  key={prov.field_path}
                  scopeType={scopeType}
                  meta={meta}
                  provenance={rowProvenance}
                  draftValue={drafts[prov.field_path]}
                  stagedForClear={clears.has(prov.field_path)}
                  overriddenOnThisScope={isOverriddenOnThisScope(prov)}
                  toolpacks={toolpacks}
                  styleLibraryProfiles={styleLibraryProfiles}
                  disabled={saving}
                  onChangeValue={handleChangeValue}
                  onToggleClear={handleToggleClear}
                />
              );
            })
          )}
        </div>
      </Card>

      <StickySaveBar
        changedCount={Object.keys(drafts).length}
        clearedCount={clears.size}
        saving={saving}
        error={saveError}
        onDiscard={handleDiscard}
        onSave={handleSave}
      />

      <ConfirmDialog
        open={resetDialogOpen}
        title={`Reset all overrides for ${title}?`}
        description="This removes every SQLite override in this scope and restores the baseline values from config/policies.yaml."
        confirmLabel="Reset Scope"
        loading={resettingScope}
        onCancel={() => setResetDialogOpen(false)}
        onConfirm={handleResetScope}
      />
    </div>
  );
}
