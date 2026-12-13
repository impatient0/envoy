import { RotateCcw } from 'lucide-react';
import {
  formatBytesHelper,
  formatShortTimestamp,
  LONG_DURATION_FIELDS,
  MULTILINE_STRING_FIELDS,
  MULTILINE_STRING_LIST_FIELDS,
} from '../../api/policySections';
import type {
  FieldMetadata,
  FieldProvenance,
  JsonValue,
  ScopeType,
  StyleLibrarySummary,
} from '../../api/types';
import {
  formatStyleProfileValue,
  parseStyleProfileValue,
  type StyleProfileMode,
} from '../style/styleProfileValue';
import { MODEL_FIELD_PATHS, ModelCombobox } from './ModelCombobox';
import {
  AvailabilityWindowsEditor,
  DurationInput,
  StringListEditor,
} from '../../ui/composites';
import {
  Badge,
  Button,
  CollapsibleReveal,
  NumberInput,
  RadioGroup,
  Select,
  Switch,
  TextArea,
  TextInput,
  type BadgeTone,
  type RadioOption,
} from '../../ui/primitives';

export interface PolicyFieldRowProps {
  scopeType: ScopeType;
  meta: FieldMetadata;
  provenance: FieldProvenance;
  /** Current edited value (undefined means unchanged from provenance.effective_value). */
  draftValue: JsonValue | undefined;
  /** True when the user staged this field for reset in clear_fields. */
  stagedForClear: boolean;
  /** True when this field is explicitly overridden on THIS scope (not merely inherited). */
  overriddenOnThisScope: boolean;
  /** Optional inherited source label for Tier 3 contact provenance clarity. */
  inheritedSourceLabel?: string;
  toolpacks: Record<string, string[]>;
  styleLibraryProfiles?: StyleLibrarySummary[];
  disabled?: boolean;
  onChangeValue: (fieldPath: string, nextValue: JsonValue) => void;
  onToggleClear: (fieldPath: string) => void;
}

function formatBaselinePreview(val: JsonValue | undefined): string {
  if (val === undefined || val === null) return 'unset';
  if (Array.isArray(val)) {
    if (val.length === 0) return '[]';
    return val.map(String).join(', ');
  }
  return String(val);
}

function provenanceBadge(
  provenance: FieldProvenance,
  overriddenOnThisScope: boolean,
  inheritedSourceLabel?: string,
): { label: string; tone: BadgeTone; title?: string } {
  if (provenance.quarantined) {
    return {
      label: 'Quarantined',
      tone: 'danger',
      title: provenance.quarantine_reason ?? 'Invalid override row quarantined on load',
    };
  }
  if (overriddenOnThisScope) {
    const actor = provenance.updated_by ? ` · ${provenance.updated_by}` : '';
    const when = formatShortTimestamp(provenance.updated_at);
    return {
      label: `SQLite${actor}`,
      tone: 'override',
      title: when ? `Updated ${when}` : undefined,
    };
  }
  if (inheritedSourceLabel) {
    return { label: inheritedSourceLabel, tone: 'neutral' };
  }
  switch (provenance.source_tier) {
    case 'default':
      return { label: 'default', tone: 'neutral' };
    case 'profile':
      return { label: 'profile', tone: 'neutral' };
    case 'modifier':
      return { label: 'modifier', tone: 'neutral' };
    case 'yaml_chat_override':
      return { label: 'yaml chat', tone: 'neutral' };
    case 'sqlite_override':
      return {
        label: `inherited SQLite`,
        tone: 'accent',
        title: 'Inherited from an upstream defaults/profile/modifier SQLite override',
      };
    default:
      return { label: 'unset', tone: 'neutral' };
  }
}

export function PolicyFieldRow({
  scopeType,
  meta,
  provenance,
  draftValue,
  stagedForClear,
  overriddenOnThisScope,
  inheritedSourceLabel,
  toolpacks,
  styleLibraryProfiles,
  disabled = false,
  onChangeValue,
  onToggleClear,
}: PolicyFieldRowProps) {
  const effectiveValue = stagedForClear
    ? provenance.baseline_value
    : draftValue !== undefined
      ? draftValue
      : provenance.effective_value;

  const isDirty = draftValue !== undefined || stagedForClear;
  const badge = provenanceBadge(provenance, overriddenOnThisScope, inheritedSourceLabel);

  const isWideControl =
    meta.type === 'string_list' ||
    meta.type === 'availability_windows' ||
    MULTILINE_STRING_FIELDS.has(meta.field_path) ||
    meta.field_path === 'model' ||
    meta.field_path === 'stt_model' ||
    meta.field_path === 'vision_summary_model' ||
    meta.field_path === 'semantic_classifier.model' ||
    meta.field_path === 'style_profile' ||
    meta.field_path === 'style_curator.model';

  const renderControl = () => {
    if (meta.field_path === 'style_profile') {
      const parsed = parseStyleProfileValue(effectiveValue);
      const profiles = styleLibraryProfiles ?? [];
      const slugSet = new Set(profiles.map((p) => p.slug));
      const modeOptions: readonly RadioOption<StyleProfileMode>[] = [
        { id: 'curator', label: 'Curator' },
        { id: 'library', label: 'Library' },
        { id: 'off', label: 'Off' },
      ];
      const slugOptions = [
        ...(parsed.slug && !slugSet.has(parsed.slug)
          ? [{ value: parsed.slug, label: `Missing profile (${parsed.slug})` }]
          : []),
        ...profiles.map((p) => ({ value: p.slug, label: `${p.name} (${p.slug})` })),
        ...(profiles.length === 0 && !parsed.slug
          ? [{ value: '', label: '— No library profiles —' }]
          : []),
      ];
      return (
        <div className="flex flex-wrap items-center gap-2 min-w-[260px]">
          <RadioGroup
            options={modeOptions}
            value={parsed.mode}
            ariaLabel="style_profile mode"
            onChange={(nextMode) => {
              if (disabled || stagedForClear) return;
              if (nextMode === 'library') {
                const nextSlug = parsed.slug || profiles[0]?.slug || '';
                onChangeValue(meta.field_path, formatStyleProfileValue('library', nextSlug));
              } else {
                onChangeValue(meta.field_path, formatStyleProfileValue(nextMode));
              }
            }}
          />
          {parsed.mode === 'library' ? (
            <Select
              ariaLabel="style_profile library slug"
              disabled={disabled || stagedForClear}
              value={parsed.slug ?? ''}
              options={slugOptions}
              onChange={(nextSlug) => {
                if (nextSlug) {
                  onChangeValue(meta.field_path, formatStyleProfileValue('library', nextSlug));
                }
              }}
              className="min-w-[200px] flex-1"
            />
          ) : null}
        </div>
      );
    }

    if (meta.field_path === 'toolpack') {
      const names = Object.keys(toolpacks);
      const current = typeof effectiveValue === 'string' ? effectiveValue : '';
      const tools = current ? toolpacks[current] : undefined;
      const options = [
        ...(current === '' ? [{ value: '', label: '— inherit / unset —' }] : []),
        ...names.map((name) => ({ value: name, label: name })),
      ];
      return (
        <div className="min-w-[200px]">
          <Select
            ariaLabel={meta.field_path}
            disabled={disabled || stagedForClear}
            value={current}
            options={options}
            onChange={(next) => {
              if (next) onChangeValue(meta.field_path, next);
            }}
            className="w-full"
          />
          <CollapsibleReveal open={Boolean(tools)} innerClassName="pt-1.5">
            {tools ? (
              <div className="text-[11px] text-[var(--ink-muted)] font-mono leading-snug">
                {tools.length > 0 ? tools.join(', ') : 'No tools'}
              </div>
            ) : null}
          </CollapsibleReveal>
        </div>
      );
    }

    if (meta.enum_values && meta.enum_values.length > 0) {
      const current = typeof effectiveValue === 'string' ? effectiveValue : '';
      const options = [
        ...(current === '' ? [{ value: '', label: '— inherit / unset —' }] : []),
        ...meta.enum_values.map((val) => ({ value: val, label: val })),
      ];
      return (
        <Select
          ariaLabel={meta.field_path}
          disabled={disabled || stagedForClear}
          value={current}
          options={options}
          onChange={(next) => {
            if (next) onChangeValue(meta.field_path, next);
          }}
          className="min-w-[180px]"
        />
      );
    }

    if (meta.type === 'boolean') {
      const checked = Boolean(effectiveValue);
      return (
        <Switch
          ariaLabel={meta.field_path}
          checked={checked}
          disabled={disabled || stagedForClear}
          onChange={(next) => onChangeValue(meta.field_path, next)}
        />
      );
    }

    if (meta.type === 'availability_windows') {
      const list = Array.isArray(effectiveValue) ? effectiveValue.map(String) : [];
      return (
        <AvailabilityWindowsEditor
          windows={list}
          disabled={disabled || stagedForClear}
          onChange={(next) => onChangeValue(meta.field_path, next)}
        />
      );
    }

    if (meta.type === 'string_list') {
      const list = Array.isArray(effectiveValue) ? effectiveValue.map(String) : [];
      const multiline = MULTILINE_STRING_LIST_FIELDS.has(meta.field_path);
      return (
        <StringListEditor
          ariaLabel={meta.field_path}
          items={list}
          multiline={multiline}
          mono={!multiline}
          disabled={disabled || stagedForClear}
          placeholder={
            meta.field_path === 'instructions'
              ? 'Add behavioral instruction for this tier…'
              : meta.field_path === 'cold_start_voice_notes'
                ? 'Add cold-start style note…'
                : 'Add value…'
          }
          addLabel={multiline ? 'Add note' : 'Add'}
          onChange={(next) => onChangeValue(meta.field_path, next)}
        />
      );
    }

    if (meta.type === 'integer' || meta.type === 'long' || meta.type === 'double') {
      const currentStr =
        effectiveValue === undefined || effectiveValue === null ? '' : String(effectiveValue);
      const byteHelper = meta.field_path.endsWith('max_size_bytes')
        ? formatBytesHelper(typeof effectiveValue === 'number' ? effectiveValue : Number(currentStr))
        : null;
      const isFloat = meta.type === 'double';
      return (
        <div className="flex items-center gap-2">
          <NumberInput
            ariaLabel={meta.field_path}
            value={currentStr}
            step={isFloat ? 0.05 : 1}
            isFloat={isFloat}
            disabled={disabled || stagedForClear}
            onChangeNumber={(num) => onChangeValue(meta.field_path, num)}
            className="w-36"
          />
          {byteHelper ? (
            <span className="text-xs font-mono text-[var(--ink-muted)] whitespace-nowrap">
              {byteHelper}
            </span>
          ) : null}
        </div>
      );
    }

    const currentStr =
      effectiveValue === undefined || effectiveValue === null ? '' : String(effectiveValue);

    if (meta.type === 'duration') {
      return (
        <DurationInput
          ariaLabel={meta.field_path}
          scale={LONG_DURATION_FIELDS.has(meta.field_path) ? 'long' : 'short'}
          disabled={disabled || stagedForClear}
          value={currentStr}
          onChange={(next) => onChangeValue(meta.field_path, next)}
        />
      );
    }

    if (MULTILINE_STRING_FIELDS.has(meta.field_path)) {
      return (
        <TextArea
          rows={6}
          aria-label={meta.field_path}
          disabled={disabled || stagedForClear}
          value={currentStr}
          placeholder="Blank falls back to classpath prompts/style-curator-instructions.md…"
          onChange={(e) => onChangeValue(meta.field_path, e.target.value)}
          className="w-full"
        />
      );
    }

    if (MODEL_FIELD_PATHS.has(meta.field_path)) {
      return (
        <ModelCombobox
          fieldPath={meta.field_path}
          value={currentStr}
          disabled={disabled || stagedForClear}
          onChange={(next) => onChangeValue(meta.field_path, next)}
        />
      );
    }

    return (
      <TextInput
        mono={meta.field_path.includes('model')}
        aria-label={meta.field_path}
        disabled={disabled || stagedForClear}
        value={currentStr}
        placeholder="unset"
        onChange={(e) => onChangeValue(meta.field_path, e.target.value)}
        className={isWideControl ? 'w-full max-w-md' : 'w-44'}
      />
    );
  };

  return (
    <div
      className={[
        'py-3.5 px-4 border-b border-[var(--border-subtle)] last:border-b-0 transition-colors',
        isDirty ? 'bg-[var(--accent-soft)]/35' : '',
        stagedForClear ? 'opacity-70' : '',
      ].join(' ')}
    >
      <div
        className={
          isWideControl
            ? 'space-y-2.5'
            : 'flex flex-wrap items-center justify-between gap-3'
        }
      >
        <div className="space-y-1 min-w-0">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-xs font-mono font-medium text-[var(--ink-primary)] break-all">
              {meta.field_path}
            </span>
            <Badge tone={badge.tone} title={badge.title}>
              {badge.label}
            </Badge>
            {scopeType === 'chat' && meta.mcp_writable ? (
              <Badge tone="accent" title="Also writable by Hermes via Owner Control Protocol /mcp">
                MCP
              </Badge>
            ) : null}
            {stagedForClear ? <Badge tone="warn">Pending reset</Badge> : null}
          </div>

          {meta.description ? (
            <p className="text-xs text-[var(--ink-muted)] leading-snug max-w-2xl">
              {meta.description}
            </p>
          ) : null}

          {overriddenOnThisScope && !stagedForClear ? (
            <div className="text-xs text-[var(--ink-muted)]">
              Baseline:{' '}
              <span className="font-mono">{formatBaselinePreview(provenance.baseline_value)}</span>
            </div>
          ) : null}
          {provenance.quarantined && provenance.quarantine_reason ? (
            <div className="text-xs text-[var(--danger-ink)]">{provenance.quarantine_reason}</div>
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {renderControl()}
          {overriddenOnThisScope ? (
            <Button
              variant="ghost"
              size="sm"
              disabled={disabled}
              onClick={() => onToggleClear(meta.field_path)}
              icon={<RotateCcw className="w-3.5 h-3.5" />}
              title={stagedForClear ? 'Undo pending reset' : 'Reset field to baseline'}
            >
              {stagedForClear ? 'Undo' : 'Reset'}
            </Button>
          ) : null}
        </div>
      </div>
    </div>
  );
}
